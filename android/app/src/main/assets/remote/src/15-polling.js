  // --- Polling & Connection Loop ---
  async function pollState() {
    if (pollActive) return;
    if (central && (!key || !device)) {
      setTimeout(pollState, 1800);
      return;
    }
    pollActive = true;
    try {
      const suffix = central && device ? "?device=" + encodeURIComponent(device) : "";
      const res = await fetchJson("/api/state" + suffix, {}, 8000);
      renderPlayback(res);
      $("pairPanel").hidden = true;
    } catch (err) {
      if (central && err.status === 404) {
        // 终端已被移除（在账号里退出了）：重新选择。
        cloudSaveDevice("");
        device = "";
        cloudLock(true);
        $("status").textContent = "所选终端已不在账号中，请重新选择";
        openCloudDevices();
      } else if (err.status === 401) {
        requireLanPair(central ? "登录已失效，请重新登录" : "配对已失效，请重新输入配对码");
      } else {
        $("status").textContent = "正在重连…";
        $("status").classList.remove("ok");
      }
    } finally {
      pollActive = false;
      setTimeout(pollState, 1800);
    }
  }

  function escapeHtml(str) {
    if (!str) return "";
    return String(str)
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#039;");
  }

