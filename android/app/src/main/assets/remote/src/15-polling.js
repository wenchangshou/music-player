  // --- Polling & Connection Loop ---
  let pollTimer = null;
  let pollFailures = 0;
  let initialStateWaiters = [];

  function resolveInitialStateWaiters() {
    if (!initialStateWaiters.length) return;
    const list = initialStateWaiters;
    initialStateWaiters = [];
    for (const fn of list) fn();
  }

  function waitInitialState(timeoutMs = 2000) {
    if (lastState) return Promise.resolve();
    return new Promise(resolve => {
      let done = false;
      const finish = () => {
        if (done) return;
        done = true;
        resolve();
      };
      initialStateWaiters.push(finish);
      setTimeout(finish, timeoutMs);
    });
  }

  function schedulePoll(delay) {
    if (pollTimer) clearTimeout(pollTimer);
    pollTimer = setTimeout(() => {
      pollTimer = null;
      pollState();
    }, delay);
  }

  function pollNow() {
    if (pollTimer) {
      clearTimeout(pollTimer);
      pollTimer = null;
    }
    pollState();
  }

  async function pollState() {
    if (pollActive && pollActive.key === key && pollActive.device === device) return;
    if ((central && !device) || ((central || webPlayerMode) && !key && !webAuthOk)) {
      schedulePoll(1800);
      return;
    }
    // Switching targets must neither wait for a previous request nor let it
    // replace a newer control reply, reconnect prompt or playback snapshot.
    const request = { key, device };
    pollActive = request;
    const isCurrent = () => pollActive === request && request.key === key && request.device === device;
    const previousState = lastState;
    const receiver = webPlayerMode && !central;
    const desktop = receiver && window.listeningRoomDesktop?.isDesktop;
    try {
      const params = ["slim=1"];
      if (central && device) params.push("device=" + encodeURIComponent(device));
      const query = "?" + params.join("&");
      // Only a local player can receive commands. Controller tabs, including
      // those embedded in the desktop app, must never advertise a second output.
      const headers = {};
      if (receiver) {
        headers["X-Player-Platform"] = desktop ? "desktop" : "web";
        if (window.listeningRoomUSB?.hardwareVolume || window.listeningRoomUSB?.fixedVolume) headers["X-Player-Volume"] = "local";
        const playing = webPlaybackReceipt();
        if (playing !== null) headers["X-Player-Playing"] = playing;
      }
      const res = await fetchJson("/api/state" + query, { headers }, 10000);
      if (!isCurrent()) return;
      if (receiver && res.transferWarning) toast(res.transferWarning, "i-devices");
      if (previousState !== lastState) return;
      pollFailures = 0;
      renderPlayback(res);
      resolveInitialStateWaiters();
      $("pairPanel").hidden = true;
    } catch (err) {
      if (!isCurrent() || previousState !== lastState) return;
      if (central && err.status === 404) {
        // 终端已被移除（在账号里退出了）：重新选择。
        pollFailures = 0;
        cloudSaveDevice("");
        device = "";
        cloudLock(true);
        $("status").textContent = "所选终端已不在账号中，请重新选择";
        openCloudDevices();
      } else if (err.status === 401) {
        pollFailures = 0;
        requireLanPair((central || webPlayerMode) ? "登录已失效，请重新登录" : "配对已失效，请重新输入配对码");
      } else {
        pollFailures++;
        // 已连接状态下忽略偶发 1~2 次瞬时抖动，避免状态栏频繁闪烁「正在重连…」。
        if (!ready || pollFailures >= 3 || (central && err.status === 409)) {
          if (central) {
            ready = false;
            window.__notifyDesktopBridge?.();
            syncPlaybackAvailability();
          }
          const mirrorCount = central && typeof cloudDeviceMirror !== "undefined" && cloudDeviceMirror?.tracks > 0
            ? cloudDeviceMirror.tracks : 0;
          $("status").textContent = central && err.status === 409 && cloudDeviceName
            ? (mirrorCount > 0
              ? `「${cloudDeviceName}」离线 · 可浏览云端曲库（${mirrorCount} 首）`
              : `「${cloudDeviceName}」暂时离线，等待重连…`)
            : "正在重连…";
          $("status").classList.remove("ok");
        }
      }
    } finally {
      if (pollActive === request) {
        pollActive = false;
        // A minimized desktop player is still a receiver. Keep it responsive
        // to the phone's transport controls while it sits in the tray.
        const normalDelay = document.hidden && !desktop ? (receiver ? 2500 : 5000) : (receiver ? 1200 : 1800);
        const delay = pollFailures === 0 ? normalDelay
          : pollFailures === 1 ? 900
          : pollFailures === 2 ? 1400
          : Math.min(6000, Math.round(1800 * Math.pow(1.4, pollFailures - 2)));
        schedulePoll(delay);
      }
    }
  }

  document.addEventListener("visibilitychange", () => {
    if (!document.hidden && (ready || (central && device) || (!central && key))) {
      pollNow();
    }
  });
  window.addEventListener("online", () => {
    if ((central && device) || (!central && (key || (webPlayerMode && webAuthOk)))) {
      pollNow();
    }
  });

  function escapeHtml(str) {
    if (!str) return "";
    return String(str)
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#039;");
  }

