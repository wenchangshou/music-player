  // All figures and corrections belong to the authenticated account. No
  // listening history or taste profile is persisted in browser storage.
  const profileDimensions = {
    artists: "歌手", albums: "专辑", genres: "风格", decades: "年代", languages: "语言",
    versions: "版本", composers: "作曲家", conductors: "指挥", performers: "演奏家", orchestras: "乐团"
  };
  const soundTransitions = {
    natural: ["自然过渡", "衔接相近的节奏和音色，保留一些变化。"],
    steady: ["保持感觉", "尽量延续上一首歌的节奏、音色和能量。"],
    rise: ["渐入佳境", "循序渐进，下一首更有活力。"],
    relax: ["渐渐放松", "逐渐降低音乐的能量，越听越舒缓。"]
  };

  // All profile writes, including one-off corrections in the song menu, must
  // invalidate the same account's home even if their dialog has since closed.
  async function requestMusicProfile(state, fields) {
    if (state !== personalAccount() || state.profilePending) return;
    const writing = !!fields.edit;
    const needsDeep = ["scene", "deep", "undoDeep"].includes(fields.edit);
    const needsSound = ["sound", "undoSound", "transition"].includes(fields.edit);
    const needsDna = ["dnaExploration", "dnaAdaptive", "dna", "undoDna"].includes(fields.edit);
    if (needsDeep && !state.deepSupported) throw new Error("此服务器暂不支持该反馈");
    if (needsSound && !state.soundSupported) throw new Error("此服务器暂不支持听感偏好");
    if (needsDna && !state.dnaSupported) throw new Error("此服务器暂不支持音乐 DNA");
    if (writing) state.profilePending = true;
    try {
      const result = await personalRequest(state, "personal-profile", fields);
      if (state !== personalAccount()) return;
      if (!result?.ok || !result.profile?.windows) throw new Error(result?.error || "此服务器暂不支持音乐画像");
      if (needsDeep && !(result.deepSupported === true && result.deep)) throw new Error("服务器未确认反馈");
      if (needsSound && !(result.soundSupported === true && result.sound &&
          (fields.edit !== "transition" || result.sound.transition === fields.mode))) throw new Error("服务器未确认听感偏好");
      if (needsDna && !(result.dnaSupported === true && validDnaProfile(result.dna) &&
          (fields.edit !== "dnaExploration" || result.dna.exploration === fields.mode) &&
          (fields.edit !== "dnaAdaptive" || result.dna.adaptive === fields.enabled))) throw new Error("服务器未确认音乐 DNA 偏好");
      let refreshed = true;
      if (writing) {
        if (state.radio && (fields.edit === "reset" || fields.edit === "clearWeek")) clearRadioLearning(state);
        state.version++;
        smartPlaylistsCache = [];
        const host = activeView === "home" && $("homeDiscoverBody")?.querySelector(".personal-home");
        try {
          if (host) await loadPersonalHome(host, true, true);
          else await readPersonalHome(state);
        } catch { refreshed = false; }
      }
      if (state === personalAccount()) return { result, refreshed };
    } finally {
      if (writing) state.profilePending = false;
    }
  }

  function openMusicProfile(state, initialPage = state.dnaSupported ? "dna" : "taste") {
    if (personalAccount() !== state || !state.learning || state.profilePending) return;
    state.dialog?.close();
    const dialog = state.dialog = document.createElement("dialog");
    dialog.className = "personal-feedback music-profile";
    dialog.setAttribute("aria-label", "我的音乐画像");
    const header = document.createElement("header");
    const close = homeButton("", () => dialog.close(), "icon-btn", "close");
    close.setAttribute("aria-label", "关闭音乐画像");
    header.append(homeText("strong", "我的音乐画像"), close);
    const nav = document.createElement("nav");
    nav.className = "profile-nav";
    nav.setAttribute("aria-label", "音乐画像栏目");
    const body = document.createElement("section");
    body.className = "profile-body";
    const note = homeText("small", "");
    note.setAttribute("role", "status");
    const retry = homeButton("重新加载", () => load(), "ghost", "refresh");
    retry.hidden = true;
    const status = document.createElement("div");
    status.className = "profile-status";
    status.append(note, retry);
    dialog.append(header, nav, body, status);

    let profile, deep, sound, dna, revision, busy = false, page = initialPage, range = "quarter", dimension = "artists", confirmEdit = "";
    const dnaView = { tab: "groups", open: new Set() };
    const current = () => state === personalAccount() && state.dialog === dialog && dialog.open;
    const list = value => Array.isArray(value) ? value : [];
    const number = value => Number.isSafeInteger(value) && value >= 0 ? value : 0;
    const tabs = {};
    for (const [id, label] of [["dna", "音乐 DNA"], ["taste", "听歌口味"], ["sound", "听感画像"], ["scene", "场景偏好"],
        ["feedback", "推荐反馈"], ["manage", "学习管理"]]) {
      tabs[id] = homeButton(label, () => {
        page = id;
        confirmEdit = "";
        render();
        body.scrollTop = 0;
      });
      tabs[id].dataset.page = id;
      tabs[id].hidden = (id === "scene" && !state.deepSupported) || (id === "sound" && !state.soundSupported) ||
        (id === "dna" && !state.dnaSupported);
      if (id !== "dna" || state.dnaSupported) nav.append(tabs[id]);
    }

    function heading(title, extra) {
      const line = document.createElement("div");
      line.className = "profile-heading";
      line.append(homeText("strong", title));
      if (extra) line.append(extra);
      body.append(line);
    }

    function metric(host, value, label, detail) {
      const box = document.createElement("div");
      box.append(homeText("small", label), homeText("strong", value));
      if (detail) box.append(homeText("small", detail));
      host.append(box);
    }

    function distribution(entries, key) {
      const most = Math.max(1, ...entries.map(item => number(item.count)));
      for (const item of entries) {
        if (!item.name || !number(item.count)) continue;
        const row = document.createElement("div");
        row.className = "profile-bar";
        row.style.setProperty("--score", Math.round(100 * item.count / most) + "%");
        row.append(homeText("span", item.name), homeText("small", number(item.count) + " 次"));
        if (key) {
          const muted = list(profile.muted).some(m => m.dimension === key && m.name === item.name);
          const btn = homeButton(muted ? "恢复" : "忽略", () => load({
            edit: muted ? "unmute" : "mute", dimension: key, name: item.name
          }), "ghost profile-edit");
          btn.setAttribute("aria-label", (muted ? "恢复" : "忽略") + profileDimensions[key] + "偏好 " + item.name);
          row.append(btn);
        }
        body.append(row);
      }
    }

    function taste() {
      const periods = document.createElement("div");
      periods.className = "profile-periods";
      for (const [key, label] of [["week", "近 7 天"], ["quarter", "近 90 天"], ["lifetime", "长期"]]) {
        const button = homeButton(label, () => { range = key; render(); });
        button.setAttribute("aria-pressed", String(range === key));
        periods.append(button);
      }
      body.append(periods);
      const selected = profile.windows[range] || {};
      const dimensions = Object.keys(profileDimensions).filter(k => list(selected[k]).length);
      const summary = document.createElement("div");
      summary.className = "profile-summary";
      metric(summary, number(selected.plays), "有效播放");
      metric(summary, number(selected.days) + " 天", "收听天数");
      if (profile.period) metric(summary, profile.period, "当前时段");
      body.append(summary);
      if (dimensions.length) {
        if (!dimensions.includes(dimension)) dimension = dimensions[0];
        const select = document.createElement("select");
        select.setAttribute("aria-label", "选择偏好维度");
        for (const key of dimensions) {
          const option = homeText("option", profileDimensions[key]);
          option.value = key;
          select.append(option);
        }
        select.value = dimension;
        select.onchange = () => { dimension = select.value; render(); };
        heading("常听偏好", select);
        distribution(selected[dimension], dimension);
        body.append(homeText("small", "忽略后，该偏好不再帮助挑歌。可在「学习管理」里恢复。"));
      } else {
        body.append(homeText("small", "这个时段还没有足够的收听记录。试试其他时间范围，或主动播放几首喜欢的歌。"));
      }
      if (list(profile.hours).some(item => number(item.count))) {
        heading("长期常听时段");
        distribution(profile.hours);
      }
    }

    function corrections(items, prefix, edit, empty = "暂无可撤销的反馈。点歌曲旁的 ⋯ 可以调整推荐。") {
      const edits = list(items).filter(item => item?.label && typeof item.key === "string" &&
        item.key.startsWith(prefix) && number(item.version));
      if (!edits.length) body.append(homeText("small", empty));
      for (const { key, version, label } of edits) {
        const row = document.createElement("div");
        row.className = "profile-heading profile-correction";
        const undo = homeButton("撤销", () => load({ edit, key, version }), "ghost profile-edit");
        undo.setAttribute("aria-label", "撤销 " + label);
        row.append(homeText("span", label), undo);
        body.append(row);
      }
    }

    function soundPreferences() {
      const analyzed = number(sound.analyzed), total = number(sound.total);
      heading("曲库听感分析", homeText("small", "已分析 " + analyzed + " / " + total + " 首"));
      if (webPlayerMode && typeof webAuthIsAdmin !== "undefined" && webAuthIsAdmin) {
        const admin = homeText("a", "管理听感分析 ↗");
        admin.className = "profile-analysis";
        admin.href = "/admin/sound";
        admin.target = "_blank";
        admin.rel = "noopener";
        body.append(admin);
      }
      const profiles = list(sound.profiles).filter(item => item?.label && list(item.tags).length);
      if (!profiles.length) body.append(homeText("small", analyzed
        ? "多听几首喜欢的歌，或在歌曲旁点 ⋯ 反馈听感，这里会逐渐显示你偏爱的节奏和音色。"
        : "暂时没有可用的分析结果。分析完成后，可以按节奏、音色和动态找相似歌曲。"));
      for (const item of profiles) {
        const row = document.createElement("div");
        row.className = "profile-sound";
        row.append(homeText("strong", item.label), homeText("small", number(item.days) ? item.days + " 天" : ""));
        const tags = item.tags.filter(tag => !item.label.endsWith(" · " + tag));
        const description = soundDescription({ bpm: item.bpm, tags });
        if (description) row.append(homeText("span", description));
        body.append(row);
      }
      heading("电台过渡");
      const choices = document.createElement("div");
      choices.className = "profile-periods sound-transitions";
      for (const [mode, [label, detail]] of Object.entries(soundTransitions)) {
        const button = homeButton(label, () => {
          if (mode !== sound.transition) return load({ edit: "transition", mode });
        });
        button.dataset.transition = mode;
        button.setAttribute("aria-description", detail);
        button.setAttribute("aria-pressed", String(mode === sound.transition));
        choices.append(button);
      }
      body.append(choices, homeText("small", soundTransitions[sound.transition][1] + "下次选歌生效，当前队列保持不变。"));
      heading("听感反馈");
      corrections(sound.feedback, "sound:", "undoSound");
    }

    function scenePreferences() {
      const scene = deep.scene;
      const toggle = homeButton(scene.enabled ? "已开启" : "已关闭",
        () => load({ edit: "scene", enabled: !scene.enabled }), "ghost profile-edit profile-switch");
      toggle.setAttribute("role", "switch");
      toggle.setAttribute("aria-label", "按场景推荐");
      toggle.setAttribute("aria-checked", String(scene.enabled));
      heading("按场景推荐", toggle);
      body.append(homeText("small", "根据工作日、周末和当地时段调整选曲。关闭后保留学习记录，普通推荐仍会更新。"));
      const box = document.createElement("div");
      box.className = "profile-scene";
      box.append(homeText("strong", scene.label || "当前时段"));
      box.append(homeText("span", scene.enabled ? scene.hint || "继续主动播放喜欢的歌，让推荐了解这个时段的口味。" : "场景推荐已关闭"));
      if (number(scene.days)) box.append(homeText("small", "这个时段共主动听歌 " + scene.days + " 天"));
      body.append(box);
      heading("常连听的歌曲");
      const links = list(deep.links).filter(item => item?.from && item.to && number(item.days));
      body.append(homeText("small", links.length
        ? "你在不同日子里主动接着听过这些歌。电台自动连播不会建立关联。"
        : "在不同日子主动接着播放同一组歌曲后，这里会显示它们之间的关联。"));
      for (const link of links) {
        const row = document.createElement("div");
        row.className = "profile-link";
        row.append(homeText("span", link.from), homeText("span", "→"), homeText("span", link.to), homeText("small", link.days + " 天"));
        body.append(row);
      }
    }

    function trends({ current, previous }) {
      heading("推荐效果变化");
      const table = document.createElement("table");
      table.className = "profile-trends";
      table.setAttribute("aria-label", "近 30 天和此前 30 天的推荐效果");
      const head = document.createElement("tr");
      for (const label of ["指标", "近 30 天", "此前 30 天"]) head.append(homeText("th", label));
      table.append(head);
      for (const [label, key, total] of [
        ["有效收听", "accepted", "total"], ["快速跳过", "skipped", "total"],
        ["7 天内主动重听", "replayed", "eligible"], ["新发现后点红心", "liked", "fresh"]
      ]) {
        const row = document.createElement("tr");
        const name = homeText("th", label);
        name.setAttribute("scope", "row");
        row.append(name);
        for (const period of [current, previous]) {
          const cell = document.createElement("td");
          const count = number(period[key]), base = number(period[total]);
          if (base) {
            const rate = Math.min(100, Math.round(100 * count / base));
            cell.append(homeText("strong", rate + "%"), homeText("small", count + " / " + base + " 首"));
            cell.style.setProperty("--rate", rate + "%");
          } else cell.append(homeText("small", "待观察"));
          row.append(cell);
        }
        table.append(row);
      }
      body.append(table, homeText("small", "重听率只看已满 7 天的推荐。新发现红心率统计首次推荐播放后 30 天内新增红心的占比。"));
    }

    function feedback() {
      if (deep?.trends?.current && deep.trends.previous) trends(deep.trends);
      const s = profile.stats || {};
      const stats = document.createElement("div");
      stats.className = "profile-summary profile-results";
      const rate = (value, total) => total ? Math.min(100, number(value)) + "%" : "—";
      heading("近 90 天的推荐");
      metric(stats, number(s.seen) + " 首", "在屏幕上看到");
      metric(stats, number(s.recommended) + " 首", "播放过");
      metric(stats, rate(s.likeRate, s.recommended), deep ? "推荐后新增红心" : "点过红心", s.recommended ? number(s.liked) + " 首" : "还没有播放");
      metric(stats, rate(s.replayRate, s.eligible), "7 天内主动重听",
        s.eligible ? number(s.replayed) + " / " + number(s.eligible) + " 首" : "待观察满 7 天");
      body.append(stats, homeText("small", "播放过的推荐包含主动跳过的歌曲。重听率只统计首次推荐播放后已满 7 天的歌曲。"));
      const discoveries = list(profile.discoveries).filter(t => personalTrackId(t));
      heading("推荐中遇见的好歌");
      if (!discoveries.length) body.append(homeText("small", "从推荐里遇到心动的歌，点亮红心或主动再听一次。"));
      for (const [index, track] of discoveries.entries()) {
        const btn = homeButton("", () => {
          if (!current()) return;
          dialog.close();
          playTracks(discoveries, false, index);
        }, "ghost profile-song", "play");
        const title = homeText("span", track.title || "未命名曲目");
        if (track.artist) title.append(homeText("small", track.artist));
        btn.append(title);
        body.append(btn);
      }
    }

    function manage() {
      const until = learningPauseText(state.tuning);
      const tuning = homeButton("调整推荐", () => openPersonalTuning(state), "ghost profile-edit");
      heading(until ? "已暂停学习" : "学习已开启", tuning);
      body.append(homeText("small", until ? "暂停期间保留历史，" + until + " 恢复学习。" :
        "在「调整推荐」中可以暂停学习、调整随心听比例，或让系统根据你的反馈微调。"));
      if (deep) {
        heading("歌曲反馈");
        corrections(deep.feedback, "deep:", "undoDeep");
      }
      const muted = list(profile.muted).filter(m => Object.hasOwn(profileDimensions, m.dimension));
      heading("忽略的偏好");
      if (!muted.length) body.append(homeText("small", "没有忽略的偏好。可在「听歌口味」里选择忽略。"));
      for (const m of muted) {
        const row = document.createElement("div");
        row.className = "profile-heading";
        const restore = homeButton("恢复", () => load({ edit: "unmute", dimension: m.dimension, name: m.name }), "ghost profile-edit");
        restore.setAttribute("aria-label", "恢复" + profileDimensions[m.dimension] + "偏好 " + m.name);
        row.append(homeText("span", profileDimensions[m.dimension] + " · " + m.name), restore);
        body.append(row);
      }
      heading("清除学习记录");
      body.append(homeText("small", "听歌历史和红心会保留。操作会同步到已绑定的 Home 和云端账号，无法撤销。"));
      const options = { clearWeek: "清除近 7 天学习", reset: "重置音乐画像" };
      const buttons = document.createElement("div");
      buttons.className = "profile-actions";
      if (confirmEdit) {
        body.append(homeText("strong", "确认" + options[confirmEdit] + "？"));
        body.append(homeText("small", confirmEdit === "reset"
          ? "画像将重新学习，已忽略的偏好也会恢复。" + (deep ? "歌曲反馈将清除，场景开关保持不变。" : "") + "手动设置的比例保持不变。"
          : "仅忽略过去 7 天的学习记录，保留已忽略的偏好。"));
        buttons.append(homeButton("取消", () => { confirmEdit = ""; render(); }),
          homeButton("确认" + options[confirmEdit], () => load({ edit: confirmEdit }), "ghost danger-text"));
      } else for (const [edit, label] of Object.entries(options)) {
        buttons.append(homeButton(label, () => { confirmEdit = edit; render(); }, "ghost"));
      }
      body.append(buttons);
    }

    function render() {
      for (const [id, tab] of Object.entries(tabs)) tab.setAttribute("aria-pressed", String(page === id));
      if (!profile) return;
      const top = body.scrollTop;
      body.replaceChildren();
      if (page === "dna") renderDnaProfile({
        state, dna, view: dnaView, body, dialog, note, current, lock, load, render, list, number, heading, corrections
      });
      else if (page === "taste") taste();
      else if (page === "sound") soundPreferences();
      else if (page === "scene") scenePreferences();
      else if (page === "feedback") feedback();
      else manage();
      body.scrollTop = top;
    }

    function lock(disabled) {
      busy = disabled;
      body.setAttribute("aria-busy", String(disabled));
      for (const el of body.querySelectorAll("button,select")) el.disabled = disabled;
      for (const tab of Object.values(tabs)) tab.disabled = disabled || !profile;
    }

    async function load(fields = {}) {
      if (busy || !current()) return;
      const writing = !!fields.edit;
      retry.hidden = true;
      note.textContent = writing ? "正在保存…" : "正在更新画像…";
      lock(true);
      try {
        const response = await requestMusicProfile(state, fields);
        if (!response || !current()) return;
        const { result, refreshed } = response;
        if (result.tuning) syncPersonalTuning(state, result.tuning);
        revision = state.revision;
        profile = result.profile;
        deep = state.deepSupported && result.deepSupported === true ? result.deep : null;
        sound = state.soundSupported && result.soundSupported === true ? result.sound : null;
        dna = state.dnaSupported && result.dnaSupported === true && validDnaProfile(result.dna) ? result.dna : null;
        tabs.dna.hidden = !dna;
        dialog.classList.toggle("with-dna", !!dna);
        if (page === "dna" && !dna) page = "taste";
        tabs.sound.hidden = !sound || !Object.hasOwn(soundTransitions, sound.transition);
        if (page === "sound" && tabs.sound.hidden) page = "taste";
        tabs.scene.hidden = typeof deep?.scene?.enabled !== "boolean";
        if (page === "scene" && tabs.scene.hidden) page = "taste";
        confirmEdit = "";
        render();
        note.textContent = !refreshed ? "画像已保存，请刷新页面获取新推荐"
          : fields.edit === "dna" ? "已保存，可在「效果与反馈」撤销"
          : fields.edit === "transition" ? "电台过渡偏好已保存" : writing ? "已保存，推荐已更新" : "";
      } catch (error) {
        if (!current()) return;
        retry.hidden = false;
        note.textContent = error.status === 409 ? "其他设备已调整反馈，请重新加载后确认" : error.message || "画像加载失败，请重试";
      } finally {
        if (current()) lock(false);
      }
    }
    const panel = state.profileDialog = {
      close: () => dialog.close(),
      refresh(next) { if (!busy && next && next !== revision && !confirmEdit) load(); }
    };
    dialog.onclose = () => {
      if (state.dialog === dialog) state.dialog = null;
      if (state.profileDialog === panel) state.profileDialog = null;
      dialog.remove();
    };
    dialog.onkeydown = event => event.stopPropagation();
    document.body.append(dialog);
    dialog.showModal();
    return load();
  }
