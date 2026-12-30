  // =========================================================================
  // 云端（中转服务器）模式：必须登录播放器账号，登录后选择要遥控的终端。
  // 登录会话在浏览器内共享。统一页面分别保存各标签页的遥控目标。
  // =========================================================================

  const CLOUD_DEVICE_KEY = "tidal-central-device";
  let cloudDevices = [];
  let cloudDeviceName = "";
  let cloudDeviceMirror = null;
  let cloudPolling = false;
  let cloudRefreshTimer = null;

  function cloudSavedDevice() {
    try { return localStorage.getItem(CLOUD_DEVICE_KEY) || ""; } catch { return ""; }
  }

  function cloudSaveDevice(id) {
    try {
      if (id) localStorage.setItem(CLOUD_DEVICE_KEY, id);
      else localStorage.removeItem(CLOUD_DEVICE_KEY);
    } catch {}
  }

  /** 同一套网页也在桌面应用内运行。设备名应反映实际的播放端。 */
  function cloudClientName() {
    const desk = window.listeningRoomDesktop;
    if (desk?.isDesktop) {
      const system = { darwin: "macOS", win32: "Windows", linux: "Linux" }[desk.platform];
      return system ? `桌面端 · ${system}` : "桌面端";
    }
    const ua = navigator.userAgent;
    const browser = /Edg\//.test(ua) ? "Edge" : /Firefox\//.test(ua) ? "Firefox" : /Chrome\//.test(ua) ? "Chrome"
      : /Safari\//.test(ua) ? "Safari" : "浏览器";
    const os = /Android/.test(ua) ? "Android" : /iPhone|iPad/.test(ua) ? "iOS" : /Mac OS X/.test(ua) ? "macOS"
      : /Windows/.test(ua) ? "Windows" : /Linux/.test(ua) ? "Linux" : "";
    return ["网页", browser, os].filter(Boolean).join(" · ").slice(0, 80);
  }

  function cloudPlatformLabel(d) {
    if (d.platform === "web") return "浏览器";
    if (d.platform === "android") return "Android 播放器";
    return "桌面端";
  }

  // Older relays list account logins alongside players. A web login without
  // an active player ID is not a remote target, even if the login is current.
  function playableCloudDevices(rows) {
    return (rows || []).filter(d => d?.id && !d.self && d.id !== "browser" &&
      (d.platform !== "web" || d.id.startsWith("web-")));
  }

  function cloudLock(locked) {
    document.body.classList.toggle("cloud-locked", locked);
  }

  function cloudShowPanel(mode, message = "") {
    const panel = $("adminPanel");
    if (!panel) return;
    panel.hidden = false;
    $("cloudLoginBox").hidden = mode !== "login";
    $("cloudDeviceBox").hidden = mode !== "devices";
    $("adminMessage").textContent = message;
    if (mode === "login") setTimeout(() => $("accountName")?.focus(), 50);
  }

  /** 会话失效或未登录：锁住界面，只显示登录框。 */
  function cloudRequireLogin(message) {
    if (typeof personalSession !== "undefined") personalSession?.dialog?.close();
    ready = false;
    webAuthOk = false;
    key = "";
    device = "";
    lastState = null;
    window.__notifyDesktopBridge?.();
    if (unifiedPage) closeOutputSwitcher();
    clearSearchResults();
    cloudDeviceName = "";
    cloudDeviceMirror = null;
    $("status").textContent = message || "请登录播放器账号";
    $("status").classList.remove("ok");
    cloudLock(true);
    cloudShowPanel("login", message && message !== "请登录播放器账号" ? message : "");
  }

  async function cloudLogin(username, password) {
    const res = await fetchJson("/account/login", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ username, password, platform: "web", name: cloudClientName() })
    }, 15000);
    if (!res.key) throw new Error("登录失败，未收到会话密钥");
    key = res.key;
    cloudSaveDevice("");
    if (typeof saveOutputTarget === "function") saveOutputTarget("browser");
    saveLanPair(key);
  }

  async function cloudLogout() {
    try { await fetchJson("/account/logout", { method: "POST" }, 8000); } catch {}
    key = "";
    saveLanPair("");
    cloudSaveDevice("");
    if (typeof saveOutputTarget === "function") saveOutputTarget("browser");
    cloudRequireLogin();
    $("status").textContent = "已退出登录";
  }

  function cloudAgo(seconds) {
    if (seconds == null) return "";
    if (seconds < 90) return "刚刚在线";
    if (seconds < 3600) return `${Math.round(seconds / 60)} 分钟前在线`;
    if (seconds < 86400) return `${Math.round(seconds / 3600)} 小时前在线`;
    return `${Math.round(seconds / 86400)} 天前在线`;
  }

  let cloudAccountUsername = "";

  async function cloudLoadDevices() {
    const res = await fetchJson("/api/devices", {}, 10000);
    webAuthOk = true;
    cloudAccountUsername = res.username || cloudAccountUsername;
    cloudDevices = playableCloudDevices(res.devices);
    return cloudDevices;
  }

  function renderCloudDevices() {
    const list = $("cloudDeviceList");
    if (!list) return;
    list.replaceChildren();
    if (!cloudDevices.length) {
      const empty = document.createElement("p");
      empty.className = "modal-lead";
      empty.textContent = "暂无其他播放器。请在另一台电脑、浏览器或安卓设备上登录同一账号并打开播放器。";
      list.append(empty);
      return;
    }
    const sorted = [...cloudDevices].sort((a, b) => (b.online - a.online) || (a.name || a.id).localeCompare(b.name || b.id));
    for (const d of sorted) {
      const row = document.createElement("button");
      row.type = "button";
      row.className = "cloud-device" + (d.id === device ? " current" : "") + (d.online ? "" : " offline");
      const playing = d.online && d.nowPlaying?.title
        ? `${(d.nowPlaying.playing ?? d.playing) ? "正在播放" : "已暂停"} · ${d.nowPlaying.title}${d.nowPlaying.artist ? " — " + d.nowPlaying.artist : ""}`
        : "";
      const state = d.online ? "在线" : (cloudAgo(d.lastSeenAgo) || "离线");
      row.innerHTML = `<span class="dot"></span>
        <span class="info"><span class="name"></span><span class="meta"></span><span class="np"></span></span>
        <span class="pick"></span>`;
      const mirrorText = d.mirror && d.mirror.tracks > 0
        ? `云端曲库 ${d.mirror.tracks} 首 / ${d.mirror.albums || 0} 张专辑`
        : "";
      remoteArt.thumbnail(row, d.nowPlaying, getArtworkUrl(d.nowPlaying, 160));
      row.querySelector(".name").textContent = d.name || d.id;
      row.querySelector(".meta").textContent = [cloudPlatformLabel(d), state, d.version ? "v" + d.version : "", mirrorText].filter(Boolean).join(" · ");
      row.querySelector(".np").textContent = playing;
      row.querySelector(".np").hidden = !playing;
      row.disabled = !d.online && !mirrorText;
      row.querySelector(".pick").textContent = d.id === device ? "当前" : (d.online ? "遥控" : (mirrorText ? "浏览曲库" : "离线"));
      row.addEventListener("click", () => chooseCloudDevice(d));
      list.append(row);
    }
  }

  async function openCloudDevices() {
    if (unifiedPage) {
      cloudLock(false);
      $("adminPanel").hidden = true;
      if (!device) {
        cloudDeviceName = "";
        cloudDeviceMirror = null;
        lastState = null;
        ready = false;
        window.__notifyDesktopBridge?.();
        syncPlaybackAvailability();
        resetQueueStore();
      }
      return openOutputSwitcher();
    }
    cloudShowPanel("devices");
    $("cloudDeviceList").textContent = "正在读取终端…";
    try {
      await cloudLoadDevices();
      renderCloudDevices();
    } catch (err) {
      if (err.status !== 401) $("adminMessage").textContent = err.message;
    }
    clearInterval(cloudRefreshTimer);
    // 选择终端时每 5 秒刷新在线状态。
    cloudRefreshTimer = setInterval(async () => {
      if ($("adminPanel").hidden || $("cloudDeviceBox").hidden) return clearInterval(cloudRefreshTimer);
      try { await cloudLoadDevices(); renderCloudDevices(); } catch {}
    }, 5000);
  }

  function chooseCloudDevice(d) {
    const switching = device && device !== d.id;
    if (device !== d.id) clearSearchResults();
    device = d.id;
    cloudDeviceName = d.name || d.id;
    cloudDeviceMirror = d.mirror || null;
    // The browser and the desktop app already use this server's library.
    if (device.startsWith("web-")) libraryScope = "device";
    cloudSaveDevice(d.id);
    if (unifiedPage) saveOutputTarget(d.id);
    lastState = null;
    ready = false;
    window.__notifyDesktopBridge?.();
    syncPlaybackAvailability();
    resetQueueStore();
    clearInterval(cloudRefreshTimer);
    $("adminPanel").hidden = true;
    cloudLock(false);
    const hasMirror = Boolean(cloudDeviceMirror && cloudDeviceMirror.tracks > 0);
    $("status").textContent = d.online
      ? `正在连接「${d.name}」…`
      : (hasMirror ? `「${d.name}」离线 · 可浏览云端曲库（${cloudDeviceMirror.tracks} 首）` : `「${d.name}」当前离线，上线后自动同步`);
    $("status").classList.remove("ok");
    if (switching) toast(`已切换到「${d.name}」`, "i-devices");
    pollFailures = 0;
    if (!cloudPolling) {
      cloudPolling = true;
      pollNow();
    } else {
      pollNow();
    }
    if (d.online) loadDownloads();
    if (!d.online && hasMirror && (!location.hash || location.hash === "#" || location.hash === "#/player")) {
      showView("library");
    } else {
      applyRouteFromHash(location.hash);
    }
  }

  /** 只恢复明确选择过的设备。离线或退出登录时，不能把命令转给另一台在线设备。 */
  async function cloudStart(target = unifiedPage ? savedOutput : cloudSavedDevice()) {
    if (!key && !unifiedPage) {
      cloudRequireLogin();
      return;
    }
    cloudLock(true);
    $("status").textContent = "正在读取终端…";
    let devices;
    try {
      devices = await cloudLoadDevices();
    } catch (err) {
      if (err.status === 401) return; // fetchJson 已切到登录框
      $("status").textContent = err.message;
      if (unifiedPage) return openCloudDevices();
      cloudShowPanel("devices", err.message);
      return;
    }
    const saved = devices.find(d => d.id === target);
    if (saved && (saved.online || saved.mirror?.tracks > 0)) return chooseCloudDevice(saved);
    $("status").textContent = target ? "原播放设备已离线，请重新选择" : "请选择要遥控的设备";
    return openCloudDevices();
  }

  function mountCloud() {
    if (!central) return;
    const style = document.createElement("style");
    style.textContent = `
body.cloud-locked .app-shell { grid-template-columns: minmax(0, 1fr) !important; min-height: 100dvh; align-items: center; }
body.cloud-locked { padding-bottom: 0 !important; }
body.cloud-locked main > section:not(#adminPanel), body.cloud-locked .app-sidebar, body.cloud-locked .mobile-tabbar,
body.cloud-locked #miniPlayer, body.cloud-locked #rightDrawer, body.cloud-locked #rightDrawerBackdrop,
body.cloud-locked #btnMobileMood, body.cloud-locked #btnMobileAiChat, body.cloud-locked #btnMobileSettings { display: none !important; }
#adminPanel { max-width: 520px; margin: 32px auto; }
#adminPanel h2 { margin: 0 0 6px; font-size: 21px; }
#accountForm input { flex: 1 1 160px; }
.cloud-device-list { display: flex; flex-direction: column; gap: 8px; margin-top: 12px; }
.cloud-device { display: grid; grid-template-columns: 10px 1fr auto; align-items: center; gap: 12px; width: 100%; text-align: left;
  padding: 12px 14px; border-radius: var(--radius-md); border: 1px solid var(--border); background: var(--surface-raised);
  color: var(--ink); font: inherit; cursor: pointer; }
.cloud-device:hover { border-color: var(--border-focus); }
.cloud-device.current { border-color: var(--accent); background: var(--accent-tint); }
.cloud-device .dot { width: 9px; height: 9px; border-radius: 50%; background: var(--success); box-shadow: 0 0 0 3px var(--success-bg); }
.cloud-device.offline .dot { background: var(--dim); box-shadow: none; }
.cloud-device .info { display: flex; flex-direction: column; min-width: 0; }
.cloud-device .name { font-weight: 650; }
.cloud-device .meta, .cloud-device .np { font-size: 12px; color: var(--muted); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.cloud-device .np { color: var(--ink); opacity: .85; margin-top: 2px; }
.cloud-device .pick { font-size: 12px; font-weight: 650; color: var(--accent); }
.cloud-actions { display: flex; gap: 8px; justify-content: space-between; margin-top: 14px; flex-wrap: wrap; }
.cloud-actions button { font: inherit; font-size: 12.5px; padding: 6px 14px; border-radius: var(--radius-full); border: 1px solid var(--border);
  background: transparent; color: var(--muted); cursor: pointer; }
.cloud-actions button:hover { color: var(--ink); border-color: var(--border-focus); }
`;
    document.head.append(style);

    const panel = $("adminPanel");
    const form = $("accountForm");
    const title = panel.querySelector("h2");
    const lead = panel.querySelector(".modal-lead");
    const login = document.createElement("div");
    login.id = "cloudLoginBox";
    title.textContent = "登录播放器账号";
    lead.textContent = "云端遥控需要登录。登录后可选择账号下任意一台在线的播放器。";
    login.append(title, lead, form);
    const devices = document.createElement("div");
    devices.id = "cloudDeviceBox";
    devices.hidden = true;
    devices.innerHTML = `<h2>选择终端</h2><p class="modal-lead">选择要遥控的播放器。离线的终端上线后会自动同步。</p>
      <div class="cloud-device-list" id="cloudDeviceList"></div>
      <div class="cloud-actions"><button type="button" id="cloudRefresh">刷新</button><button type="button" id="cloudLogout">退出登录</button></div>`;
    panel.prepend(login, devices);
    $("cloudRefresh").addEventListener("click", openCloudDevices);
    $("cloudLogout").addEventListener("click", cloudLogout);

    form.addEventListener("submit", async e => {
      e.preventDefault();
      const btn = form.querySelector("button");
      btn.disabled = true;
      $("adminMessage").textContent = "";
      try {
        await cloudLogin($("accountName").value.trim(), $("accountPassword").value);
        $("accountPassword").value = "";
        toast("登录成功", "i-music");
        await cloudStart("");
      } catch (err) {
        $("adminMessage").textContent = err.status === 400 ? "用户名或密码格式无效" : err.message;
      } finally {
        btn.disabled = false;
      }
    });

    if (!unifiedPage) $("btnDevices").title = "选择终端 / 账号";
  }
