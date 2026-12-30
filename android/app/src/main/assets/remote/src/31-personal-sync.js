  // Pair only against the account on the current origin. Home contacts the
  // configured cloud server itself. Never forward a code to a playback device.
  function personalSyncCode(raw) {
    const compact = String(raw || "").replace(/[\s-]/g, "");
    return /^[a-z0-9]{12}$/i.test(compact) ? compact.toUpperCase() : "";
  }

  function openPersonalSync(state) {
    if (state !== personalAccount() || !state.username || !state.homeData?.personalSyncSupported) return;
    state.dialog?.close();
    const dialog = state.dialog = document.createElement("dialog");
    dialog.className = "personal-feedback personal-sync";
    dialog.setAttribute("aria-label", "跨服同步");
    const header = document.createElement("header");
    const title = document.createElement("div");
    const account = homeText("small", state.username + " · " + location.host);
    const close = homeButton("", () => dialog.close(), "icon-btn", "close");
    close.setAttribute("aria-label", "关闭跨服同步");
    title.append(homeText("strong", "跨服同步"), account);
    header.append(title, close);
    const description = homeText("div", "Home 与云端双向同步听歌记录、喜欢的歌曲、偏爱版本和推荐偏好。" +
      (state.soundSupported ? "两端均支持听感分析时，还可共享分析结果，同步听感画像、反馈和电台过渡偏好。" : "") +
      (state.dnaSupported ? "双方均支持音乐 DNA 时，组合反馈、智能探索和自动学习设置也会同步。" : "") +
      "音乐文件留在各自的曲库。");
    description.className = "sync-summary";
    const body = document.createElement("div");
    const notice = homeText("small", "");
    notice.setAttribute("role", "status");
    dialog.append(header, description, body, notice);

    let busy = false;
    let expiry;
    const current = () => state === personalAccount() && state.dialog === dialog && dialog.open;
    const timestamp = seconds => new Date(seconds * 1000).toLocaleString("zh-CN", { hour12: false });

    function message(text = "", failed = false) {
      notice.textContent = text;
      notice.classList.toggle("danger-text", failed);
    }
    function section(label, hint) {
      const box = document.createElement("section");
      box.append(homeText("strong", label));
      if (hint) box.append(homeText("small", hint));
      body.append(box);
      return box;
    }
    function actions(...buttons) {
      const row = document.createElement("div");
      row.className = "sync-actions";
      row.append(...buttons);
      return row;
    }
    function reset() {
      clearTimeout(expiry);
      body.replaceChildren();
      message();
    }

    function paint(info) {
      reset();
      const refresh = homeButton("刷新状态", () => request("status"), "ghost", "refresh");
      if (info.linked) {
        const home = info.role === "home";
        const box = section(home ? "Home 已连接云端" : "云端已连接 Home", info.cloudOrigin);
        box.append(homeText("small", info.lastSync > 0 ? "上次同步 · " + timestamp(info.lastSync) : "等待首次同步"));
        box.append(homeText("small", info.pending > 0
          ? "待匹配 " + info.pending + " 项，曲库更新后会再次尝试。" : "暂无待匹配记录"));
        if (info.error) {
          const warning = homeText("small", info.error);
          warning.className = "danger-text";
          box.append(warning);
        }
        if (!home) box.append(homeText("small", "Home 会自动同步。也可以在 Home 端点「立即同步」。"));
        const unlink = homeButton("解除绑定", () => {
          if (!current() || busy) return;
          reset();
          const prompt = section("确认解除绑定？", "两边已同步的记录都会保留，之后的改动将各自保存。");
          const cancel = homeButton("取消", () => paint(info));
          prompt.append(actions(cancel, homeButton("确认解绑", () => request("unlink"), "subtle danger")));
          cancel.focus();
        }, "ghost danger");
        box.append(actions(unlink, refresh, ...(home ? [homeButton("立即同步", () => request("sync"), "primary")] : [])));
        return;
      }
      const code = personalSyncCode(info.code);
      if (code) {
        const box = section("在 Home 输入下方绑定码", "在自己的 Home 登录同名账号，打开首页「跨服同步」。请勿与他人分享绑定码。");
        const output = document.createElement("output");
        output.textContent = code.match(/.{4}/g).join(" ");
        const copy = homeButton("复制绑定码", async () => {
          if (!current() || !output.isConnected) return;
          try {
            await navigator.clipboard.writeText(code);
            if (current() && output.isConnected) message("绑定码已复制");
          } catch {
            if (current() && output.isConnected) message("请选中上方绑定码手动复制", true);
          }
        }, "primary");
        box.append(output, homeText("small", "仅可使用一次 · " + timestamp(info.expiresAt) + " 失效"), actions(refresh, copy));
        expiry = setTimeout(() => {
          if (!current() || !output.isConnected) return;
          reset();
          message("绑定码已过期，请刷新状态后重新生成。");
          body.append(refresh);
        }, Math.max(0, info.expiresAt * 1000 - Date.now()));
        return;
      }
      if (info.canIssue !== false) {
        section("第一步 · 在云端生成绑定码", "绑定码 10 分钟内有效，仅限绑定自己的 Home。")
          .append(homeButton("生成绑定码", () => request("issue"), "subtle"));
      }
      if (info.canLink !== false) {
        const box = section("第二步 · 在 Home 绑定", "使用同名账号登录 Home，输入云端生成的绑定码。首次同步会合并两边的记录。");
        if (info.cloudOrigin) box.append(homeText("small", "云端 · " + info.cloudOrigin));
        const input = document.createElement("input");
        input.type = "text";
        input.autocomplete = "off";
        input.autocapitalize = "characters";
        input.spellcheck = false;
        input.placeholder = "输入 12 位绑定码";
        input.maxLength = 30;
        input.setAttribute("aria-label", "云端绑定码");
        const link = () => {
          const value = personalSyncCode(input.value);
          if (!value) {
            message("请输入 12 位英文字母或数字", true);
            input.focus();
            return;
          }
          return request("link", value);
        };
        input.onkeydown = event => {
          if (event.key === "Enter" && !event.isComposing) {
            event.preventDefault();
            link();
          }
        };
        box.append(input, homeButton("绑定并同步", link, "primary"));
      }
      if (info.canIssue === false && info.canLink === false) message("此服务器尚未开启跨服同步。");
    }

    async function request(action, code) {
      if (!current() || busy) return;
      busy = true;
      const controls = body.querySelectorAll("button,input");
      for (const control of controls) control.disabled = true;
      message(({ status: "读取中…", issue: "正在生成…", link: "正在绑定…", sync: "正在同步…", unlink: "正在解绑…" })[action]);
      try {
        const info = await fetchJson("/account/personal-sync", {
          method: "POST", credentials: "same-origin", cache: "no-store", redirect: "error",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ action, expectedUsername: state.username, ...(code && { code }) })
        }, 60000);
        if (state !== personalAccount()) return;
        if (info?.username !== state.username.trim().toLowerCase() || typeof info.linked !== "boolean"
            || !(info.linked ? ["home", "cloud"].includes(info.role) : info.role === "unlinked")
            || (action === "issue" && (!personalSyncCode(info.code) || !Number.isSafeInteger(info.expiresAt)))
            || (action === "link" && !(info.linked && info.role === "home"))
            || (action === "unlink" && info.linked)) {
          throw new Error("服务器未确认同步状态，请刷新后重试");
        }
        if (!info.linked) {
          if (current()) {
            paint(info);
            if (action === "unlink") message("已解除绑定");
            if (info.error) message(info.error, true);
          }
          return;
        }
        // A successful exchange can invalidate all four personal views at once.
        state.version++;
        smartPlaylistsCache = [];
        const host = activeView === "home" && $("homeDiscoverBody")?.querySelector(".personal-home");
        let failed = false;
        try {
          if (host) await loadPersonalHome(host, true, true);
          else await readPersonalHome(state);
        } catch { failed = true; }
        if (!current()) return;
        paint(info);
        if (failed) message("已读取同步状态，个人首页需要重新刷新。", true);
        else if (action === "sync" && !info.error) message("已完成本次同步");
      } catch (error) {
        if (!current()) return;
        const unsupported = action === "status" && [404, 405].includes(error.status);
        // The claim may have committed even if the first exchange timed out.
        // Read its result before letting the user resubmit a single-use code.
        if (unsupported || body.querySelector("output") || (action === "link" && error.status !== 400)) reset();
        if (!body.firstChild && !unsupported) body.append(homeButton("刷新状态", () => request("status"), "subtle"));
        message(unsupported ? "请将 Home 和云端都升级到 0.8.6 或更高版本。"
          : error.name === "AbortError" ? "请求超时，请刷新确认当前绑定状态。"
          : error.message || "暂时无法连接，请稍后重试。", true);
      } finally {
        busy = false;
        for (const control of controls) control.disabled = false;
      }
    }

    dialog.onkeydown = event => event.stopPropagation();
    dialog.onclose = () => {
      reset();
      if (state.dialog === dialog) state.dialog = null;
      dialog.remove();
    };
    document.body.append(dialog);
    dialog.showModal();
    request("status");
  }
