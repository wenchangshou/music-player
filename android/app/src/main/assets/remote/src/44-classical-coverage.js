  // Compare explicit movement numbers, never track positions. A finale can be
  // split across several tracks, and a single track can contain several parts.
  function classicalCoverage(perf, work) {
    const expected = work?.movements;
    if (!expected) return null;
    if (perf.rehearsal) return { status: "rehearsal", label: "排练" };
    const tracks = perf.tracks || [];
    const unknown = { status: "unknown", label: tracks.length + " 轨 · 分轨待核" };
    const ids = recordingTrackIds(tracks);
    if (!ids || new Set(ids).size !== tracks.length || tracks.length > expected) return unknown;
    const numbers = [];
    for (const t of tracks) {
      const { number } = describeClassicalMovement(t);
      if (!number || number > expected || number <= (numbers[numbers.length - 1] || 0)) return unknown;
      numbers.push(number);
    }
    const missing = Array.from({ length: expected }, (_, i) => i + 1).filter(n => !numbers.includes(n));
    if (!missing.length) return { status: "complete", numbers, label: expected + " 个乐章齐全" };
    const detail = numbers.length < missing.length ? "收录第 " + numbers.join("、") : "未见第 " + missing.join("、");
    return { status: "partial", numbers, missing, label: detail + " 乐章" };
  }

  function recordingAction(perf) {
    if (perf.rehearsal) return "播放排练";
    switch (perf.coverage?.status) {
      case "partial": return "播放选段";
      case "complete": return "播放全曲";
      default: return "播放录音";
    }
  }

  function coverageLine(work, perfs) {
    const full = perfs.filter(p => p.coverage?.status === "complete");
    const durations = full.map(p => Number(p.duration)).filter(d => d > 0);
    const parts = [perfs.length + " 版"];
    if (full.length) {
      let text = full.length + " 版乐章齐全";
      if (durations.length === full.length) {
        const min = Math.min(...durations), max = Math.max(...durations);
        text += "（" + classicalDuration(min) + (max === min ? "" : " – " + classicalDuration(max)) + "）";
      }
      parts.push(text);
    }
    for (const [state, caption] of [["partial", " 版选段"], ["unknown", " 版分轨待核"], ["rehearsal", " 版排练"]]) {
      const count = perfs.filter(p => p.coverage?.status === state).length;
      if (count) parts.push(count + caption);
    }
    const bar = guideEl("div", "coverage-line");
    const link = guideEl("a", "guide-link", "全曲 " + work.movements + " 个乐章 ↗");
    link.href = work.movementSource;
    link.target = "_blank";
    link.rel = "noopener noreferrer";
    link.title = "在 IMSLP 查看乐章目录";
    bar.append(link);
    parts.forEach((part, i) => {
      const fullTime = i === 1 && full.length;
      bar.appendChild(guideEl("span", fullTime ? "ed-stats full-duration" : "ed-stats", part));
    });
    return bar;
  }

  // Keep the card and selector numbers stable when only complete takes are shown.
  function workVersionPicker(header, host, perfs, scope, current) {
    const playable = perfs.filter(p => p.tracks?.length);
    const complete = playable.filter(p => p.coverage?.status === "complete");
    const canFilter = complete.length > 0 && complete.length < playable.length;
    const saved = history.state?.classicalPair;
    const state = saved?.scope === scope ? { ...saved } : { scope };
    let filtered = canFilter && !!state.filtered;
    let picker, choices;
    const anchor = document.createComment("recording comparison");
    host.appendChild(anchor);
    const save = () => {
      if (current()) history.replaceState({ ...history.state, classicalPair: state }, "");
    };
    function draw() {
      const visible = filtered ? complete : playable;
      if (choices) {
        choices.forEach((btn, i) => btn.setAttribute("aria-pressed", String(filtered === (i === 1))));
        for (const card of host.querySelectorAll(".shelf-score")) {
          card.hidden = filtered && card.dataset.coverage !== "complete";
        }
      }
      picker?.remove();
      if (visible.length < 2) return;
      picker = movementComparison(visible, state.recordings, recordings => {
        state.recordings = recordings;
        save();
      });
      anchor.after(picker);
    }
    if (canFilter) {
      const toolbar = guideEl("div", "coverage-choices");
      toolbar.setAttribute("role", "group");
      toolbar.setAttribute("aria-label", "筛选录音版本");
      choices = ["全部 " + playable.length, "乐章齐全 " + complete.length].map((text, i) => {
        const btn = guideButton("", text, () => {
          state.filtered = filtered = i === 1;
          save();
          draw();
        });
        toolbar.appendChild(btn);
        return btn;
      });
      header.appendChild(toolbar);
    }
    draw();
    return filtered;
  }
