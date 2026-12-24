  // =========================================================================
  // 27-output.js — Roon-style Multi-Zone Manager & 1-Click Seamless Transfer
  // 统一页面（/remote）的「播放到 / 多端协同」：本浏览器 + 账号下任意终端（M7 / 手机）。
  // 支持各端实时播放状态、行内播放/暂停与音量调节，以及免刷新一键无感转移播放！
  // =========================================================================

  function saveOutputTarget(target) {
    try { localStorage.setItem(OUTPUT_KEY, target || "browser"); } catch {}
  }

  function currentOutputLabel() {
    if (!central) return "本浏览器";
    return cloudDeviceName || "终端";
  }

  function refreshOutputBadge() {
    const label = currentOutputLabel();
    const badge = $("outputBadge");
    if (badge) badge.textContent = "播放到 · " + label;
    const fsLabel = $("fsOutputLabel");
    if (fsLabel) fsLabel.textContent = label;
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
    setTimeout(() => location.reload(), 220);
  }

  function closeOutputSwitcher() {
    $("outputSwitcher")?.remove();
  }

  async function openOutputSwitcher() {
    closeOutputSwitcher();
    const overlay = document.createElement("div");
    overlay.id = "outputSwitcher";
    overlay.className = "output-overlay";
    overlay.innerHTML = `<div class="output-sheet zone-sheet" role="dialog" aria-label="多端播放管理与转移">
      <div class="output-head">
        <div>
          <strong>播放区域 · Zone Manager</strong>
          <div class="output-sub-kicker">跨设备协同控制 · 一键无感转移当前队列与进度</div>
        </div>
        <button type="button" class="output-close" title="关闭">✕</button>
      </div>
      <p class="output-lead">正在扫描当前账号下的音频终端…</p>
      <div class="output-list" id="outputList"></div>
      <div class="output-foot">
        <button type="button" id="outputRefreshBtn">刷新区域</button>
        <button type="button" id="outputLogout">退出登录</button>
      </div>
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

    const loadZones = async () => {
      const list = $("outputList");
      const leadEl = overlay.querySelector(".output-lead");
      if (!list) return;
      const nowTarget = central ? device : "browser";
      list.innerHTML = `<p class="output-lead" style="text-align:center;padding:18px 0;">正在同步各播放端状态…</p>`;

      let zones = [];
      let username = "";
      let supportsZonesApi = false;
      try {
        const zr = await call("zones", { action: "list" });
        if (!zr || !Array.isArray(zr.zones)) {
          throw new Error("zones unsupported");
        }
        zones = zr.zones;
        username = zr.username || "";
        supportsZonesApi = true;
      } catch {
        // Fallback to /api/devices when connected to an older endpoint
        try {
          const res = await fetchJson("/api/devices", {}, 10000);
          username = res.username || "";
          zones = [{
            id: "browser",
            name: "本浏览器",
            platform: "web",
            online: true,
            playing: Boolean(lastState?.playing),
            volume: Number(lastState?.volume ?? 100),
            nowPlaying: lastState?.nowPlaying || null
          }];
          for (const d of (res.devices || []).filter(x => x.platform !== "web")) {
            zones.push(d);
          }
        } catch (err) {
          list.innerHTML = `<p class="output-lead">${escapeHtml(err.message || "读取终端失败")}</p>`;
          return;
        }
      }

      if (leadEl) {
        leadEl.textContent = username
          ? `当前账号：${username} · 可直接调节任意在线端音量/启停，或一键把正在播放的曲目与进度无缝转移到其他设备。`
          : "选择在哪里出声，或一键转移当前播放进度到其他在线终端。";
      }

      zones.sort((a, b) => {
        if (a.id === nowTarget) return -1;
        if (b.id === nowTarget) return 1;
        if (a.id === "browser") return -1;
        if (b.id === "browser") return 1;
        return (Number(Boolean(b.online)) - Number(Boolean(a.online))) || String(a.name || "").localeCompare(String(b.name || ""));
      });

      list.replaceChildren();
      if (!zones.length) {
        list.innerHTML = `<p class="output-lead">暂无可用播放端</p>`;
        return;
      }

      const activeHasQueue = Boolean(
        (nowTarget === "browser" && (lastState?.nowPlaying || (lastState?.queueTotal || 0) > 0)) ||
        zones.some(z => z.id === nowTarget && (z.nowPlaying?.title || (z.queueTotal || 0) > 0))
      );

      for (const z of zones) {
        const isCurrent = z.id === nowTarget;
        const online = Boolean(z.online || z.id === "browser");
        const np = z.nowPlaying || null;
        const isPlaying = Boolean(np?.playing ?? z.playing);
        const vol = Math.max(0, Math.min(100, Math.round(Number(z.volume ?? (z.id === "browser" ? (lastState?.volume ?? 100) : 80)))));
        const platLabel = z.id === "browser" ? "Web 无损引擎" : (z.platform === "android" ? "Android 播放器" : "桌面终端");
        const npText = np && np.title
          ? `${isPlaying ? "正在播放" : "已暂停"} · ${np.title}${np.artist ? ` — ${np.artist}` : ""}`
          : (online ? "空闲 · 等待点播" : "当前离线");

        const card = document.createElement("div");
        card.className = "zone-card" + (isCurrent ? " current" : "") + (online ? "" : " offline") + (isPlaying ? " playing" : "");
        card.innerHTML = `
          <div class="zone-card-top">
            <span class="zone-dot${isPlaying ? " is-playing" : ""}"></span>
            <div class="zone-info">
              <div class="zone-name-row">
                <span class="zone-name">${escapeHtml(z.name || z.id)}</span>
                <span class="zone-plat">${escapeHtml(platLabel)}</span>
                ${isCurrent ? `<span class="zone-cur-tag">当前控制</span>` : ""}
              </div>
              <div class="zone-np">${escapeHtml(npText)}</div>
            </div>
          </div>
          <div class="zone-controls"></div>
        `;

        remoteArt.thumbnail(card.querySelector(".zone-card-top"), np, getArtworkUrl(np, 160));
        const ctrls = card.querySelector(".zone-controls");

        if (online && supportsZonesApi) {
          const playBtn = document.createElement("button");
          playBtn.type = "button";
          playBtn.className = "zone-mini-btn";
          playBtn.title = isPlaying ? "暂停此终端" : "继续播放此终端";
          playBtn.textContent = isPlaying ? "⏸ 暂停" : "▶ 播放";
          playBtn.onclick = async () => {
            playBtn.disabled = true;
            try {
              const r = await call("zones", { action: "control", target: z.id, cmd: "toggle" });
              if (z.id === "browser" && r?.state) {
                renderPlayback(r.state);
              }
              setTimeout(loadZones, 220);
            } catch (err) {
              toast(err.message || "控制失败", "i-trash");
            } finally {
              playBtn.disabled = false;
            }
          };
          ctrls.appendChild(playBtn);

          const volWrap = document.createElement("label");
          volWrap.className = "zone-vol-wrap";
          volWrap.title = "调节该播放端音量";
          volWrap.innerHTML = `<span class="zone-vol-icon">🔊</span><input type="range" min="0" max="100" value="${vol}" class="zone-vol-slider"><span class="zone-vol-num">${vol}%</span>`;
          const slider = volWrap.querySelector("input");
          const numEl = volWrap.querySelector(".zone-vol-num");
          let volTimer = null;
          slider.addEventListener("input", () => {
            numEl.textContent = `${slider.value}%`;
            clearTimeout(volTimer);
            volTimer = setTimeout(async () => {
              try {
                const r = await call("zones", { action: "control", target: z.id, cmd: "volume", value: Number(slider.value) });
                if (z.id === "browser" && r?.state) renderPlayback(r.state);
              } catch {}
            }, 140);
          });
          ctrls.appendChild(volWrap);
        }

        const actGroup = document.createElement("div");
        actGroup.className = "zone-act-group";

        if (!isCurrent && online && supportsZonesApi && activeHasQueue) {
          const xferBtn = document.createElement("button");
          xferBtn.type = "button";
          xferBtn.className = "zone-xfer-btn";
          xferBtn.title = "无感转移当前播放队列与毫秒级进度至此设备";
          xferBtn.textContent = "⇄ 转移播放到此";
          xferBtn.onclick = async () => {
            xferBtn.disabled = true;
            xferBtn.textContent = "转移中…";
            try {
              const r = await call("zones", { action: "transfer", from: nowTarget, to: z.id });
              if (nowTarget === "browser" && typeof webAudioEl !== "undefined" && webAudioEl) {
                try { webAudioEl.pause(); } catch {}
              }
              if (z.id === "browser" && r?.state) {
                if (!central) {
                  renderPlayback(r.state);
                  toast("已无感接力至本浏览器继续播放", "i-devices");
                  closeOutputSwitcher();
                  return;
                }
                saveOutputTarget("browser");
                toast("已转移至本浏览器，正在接管控制…", "i-devices");
                closeOutputSwitcher();
                setTimeout(() => location.reload(), 200);
                return;
              }
              toast(`已无感转移至「${r?.toName || z.name}」（进度 ${Math.floor(Number(r?.positionMs || 0) / 1000)}s）`, "i-devices");
              setTimeout(loadZones, 350);
            } catch (err) {
              toast(err.message || "转移播放失败", "i-trash");
              xferBtn.disabled = false;
              xferBtn.textContent = "⇄ 转移播放到此";
            }
          };
          actGroup.appendChild(xferBtn);
        }

        if (!isCurrent) {
          const swBtn = document.createElement("button");
          swBtn.type = "button";
          swBtn.className = "zone-switch-btn";
          swBtn.textContent = "切换控制";
          swBtn.onclick = () => switchOutputTo(z.id, z.name);
          actGroup.appendChild(swBtn);
        }

        if (actGroup.childElementCount) ctrls.appendChild(actGroup);
        list.appendChild(card);
      }

      if (zones.length === 1) {
        const tip = document.createElement("p");
        tip.className = "output-lead";
        tip.style.marginTop = "6px";
        tip.textContent = "在 M7 或手机 App 登录同一账号后，即可在此统一协同控制与一键无感转移播放。";
        list.appendChild(tip);
      }
    };

    overlay.querySelector("#outputRefreshBtn").addEventListener("click", loadZones);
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
.zone-name { font-weight: 700; font-size: 14px; }
.zone-plat { font-size: 11px; color: var(--muted); padding: 1px 7px; border-radius: 999px; border: 1px solid var(--border); }
.zone-cur-tag { font-size: 11px; font-weight: 650; color: var(--gold, var(--accent)); padding: 1px 7px; border-radius: 999px; background: rgba(212,163,89,.16); }
.zone-np { font-size: 12px; color: var(--muted); margin-top: 3px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.zone-controls { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; padding-top: 6px; border-top: 1px solid var(--border); }
.zone-mini-btn { font: inherit; font-size: 12px; font-weight: 600; padding: 4px 10px; border-radius: 999px;
  border: 1px solid var(--border); background: var(--surface-raised, transparent); color: var(--ink); cursor: pointer; }
.zone-mini-btn:hover { border-color: var(--accent); color: var(--accent); }
.zone-vol-wrap { display: inline-flex; align-items: center; gap: 6px; flex: 1; min-width: 120px; max-width: 210px; }
.zone-vol-icon { font-size: 12px; opacity: .75; }
.zone-vol-slider { flex: 1; accent-color: var(--accent); height: 4px; cursor: pointer; }
.zone-vol-num { width: 34px; font-size: 11.5px; color: var(--muted); font-variant-numeric: tabular-nums; text-align: right; }
.zone-act-group { display: flex; align-items: center; gap: 6px; margin-left: auto; }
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
`;
    document.head.append(style);
    const wrap = document.querySelector("#btnDevices .device-status-wrap");
    if (wrap && !$("outputBadge")) {
      const badge = document.createElement("span");
      badge.id = "outputBadge";
      badge.className = "output-badge";
      wrap.prepend(badge);
    }
    $("btnDevices").title = "多端播放管理与一键转移（本浏览器 / M7 / 手机）";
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
