  const dnaExplorationModes = {
    manual: ["原比例", "关闭智能探索，沿用「调整推荐」中的比例。"],
    auto: ["智能", "跟随你的收听和跳过记录，自动调整探索强度。"],
    steady: ["保守", "优先选择贴近你常听风格的歌曲。"],
    curious: ["探索", "多尝试不同歌手和相近风格的新歌。"]
  };

  function validDnaProfile(dna) {
    return dna && typeof dna.adaptive === "boolean" && Object.hasOwn(dnaExplorationModes, dna.exploration);
  }

  // A combination is an account preference. Its members are resolved anew on
  // this server, since an identical ID on the other server can be a different song.
  function renderDnaProfile({ state, dna, view, body, dialog, note, current, lock, load, render,
      list, number, heading, corrections }) {
    const nav = document.createElement("nav");
    nav.className = "profile-periods profile-dna";
    nav.setAttribute("aria-label", "音乐 DNA 栏目");
    for (const [id, label] of [["groups", "常听组合"], ["weights", "推荐权重"], ["effects", "效果与反馈"]]) {
      const button = homeButton(label, () => {
        if (!current()) return;
        view.tab = id;
        render();
        body.scrollTop = 0;
      });
      button.dataset.dnaTab = id;
      button.setAttribute("aria-pressed", String(view.tab === id));
      nav.append(button);
    }
    body.append(nav);

    async function playGroup(dnaKey) {
      if (!current() || !state.dnaSupported || view.fetching) return;
      view.fetching = true;
      lock(true);
      note.textContent = "正在从当前曲库选歌…";
      try {
        const result = await personalRequest(state, "personal-home", { section: "dnaGroup", dnaKey, offset: 0, limit: 30 });
        if (!current()) return;
        if (!result?.ok || !result.dnaSupported || !Array.isArray(result.tracks)) {
          throw new Error(result?.error || "此服务器暂不支持播放偏好组合");
        }
        const tracks = result.tracks.filter(track => personalTrackId(track));
        if (!tracks.length) {
          note.textContent = "当前曲库暂无匹配歌曲，请试试其他组合。";
          return;
        }
        dialog.close();
        return playTracks(tracks, false, 0, "", "auto", tracks[0].recSection);
      } catch (error) {
        if (current()) note.textContent = error.message || "组合加载失败，请稍后再试";
      } finally {
        view.fetching = false;
        if (current()) lock(false);
      }
    }

    function groupCard(group) {
      const box = document.createElement("article");
      box.className = "dna-group";
      const title = document.createElement("div");
      title.className = "dna-title";
      title.append(homeText("strong", group.label));
      const feedback = group.signal === "more" ? "多推荐" : group.signal === "less" ? "少推荐" : "";
      const info = [feedback, number(group.days) && group.days + " 天"].filter(Boolean).join(" · ");
      if (info) title.append(homeText("small", info));
      const actions = document.createElement("div");
      actions.className = "dna-actions";
      const play = homeButton("播放组合", () => playGroup(group.key), "ghost dna-play", "play");
      actions.append(play);
      if (radioOwner(state, state.radio)) {
        const radio = homeButton("开电台", () => {
          if (!current() || !state.dnaSupported || !radioOwner(state, state.radio)) return;
          if (state.radio.job) {
            note.textContent = "电台正在选歌，请稍后再试。";
            return;
          }
          dialog.close();
          return startSeededRadio(state, { dnaKey: group.key });
        }, "ghost dna-radio", "radio");
        radio.title = state.radio.run ? "保留当前歌曲和手动队列，按这个组合继续选歌" : "围绕这个组合连续选歌";
        actions.append(radio);
      }
      const details = document.createElement("div");
      details.className = "dna-details";
      details.hidden = !view.open.has(group.key);
      const toggle = homeButton("", () => {
        details.hidden = !details.hidden;
        if (details.hidden) view.open.delete(group.key);
        else view.open.add(group.key);
        caption();
      }, "ghost dna-basis");
      function caption() {
        toggle.textContent = details.hidden ? "依据与调整" : "收起";
        toggle.setAttribute("aria-expanded", String(!details.hidden));
      }
      caption();
      actions.append(toggle);
      const votes = document.createElement("div");
      votes.className = "dna-votes";
      for (const [signal, label] of [["more", "多推荐"], ["less", "少推荐"], ["mute", "忽略组合"]]) {
        const button = homeButton(label, () => {
          if (group.signal !== signal) return load({ edit: "dna", dnaKey: group.key, signal });
        });
        button.dataset.dnaSignal = signal;
        button.setAttribute("aria-pressed", String(group.signal === signal));
        votes.append(button);
      }
      details.append(homeText("span", group.reason || "根据你的主动收听记录和偏好推荐。"), votes);
      const correction = list(dna.feedback).find(item => item?.key === "dna:group:" + group.key && number(item.version));
      if (correction) {
        const undo = homeButton("撤销", () => load({ edit: "undoDna", key: correction.key, version: correction.version }));
        undo.setAttribute("aria-label", "撤销 " + correction.label);
        votes.append(undo);
      }
      box.append(title, actions, details);
      body.append(box);
    }

    function interests(entries, label) {
      const box = document.createElement("div");
      box.append(homeText("strong", label));
      const items = list(entries).filter(item => item?.label);
      if (!items.length) box.append(homeText("small", "还在积累记录"));
      for (const item of view.allInterests ? items : items.slice(0, 2)) {
        const row = document.createElement("div");
        row.append(homeText("span", item.label));
        if (number(item.days)) row.append(homeText("small", item.days + " 天"));
        box.append(row);
      }
      return box;
    }

    function weights() {
      const toggle = homeButton(dna.adaptive ? "已开启" : "已关闭",
        () => load({ edit: "dnaAdaptive", enabled: !dna.adaptive }), "ghost profile-edit profile-switch");
      toggle.setAttribute("role", "switch");
      toggle.setAttribute("aria-label", "自动学习推荐权重");
      toggle.setAttribute("aria-checked", String(dna.adaptive));
      heading("自动学习推荐权重", toggle);
      if (dna.status) body.append(homeText("small", dna.status));
      for (const item of list(dna.weights)) {
        if (!item?.label) continue;
        const row = document.createElement("div");
        row.className = "dna-weight";
        const pct = Math.min(100, number(item.percent));
        row.style.setProperty("--weight", pct + "%");
        row.append(homeText("span", item.label), homeText("strong", pct + "%"),
          homeText("small", "初始 " + number(item.base) + "% · " + number(item.samples) + " 条记录"));
        body.append(row);
      }
      const share = state.effectiveMix?.explore;
      heading("智能探索", Number.isInteger(share) ? homeText("small", "当前新发现 " + share + "%") : null);
      const modes = document.createElement("div");
      modes.className = "profile-periods dna-exploration";
      for (const [mode, [label]] of Object.entries(dnaExplorationModes)) {
        const button = homeButton(label, () => {
          if (mode !== dna.exploration) return load({ edit: "dnaExploration", mode });
        });
        button.dataset.exploration = mode;
        button.setAttribute("aria-pressed", String(mode === dna.exploration));
        modes.append(button);
      }
      body.append(modes, homeText("small", dnaExplorationModes[dna.exploration][1] +
        (share === 0 || share === 100 ? "新发现比例已固定，可在「调整推荐」中修改。" : "")));
    }

    function effects() {
      const m = dna.metrics || {};
      heading("近 30 天的推荐效果");
      const summary = document.createElement("div");
      summary.className = "profile-summary profile-results";
      for (const [label, key, total, unit] of [
        ["开场快速跳过", "quickSkips", "starts", "首"], ["连续听满 5 首", "fivePlays", "sessions", "场"],
        ["新发现后点红心", "newLikes", "discoveries", "首"], ["7 天内主动重听", "replays", "eligible", "首"]
      ]) {
        const count = number(m[key]), base = number(m[total]);
        const rate = base ? Math.min(100, Math.round(100 * count / base)) + "%" : "—";
        const cell = document.createElement("div");
        cell.append(homeText("small", label), homeText("strong", rate),
          homeText("small", base ? count + " / " + base + " " + unit : "待观察"));
        summary.append(cell);
      }
      body.append(summary, homeText("small", "间隔超过 30 分钟算新的一场。主动重听只统计已满 7 天的推荐。"));
      heading("组合反馈");
      corrections(dna.feedback, "dna:group:", "undoDna", "还没有调整过组合。可在「常听组合」里查看依据并反馈。");
    }

    if (view.tab === "weights") return weights();
    if (view.tab === "effects") return effects();
    const columns = document.createElement("div");
    columns.className = "dna-interests";
    columns.append(interests(dna.longTerm, "长期偏爱"), interests(dna.recent, "近 30 天兴趣"));
    body.append(columns);
    if (Math.max(list(dna.longTerm).length, list(dna.recent).length) > 2) {
      const expand = homeButton(view.allInterests ? "收起" : "查看全部兴趣", () => {
        view.allInterests = !view.allInterests;
        render();
      }, "ghost profile-edit");
      expand.setAttribute("aria-expanded", String(!!view.allInterests));
      columns.append(expand);
    }
    heading("偏好组合", homeText("small", "已分析 " + number(dna.analyzed) + " / " + number(dna.total) + " 首"));
    const groups = list(dna.groups).filter(item => item?.label && typeof item.key === "string" && item.key);
    if (!groups.length) body.append(homeText("small", "在不同日子里主动听几首喜欢的歌，积累足够记录后，这里会出现常听的组合。"));
    for (const group of groups) groupCard(group);
  }
