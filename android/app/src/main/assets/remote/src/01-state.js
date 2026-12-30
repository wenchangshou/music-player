(() => {
  "use strict";

  const $ = id => document.getElementById(id);

  // --- State & Session ---
  const hashVal = location.hash.slice(1);
  let sharedCode = /^[0-9]{6}$/.test(hashVal) ? hashVal : "";
  // The unified page (/remote) plays either in this browser or on a device of the account.
  // Which one is chosen in the "播放到" switcher and kept here; switching reloads the page.
  const unifiedPage = document.documentElement.dataset.unified === "1";
  const OUTPUT_KEY = "listening_room_output";
  const savedOutput = (() => {
    // Browser tabs are independent players. Only a desktop app restores its
    // last target across a fresh launch. Reloading always keeps this tab's pick.
    try {
      const target = sessionStorage.getItem(OUTPUT_KEY);
      if (target) return target;
      if (window.listeningRoomDesktop?.isDesktop) return localStorage.getItem(OUTPUT_KEY) || "";
    } catch {}
    return "";
  })();
  const central = unifiedPage
    ? Boolean(savedOutput) && savedOutput !== "browser"
    : document.documentElement.dataset.central === "1";
  let webPlayerMode = unifiedPage ? !central : document.documentElement.dataset.webPlayer === "1";
  if (unifiedPage) {
    if (central) document.documentElement.dataset.central = "1";
    else document.documentElement.dataset.webPlayer = "1";
  }
  let key = (!webPlayerMode && !sharedCode && !hashVal.startsWith("/") && hashVal.length > 10) ? hashVal : "";
  const sessionKey = "tidal-lan-pair";
  const webAuthStorageKey = "listening_room_web_auth";
  const webClientIdStorageKey = "listening_room_client_id";
  const webClientId = (() => {
    const gen = () => "cli_" + Math.random().toString(36).slice(2, 10) + Date.now().toString(36).slice(-6);
    try {
      let cid = sessionStorage.getItem(webClientIdStorageKey);
      if (!cid || !/^[A-Za-z0-9_.:-]{6,64}$/.test(cid)) {
        cid = gen();
        sessionStorage.setItem(webClientIdStorageKey, cid);
      }
      return cid;
    } catch {
      return gen();
    }
  })();
  function isStreamingServerMode() {
    return webPlayerMode || Boolean(lastState?.streamingStatus) || lastState?.version === "web-2.0";
  }
  let device = "";
  const adminSessionKey = "tidal-central-admin";
  const accountSessionKey = "tidal-player-account";
  let ready = false;
  let lastState = null;
  let pollActive = false;
  let seeking = false;
  let currentVolume = 80;
  let volumeDragging = false;
  let volumeDebounceTimer = null;
  let lastVolumeUserActionTime = 0;
  let activeView = "player";
  let libraryTab = "local";
  let currentLyrics = [];
  let currentLyricsTrackId = null;
  let activeLyricIndex = -1;
  let isLyricsViewFs = false;
  let currentSearchSource = "local";
  let searchDebounceTimer = null;
  let libraryRevision = 0;
  let currentPlaylist = "";
  let currentCollection = null;
  let currentGroup = null;
  let localSubCat = "songs";
  let detailStack = [];
  let currentDetail = null;
  let currentDetailTracks = [];
  let libraryOffset = 0;
  let libraryNext = -1;
  let autoDjEnabled = true; // 以手机上报的状态为准
  let libraryHasMore = false;
  let localPlaylistsCache = [];

  function readLanPair() {
    try {
      // Both outputs of the unified page share one account session.
      if (webPlayerMode || unifiedPage) return localStorage.getItem(webAuthStorageKey) || "";
      return localStorage.getItem(sessionKey) || sessionStorage.getItem(sessionKey) || "";
    } catch { return ""; }
  }
  function saveLanPair(val) {
    try {
      if (webPlayerMode || unifiedPage) {
        if (val) localStorage.setItem(webAuthStorageKey, val);
        else localStorage.removeItem(webAuthStorageKey);
        return;
      }
      if (val) localStorage.setItem(sessionKey, val);
      else localStorage.removeItem(sessionKey);
      if (val) sessionStorage.setItem(sessionKey, val);
      else sessionStorage.removeItem(sessionKey);
    } catch {}
  }
  if (!key) key = readLanPair();
  if (key && !sharedCode) saveLanPair(key);

  function showPairPanel(message) {
    ready = false;
    $("status").textContent = message || "请先在手机配对";
    $("status").classList.remove("ok");
    $("pairPanel").hidden = false;
    if (sharedCode) $("pairCode").value = sharedCode;
  }

  // 手机没有要求配对码时（默认），页面自己完成配对，无需输入；要求配对码时才显示输入框。
  let autoPairing = null;
  function autoPair() {
    if (central || webPlayerMode) return Promise.resolve(false);
    if (autoPairing) return autoPairing;
    autoPairing = (async () => {
      try {
        const res = await fetch("/api/pair", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ code: "" })
        });
        const json = res.ok ? await res.json().catch(() => ({})) : {};
        if (!json.key) return false;
        key = json.key;
        saveLanPair(key);
        $("pairPanel").hidden = true;
        pollState();
        loadDownloads();
        applyRouteFromHash(location.hash);
        return true;
      } catch {
        return false;
      }
    })();
    autoPairing.then(ok => {
      // Allow another try later (e.g. after the phone restarts or the key changes).
      setTimeout(() => { autoPairing = null; }, ok ? 0 : 5000);
    });
    return autoPairing;
  }

  function requireLanPair(message) {
    ready = false;
    if (central) {
      cloudRequireLogin(message);
      return;
    }
    if (webPlayerMode) {
      if (typeof webRequireLogin === "function") webRequireLogin(message);
      return;
    }
    if (sharedCode) {
      showPairPanel(message);
      return;
    }
    $("status").textContent = "正在连接播放器…";
    autoPair().then(ok => { if (!ok) showPairPanel(message); });
  }

  async function pair(code) {
    if (!code || !/^[0-9]{6}$/.test(code.trim())) {
      toast("请输入 6 位数字配对码", "i-trash");
      return;
    }
    const cleanCode = code.trim();
    const btn = $("pairForm").querySelector("button");
    btn.disabled = true;
    $("pairCode").disabled = true;
    $("status").textContent = "正在验证配对码…";
    try {
      const res = await fetchJson("/api/pair", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ code: cleanCode })
      }, 8000);
      if (!res.key) throw new Error("配对失败，未收到密钥");
      key = res.key;
      saveLanPair(key);
      sharedCode = "";
      $("pairCode").value = "";
      $("pairPanel").hidden = true;
      toast("设备配对成功！", "i-music");
      pollState();
      loadDownloads();
      applyRouteFromHash("");
    } catch (err) {
      toast(err.message, "i-trash");
      $("status").textContent = err.message;
    } finally {
      btn.disabled = false;
      $("pairCode").disabled = false;
    }
  }

  $("pairForm").addEventListener("submit", e => {
    e.preventDefault();
    pair($("pairCode").value);
  });

  $("btnDevices").addEventListener("click", () => {
    if (unifiedPage && (key || webAuthOk)) {
      openOutputSwitcher();
      return;
    }
    if (webPlayerMode) {
      if (!key && typeof webRequireLogin === "function") {
        webRequireLogin();
      } else {
        const who = (typeof webAuthUsername === "string" && webAuthUsername) ? webAuthUsername : (lastState?.username || "");
        toast(who ? `当前账号：${who} · 独立无损播放端` : "当前为本机独立无损播放端", "i-music");
      }
      return;
    }
    if (central) {
      if (!key) cloudRequireLogin();
      else if ($("adminPanel").hidden || $("cloudDeviceBox").hidden) openCloudDevices();
      else if (device) $("adminPanel").hidden = true;
    } else {
      $("pairPanel").hidden = !$("pairPanel").hidden;
      if (!$("pairPanel").hidden) $("pairCode").focus();
    }
  });

