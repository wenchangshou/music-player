(() => {
  "use strict";

  const $ = id => document.getElementById(id);
  const TOKEN_STORAGE_KEY = "listening_room_web_auth";
  const THEME_STORAGE_KEY = "listening_room_admin_theme";

  let authToken = "";
  try { authToken = localStorage.getItem(TOKEN_STORAGE_KEY) || ""; } catch (_) {}
  let currentUser = "";
  let needsSetup = false;
  let activeTab = "overview";
  let overviewData = null;
  let cachedSources = [];
  let cachedDlData = null;
  let dlFilter = "all";
  let dlAutoRefresh = true;
  let dlPollTimer = null;
  let scanPollTimer = null;
  let tidalPollTimer = null;
  let neteasePollTimer = null;
  let cachedMcpToken = "";
  let explorerRoot = "";
  let explorerPath = "";

  const AI_PRESETS = {
    deepseek: { endpoint: "https://api.deepseek.com/v1", model: "deepseek-chat" },
    openai: { endpoint: "https://api.openai.com/v1", model: "gpt-4o-mini" },
    openrouter: { endpoint: "https://openrouter.ai/api/v1", model: "google/gemini-2.5-flash" },
    custom: { endpoint: "", model: "" },
  };

  function toast(msg, type = "") {
    const stack = $("toastStack");
    if (!stack) return;
    const el = document.createElement("div");
    el.className = `toast-item ${type}`.trim();
    el.textContent = msg;
    stack.appendChild(el);
    setTimeout(() => {
      el.style.opacity = "0";
      el.style.transition = "opacity 0.2s ease";
      setTimeout(() => el.remove(), 220);
    }, 3400);
  }

  function fmtBytes(bytes) {
    const b = Number(bytes || 0);
    if (b <= 0) return "0 B";
    const units = ["B", "KB", "MB", "GB", "TB"];
    let i = 0;
    let v = b;
    while (v >= 1024 && i < units.length - 1) {
      v /= 1024;
      i++;
    }
    return `${v >= 100 ? v.toFixed(0) : v >= 10 ? v.toFixed(1) : v.toFixed(2)} ${units[i]}`;
  }

  function fmtDuration(sec) {
    const s = Math.max(0, Math.floor(Number(sec || 0)));
    const d = Math.floor(s / 86400);
    const h = Math.floor((s % 86400) / 3600);
    const m = Math.floor((s % 3600) / 60);
    if (d > 0) return `${d}天 ${h}小时 ${m}分`;
    if (h > 0) return `${h}小时 ${m}分`;
    return `${m}分 ${s % 60}秒`;
  }

  function fmtTimeAgo(ts) {
    if (!ts) return "-";
    const diff = Math.max(0, Math.floor(Date.now() / 1000 - Number(ts)));
    if (diff < 10) return "刚刚";
    if (diff < 60) return `${diff}秒前`;
    if (diff < 3600) return `${Math.floor(diff / 60)}分钟前`;
    if (diff < 86400) return `${Math.floor(diff / 3600)}小时前`;
    return `${Math.floor(diff / 86400)}天前`;
  }

  function fmtExpiry(ts) {
    if (!ts) return "-";
    const d = new Date(Number(ts) * 1000);
    return d.toLocaleDateString("zh-CN") + " " + d.toLocaleTimeString("zh-CN", { hour: "2-digit", minute: "2-digit" });
  }

  function applyTheme(theme) {
    document.documentElement.dataset.theme = theme;
    try { localStorage.setItem(THEME_STORAGE_KEY, theme); } catch (_) {}
  }

  function initTheme() {
    let saved = "dark";
    try { saved = localStorage.getItem(THEME_STORAGE_KEY) || "dark"; } catch (_) {}
    applyTheme(saved);
  }

  async function apiFetch(url, opts = {}) {
    const headers = Object.assign({}, opts.headers || {});
    if (authToken && !headers.Authorization) {
      headers.Authorization = `Bearer ${authToken}`;
    }
    const res = await fetch(url, { ...opts, headers, credentials: "same-origin" });
    const data = await res.json().catch(() => ({}));
    if (res.status === 401) {
      showGateLogin(Boolean(data.needsSetup), data.error || "登录已过期，请重新登录");
      throw new Error(data.error || "未登录");
    }
    if (res.status === 403) {
      throw new Error(data.error || "权限不足：仅管理员可执行此操作");
    }
    if (!res.ok) {
      throw new Error(data.error || `请求失败 (HTTP ${res.status})`);
    }
    return data;
  }

  async function callControl(op, extra = {}) {
    return apiFetch("/api/control", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ op, ...extra }),
    });
  }

  async function callAdmin(action, extra = {}) {
    return apiFetch("/admin/api/action", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ action, ...extra }),
    });
  }

  // ─── Auth Gate ──────────────────────────────────────────────────────────

  function showGateLogin(isSetup, message = "") {
    stopAllTimers();
    needsSetup = Boolean(isSetup);
    $("adminShell").hidden = true;
    $("mobileBar").hidden = true;
    $("gateWrap").hidden = false;
    $("gateForm").hidden = false;
    $("gateForbidden").hidden = true;
    $("gateTitle").textContent = needsSetup ? "初始化流媒体管理员账号" : "流媒体管理后台";
    $("gateSub").textContent = needsSetup
      ? "首次部署请创建首位管理员账号，创建后即可配置音源、流媒体平台与普通听众账号。"
      : "请使用管理员账号登录以管理音源、流媒体账号、下载任务与用户权限。";
    $("gateSubmit").textContent = needsSetup ? "创建管理员并进入后台" : "登录管理后台";
    $("gateErr").textContent = message || "";
  }

  function showGateForbidden(username) {
    stopAllTimers();
    $("adminShell").hidden = true;
    $("mobileBar").hidden = true;
    $("gateWrap").hidden = false;
    $("gateForm").hidden = true;
    $("gateForbidden").hidden = false;
    $("gateTitle").textContent = "访问受限";
    $("gateSub").textContent = "此页面仅向管理员开放。";
    $("gateCurUser").textContent = username || "";
  }

  function showAdminShell(username) {
    currentUser = username || "";
    $("gateWrap").hidden = true;
    $("adminShell").hidden = false;
    $("mobileBar").hidden = false;
    $("sideUser").textContent = currentUser || "admin";
  }

  async function bootstrap() {
    try {
      const hdrs = authToken ? { Authorization: `Bearer ${authToken}` } : {};
      const res = await fetch("/account/bootstrap", { headers: hdrs, credentials: "same-origin" });
      const data = await res.json().catch(() => ({}));
      if (!data.authenticated) {
        showGateLogin(Boolean(data.needsSetup));
        return;
      }
      if (!data.isAdmin) {
        showGateForbidden(data.username || "");
        return;
      }
      showAdminShell(data.username || "");
      await loadOverview();
      switchTab(location.hash.replace(/^#\/?/, "") || "overview");
    } catch (err) {
      showGateLogin(false, `无法连接服务器：${err.message}`);
    }
  }

  async function doLogout() {
    stopAllTimers();
    try {
      await fetch("/account/logout", {
        method: "POST",
        headers: authToken ? { Authorization: `Bearer ${authToken}`, "Content-Type": "application/json" } : { "Content-Type": "application/json" },
        body: "{}",
        credentials: "same-origin",
      });
    } catch (_) {}
    authToken = "";
    try { localStorage.removeItem(TOKEN_STORAGE_KEY); } catch (_) {}
    showGateLogin(false);
    toast("已退出登录");
  }

  // ─── Navigation ─────────────────────────────────────────────────────────

  function stopAuthPolls() {
    if (tidalPollTimer) { clearInterval(tidalPollTimer); tidalPollTimer = null; }
    if (neteasePollTimer) { clearInterval(neteasePollTimer); neteasePollTimer = null; }
  }

  function stopAllTimers() {
    stopAuthPolls();
    if (dlPollTimer) { clearInterval(dlPollTimer); dlPollTimer = null; }
    if (scanPollTimer) { clearInterval(scanPollTimer); scanPollTimer = null; }
  }

  function switchTab(tab) {
    const valid = ["overview", "sources", "streaming", "downloads", "users", "integrations"];
    if (!valid.includes(tab)) tab = "overview";
    activeTab = tab;
    if (location.hash !== `#${tab}`) {
      history.replaceState(null, "", `#${tab}`);
    }
    document.querySelectorAll("#adminNav .nav-btn").forEach(btn => {
      btn.classList.toggle("active", btn.dataset.tab === tab);
    });
    document.querySelectorAll(".admin-tab").forEach(sec => {
      sec.hidden = sec.id !== `tab-${tab}`;
    });
    $("adminSidebar").classList.remove("open");

    if (tab === "overview") loadOverview();
    if (tab === "sources") { loadOverview(); loadExplorerRoots(); }
    if (tab === "streaming") loadStreamingStatus();
    if (tab === "downloads") { loadDownloads(); ensureDlPoller(); }
    if (tab === "users") loadUsersAndSessions();
    if (tab === "integrations") loadOverview();
  }

  // ─── Tab 1: Overview ────────────────────────────────────────────────────

  async function loadOverview() {
    try {
      const data = await apiFetch("/admin/api/overview");
      overviewData = data;
      renderOverview(data);
      renderSourcesList(data.sources || [], data.library?.scan);
      renderStreamingStatus(data.streaming);
      renderDownloadsData(data.downloads);
      renderUsersAndSessions(data.users || [], data.sessions || [], data.currentUser || currentUser);
      renderIntegrations(data);
      watchScanIfActive(data.library?.scan);
    } catch (err) {
      toast(`加载系统状态失败：${err.message}`, "err");
    }
  }

  function renderOverview(data) {
    const srv = data.server || {};
    $("ovServerMeta").textContent = `主机 ${srv.hostName || "-"} · 版本 ${srv.version || "-"} · 已运行 ${fmtDuration(srv.uptimeSec)} · 数据目录 ${srv.dataDir || "-"}`;

    const lib = data.library || {};
    const cls = lib.classical || {};
    $("kpiTracks").textContent = (lib.tracks || 0).toLocaleString();
    $("kpiAlbums").textContent = `${(lib.albums || 0).toLocaleString()} 张专辑`;
    $("kpiClassicalWorks").textContent = (cls.works || 0).toLocaleString();
    $("kpiClassicalSub").textContent = `${cls.composers || 0} 位作曲家 · ${cls.albums || 0} 张唱片`;

    const sources = data.sources || [];
    $("kpiSources").textContent = String(sources.length);
    const stdCnt = sources.filter(s => s.libraryType !== "classical").length;
    const clsCnt = sources.filter(s => s.libraryType === "classical").length;
    $("kpiSourcesSub").textContent = `标准馆 ${stdCnt} · 古典馆 ${clsCnt}`;
    $("navSourcesCount").textContent = String(sources.length);
    $("navSourcesCount").hidden = sources.length === 0;

    const dlCnts = data.downloads?.counts || { all: 0, active: 0, failed: 0, complete: 0 };
    $("kpiDownloads").textContent = String(dlCnts.active || 0);
    $("kpiDownloadsSub").textContent = `已完成 ${dlCnts.complete || 0} · 失败 ${dlCnts.failed || 0}`;
    $("navDlActive").textContent = String(dlCnts.active || 0);
    $("navDlActive").hidden = !dlCnts.active;

    const users = data.users || [];
    const players = data.activePlayers || [];
    $("kpiUsers").textContent = `${users.length} / ${players.length}`;
    const playingNow = players.filter(p => p.playing).length;
    $("kpiPlayersSub").textContent = `${playingNow} 端正在播放 · ${(data.sessions || []).length} 个活跃会话`;

    const cache = data.cache || {};
    $("kpiCache").textContent = fmtBytes(cache.bytes || 0);
    $("kpiCacheSub").textContent = `${cache.files || 0} 个文件 · 上限 ${fmtBytes(cache.maxBytes || 0)}`;

    // Service Status
    const stm = data.streaming || {};
    const tidalOk = Boolean(stm.tidal?.loggedIn || stm.tidal?.connected);
    const qobuzAccounts = stm.qobuz?.accounts || stm.qobuz?.pool || [];
    const qobuzTotal = Number(stm.qobuz?.totalCount ?? stm.qobuz?.poolTotal ?? qobuzAccounts.length);
    const qobuzActive = Number(stm.qobuz?.activeCount ?? stm.qobuz?.poolHealthy ?? 0);
    const qobuzOk = Boolean(stm.qobuz?.loggedIn || stm.qobuz?.connected || qobuzActive > 0);
    const neteaseOk = Boolean(stm.netease?.loggedIn || stm.netease?.connected);
    const rows = [
      {
        name: "TIDAL Max Hi-Res",
        ok: tidalOk,
        text: tidalOk
          ? `已登录 · ${stm.tidal.username || stm.tidal.userId || ""} (${stm.tidal.country || stm.tidal.countryCode || "Global"})`.replace("·  (", "(")
          : "未登录",
      },
      {
        name: "Qobuz Studio 轮询池",
        ok: qobuzOk,
        text: qobuzTotal ? `${qobuzActive}/${qobuzTotal} 可用` : "未配置",
      },
      {
        name: "网易云音乐 VIP",
        ok: neteaseOk,
        text: neteaseOk ? (stm.netease.nickname || "已登录") : "未绑定 VIP",
      },
      {
        name: "海外代理 (TIDAL/Qobuz)",
        ok: Boolean(stm.proxy?.enabled),
        text: stm.proxy?.enabled ? (stm.proxy.url || "已启用") : "直连",
      },
      {
        name: "AI 音乐助理",
        ok: Boolean(data.aiConfig?.configured),
        text: data.aiConfig?.configured ? `${data.aiConfig.provider} · ${data.aiConfig.model}` : "未配置 API Key",
      },
      {
        name: "多端云控中枢",
        ok: Boolean(data.centralRelay?.connected),
        text: data.centralRelay?.connected ? `在线 (${data.centralRelay.username || ""})` : (data.centralRelay?.enabled ? "连接中" : "未接入"),
      },
    ];
    const box = $("ovServiceStatus");
    box.replaceChildren();
    rows.forEach(r => {
      const div = document.createElement("div");
      div.className = "source-card";
      div.style.padding = "9px 12px";
      const left = document.createElement("strong");
      left.style.fontSize = "13px";
      left.textContent = r.name;
      const right = document.createElement("span");
      right.className = `badge ${r.ok ? "ok" : ""}`;
      right.textContent = r.text;
      div.append(left, right);
      box.appendChild(div);
    });

    // Active Players
    $("ovPlayerCountBadge").textContent = `${players.length} 端`;
    const pWrap = $("ovActivePlayers");
    pWrap.replaceChildren();
    if (!players.length) {
      pWrap.innerHTML = `<div class="empty-hint">当前暂无活跃浏览器播放端</div>`;
    } else {
      const tbl = document.createElement("table");
      tbl.innerHTML = `<thead><tr><th>用户</th><th>状态</th><th>当前曲目</th><th>活跃</th></tr></thead><tbody></tbody>`;
      const tb = tbl.querySelector("tbody");
      players.forEach(p => {
        const tr = document.createElement("tr");
        const qMap = { 3: "原盘302", 0: "48k FLAC", 1: "320k AAC", 2: "128k AAC" };
        const tdU = document.createElement("td");
        tdU.textContent = p.username || "-";
        const tdS = document.createElement("td");
        const sp = document.createElement("span");
        sp.className = `badge ${p.playing ? "ok" : ""}`;
        sp.textContent = p.playing ? `▶ 播放中 · ${qMap[p.quality] || ""}` : "⏸ 已暂停";
        tdS.appendChild(sp);
        const tdT = document.createElement("td");
        tdT.textContent = p.nowPlaying ? `${p.nowPlaying.title} — ${p.nowPlaying.artist}` : `队列 ${p.queueTotal} 首`;
        const tdA = document.createElement("td");
        tdA.style.color = "var(--muted)";
        tdA.textContent = fmtTimeAgo(p.lastActive);
        tr.append(tdU, tdS, tdT, tdA);
        tb.appendChild(tr);
      });
      pWrap.appendChild(tbl);
    }
  }

  function updateScanBanners(scan) {
    const active = Boolean(scan && scan.active);
    const msg = scan?.message || "正在扫描音源目录…";
    $("ovScanBanner").hidden = !active;
    $("ovScanText").textContent = msg;
    $("srcScanBanner").hidden = !active;
    $("srcScanBannerText").textContent = msg;
  }

  function watchScanIfActive(scan) {
    updateScanBanners(scan);
    if (scan && scan.active) {
      if (!scanPollTimer) {
        scanPollTimer = setInterval(async () => {
          try {
            const res = await callControl("sources", { action: "list" });
            renderSourcesList(res.sources || [], res.scan);
            updateScanBanners(res.scan);
            if (!res.scan?.active) {
              clearInterval(scanPollTimer);
              scanPollTimer = null;
              toast(res.scan?.message || "音源扫描完成", "ok");
              loadOverview();
            }
          } catch (_) {}
        }, 2200);
      }
    } else if (scanPollTimer) {
      clearInterval(scanPollTimer);
      scanPollTimer = null;
    }
  }

  // ─── Tab 2: Sources & File Explorer ─────────────────────────────────────

  function renderSourcesList(sources, scan) {
    cachedSources = sources || [];
    updateScanBanners(scan);
    $("srcCountBadge").textContent = `${cachedSources.length} 个音源`;
    const list = $("sourcesList");
    list.replaceChildren();
    if (!cachedSources.length) {
      list.innerHTML = `<div class="empty-hint">尚未配置任何存储源，点击右上角「添加存储源」接入 WebDAV / SMB / 本地目录。</div>`;
      return;
    }
    cachedSources.forEach(s => {
      const card = document.createElement("div");
      card.className = "source-card";

      const meta = document.createElement("div");
      meta.className = "source-meta";
      const titleRow = document.createElement("div");
      titleRow.className = "source-title";
      const nameEl = document.createElement("span");
      nameEl.textContent = s.name || s.id;
      const kindB = document.createElement("span");
      kindB.className = "badge info";
      kindB.textContent = (s.kind || "webdav").toUpperCase();
      const libB = document.createElement("span");
      libB.className = `badge ${s.libraryType === "classical" ? "gold" : ""}`;
      libB.textContent = s.libraryType === "classical" ? "🎻 古典音乐馆" : "🎵 本地曲库";
      titleRow.append(nameEl, kindB, libB);
      if (s.kind === "webdav" && s.config?.direct302 !== false) {
        const b302 = document.createElement("span");
        b302.className = "badge ok";
        b302.textContent = "302 直连";
        titleRow.appendChild(b302);
      }
      if (s.rateLimited) {
        const bRl = document.createElement("span");
        bRl.className = "badge warn";
        bRl.textContent = "防风控";
        titleRow.appendChild(bRl);
      }
      const sub = document.createElement("div");
      sub.className = "source-sub";
      const cfg = s.config || {};
      const loc = s.kind === "webdav"
        ? `${cfg.url || ""}${cfg.subpath || ""}`
        : s.kind === "smb"
          ? `smb://${cfg.host || ""}:${cfg.port || 445}/${cfg.share || ""}/${cfg.subpath || ""}`
          : (cfg.path || "");
      sub.textContent = `${loc}  ·  ${s.trackCount ?? 0} 首曲目`;
      meta.append(titleRow, sub);

      const acts = document.createElement("div");
      acts.className = "row-inline";
      const btnScan = document.createElement("button");
      btnScan.className = "sm";
      btnScan.textContent = "扫描";
      btnScan.onclick = async () => {
        try {
          const r = await callControl("sources", { action: "scan", id: s.id });
          watchScanIfActive(r.scan || r);
          toast(`已开始扫描「${s.name}」`, "ok");
        } catch (err) { toast(err.message, "err"); }
      };
      const btnBrowse = document.createElement("button");
      btnBrowse.className = "sm";
      btnBrowse.textContent = "浏览目录";
      btnBrowse.onclick = () => browseDirectory(s.id, "");
      const btnEdit = document.createElement("button");
      btnEdit.className = "sm";
      btnEdit.textContent = "编辑";
      btnEdit.onclick = () => openSourceModal(s);
      const btnDel = document.createElement("button");
      btnDel.className = "sm danger";
      btnDel.textContent = "删除";
      btnDel.onclick = async () => {
        if (!confirm(`确定删除音源「${s.name}」？这会从索引库移除该音源下的曲目记录（不会删除网盘/磁盘原文件）。`)) return;
        try {
          await callControl("sources", { action: "delete", id: s.id });
          toast(`已删除音源「${s.name}」`, "ok");
          loadOverview();
          loadExplorerRoots();
        } catch (err) { toast(err.message, "err"); }
      };
      acts.append(btnScan, btnBrowse, btnEdit, btnDel);
      card.append(meta, acts);
      list.appendChild(card);
    });
  }

  function syncSourceKindFields() {
    const kind = $("srcKindSelect").value;
    $("srcFieldsWebdav").hidden = kind !== "webdav";
    $("srcFieldsSmb").hidden = kind !== "smb";
    $("srcFieldsLocal").hidden = kind !== "local";
  }

  function openSourceModal(src = null) {
    $("srcModalTitle").textContent = src ? `编辑存储源：${src.name}` : "添加存储源";
    $("srcEditId").value = src ? src.id : "";
    $("srcKindSelect").value = src ? (src.kind || "webdav") : "webdav";
    $("srcLibTypeSelect").value = src ? (src.libraryType || "standard") : "standard";
    $("srcNameInput").value = src ? (src.name || "") : "";
    $("srcRateLimitedChk").checked = Boolean(src?.rateLimited);
    const cfg = src?.config || {};
    $("srcDavUrl").value = cfg.url || "";
    $("srcDavSubpath").value = cfg.subpath || "";
    $("srcDavUser").value = cfg.username || "";
    $("srcDavPass").value = "";
    $("srcDavDirect302Chk").checked = cfg.direct302 !== false;
    $("srcSmbHost").value = cfg.host || "";
    $("srcSmbPort").value = cfg.port || 445;
    $("srcSmbShare").value = cfg.share || "";
    $("srcSmbSubpath").value = cfg.subpath || "";
    $("srcSmbUser").value = cfg.username || "";
    $("srcSmbPass").value = "";
    $("srcLocalPath").value = cfg.path || "";
    $("srcTestMsg").hidden = true;
    syncSourceKindFields();
    $("sourceModal").hidden = false;
  }

  function collectSourcePayload() {
    const kind = $("srcKindSelect").value;
    let config = {};
    if (kind === "webdav") {
      config = {
        url: $("srcDavUrl").value.trim(),
        subpath: $("srcDavSubpath").value.trim(),
        username: $("srcDavUser").value.trim(),
        password: $("srcDavPass").value,
        direct302: Boolean($("srcDavDirect302Chk").checked),
      };
    } else if (kind === "smb") {
      config = {
        host: $("srcSmbHost").value.trim(),
        port: parseInt($("srcSmbPort").value || "445", 10) || 445,
        share: $("srcSmbShare").value.trim(),
        subpath: $("srcSmbSubpath").value.trim(),
        username: $("srcSmbUser").value.trim(),
        password: $("srcSmbPass").value,
      };
    } else {
      config = { path: $("srcLocalPath").value.trim() };
    }
    return {
      id: $("srcEditId").value.trim(),
      name: $("srcNameInput").value.trim(),
      kind,
      libraryType: $("srcLibTypeSelect").value,
      rateLimited: Boolean($("srcRateLimitedChk").checked),
      keepPassword: true,
      config,
    };
  }

  async function loadExplorerRoots() {
    try {
      const res = await callControl("files", {});
      const roots = res.folders || res.roots || [];
      const box = $("explorerRoots");
      box.replaceChildren();
      if (!roots.length) {
        box.innerHTML = `<div class="empty-hint">暂无挂载目录</div>`;
        return;
      }
      roots.forEach(r => {
        const b = document.createElement("button");
        b.type = "button";
        b.dataset.rootId = r.id;
        b.className = `root-item ${r.id === explorerRoot ? "active" : ""}`;
        b.textContent = `📁 ${r.name || r.id}`;
        b.onclick = () => browseDirectory(r.id, "");
        box.appendChild(b);
      });
      if (!explorerRoot && roots[0]) {
        browseDirectory(roots[0].id, "");
      }
    } catch (err) {
      $("explorerList").innerHTML = `<div class="empty-hint">${err.message}</div>`;
    }
  }

  async function browseDirectory(rootId, path) {
    explorerRoot = rootId;
    explorerPath = path || "";
    document.querySelectorAll("#explorerRoots .root-item").forEach(btn => {
      btn.classList.toggle("active", btn.dataset.rootId === rootId);
    });
    $("explorerList").innerHTML = `<div class="empty-hint">读取目录中…</div>`;
    try {
      const res = await callControl("file-directory", { root: rootId, path: explorerPath });
      const crumbs = $("explorerCrumbs");
      crumbs.replaceChildren();
      const parts = (explorerPath || "").split("/").filter(Boolean);
      const srcMeta = cachedSources.find(s => s.id === rootId);
      const rootLink = document.createElement("button");
      rootLink.className = "ghost sm";
      rootLink.textContent = res.rootName || srcMeta?.name || rootId;
      rootLink.onclick = () => browseDirectory(rootId, "");
      crumbs.appendChild(rootLink);
      let acc = "";
      parts.forEach(p => {
        acc = acc ? `${acc}/${p}` : p;
        const curAcc = acc;
        const sep = document.createElement("span");
        sep.textContent = "/";
        const b = document.createElement("button");
        b.className = "ghost sm";
        b.textContent = p;
        b.onclick = () => browseDirectory(rootId, curAcc);
        crumbs.append(sep, b);
      });
      $("btnExplorerUp").hidden = !explorerPath;

      const list = $("explorerList");
      list.replaceChildren();
      const folders = res.directories || res.folders || [];
      const rawFiles = res.files || [];
      const tracks = res.tracks || rawFiles.filter(f => !f.attachment);
      const atts = res.attachments || rawFiles.filter(f => f.attachment);
      if (!folders.length && !tracks.length && !atts.length) {
        list.innerHTML = `<div class="empty-hint">此目录为空</div>`;
        return;
      }
      folders.forEach(f => {
        const row = document.createElement("div");
        row.className = "file-row clickable";
        const fname = typeof f === "string" ? f : (f.name || f.path || "");
        const fpath = typeof f === "string"
          ? (explorerPath ? `${explorerPath}/${f}` : f)
          : (f.id || f.path || (explorerPath ? `${explorerPath}/${fname}` : fname));
        const left = document.createElement("span");
        left.textContent = `📁 ${fname}`;
        const right = document.createElement("span");
        right.style.color = "var(--muted)";
        right.textContent = "目录 →";
        row.append(left, right);
        row.onclick = () => browseDirectory(rootId, fpath);
        list.appendChild(row);
      });
      tracks.forEach(t => {
        const row = document.createElement("div");
        row.className = "file-row";
        const left = document.createElement("span");
        left.textContent = `🎵 ${t.name || t.title || ""}`;
        const right = document.createElement("span");
        right.style.color = "var(--muted)";
        right.textContent = t.audioBadge || (t.size ? fmtBytes(t.size) : "");
        row.append(left, right);
        list.appendChild(row);
      });
      atts.forEach(a => {
        const row = document.createElement("div");
        row.className = "file-row clickable";
        const left = document.createElement("span");
        left.textContent = `📄 ${a.name || ""}`;
        const right = document.createElement("span");
        right.style.color = "var(--accent)";
        right.textContent = "预览";
        row.append(left, right);
        row.onclick = async () => {
          try {
            const p = await callControl("file-directory", { root: rootId, path: explorerPath, preview: "attachment", name: a.name });
            $("previewTitle").textContent = a.name || "文件预览";
            if (p.image) {
              $("previewImg").src = `data:image/jpeg;base64,${p.image}`;
              $("previewImg").hidden = false;
              $("previewContent").hidden = true;
            } else {
              $("previewImg").hidden = true;
              $("previewContent").hidden = false;
              $("previewContent").textContent = p.content || p.text || "(空文件)";
            }
            $("previewModal").hidden = false;
          } catch (err) { toast(`预览失败：${err.message}`, "err"); }
        };
        list.appendChild(row);
      });
    } catch (err) {
      $("explorerList").innerHTML = `<div class="empty-hint">读取失败：${err.message}</div>`;
    }
  }

  // ─── Tab 3: Streaming & Proxy ───────────────────────────────────────────

  async function loadStreamingStatus() {
    try {
      const st = await callControl("streaming-auth", { action: "status" });
      renderStreamingStatus(st);
    } catch (err) {
      toast(`读取流媒体状态失败：${err.message}`, "err");
    }
  }

  function renderStreamingStatus(st) {
    if (!st) return;
    if (st.proxy) {
      $("stmProxyEnabled").checked = Boolean(st.proxy.enabled);
      if (!$("stmProxyUrl").matches(":focus")) {
        $("stmProxyUrl").value = st.proxy.url || "";
      }
    }
    const td = st.tidal || {};
    const tdOk = Boolean(td.loggedIn || td.connected);
    const tdCountry = td.country || td.countryCode || "Global";
    const tdUser = td.username || td.userId || "";
    $("stmTidalBadge").className = `badge ${tdOk ? "ok" : ""}`;
    $("stmTidalBadge").textContent = tdOk
      ? `✓ 已登录${tdUser ? " · " + tdUser : ""} (${tdCountry}${td.hiRes ? " · Hi-Res" : ""})`
      : "未登录";
    $("btnStmTidalLogout").hidden = !tdOk;
    if (tdOk) $("stmTidalDeviceBox").hidden = true;

    const ne = st.netease || {};
    const neOk = Boolean(ne.loggedIn || ne.connected);
    $("stmNeteaseBadge").className = `badge ${neOk ? "ok" : ""}`;
    $("stmNeteaseBadge").textContent = neOk ? `✓ ${ne.nickname || "已登录 VIP"}` : "免登推荐 · 未绑 VIP";
    $("btnStmNeteaseLogout").hidden = !neOk;
    if (neOk) $("stmNeteaseQrBox").hidden = true;

    const qb = st.qobuz || {};
    const pool = qb.accounts || qb.pool || [];
    const qbActive = Number(qb.activeCount ?? qb.poolHealthy ?? pool.filter(a => a.status === "active" || a.status === "ok" || !a.status).length);
    const qbTotal = Number(qb.totalCount ?? qb.poolTotal ?? pool.length);
    const qbOk = Boolean(qb.loggedIn || qb.connected || qbActive > 0);
    $("stmQobuzBadge").className = `badge ${qbOk ? "ok" : ""}`;
    $("stmQobuzBadge").textContent = qbTotal ? `✓ ${qbActive} / ${qbTotal} 可用` : "未配置号池";
    $("btnStmQobuzLogout").hidden = pool.length === 0;
    $("btnStmQobuzPurgeDead").hidden = !pool.some(a => a.status && a.status !== "active" && a.status !== "ok");

    const pList = $("stmQobuzPoolList");
    pList.replaceChildren();
    if (!pool.length) {
      pList.innerHTML = `<div class="empty-hint" style="padding:12px;">暂未添加 Qobuz 账号，请在下方粘贴 localuser JSON 或 Token。</div>`;
    } else {
      pool.forEach((acc, idx) => {
        const row = document.createElement("div");
        row.className = "source-card";
        row.style.padding = "9px 12px";
        const left = document.createElement("div");
        const stOk = acc.status === "active" || acc.status === "ok" || !acc.status;
        const accTitle = acc.name || acc.email || acc.label || acc.id || "Qobuz";
        const subMeta = [
          acc.label || acc.subscription || "Studio",
          acc.country || "",
          acc.hires ? "Hi-Res" : "",
          `已调用 ${acc.usedCount ?? acc.totalCount ?? 0} 次`,
          acc.cooldownLeft > 0 ? `冷却 ${acc.cooldownLeft}s` : "",
          acc.lastError || "",
        ].filter(Boolean).join(" · ");
        const strongEl = document.createElement("strong");
        strongEl.textContent = `#${idx + 1} ${accTitle}`;
        const subEl = document.createElement("div");
        subEl.style.cssText = "font-size:11.5px; color:var(--muted);";
        subEl.textContent = subMeta;
        left.append(strongEl, subEl);
        const right = document.createElement("div");
        right.className = "row-inline";
        const b = document.createElement("span");
        b.className = `badge ${stOk ? "ok" : "warn"}`;
        b.textContent = stOk ? "正常" : (acc.status || "受限");
        const rm = document.createElement("button");
        rm.className = "sm danger";
        rm.textContent = "移除";
        rm.onclick = async () => {
          try {
            const r = await callControl("streaming-auth", { action: "qobuz-remove", accountId: acc.id });
            renderStreamingStatus(r.status);
            toast("已从号池移除账号", "ok");
          } catch (err) { toast(err.message, "err"); }
        };
        right.append(b, rm);
        row.append(left, right);
        pList.appendChild(row);
      });
    }
  }

  // ─── Tab 4: Downloads ───────────────────────────────────────────────────

  async function loadDownloads() {
    try {
      const data = await callControl("downloads", { action: "list", limit: 300 });
      renderDownloadsData(data);
    } catch (err) {
      toast(`加载下载任务失败：${err.message}`, "err");
    }
  }

  function ensureDlPoller() {
    if (dlPollTimer) return;
    dlPollTimer = setInterval(() => {
      if (activeTab === "downloads" && dlAutoRefresh) {
        loadDownloads();
      }
    }, 3000);
  }

  function renderDownloadsData(data) {
    if (!data) return;
    cachedDlData = data;
    const settings = data.settings || {};
    const sel = $("dlTargetSourceSelect");
    const sources = settings.sources || [];
    sel.replaceChildren();
    if (!sources.length) {
      sel.appendChild(new Option("请先在「音源与存储」添加存储源", ""));
    } else {
      sources.forEach(s => {
        const tag = s.kind === "webdav" ? "WebDAV" : s.kind === "smb" ? "SMB" : "本地";
        const cls = s.libraryType === "classical" ? " · 古典馆" : "";
        sel.appendChild(new Option(`[${tag}${cls}] ${s.name}`, s.id));
      });
      if (settings.targetSourceId) sel.value = settings.targetSourceId;
    }
    if (settings.qobuzSafeMode) $("dlQobuzSafeSelect").value = settings.qobuzSafeMode;
    $("dlAutoRouteClassicalChk").checked = Boolean(settings.autoRouteClassical);
    if (data.parallel) $("dlParallelSelect").value = String(data.parallel);

    const cnts = data.counts || { all: 0, active: 0, failed: 0, complete: 0 };
    $("dlCntAll").textContent = String(cnts.all || 0);
    $("dlCntActive").textContent = String(cnts.active || 0);
    $("dlCntFailed").textContent = String(cnts.failed || 0);
    $("dlCntComplete").textContent = String(cnts.complete || 0);
    $("btnDlRetryFailed").hidden = !(cnts.failed > 0);
    $("navDlActive").textContent = String(cnts.active || 0);
    $("navDlActive").hidden = !cnts.active;

    const total = cnts.all || 0;
    const done = cnts.complete || 0;
    const pct = total > 0 ? Math.round((done / total) * 100) : 0;
    $("dlProgressText").textContent = `${done} / ${total} 完成 (${pct}%)`;
    $("dlProgressFill").style.width = `${pct}%`;
    $("dlSpeedText").className = `badge ${cnts.active > 0 ? "ok" : ""}`;
    $("dlSpeedText").textContent = cnts.active > 0 ? `进行中 ${cnts.active} 项` : "空闲";

    const jobs = (data.jobs || []).filter(j => {
      if (dlFilter === "all") return true;
      if (dlFilter === "active") return ["transferring", "preparing", "queued", "waiting"].includes(j.state);
      if (dlFilter === "failed") return ["failed", "cancelled"].includes(j.state);
      if (dlFilter === "complete") return j.state === "complete";
      return true;
    });

    const wrap = $("dlJobsList");
    wrap.replaceChildren();
    if (!jobs.length) {
      wrap.innerHTML = `<div class="empty-hint">当前筛选条件下暂无下载任务</div>`;
      return;
    }
    const tbl = document.createElement("table");
    tbl.innerHTML = `<thead><tr><th>曲目 / 专辑</th><th>来源</th><th>状态 / 规格</th><th>操作</th></tr></thead><tbody></tbody>`;
    const tb = tbl.querySelector("tbody");
    jobs.slice(0, 150).forEach(j => {
      const tr = document.createElement("tr");
      const tdTitle = document.createElement("td");
      const strong = document.createElement("strong");
      strong.textContent = j.title || "-";
      const sub = document.createElement("div");
      sub.style.cssText = "font-size:11.5px; color:var(--muted);";
      sub.textContent = `${j.artist || ""}${j.album ? " · " + j.album : ""}`;
      tdTitle.append(strong, sub);

      const tdSrc = document.createElement("td");
      const srcB = document.createElement("span");
      srcB.className = "badge";
      srcB.textContent = j.source || "-";
      tdSrc.appendChild(srcB);

      const tdSt = document.createElement("td");
      const stB = document.createElement("span");
      const stMap = {
        complete: ["ok", "已完成"],
        transferring: ["info", "下载中"],
        preparing: ["info", "准备中"],
        queued: ["gold", "排队中"],
        waiting: ["gold", "等待中"],
        failed: ["danger", "失败"],
        cancelled: ["warn", "已取消"],
      };
      const [cls, label] = stMap[j.state] || ["", j.state];
      stB.className = `badge ${cls}`;
      stB.textContent = label;
      const detail = document.createElement("div");
      detail.style.cssText = "font-size:11.5px; color:var(--muted); margin-top:3px;";
      detail.textContent = j.error ? `错误：${j.error}` : (j.resolution || (j.total ? `${fmtBytes(j.bytes || 0)} / ${fmtBytes(j.total)}` : ""));
      tdSt.append(stB, detail);

      const tdAct = document.createElement("td");
      const actRow = document.createElement("div");
      actRow.className = "row-inline";
      if (j.state === "queued") {
        const bPri = document.createElement("button");
        bPri.className = "sm";
        bPri.textContent = "优先";
        bPri.onclick = async () => {
          const r = await callControl("downloads", { action: "prioritize", ids: [j.id] });
          renderDownloadsData(r);
        };
        actRow.appendChild(bPri);
      }
      if (["failed", "cancelled"].includes(j.state)) {
        const bRet = document.createElement("button");
        bRet.className = "sm";
        bRet.textContent = "重试";
        bRet.onclick = async () => {
          const r = await callControl("downloads", { action: "retry", ids: [j.id] });
          renderDownloadsData(r);
        };
        actRow.appendChild(bRet);
      }
      if (["queued", "preparing", "transferring"].includes(j.state)) {
        const bCan = document.createElement("button");
        bCan.className = "sm danger";
        bCan.textContent = "取消";
        bCan.onclick = async () => {
          const r = await callControl("downloads", { action: "cancel", ids: [j.id] });
          renderDownloadsData(r);
        };
        actRow.appendChild(bCan);
      }
      const bRm = document.createElement("button");
      bRm.className = "sm ghost";
      bRm.textContent = "移除";
      bRm.onclick = async () => {
        const r = await callControl("downloads", { action: "remove", ids: [j.id] });
        renderDownloadsData(r);
      };
      actRow.appendChild(bRm);
      tdAct.appendChild(actRow);

      tr.append(tdTitle, tdSrc, tdSt, tdAct);
      tb.appendChild(tr);
    });
    wrap.appendChild(tbl);
  }

  // ─── Tab 5: Users & Sessions ────────────────────────────────────────────

  async function loadUsersAndSessions() {
    try {
      const res = await callAdmin("users-list");
      renderUsersAndSessions(res.users || [], res.sessions || [], res.currentUser || currentUser);
    } catch (err) {
      toast(`加载用户列表失败：${err.message}`, "err");
    }
  }

  function renderUsersAndSessions(users, sessions, curUser) {
    $("usersCountBadge").textContent = `${users.length} 个账号`;
    const uWrap = $("usersTableWrap");
    uWrap.replaceChildren();
    const uTbl = document.createElement("table");
    uTbl.innerHTML = `<thead><tr><th>用户名</th><th>角色权限</th><th>活跃会话</th><th>操作</th></tr></thead><tbody></tbody>`;
    const uTb = uTbl.querySelector("tbody");
    users.forEach(u => {
      const tr = document.createElement("tr");
      const isSelf = u.username === curUser;
      const tdName = document.createElement("td");
      tdName.innerHTML = `<strong>${u.username}</strong>${isSelf ? ' <span class="badge info">当前登录</span>' : ""}`;
      const tdRole = document.createElement("td");
      const rB = document.createElement("span");
      rB.className = `badge ${u.role === "admin" ? "gold" : ""}`;
      rB.textContent = u.role === "admin" ? "管理员" : "普通听众";
      tdRole.appendChild(rB);
      const tdSes = document.createElement("td");
      tdSes.textContent = String(u.sessions || 0);
      const tdAct = document.createElement("td");
      const acts = document.createElement("div");
      acts.className = "row-inline";
      if (!isSelf) {
        const btnRole = document.createElement("button");
        btnRole.className = "sm";
        btnRole.textContent = u.role === "admin" ? "设为普通听众" : "设为管理员";
        btnRole.onclick = async () => {
          try {
            const targetRole = u.role === "admin" ? "user" : "admin";
            const r = await callAdmin("user-role", { username: u.username, role: targetRole });
            renderUsersAndSessions(r.users || [], sessions, curUser);
            toast(`已将「${u.username}」角色更新为 ${targetRole === "admin" ? "管理员" : "普通听众"}`, "ok");
          } catch (err) { toast(err.message, "err"); }
        };
        const btnDel = document.createElement("button");
        btnDel.className = "sm danger";
        btnDel.textContent = "删除";
        btnDel.onclick = async () => {
          if (!confirm(`确定删除账号「${u.username}」吗？该账号的所有在线会话将立即失效。`)) return;
          try {
            const r = await callControl("web-users", { action: "delete", username: u.username });
            toast(`已删除账号「${u.username}」`, "ok");
            loadUsersAndSessions();
          } catch (err) { toast(err.message, "err"); }
        };
        acts.append(btnRole, btnDel);
      } else {
        const note = document.createElement("span");
        note.style.cssText = "font-size:12px; color:var(--dim);";
        note.textContent = "可在上方表单修改密码";
        acts.appendChild(note);
      }
      tdAct.appendChild(acts);
      tr.append(tdName, tdRole, tdSes, tdAct);
      uTb.appendChild(tr);
    });
    uWrap.appendChild(uTbl);

    $("sessionsCountBadge").textContent = `${sessions.length} 个会话`;
    const sWrap = $("sessionsTableWrap");
    sWrap.replaceChildren();
    if (!sessions.length) {
      sWrap.innerHTML = `<div class="empty-hint">暂无活跃会话</div>`;
      return;
    }
    const sTbl = document.createElement("table");
    sTbl.innerHTML = `<thead><tr><th>账号</th><th>终端 / 浏览器</th><th>有效期至</th><th>操作</th></tr></thead><tbody></tbody>`;
    const sTb = sTbl.querySelector("tbody");
    sessions.forEach(s => {
      const tr = document.createElement("tr");
      const tdU = document.createElement("td");
      tdU.innerHTML = `<strong>${s.username}</strong> <span class="badge ${s.role === "admin" ? "gold" : ""}">${s.role === "admin" ? "管理员" : "听众"}</span>`;
      const tdN = document.createElement("td");
      tdN.textContent = s.name || s.platform || "Web";
      const tdE = document.createElement("td");
      tdE.style.color = "var(--muted)";
      tdE.textContent = fmtExpiry(s.expires);
      const tdA = document.createElement("td");
      const btnRev = document.createElement("button");
      btnRev.className = "sm danger";
      btnRev.textContent = "强制下线";
      btnRev.onclick = async () => {
        try {
          const r = await callAdmin("session-revoke", { sessionId: s.id });
          renderUsersAndSessions(r.users || users, r.sessions || [], curUser);
          toast("已撤销该登录会话", "ok");
        } catch (err) { toast(err.message, "err"); }
      };
      tdA.appendChild(btnRev);
      tr.append(tdU, tdN, tdE, tdA);
      sTb.appendChild(tr);
    });
    sWrap.appendChild(sTbl);
  }

  // ─── Tab 6: Integrations (AI / Central Relay / MCP) ─────────────────────

  function renderIntegrations(data) {
    const ai = data.aiConfig || {};
    $("aiStatusBadge").className = `badge ${ai.configured ? "ok" : ""}`;
    $("aiStatusBadge").textContent = ai.configured ? `✓ 已配置 (${ai.model || ""})` : "未配置";
    if (!$("aiProviderSelect").matches(":focus")) $("aiProviderSelect").value = ai.provider || "deepseek";
    if (!$("aiEndpointInput").matches(":focus")) $("aiEndpointInput").value = ai.endpoint || "";
    if (!$("aiModelInput").matches(":focus")) $("aiModelInput").value = ai.model || "";
    $("aiKeyInput").placeholder = ai.hasKey ? "已保存密钥（留空保持不变）" : "sk-...";

    const cr = data.centralRelay || {};
    $("centralStatusBadge").className = `badge ${cr.connected ? "ok" : ""}`;
    $("centralStatusBadge").textContent = cr.connected ? `✓ ${cr.statusText || "已上线"} · ${cr.username || ""}` : (cr.enabled ? (cr.statusText || "连接中") : "未接入");
    $("btnCentralDisconnect").hidden = !cr.enabled;
    if (cr.origin && !$("centralOriginInput").matches(":focus")) $("centralOriginInput").value = cr.origin;
    if (cr.deviceName && !$("centralDeviceInput").matches(":focus")) $("centralDeviceInput").value = cr.deviceName;
    if (cr.username && !$("centralUserInput").matches(":focus")) $("centralUserInput").value = cr.username;

    const mcp = data.mcp || {};
    cachedMcpToken = mcp.token || "";
    $("mcpUrlInput").value = cachedMcpToken ? `${location.origin}/mcp?token=${cachedMcpToken}` : "";
    $("mcpToolsCount").textContent = String(mcp.toolsCount || 0);
    $("mcpStatusBadge").textContent = `✓ 已就绪 · ${mcp.toolsCount || 0} 个工具`;
    const tBox = $("mcpToolsList");
    tBox.replaceChildren();
    (mcp.tools || []).forEach(t => {
      const chip = document.createElement("span");
      chip.className = "badge";
      chip.title = t.description || "";
      chip.textContent = typeof t === "string" ? t : t.name;
      tBox.appendChild(chip);
    });
  }

  // ─── Event Bindings ─────────────────────────────────────────────────────

  function bindEvents() {
    // Gate Login / Setup
    $("gateForm").addEventListener("submit", async e => {
      e.preventDefault();
      $("gateErr").textContent = "";
      const btn = $("gateSubmit");
      btn.disabled = true;
      try {
        const ep = needsSetup ? "/account/setup" : "/account/login";
        const res = await fetch(ep, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          credentials: "same-origin",
          body: JSON.stringify({
            username: $("gateUser").value.trim(),
            password: $("gatePass").value,
            name: "Admin Console",
          }),
        });
        const data = await res.json().catch(() => ({}));
        if (!res.ok || !data.key) {
          $("gateErr").textContent = data.error || `登录失败 (HTTP ${res.status})`;
          return;
        }
        authToken = data.key;
        try { localStorage.setItem(TOKEN_STORAGE_KEY, authToken); } catch (_) {}
        $("gatePass").value = "";
        if (!data.isAdmin) {
          showGateForbidden(data.username || "");
          return;
        }
        showAdminShell(data.username || "");
        toast(`欢迎回来，${data.username}`, "ok");
        await loadOverview();
        switchTab("overview");
      } catch (err) {
        $("gateErr").textContent = err.message || "网络异常";
      } finally {
        btn.disabled = false;
      }
    });

    $("btnGateSwitch").addEventListener("click", doLogout);
    $("btnAdminLogout").addEventListener("click", doLogout);
    $("btnThemeToggle").addEventListener("click", () => {
      applyTheme(document.documentElement.dataset.theme === "light" ? "dark" : "light");
    });
    $("btnMobileMenu").addEventListener("click", () => $("adminSidebar").classList.toggle("open"));

    document.querySelectorAll("#adminNav .nav-btn").forEach(btn => {
      btn.addEventListener("click", () => switchTab(btn.dataset.tab));
    });
    document.querySelectorAll("[data-jump-tab]").forEach(btn => {
      btn.addEventListener("click", () => switchTab(btn.dataset.jumpTab));
    });

    // Overview buttons
    $("btnOvRefresh").addEventListener("click", loadOverview);
    $("btnOvScanAll").addEventListener("click", async () => {
      try {
        const r = await callControl("sources", { action: "scan" });
        watchScanIfActive(r.scan || r);
        toast("已触发全部音源扫描", "ok");
      } catch (err) { toast(err.message, "err"); }
    });
    $("btnOvClearCache").addEventListener("click", async () => {
      if (!confirm("确定清空音频磁盘缓存吗？正在播放的曲目不会中断。")) return;
      try {
        const r = await callAdmin("cache-clear");
        toast(`已清理 ${r.removed || 0} 个缓存文件，释放 ${fmtBytes(r.freedBytes || 0)}`, "ok");
        loadOverview();
      } catch (err) { toast(err.message, "err"); }
    });

    // Sources Modal & Explorer
    $("btnSrcScanAll").addEventListener("click", () => $("btnOvScanAll").click());
    $("btnSrcOpenAdd").addEventListener("click", () => openSourceModal(null));
    $("btnSrcModalClose").addEventListener("click", () => { $("sourceModal").hidden = true; });
    $("btnSrcCancel").addEventListener("click", () => { $("sourceModal").hidden = true; });
    $("sourceModal").addEventListener("click", e => { if (e.target === $("sourceModal")) $("sourceModal").hidden = true; });
    $("srcKindSelect").addEventListener("change", syncSourceKindFields);
    $("btnPreviewClose").addEventListener("click", () => { $("previewModal").hidden = true; });
    $("previewModal").addEventListener("click", e => { if (e.target === $("previewModal")) $("previewModal").hidden = true; });

    $("btnSrcTest").addEventListener("click", async () => {
      const msg = $("srcTestMsg");
      msg.hidden = false;
      msg.style.color = "var(--muted)";
      msg.textContent = "正在测试连接…";
      try {
        const p = collectSourcePayload();
        const r = await callControl("sources", { action: "test", id: p.id, kind: p.kind, config: p.config });
        msg.style.color = "var(--ok)";
        msg.textContent = `✓ 连接成功！发现 ${r.directories || 0} 个目录、${r.audioFiles || 0} 个音频文件。`;
      } catch (err) {
        msg.style.color = "var(--danger)";
        msg.textContent = `✕ 连接失败：${err.message}`;
      }
    });

    $("srcEditForm").addEventListener("submit", async e => {
      e.preventDefault();
      const btn = $("btnSrcSave");
      btn.disabled = true;
      try {
        const p = collectSourcePayload();
        const r = await callControl("sources", { action: "save", ...p, scanNow: true });
        $("sourceModal").hidden = true;
        renderSourcesList(r.sources || [], r.scan);
        watchScanIfActive(r.scan);
        loadExplorerRoots();
        toast("存储源已保存并开始后台扫描", "ok");
      } catch (err) {
        const msg = $("srcTestMsg");
        msg.hidden = false;
        msg.style.color = "var(--danger)";
        msg.textContent = `保存失败：${err.message}`;
      } finally {
        btn.disabled = false;
      }
    });

    $("btnExplorerRefresh").addEventListener("click", () => {
      if (explorerRoot) browseDirectory(explorerRoot, explorerPath);
      else loadExplorerRoots();
    });
    $("btnExplorerUp").addEventListener("click", () => {
      const parts = (explorerPath || "").split("/").filter(Boolean);
      parts.pop();
      browseDirectory(explorerRoot, parts.join("/"));
    });

    // Streaming & Proxy
    $("btnStmRefresh").addEventListener("click", loadStreamingStatus);
    $("btnStmProxyTest").addEventListener("click", async () => {
      const msg = $("stmProxyMsg");
      msg.hidden = false;
      msg.style.color = "var(--muted)";
      msg.textContent = "正在测试 TIDAL / Qobuz 连通性…";
      try {
        const u = $("stmProxyUrl").value.trim();
        const en = $("stmProxyEnabled").checked || Boolean(u);
        const r = await callControl("streaming-auth", { action: "test-proxy", url: u, enabled: en });
        const parts = Object.entries(r.results || {}).map(([k, v]) => v.ok ? `${k}: ✓ ${v.ms}ms` : `${k}: ✕ ${v.error || "失败"}`);
        const allOk = Object.values(r.results || {}).every(v => v.ok);
        msg.style.color = allOk ? "var(--ok)" : "var(--warn)";
        msg.textContent = `测试完成（${r.proxy}）— ${parts.join(" | ")}`;
      } catch (err) {
        msg.style.color = "var(--danger)";
        msg.textContent = `✕ 测试失败：${err.message}`;
      }
    });

    $("btnStmProxySave").addEventListener("click", async () => {
      try {
        const u = $("stmProxyUrl").value.trim();
        if (u && !$("stmProxyEnabled").checked) $("stmProxyEnabled").checked = true;
        const r = await callControl("streaming-auth", { action: "save-proxy", enabled: $("stmProxyEnabled").checked, url: u });
        renderStreamingStatus(r.status);
        toast("海外代理设置已保存", "ok");
      } catch (err) { toast(err.message, "err"); }
    });

    // TIDAL
    $("btnStmTidalDevice").addEventListener("click", async () => {
      stopAuthPolls();
      try {
        const r = await callControl("streaming-auth", { action: "tidal-device-start" });
        $("stmTidalDeviceBox").hidden = false;
        $("stmTidalVerifyLink").href = r.verificationUri;
        $("stmTidalVerifyLink").textContent = r.verificationUri;
        $("stmTidalUserCode").textContent = r.userCode || "";
        $("stmTidalQrImg").src = `/api/qr?data=${encodeURIComponent(r.verificationUri)}&t=${Date.now()}`;
        $("stmTidalPollStatus").textContent = "等待网页授权确认中…";
        tidalPollTimer = setInterval(async () => {
          try {
            const p = await callControl("streaming-auth", { action: "tidal-device-poll" });
            if (!p.pending && p.status) {
              stopAuthPolls();
              renderStreamingStatus(p.status);
              toast("TIDAL 授权成功！", "ok");
            }
          } catch (err) {
            stopAuthPolls();
            $("stmTidalPollStatus").textContent = err.message;
          }
        }, 3500);
      } catch (err) { toast(err.message, "err"); }
    });

    $("btnStmTidalSaveToken").addEventListener("click", async () => {
      try {
        const r = await callControl("streaming-auth", {
          action: "tidal-token",
          accessToken: $("stmTidalAccessToken").value.trim(),
          refreshToken: $("stmTidalRefreshToken").value.trim(),
        });
        $("stmTidalAccessToken").value = "";
        $("stmTidalRefreshToken").value = "";
        renderStreamingStatus(r.status);
        toast("TIDAL Token 登录成功", "ok");
      } catch (err) { toast(err.message, "err"); }
    });

    $("btnStmTidalLogout").addEventListener("click", async () => {
      const r = await callControl("streaming-auth", { action: "tidal-logout" });
      renderStreamingStatus(r.status);
      toast("已退出 TIDAL");
    });

    // Qobuz Pool
    $("btnStmQobuzCopyCmd").addEventListener("click", async () => {
      const snippet = "if(location.hostname!=='play.qobuz.com'){location.href='https://www.qobuz.com/signin/oauth?ext_app_id=798273057&redirect_url=https%3A%2F%2Fplay.qobuz.com%2Fdiscover'}else{var _q=localStorage.getItem('localuser');if(_q){copy(_q);console.log('✅ 已复制 Qobuz localuser 凭证！')}else{location.href='https://www.qobuz.com/signin/oauth?ext_app_id=798273057&redirect_url=https%3A%2F%2Fplay.qobuz.com%2Fdiscover'}}";
      try {
        await navigator.clipboard.writeText(snippet);
        toast("已复制 Qobuz 凭证提取命令", "ok");
      } catch (_) {
        $("stmQobuzToken").value = snippet;
        $("stmQobuzToken").select();
        toast("请手动复制输入框中的命令");
      }
    });

    $("btnStmQobuzSaveToken").addEventListener("click", async () => {
      const btn = $("btnStmQobuzSaveToken");
      btn.disabled = true;
      try {
        const r = await callControl("streaming-auth", { action: "qobuz-login", token: $("stmQobuzToken").value.trim() });
        $("stmQobuzToken").value = "";
        renderStreamingStatus(r.status);
        toast(`已导入 ${r.addedCount || 1} 个 Qobuz 账号至号池！`, "ok");
      } catch (err) {
        toast(`导入失败：${err.message}`, "err");
      } finally {
        btn.disabled = false;
      }
    });

    $("btnStmQobuzPurgeDead").addEventListener("click", async () => {
      const r = await callControl("streaming-auth", { action: "qobuz-remove", accountId: "__dead__" });
      renderStreamingStatus(r.status);
      toast("已清理失效账号", "ok");
    });

    $("btnStmQobuzLogout").addEventListener("click", async () => {
      if (!confirm("确定清空全部 Qobuz 号池吗？")) return;
      const r = await callControl("streaming-auth", { action: "qobuz-logout" });
      renderStreamingStatus(r.status);
      toast("已清空 Qobuz 号池");
    });

    // NetEase
    $("btnStmNeteaseQr").addEventListener("click", async () => {
      stopAuthPolls();
      try {
        const r = await callControl("streaming-auth", { action: "netease-qr-start" });
        $("stmNeteaseQrBox").hidden = false;
        $("stmNeteaseQrImg").src = r.qrImg || `/api/qr?data=${encodeURIComponent(r.qrUrl)}&t=${Date.now()}`;
        $("stmNeteasePollStatus").textContent = "等待手机扫码确认…";
        neteasePollTimer = setInterval(async () => {
          try {
            const p = await callControl("streaming-auth", { action: "netease-qr-poll" });
            if (!p.pending && p.status) {
              stopAuthPolls();
              renderStreamingStatus(p.status);
              toast("网易云扫码登录成功！", "ok");
            } else if (p.code === 802) {
              $("stmNeteasePollStatus").textContent = "已扫码，请在手机点击确认…";
            }
          } catch (err) {
            stopAuthPolls();
            $("stmNeteasePollStatus").textContent = err.message;
          }
        }, 2500);
      } catch (err) { toast(err.message, "err"); }
    });

    $("btnStmNeteaseSaveCookie").addEventListener("click", async () => {
      try {
        const r = await callControl("streaming-auth", { action: "netease-cookie", cookie: $("stmNeteaseCookie").value.trim() });
        $("stmNeteaseCookie").value = "";
        renderStreamingStatus(r.status);
        toast("网易云 Cookie 保存成功", "ok");
      } catch (err) { toast(err.message, "err"); }
    });

    $("btnStmNeteaseLogout").addEventListener("click", async () => {
      const r = await callControl("streaming-auth", { action: "netease-logout" });
      renderStreamingStatus(r.status);
      toast("已退出网易云账号");
    });

    // Downloads Controls
    const saveDlSettings = async () => {
      try {
        const r = await callControl("downloads", {
          action: "settings",
          save: {
            targetSourceId: $("dlTargetSourceSelect").value,
            qobuzSafeMode: $("dlQobuzSafeSelect").value,
            autoRouteClassical: Boolean($("dlAutoRouteClassicalChk").checked),
          },
        });
        toast("下载存储与策略已更新", "ok");
        if (r.settings && cachedDlData) {
          cachedDlData.settings = r.settings;
        }
      } catch (err) { toast(err.message, "err"); }
    };
    $("dlTargetSourceSelect").addEventListener("change", saveDlSettings);
    $("dlQobuzSafeSelect").addEventListener("change", saveDlSettings);
    $("dlAutoRouteClassicalChk").addEventListener("change", saveDlSettings);
    $("dlParallelSelect").addEventListener("change", async () => {
      try {
        const r = await callControl("downloads", { action: "parallel", count: Number($("dlParallelSelect").value) });
        renderDownloadsData(r);
        toast(`并发数已更新为 ${$("dlParallelSelect").value}`, "ok");
      } catch (err) { toast(err.message, "err"); }
    });

    document.querySelectorAll("#dlFilterTabs .tab-btn").forEach(btn => {
      btn.addEventListener("click", () => {
        dlFilter = btn.dataset.dlFilter || "all";
        document.querySelectorAll("#dlFilterTabs .tab-btn").forEach(b => b.classList.toggle("active", b === btn));
        if (cachedDlData) renderDownloadsData(cachedDlData);
      });
    });

    $("btnDlRefresh").addEventListener("click", loadDownloads);
    $("btnDlAutoRefresh").addEventListener("click", () => {
      dlAutoRefresh = !dlAutoRefresh;
      $("btnDlAutoRefresh").textContent = `自动刷新: ${dlAutoRefresh ? "开" : "关"}`;
    });
    $("btnDlClearDone").addEventListener("click", async () => {
      const r = await callControl("downloads", { action: "clear" });
      renderDownloadsData(r);
      toast("已清理已结束任务", "ok");
    });
    $("btnDlRetryFailed").addEventListener("click", async () => {
      const failedIds = (cachedDlData?.jobs || []).filter(j => ["failed", "cancelled"].includes(j.state)).map(j => j.id);
      if (!failedIds.length) return;
      const r = await callControl("downloads", { action: "retry", ids: failedIds });
      renderDownloadsData(r);
      toast(`已重新加入 ${failedIds.length} 个失败任务`, "ok");
    });

    // Quick Search & Archive Download in Admin
    $("adminDlSearchForm").addEventListener("submit", async e => {
      e.preventDefault();
      const plat = $("adminDlSearchPlatform").value;
      const kind = $("adminDlSearchKind").value;
      const q = $("adminDlSearchInput").value.trim();
      if (!q) return;
      const box = $("adminDlSearchResults");
      box.innerHTML = `<div class="empty-hint">正在检索 ${plat.toUpperCase()}…</div>`;
      try {
        const isTrack = kind === "TRACK";
        const action = isTrack ? `${plat}-search` : `${plat}-collections`;
        const res = await callControl("library", { action, query: q, kind, offset: 0 });
        const items = isTrack ? (res.tracks || []) : (res.collections || []);
        box.replaceChildren();
        if (!items.length) {
          box.innerHTML = `<div class="empty-hint">未找到相关结果（请确认该平台已在「流媒体与代理」完成登录）</div>`;
          return;
        }
        const list = document.createElement("div");
        list.className = "item-list";
        items.slice(0, 12).forEach(it => {
          const row = document.createElement("div");
          row.className = "source-card";
          row.style.padding = "9px 12px";
          const info = document.createElement("div");
          info.className = "source-meta";
          const t = document.createElement("strong");
          t.textContent = it.title || it.name || "-";
          const sub = document.createElement("div");
          sub.className = "source-sub";
          sub.textContent = `${it.artist || ""}${it.album && isTrack ? " · " + it.album : ""}${it.tracks ? " · " + it.tracks + " 首" : ""}`;
          info.append(t, sub);
          const btn = document.createElement("button");
          btn.className = "sm primary";
          btn.textContent = isTrack ? "下载单曲" : "整张下载入库";
          btn.onclick = async () => {
            btn.disabled = true;
            try {
              const payload = isTrack
                ? { source: plat, kind: "TRACK", id: it.id, title: it.title, artist: it.artist, album: it.album, track: it }
                : { source: plat, kind, collection: String(it.id), title: it.title || it.name, artist: it.artist || "" };
              await callControl("download", payload);
              toast(`已加入下载队列：${it.title || it.name}`, "ok");
              loadDownloads();
            } catch (err) {
              toast(`加入下载失败：${err.message}`, "err");
              btn.disabled = false;
            }
          };
          row.append(info, btn);
          list.appendChild(row);
        });
        box.appendChild(list);
      } catch (err) {
        box.innerHTML = `<div class="empty-hint">检索失败：${err.message}</div>`;
      }
    });

    // Users
    $("btnUsersRefresh").addEventListener("click", loadUsersAndSessions);
    $("userCreateForm").addEventListener("submit", async e => {
      e.preventDefault();
      try {
        const res = await callControl("web-users", {
          action: "create",
          username: $("newUserName").value.trim(),
          password: $("newUserPass").value,
          role: $("newUserRole").value,
        });
        $("newUserName").value = "";
        $("newUserPass").value = "";
        toast(`已保存用户「${res.username}」`, "ok");
        loadUsersAndSessions();
      } catch (err) { toast(err.message, "err"); }
    });

    // Integrations: AI
    $("aiProviderSelect").addEventListener("change", () => {
      const p = AI_PRESETS[$("aiProviderSelect").value];
      if (p && p.endpoint) {
        $("aiEndpointInput").value = p.endpoint;
        $("aiModelInput").value = p.model;
      }
    });

    $("aiConfigForm").addEventListener("submit", async e => {
      e.preventDefault();
      try {
        const save = {
          provider: $("aiProviderSelect").value,
          endpoint: $("aiEndpointInput").value.trim(),
          model: $("aiModelInput").value.trim(),
        };
        if ($("aiKeyInput").value.trim()) save.apiKey = $("aiKeyInput").value.trim();
        const r = await callControl("ai-config", { save });
        $("aiKeyInput").value = "";
        $("aiStatusBadge").className = `badge ${r.configured ? "ok" : ""}`;
        $("aiStatusBadge").textContent = r.configured ? `✓ 已配置 (${r.model})` : "未配置";
        toast("AI 大模型配置已保存", "ok");
      } catch (err) { toast(err.message, "err"); }
    });

    $("btnAiTest").addEventListener("click", async () => {
      const msg = $("aiTestMsg");
      msg.style.color = "var(--muted)";
      msg.textContent = "测试请求发送中…";
      try {
        const tc = {
          endpoint: $("aiEndpointInput").value.trim(),
          model: $("aiModelInput").value.trim(),
          apiKey: $("aiKeyInput").value.trim(),
        };
        const r = await callControl("ai", {
          testConfig: tc,
          messages: [{ role: "user", content: "Reply with OK only." }],
          temperature: 0,
        });
        const jobId = r.job;
        for (let i = 0; i < 20; i++) {
          await new Promise(res => setTimeout(res, 1200));
          const j = await callControl("ai", { job: jobId });
          if (!j.pending) {
            if (j.error) throw new Error(j.error);
            msg.style.color = "var(--ok)";
            msg.textContent = `✓ 连接成功：${(j.content || "OK").slice(0, 60)}`;
            return;
          }
        }
        throw new Error("测试超时");
      } catch (err) {
        msg.style.color = "var(--danger)";
        msg.textContent = `✕ 测试失败：${err.message}`;
      }
    });

    // Central Relay
    $("btnCentralConnect").addEventListener("click", async () => {
      const btn = $("btnCentralConnect");
      btn.disabled = true;
      try {
        const r = await callControl("central-relay", {
          action: "login",
          origin: $("centralOriginInput").value.trim() || "https://music.5ifly.art",
          deviceName: $("centralDeviceInput").value.trim() || "流媒体无损服务器",
          username: $("centralUserInput").value.trim(),
          password: $("centralPassInput").value,
        });
        $("centralPassInput").value = "";
        renderIntegrations({ ...overviewData, centralRelay: r });
        toast("已接入云控中枢！", "ok");
      } catch (err) {
        toast(`接入失败：${err.message}`, "err");
      } finally {
        btn.disabled = false;
      }
    });

    $("btnCentralDisconnect").addEventListener("click", async () => {
      try {
        const r = await callControl("central-relay", { action: "disconnect" });
        renderIntegrations({ ...overviewData, centralRelay: r });
        toast("已断开云控中枢");
      } catch (err) { toast(err.message, "err"); }
    });

    // MCP
    $("btnMcpCopyUrl").addEventListener("click", async () => {
      try {
        await navigator.clipboard.writeText($("mcpUrlInput").value);
        toast("已复制 MCP URL", "ok");
      } catch (_) { toast("复制失败", "err"); }
    });

    $("btnMcpCopyJson").addEventListener("click", async () => {
      const cfg = JSON.stringify({
        mcpServers: {
          "listening-room": {
            type: "streamable-http",
            url: `${location.origin}/mcp`,
            headers: { Authorization: `Bearer ${cachedMcpToken}` },
          },
        },
      }, null, 2);
      try {
        await navigator.clipboard.writeText(cfg);
        toast("已复制完整 mcpServers JSON 配置", "ok");
      } catch (_) { toast("复制失败", "err"); }
    });

    $("btnMcpRotate").addEventListener("click", async () => {
      if (!confirm("确定重置 MCP Token 吗？原有已配置的 Agent 连接需同步更新 Token。")) return;
      try {
        const r = await callControl("mcp-config", { rotate: true });
        cachedMcpToken = r.token || "";
        $("mcpUrlInput").value = `${location.origin}/mcp?token=${cachedMcpToken}`;
        toast("MCP Token 已重置", "ok");
      } catch (err) { toast(err.message, "err"); }
    });
  }

  initTheme();
  bindEvents();
  bootstrap();
})();
