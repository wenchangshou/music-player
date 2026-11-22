  // --- Network API ---
  async function fetchJson(path, options = {}, timeout = 22000) {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeout);
    const headers = { ...options.headers };
    if (key && !headers["Authorization"]) {
      headers["Authorization"] = `Bearer ${key}`;
    }
    try {
      const res = await fetch(path, { ...options, headers, signal: controller.signal });
      const json = await res.json().catch(() => ({}));
      if (res.status === 401) {
        const error = new Error(json.error || "配对链接已过期或未授权");
        error.status = 401;
        requireLanPair(error.message);
        throw error;
      }
      if (!res.ok) {
        const error = new Error(json.error || `请求失败 (HTTP ${res.status})`);
        error.status = res.status;
        throw error;
      }
      return json;
    } finally {
      clearTimeout(timer);
    }
  }

  /** 等播放器执行完中转指令并取回结果；服务器每次最多挂起约 5 秒，这里反复等待，最长约 65 秒。 */
  async function cloudReceipt(command, suffix) {
    if (!command) throw new Error("中转服务器未返回指令编号");
    const deadline = Date.now() + 65000;
    const sep = suffix ? "&" : "?";
    while (Date.now() < deadline) {
      const res = await fetchJson(`/api/receipt${suffix}${sep}command=${encodeURIComponent(command)}&wait=1`, {}, 15000);
      if (res && res.result !== undefined) {
        const payload = res.result || {};
        if (payload.error) throw new Error(payload.error);
        return payload;
      }
      if (!res || !res.held) await new Promise(r => setTimeout(r, 400));
    }
    throw new Error("播放器响应超时，请确认它在线");
  }

  async function call(op, fields = {}) {
    const headers = { "Content-Type": "application/json" };
    const suffix = central && device ? "?device=" + encodeURIComponent(device) : "";
    let res;
    if (!central) {
      res = await fetchJson("/api/control", { method: "POST", headers, body: JSON.stringify({ op, ...fields }) });
    } else {
      if (!device) throw new Error("请先选择要遥控的终端");
      // 中转服务器只排队转发：先拿到指令编号，再等播放器回报结果。
      const queued = await fetchJson("/api/control" + suffix, { method: "POST", headers, body: JSON.stringify({ op, ...fields }) });
      res = await cloudReceipt(queued.command, suffix);
    }
    if (res && res.queue && Array.isArray(res.queue)) {
      renderPlayback(res);
    }
    return res;
  }

