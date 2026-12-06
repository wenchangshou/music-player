  // =========================================================================
  // 统一页面（/remote）的「播放到」切换：本浏览器，或账号下任意一台终端（M7 / 手机）。
  // 两种播放端共用一个登录；切换后重新载入页面，进入对应模式。
  // =========================================================================

  function saveOutputTarget(target) {
    try { localStorage.setItem(OUTPUT_KEY, target || "browser"); } catch {}
  }

  function currentOutputLabel() {
    if (!central) return "本浏览器";
    return cloudDeviceName || "终端";
  }

  function refreshOutputBadge() {
    const badge = $("outputBadge");
    if (badge) badge.textContent = "播放到 · " + currentOutputLabel();
  }

  function switchOutputTo(target, name) {
    const next = target || "browser";
    const now = central ? (device || savedOutput) : "browser";
    closeOutputSwitcher();
    if (next === now) return;
    saveOutputTarget(next);
    if (next !== "browser") {
      try { localStorage.setItem("tidal-central-device", next); } catch {}
    }
    toast(`正在切换到「${name || (next === "browser" ? "本浏览器" : "终端")}」…`, "i-devices");
    setTimeout(() => location.reload(), 250);
  }

  function closeOutputSwitcher() {
    $("outputSwitcher")?.remove();
  }

  async function openOutputSwitcher() {
    closeOutputSwitcher();
    const overlay = document.createElement("div");
    overlay.id = "outputSwitcher";
    overlay.className = "output-overlay";
    overlay.innerHTML = `<div class="output-sheet" role="dialog" aria-label="选择播放端">
      <div class="output-head"><strong>播放到</strong><button type="button" class="output-close" title="关闭">✕</button></div>
      <p class="output-lead">选择在哪里出声。曲库、搜索、古典音乐馆和 AI 在两种播放端下都一样可用。</p>
      <div class="output-list" id="outputList"></div>
      <div class="output-foot"><button type="button" id="outputLogout">退出登录</button></div>
    </div>`;
    overlay.addEventListener("click", e => { if (e.target === overlay) closeOutputSwitcher(); });
    overlay.querySelector(".output-close").addEventListener("click", closeOutputSwitcher);
    overlay.querySelector("#outputLogout").addEventListener("click", async () => {
      try { await fetchJson("/account/logout", { method: "POST" }, 8000); } catch {}
      key = "";
      saveLanPair("");
      try { localStorage.removeItem("tidal-central-device"); } catch {}
      saveOutputTarget("browser");
      location.reload();
    });
    document.body.append(overlay);

    const list = $("outputList");
    const nowTarget = central ? device : "browser";
    const addRow = (id, name, meta, online, current) => {
      const row = document.createElement("button");
      row.type = "button";
      row.className = "output-row" + (current ? " current" : "") + (online ? "" : " offline");
      row.innerHTML = `<span class="dot"></span><span class="info"><span class="name"></span><span class="meta"></span></span><span class="pick"></span>`;
      row.querySelector(".name").textContent = name;
      row.querySelector(".meta").textContent = meta;
      row.querySelector(".pick").textContent = current ? "当前" : "切换";
      row.addEventListener("click", () => switchOutputTo(id, name));
      list.append(row);
    };
    addRow("browser", "本浏览器", "在这台电脑 / 手机的浏览器里无损播放", true, nowTarget === "browser");

    const loading = document.createElement("p");
    loading.className = "output-lead";
    loading.textContent = "正在读取终端…";
    list.append(loading);
    try {
      const res = await fetchJson("/api/devices", {}, 10000);
      loading.remove();
      const leadEl = overlay.querySelector(".output-lead");
      if (leadEl && res.username) {
        leadEl.textContent = `当前账号：${res.username}（仅显示本人名下的在线设备）。选择在哪里出声。`;
      }
      const devices = (res.devices || []).filter(d => d.platform !== "web")
        .sort((a, b) => (b.online - a.online) || String(a.name).localeCompare(String(b.name)));
      if (!devices.length) {
        loading.textContent = "当前账号下还没有已登录的终端。在 M7 或手机 App 登录同一账号后会出现在这里。";
        list.append(loading);
      }
      for (const d of devices) {
        const np = d.nowPlaying && d.nowPlaying.title
          ? `${d.nowPlaying.playing ? "正在播放" : "已暂停"}：${d.nowPlaying.title}`
          : "";
        const state = d.online ? "在线" : "离线";
        const meta = [d.platform === "android" ? "Android 播放器" : "桌面端", state, np].filter(Boolean).join(" · ");
        addRow(d.id, d.name, meta, d.online, d.id === nowTarget);
      }
    } catch (err) {
      loading.textContent = err.message || "读取终端失败";
    }
  }

  function mountOutputSwitcher() {
    if (!unifiedPage) return;
    const style = document.createElement("style");
    style.textContent = `
.output-badge { display: block; font-size: 11px; font-weight: 650; color: var(--accent); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.output-overlay { position: fixed; inset: 0; z-index: 9000; background: rgba(0,0,0,.45); display: flex; align-items: center; justify-content: center; padding: 16px; }
.output-sheet { width: min(460px, 100%); max-height: calc(100dvh - 32px); overflow-y: auto; background: var(--surface-raised, var(--surface)); color: var(--ink);
  border: 1px solid var(--border); border-radius: var(--radius-lg, 16px); padding: 18px; box-shadow: 0 24px 60px rgba(0,0,0,.35); }
.output-head { display: flex; align-items: center; justify-content: space-between; font-size: 17px; }
.output-close { border: 0; background: transparent; color: var(--muted); font-size: 16px; cursor: pointer; padding: 4px 8px; }
.output-lead { margin: 6px 0 12px; font-size: 12.5px; color: var(--muted); }
.output-list { display: flex; flex-direction: column; gap: 8px; }
.output-row { display: grid; grid-template-columns: 10px 1fr auto; align-items: center; gap: 12px; width: 100%; text-align: left;
  padding: 12px 14px; border-radius: var(--radius-md, 10px); border: 1px solid var(--border); background: var(--surface);
  color: var(--ink); font: inherit; cursor: pointer; }
.output-row:hover { border-color: var(--border-focus, var(--accent)); }
.output-row.current { border-color: var(--accent); background: var(--accent-tint, transparent); }
.output-row .dot { width: 9px; height: 9px; border-radius: 50%; background: var(--success, #3c9); }
.output-row.offline .dot { background: var(--dim, #888); }
.output-row .info { display: flex; flex-direction: column; min-width: 0; }
.output-row .name { font-weight: 650; }
.output-row .meta { font-size: 12px; color: var(--muted); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.output-row .pick { font-size: 12px; font-weight: 650; color: var(--accent); }
.output-foot { display: flex; justify-content: flex-end; margin-top: 14px; }
.output-foot button { font: inherit; font-size: 12.5px; padding: 6px 14px; border-radius: 999px; border: 1px solid var(--border);
  background: transparent; color: var(--muted); cursor: pointer; }
`;
    document.head.append(style);
    const wrap = document.querySelector("#btnDevices .device-status-wrap");
    if (wrap && !$("outputBadge")) {
      const badge = document.createElement("span");
      badge.id = "outputBadge";
      badge.className = "output-badge";
      wrap.prepend(badge);
    }
    $("btnDevices").title = "切换播放端（本浏览器 / M7 / 手机）";
    refreshOutputBadge();
    setInterval(refreshOutputBadge, 2000);
  }

  // 遥控终端时，「本地音乐」和「古典音乐馆」可以看终端本机的文件，也可以直接看云端曲库。
  function syncLibraryScopeToggle() {
    const actions = $("libraryHeaderActions");
    if (!actions) return;
    let box = $("libraryScopeToggle");
    const show = unifiedPage && central && (libraryTab === "local" || libraryTab === "classical");
    if (!show) {
      if (box) box.hidden = true;
      return;
    }
    if (!box) {
      box = document.createElement("div");
      box.id = "libraryScopeToggle";
      box.className = "scope-toggle";
      box.setAttribute("role", "tablist");
      for (const [scope, label] of [["device", ""], ["cloud", "云端曲库"]]) {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.dataset.scope = scope;
        btn.textContent = label;
        btn.addEventListener("click", () => {
          if (libraryScope === scope) return;
          setLibraryScope(scope);
          detailStack = [];
          currentDetail = null;
          currentCollection = null;
          currentGroup = null;
          if (typeof classicalWebState === "object") {
            classicalWebState = { tab: "composers", composerKey: "", performerKey: "", workKey: "", era: "", form: "", label: "", hiRes: false, multiOnly: false, focusOpen: false };
          }
          loadLibrary();
        });
        box.append(btn);
      }
      const style = document.createElement("style");
      style.textContent = `
.scope-toggle { display: inline-flex; gap: 2px; padding: 3px; border-radius: 999px; border: 1px solid var(--border); background: var(--surface); }
.scope-toggle button { font: inherit; font-size: 12.5px; padding: 5px 12px; border-radius: 999px; border: 0; background: transparent; color: var(--muted); cursor: pointer; white-space: nowrap; }
.scope-toggle button[aria-selected="true"] { background: var(--accent); color: var(--on-accent, #fff); font-weight: 650; }
`;
      document.head.append(style);
      actions.prepend(box);
    }
    box.hidden = false;
    for (const btn of box.querySelectorAll("button")) {
      if (btn.dataset.scope === "device") btn.textContent = `${cloudDeviceName || "终端"} 本机`;
      btn.setAttribute("aria-selected", String(btn.dataset.scope === libraryScope));
    }
  }
