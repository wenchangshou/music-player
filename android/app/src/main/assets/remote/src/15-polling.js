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
    if (!pollActive) pollState();
  }

  async function pollState() {
    if (pollActive) return;
    if ((central && (!key || !device)) || (webPlayerMode && !key && !webAuthOk)) {
      schedulePoll(1800);
      return;
    }
    pollActive = true;
    try {
      const params = ["slim=1"];
      if (central && device) params.push("device=" + encodeURIComponent(device));
      const query = "?" + params.join("&");
      const res = await fetchJson("/api/state" + query, {}, 10000);
      pollFailures = 0;
      renderPlayback(res);
      resolveInitialStateWaiters();
      $("pairPanel").hidden = true;
    } catch (err) {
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
        if (!ready || pollFailures >= 3) {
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
      pollActive = false;
      const delay = document.hidden
        ? 5000
        : pollFailures === 0
          ? 1800
          : pollFailures === 1
            ? 900
            : pollFailures === 2
              ? 1400
              : Math.min(6000, Math.round(1800 * Math.pow(1.4, pollFailures - 2)));
      schedulePoll(delay);
    }
  }

  document.addEventListener("visibilitychange", () => {
    if (!document.hidden && (ready || (central && key && device) || (!central && key))) {
      pollNow();
    }
  });
  window.addEventListener("online", () => {
    if ((central && key && device) || (!central && key)) {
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

