  // The shared browser and desktop UI controls either its local player or
  // one selected device. A transfer additionally replaces the target queue.
  function saveOutputTarget(target) {
    try { sessionStorage.setItem(OUTPUT_KEY, target || "browser"); } catch {}
    if (window.listeningRoomDesktop?.isDesktop) {
      try { localStorage.setItem(OUTPUT_KEY, target || "browser"); } catch {}
    }
  }

  function localOutputLabel() {
    return window.listeningRoomDesktop?.isDesktop ? "本机桌面端" : "本浏览器";
  }

  function currentOutputLabel() {
    if (!central) return localOutputLabel();
    return cloudDeviceName || "请选择设备";
  }

  function refreshOutputBadge() {
    const label = currentOutputLabel();
    const badge = $("outputBadge");
    if (badge) badge.textContent = (central ? "遥控 · " : "播放到 · ") + label;
    const fsLabel = $("fsOutputLabel");
    if (fsLabel) fsLabel.textContent = label;
  }

  function switchOutputTo(target, name, message) {
    if (!target || target === (central ? device : "browser")) return;
    saveOutputTarget(target);
    cloudSaveDevice(target === "browser" ? "" : target);
    closeOutputSwitcher();
    if (message) {
      try { sessionStorage.setItem("listening_room_transfer_notice", message); } catch {}
    }
    toast(message || `正在切换到「${name}」…`, "i-devices");
    setTimeout(() => location.reload(), 220);
  }

  function closeOutputSwitcher() {
    $("outputSwitcher")?.remove();
  }

  function zoneHasQueue(z) {
    return Boolean(z?.nowPlaying || z?.queueTotal > 0);
  }

  function zoneTrack(z) {
    return { expectedTrackId: z.nowPlaying?.id, expectedIndex: z.rawIndex, revision: z.revision };
  }

  async function transferZone(source, destination) {
    const from = source.id, to = destination.id;
    const r = await call("zones", { action: "transfer", from, to, ...zoneTrack(source) });
    if (!r?.ok || r.to !== to || (r.from && r.from !== from) || r.error) {
      throw new Error(r?.error || "目标设备未确认转移");
    }
    return r;
  }

  async function sendZoneControl(target, cmd, value, zone) {
    const account = key;
    const guard = zone && cmd !== "volume" ? zoneTrack(zone) : {};
    const r = await call("zones", { action: "control", target, cmd, value, ...guard });
    if (account !== key) throw new Error("登录已切换");
    if (!r || r.ok === false || r.error || (r.target && r.target !== target)) {
      throw new Error(r?.error || "设备未确认操作");
    }
    // A relay command ID only means queued. Wait for that exact player's
    // receipt, even if the selected device changes while we're waiting.
    const ack = r.receipt;
    let state = r.state || ack?.result;
    if (!state && ack?.command) {
      state = await cloudReceipt(ack.command, "?device=" + encodeURIComponent(target), account);
    }
    if (!state || state.error || state.ok === false) throw new Error(state?.error || ack?.error || "设备未确认操作");
    return state;
  }

  async function readOutputZones() {
    let res;
    try {
      res = await call("zones", { action: "list" });
    } catch (err) {
      if (err.status === 401) throw err;
    }
    if (Array.isArray(res?.zones)) {
      const local = res.zones.find(z => z.id === "browser") || {};
      return { local, others: playableCloudDevices(res.zones), username: res.username, controls: true };
    }
    // A controller's lastState describes its remote target, never this browser.
    const others = await cloudLoadDevices();
    return { local: central ? {} : lastState || {}, others, username: cloudAccountUsername, controls: false };
  }

  async function openOutputSwitcher() {
    closeOutputSwitcher();
    const nowTarget = central ? device : "browser";
    const account = key;
    const localName = localOutputLabel();
    const overlay = document.createElement("div");
    const active = () => $("outputSwitcher") === overlay && account === key && nowTarget === (central ? device : "browser");
    overlay.id = "outputSwitcher";
    overlay.className = "output-overlay";
    overlay.innerHTML = `<div class="output-sheet zone-sheet" role="dialog" aria-modal="true" aria-label="播放设备">
      <div class="output-head">
        <div>
          <strong>播放设备</strong>
          <div class="output-sub-kicker">可直接控制任一在线设备。选择「遥控」后，主界面将显示该设备的队列。</div>
        </div>
        <button type="button" class="output-close" title="关闭">✕</button>
      </div>
      <p class="output-lead" role="status">正在读取播放设备…</p>
      <div class="output-list" id="outputList"></div>
      <div class="output-foot">
        <button type="button" id="outputRefreshBtn">刷新设备</button>
        <button type="button" id="outputLogout">退出登录</button>
      </div>
    </div>`;
    const list = overlay.querySelector("#outputList");
    const lead = overlay.querySelector(".output-lead");
    const refresh = overlay.querySelector("#outputRefreshBtn");
    const close = overlay.querySelector(".output-close");
    const logout = overlay.querySelector("#outputLogout");
    if (!nowTarget) close.title = close.textContent = "返回本机";
    overlay.addEventListener("click", e => {
      if (e.target === overlay && nowTarget && !close.disabled) closeOutputSwitcher();
    });
    close.addEventListener("click", () => {
      if (!nowTarget) switchOutputTo("browser", localName);
      else closeOutputSwitcher();
    });
    logout.addEventListener("click", async () => {
      if (!central && webPlayerMode) stopWebReceiver();
      try { await fetchJson("/account/logout", { method: "POST" }, 8000); } catch {}
      key = "";
      saveLanPair("");
      cloudSaveDevice("");
      saveOutputTarget("browser");
      location.reload();
    });
    document.body.append(overlay);
    close.focus();
    overlay.addEventListener("keydown", e => {
      if (e.key === "Escape" && !close.disabled && !$("customModalOverlay")?.classList.contains("active")) {
        e.preventDefault();
        close.click();
      }
    });

    let busy = false;
    let request = 0;
    let timer;
    let notice = "";
    let previous = "";
    const schedule = () => {
      clearTimeout(timer);
      if (active()) timer = setTimeout(() => loadZones(true), 3000);
    };
    const perform = async (task, switching = false) => {
      if (!active() || busy) return;
      busy = true;
      request++;
      if (switching) close.disabled = true;
      const inputs = [...overlay.querySelectorAll("button:not(:disabled),input:not(:disabled)")].filter(el => el !== close);
      for (const el of inputs) el.disabled = true;
      notice = "";
      try {
        await task();
      } catch (err) {
        notice = err.message || "控制失败，请刷新设备后重试";
        if (active()) toast(notice, "i-trash");
      } finally {
        busy = false;
        close.disabled = false;
        for (const el of inputs) el.disabled = false;
        if (active()) await loadZones();
      }
    };

    async function loadZones(background = false) {
      if (!active() || busy) return;
      const editing = () => document.hidden || $("customModalOverlay")?.classList.contains("active") ||
        (list.contains(document.activeElement) && document.activeElement.tagName === "INPUT");
      if (background && editing()) return schedule();
      const req = ++request;
      let result;
      try {
        result = await readOutputZones();
      } catch (err) {
        if (active() && req === request) {
          lead.textContent = err.message || "读取设备失败，请刷新重试";
          schedule();
        }
        return;
      }
      if (!active() || req !== request) return;
      schedule();
      if (background && editing()) return;
      const { local, others, username, controls } = result;
      const zones = [{
        ...local, id: "browser", name: localName, online: true,
        platform: window.listeningRoomDesktop?.isDesktop ? "desktop" : "web"
      }, ...others];
      const current = zones.find(z => z.id === nowTarget);
      lead.textContent = notice || [
        username,
        !current ? (savedOutput && savedOutput !== "browser" ? "原设备不可用，请重新选择" : "请选择播放设备") :
          (current.online ? `当前控制 · ${current.name}` : `「${current.name}」已离线`),
        !central && current?.playing ? "切换遥控会中断本机播放" : ""
      ].filter(Boolean).join(" · ");
      // Progress changes continuously. Don't rebuild focused controls for an
      // unchanged list, and never replace a slider beneath the user's pointer.
      const snapshot = JSON.stringify([controls, zones.map(z => [
        z.id, z.name, z.platform, z.online, z.playing, z.volume, z.volumeControllable, z.receiverName,
        z.loading, z.durationMs, z.supportsPause, z.seekable, z.revision, z.rawIndex,
        z.queueTotal, z.nowPlaying?.id, z.nowPlaying?.title, z.nowPlaying?.artist, z.nowPlaying?.playing,
        z.mirror?.tracks
      ])]);
      if (background && previous === snapshot) {
        for (const z of zones) updateZonePosition(z);
        return;
      }
      previous = snapshot;
      zones.sort((a, b) => {
        if (a.id === nowTarget) return -1;
        if (b.id === nowTarget) return 1;
        if (a.id === "browser") return -1;
        if (b.id === "browser") return 1;
        return (Number(Boolean(b.online)) - Number(Boolean(a.online))) || String(a.name || "").localeCompare(String(b.name || ""));
      });

      list.replaceChildren();
      const localZone = zones.find(z => z.id === "browser");
      const activeHasQueue = current?.online && current.nowPlaying;
      for (const z of zones) {
        const isCurrent = z.id === nowTarget;
        const online = Boolean(z.online);
        const name = z.name || z.id;
        const dormant = central && z.id === "browser";
        const np = z.nowPlaying;
        const playing = online && !dormant && Boolean(z.playing ?? np?.playing);
        const detail = !online ? "离线" : dormant ? "切回本机后可播放" : np?.title
          ? `${z.loading ? "正在加载" : playing ? "正在播放" : "已暂停"} · ${np.title}${np.artist ? ` — ${np.artist}` : ""}`
          : "空闲";
        const card = document.createElement("div");
        card.dataset.zone = z.id;
        card.className = "zone-card" + (isCurrent ? " current" : "") + (online ? "" : " offline") + (playing ? " playing" : "");
        card.innerHTML = `
          <div class="zone-card-top">
            <span class="zone-dot${playing ? " is-playing" : ""}"></span>
            <div class="zone-info">
              <div class="zone-name-row">
                <span class="zone-name">${escapeHtml(name)}</span>
                <span class="zone-plat">${escapeHtml(z.id === "browser" && z.receiverName || cloudPlatformLabel(z))}</span>
                ${isCurrent ? `<span class="zone-cur-tag">当前控制</span>` : ""}
              </div>
              <div class="zone-np">${escapeHtml(detail)}</div>
            </div>
          </div>
          <div class="zone-controls"></div>
        `;
        remoteArt.thumbnail(card.querySelector(".zone-card-top"), np, getArtworkUrl(np, 160));
        const ctrls = card.querySelector(".zone-controls");

        if (online && controls && !dormant) {
          const control = (cmd, value) => perform(async () => {
            const state = await sendZoneControl(z.id, cmd, value, z);
            if (!active() || !isCurrent) return;
            if (state.slim || Array.isArray(state.queue)) renderPlayback(state);
            else pollNow();
          });
          if (np && z.durationMs > 0) {
            const seek = document.createElement("div");
            seek.className = "zone-progress";
            seek.innerHTML = '<span></span><input type="range" min="0" step="1000"><span></span>';
            const input = seek.querySelector("input");
            input.max = z.durationMs;
            input.disabled = z.seekable !== true || Boolean(z.loading);
            input.setAttribute("aria-label", `${name} 播放进度`);
            seek.lastElementChild.textContent = formatTime(z.durationMs / 1000);
            input.addEventListener("input", () => { seek.firstElementChild.textContent = formatTime(input.value / 1000); });
            input.addEventListener("change", () => control("seek", Number(input.value)));
            card.insertBefore(seek, ctrls);
          }
          if (zoneHasQueue(z) || playing) {
            const explicit = z.supportsPause || z.id === "browser" || z.id.startsWith("web-");
            const cmd = explicit ? (playing ? "pause" : "resume") : "toggle";
            for (const [action, label] of [["previous", "上一首"], [cmd, playing ? "暂停" : "播放"], ["next", "下一首"]]) {
              const btn = document.createElement("button");
              btn.type = "button";
              btn.className = "zone-mini-btn";
              btn.textContent = label;
              btn.title = `${name} · ${label}`;
              btn.onclick = () => control(action);
              ctrls.appendChild(btn);
            }
          }
          if (z.volumeControllable === false) {
            const hint = document.createElement("span");
            hint.className = "zone-np";
            hint.textContent = "请在播放设备上调节音量";
            ctrls.appendChild(hint);
          } else if (z.volume != null && Number.isFinite(Number(z.volume)) && Number(z.volume) >= 0) {
            const vol = Math.min(100, Math.round(Number(z.volume)));
            const volWrap = document.createElement("label");
            volWrap.className = "zone-vol-wrap";
            volWrap.title = `调节「${name}」音量`;
            volWrap.innerHTML = `<span class="zone-vol-icon">音量</span><input type="range" min="0" max="100" value="${vol}" class="zone-vol-slider"><span class="zone-vol-num">${vol}%</span>`;
            const slider = volWrap.querySelector("input");
            slider.setAttribute("aria-label", `${name} 音量`);
            const numEl = volWrap.querySelector(".zone-vol-num");
            slider.addEventListener("input", () => { numEl.textContent = `${slider.value}%`; });
            slider.addEventListener("change", () => control("volume", Number(slider.value)));
            ctrls.appendChild(volWrap);
          }
        }

        const actions = document.createElement("div");
        actions.className = "zone-act-group";
        const addTransfer = (source, destination, label) => {
          const xfer = document.createElement("button");
          xfer.type = "button";
          xfer.className = "zone-xfer-btn";
          xfer.textContent = label;
          xfer.title = `把「${source.name}」的队列和进度转到「${destination.name}」`;
          const transfer = () => perform(async () => {
            xfer.textContent = "转移中…";
            const r = await transferZone(source, destination);
            if (!active()) return;
            if (source.id === "browser" && r.originPaused === false) {
              notice = r.warning || "目标端已播放，请检查本机播放状态";
              pollNow();
              return;
            }
            const message = r.warning || (r.pending ? "本机开始播放后将暂停原设备" : `队列已转移至「${destination.name}」`);
            if (destination.id === nowTarget) {
              // Pulling another queue into the active player needs no reload.
              if (r.state?.webPlayer) renderPlayback(r.state);
              else pollNow();
              closeOutputSwitcher();
              toast(message, "i-devices");
              return;
            }
            if (!central && webAudioEl) webAudioEl.pause();
            switchOutputTo(destination.id, destination.name, message);
          }, true);
          xfer.onclick = () => {
            if (!zoneHasQueue(destination)) return transfer();
            return openConfirmModal(label, `${xfer.title}，会替换目标设备的当前队列。`, transfer);
          };
          actions.appendChild(xfer);
        };
        if (!isCurrent && online && controls && activeHasQueue) {
          addTransfer(current, z, dormant ? "接到本机" : "转移播放");
        }
        if (!isCurrent && !dormant && online && controls && np && z.id !== "browser") {
          addTransfer(z, localZone, "接到本机");
        }
        if (!isCurrent && (online || z.mirror?.tracks > 0)) {
          const select = document.createElement("button");
          select.type = "button";
          select.className = "zone-switch-btn";
          select.textContent = dormant ? "切回本机" : online ? "遥控" : "浏览曲库";
          select.onclick = () => perform(async () => {
            // The local audio engine is unloaded in controller mode. Pause its
            // session too, so returning later won't resume a phantom timeline.
            if (!central && lastState?.playing && controls) {
              const state = await sendZoneControl("browser", "pause", undefined, current);
              if (!active()) return;
              if (state.webPlayer) renderPlayback(state);
            }
            switchOutputTo(z.id, name);
          }, true);
          actions.appendChild(select);
        }
        if (actions.childElementCount) ctrls.appendChild(actions);
        if (!ctrls.childElementCount) ctrls.remove();
        list.appendChild(card);
        updateZonePosition(z);
      }
      if (!others.length) {
        const tip = document.createElement("p");
        tip.className = "output-lead";
        tip.textContent = "在其他浏览器、桌面端或安卓设备打开播放器，登录同一账号即可在这里遥控。";
        list.appendChild(tip);
      }
    }

    function updateZonePosition(z) {
      const card = Array.from(list.children).find(el => el.dataset.zone === z.id);
      const input = card?.querySelector(".zone-progress input");
      if (!input) return;
      input.value = Math.min(z.durationMs, Math.max(0, z.positionMs || 0));
      input.previousElementSibling.textContent = formatTime(input.value / 1000);
    }

    refresh.addEventListener("click", () => { notice = ""; loadZones(); });
    await loadZones();
  }

  function mountOutputSwitcher() {
    if (!unifiedPage) return;
    const style = document.createElement("style");
    style.textContent = `
.output-badge { display: block; font-size: 11px; font-weight: 650; color: var(--accent); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.output-overlay { position: fixed; inset: 0; z-index: 9000; background: rgba(0,0,0,.52); backdrop-filter: blur(6px); display: flex; align-items: center; justify-content: center; padding: 16px; }
.output-sheet { width: min(540px, 100%); max-height: calc(100dvh - 32px); overflow-y: auto; background: var(--surface-raised, var(--surface)); color: var(--ink);
  border: 1px solid var(--border-strong, var(--border)); border-radius: var(--radius-lg, 16px); padding: 18px 20px; box-shadow: 0 24px 64px rgba(0,0,0,.45); }
.output-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; font-size: 17px; }
.output-sub-kicker { font-size: 11.5px; color: var(--muted); font-weight: 450; margin-top: 2px; }
.output-close { border: 0; background: transparent; color: var(--muted); font-size: 16px; cursor: pointer; padding: 4px 8px; }
.output-lead { margin: 8px 0 12px; font-size: 12.5px; color: var(--muted); line-height: 1.5; }
.output-list { display: flex; flex-direction: column; gap: 10px; }
.zone-card { display: flex; flex-direction: column; gap: 10px; padding: 12px 14px; border-radius: var(--radius-md, 12px);
  border: 1px solid var(--border); background: var(--surface); transition: border-color .15s; }
.zone-card.current { border-color: var(--accent); background: rgba(212, 163, 89, .08); }
.zone-card.offline { opacity: .68; }
.zone-card-top { display: flex; align-items: flex-start; gap: 10px; min-width: 0; }
.zone-dot { width: 9px; height: 9px; border-radius: 50%; margin-top: 6px; flex-shrink: 0; background: var(--success, #3c9); }
.zone-dot.is-playing { background: var(--gold, #e5b869); box-shadow: 0 0 0 3px rgba(212,163,89,.24); }
.zone-card.offline .zone-dot { background: var(--dim, #888); box-shadow: none; }
.zone-info { flex: 1; min-width: 0; }
.zone-name-row { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; }
.zone-name { font-weight: 700; font-size: 14px; overflow-wrap: anywhere; }
.zone-plat { font-size: 11px; color: var(--muted); padding: 1px 7px; border-radius: 999px; border: 1px solid var(--border); }
.zone-cur-tag { font-size: 11px; font-weight: 650; color: var(--gold, var(--accent)); padding: 1px 7px; border-radius: 999px; background: rgba(212,163,89,.16); }
.zone-np { font-size: 12px; color: var(--muted); margin-top: 3px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.zone-progress { display: flex; align-items: center; gap: 9px; font-size: 11px; color: var(--muted); font-variant-numeric: tabular-nums; }
.zone-progress input { min-width: 0; flex: 1; height: 16px; }
.zone-progress input:disabled { opacity: .55; }
.zone-controls { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; padding-top: 6px; border-top: 1px solid var(--border); }
.zone-mini-btn { font: inherit; font-size: 12px; font-weight: 600; padding: 4px 10px; border-radius: 999px;
  border: 1px solid var(--border); background: var(--surface-raised, transparent); color: var(--ink); cursor: pointer; }
.zone-mini-btn:hover { border-color: var(--accent); color: var(--accent); }
.zone-vol-wrap { display: inline-flex; align-items: center; gap: 6px; flex: 1; min-width: 120px; max-width: 210px; }
.zone-vol-icon { font-size: 12px; opacity: .75; }
.zone-vol-slider { flex: 1; min-width: 0; accent-color: var(--accent); height: 4px; cursor: pointer; }
.zone-controls button:disabled, .zone-controls input:disabled { opacity: .55; cursor: wait; }
.zone-vol-num { width: 34px; font-size: 11.5px; color: var(--muted); font-variant-numeric: tabular-nums; text-align: right; }
.zone-act-group { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; margin-left: auto; }
.zone-xfer-btn { font: inherit; font-size: 12px; font-weight: 650; padding: 5px 11px; border-radius: 999px;
  border: 1px solid var(--accent); background: var(--accent); color: var(--on-accent, #141414); cursor: pointer; }
.zone-xfer-btn:hover { filter: brightness(1.08); }
.zone-switch-btn { font: inherit; font-size: 12px; font-weight: 600; padding: 5px 10px; border-radius: 999px;
  border: 1px solid var(--border); background: transparent; color: var(--ink); cursor: pointer; }
.zone-switch-btn:hover { border-color: var(--accent); color: var(--accent); }
.output-foot { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-top: 14px; }
.output-foot button { font: inherit; font-size: 12.5px; padding: 6px 14px; border-radius: 999px; border: 1px solid var(--border);
  background: transparent; color: var(--muted); cursor: pointer; }
.output-foot button:hover { color: var(--ink); border-color: var(--border-strong, var(--accent)); }
@media (max-width: 540px) {
  .zone-sheet { padding: 14px; }
  .zone-card { padding: 12px; }
  .zone-controls { gap: 6px; }
  .zone-controls .zone-vol-wrap, .zone-act-group { flex-basis: 100%; max-width: none; }
  .zone-act-group { justify-content: flex-end; }
  .zone-controls button { min-height: 34px; }
}
`;
    document.head.append(style);
    const wrap = document.querySelector("#btnDevices .device-status-wrap");
    if (wrap && !$("outputBadge")) {
      const badge = document.createElement("span");
      badge.id = "outputBadge";
      badge.className = "output-badge";
      wrap.prepend(badge);
    }
    $("btnDevices").title = "播放设备 · 遥控或转移播放";
    try {
      const message = sessionStorage.getItem("listening_room_transfer_notice");
      if (message) {
        sessionStorage.removeItem("listening_room_transfer_notice");
        toast(message, "i-devices");
      }
    } catch {}
    refreshOutputBadge();
    setInterval(refreshOutputBadge, 2000);
  }

  // 遥控终端时，「本地音乐」和「古典音乐馆」可以看终端本机的文件，也可以直接看云端曲库。
  function syncLibraryScopeToggle() {
    const actions = $("libraryHeaderActions");
    if (!actions) return;
    let box = $("libraryScopeToggle");
    const show = unifiedPage && central && !device.startsWith("web-") && (libraryTab === "local" || libraryTab === "classical");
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
          currentPlaylist = "";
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
