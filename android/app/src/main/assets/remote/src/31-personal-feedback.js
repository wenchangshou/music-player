  function personalFeedbackStatus(flags) {
    return [flags.archiveOnly && "仅收录", flags.disliked && "不喜欢",
      flags.snoozedUntil > Date.now() / 1000 && "暂停推荐",
      flags.artistMuted && "已屏蔽歌手", flags.similar && "多推荐类似"].filter(Boolean).join(" · ");
  }

  function personalFeedbackResult(field, flags, count) {
    if (count) return flags.archiveOnly ? `已将 ${count} 首歌设为仅收录` : `已为 ${count} 首歌解除仅收录`;
    switch (field) {
      case "favorite": return flags.favorite ? "已加入我喜欢" : "已取消喜欢";
      case "similar": return flags.similar ? "会多推荐类似歌曲" : "已撤销多推荐类似";
      case "disliked": return flags.disliked ? "已标记不喜欢" : "已撤销不喜欢";
      case "artistMuted": return flags.artistMuted ? "不再推荐该歌手" : "已解除歌手屏蔽";
      case "snoozeDays": return flags.snoozedUntil > Date.now() / 1000 ? "已暂停推荐 30 天" : "已解除暂停";
      default: return flags.archiveOnly ? "已设为仅收录，仍可在全部歌曲中播放和恢复推荐" : "已解除仅收录";
    }
  }

  function personalFeedbackOptions(track, flags) {
    const paused = flags.snoozedUntil > Date.now() / 1000;
    const options = [
      ["archiveOnly", !flags.archiveOnly, "library", flags.archiveOnly ? "解除仅收录" : "仅收录",
        flags.archiveOnly ? "允许重新参与推荐" : "保留歌曲，取消红心和多推荐类似"],
      ["snoozeDays", paused ? 0 : 30, "pause", paused ? "提前恢复推荐" : "暂停推荐 30 天",
        paused ? "原定 " + new Date(flags.snoozedUntil * 1000).toLocaleDateString("zh-CN") + " 恢复" : "保留红心，到期自动恢复"],
      ["similar", !flags.similar, "sparkles", flags.similar ? "撤销多推荐类似" : "多推荐类似",
        flags.archiveOnly ? "请先解除仅收录" : flags.disliked && "同时撤销不喜欢", flags.archiveOnly],
      ["disliked", !flags.disliked, "close", flags.disliked ? "撤销不喜欢" : "不喜欢",
        !flags.disliked && "停止推荐这首歌，取消红心和多推荐类似"]
    ];
    const artist = track.artist?.trim() || track.albumArtist?.trim();
    if (artist && !/^(未知|未知艺人|未知艺术家|未知歌手|群星|various artists|unknown( artist)?)$/i.test(artist)) {
      options.push(["artistMuted", !flags.artistMuted, "user",
        flags.artistMuted ? "恢复该歌手的推荐" : "不推荐该歌手", artist]);
    }
    return options;
  }

  // Restrict bulk changes to the current list, never a hidden page or a
  // different device's local track with an overlapping numeric ID.
  function personalListTracks(trigger, state) {
    const list = trigger.closest(".track-list, .personal-grid");
    const tracks = new Map();
    for (const heart of list?.querySelectorAll("[data-personal-id]") || []) {
      const item = personalControls.get(heart);
      if (item?.state !== state) continue;
      const id = personalTrackId(item.track);
      if (id) tracks.set(id, item.track);
    }
    return tracks;
  }

  function confirmPersonalArchive(state, tracks, archive, album = false) {
    const [first] = tracks;
    if (!first || state !== personalAccount() || !personalFeedbackAvailable(state, first)) return;
    const ids = [...new Set(tracks.map(personalTrackId))];
    if (ids.includes(0) || ids.length > 1000) return;
    const target = album ? "整张专辑" : "选中的 " + ids.length + " 首歌";
    const detail = album ? [first.album, first.albumArtist || first.artist].filter(Boolean).join(" · ") + "。 " : "";
    const question = archive ? "设为仅收录？" : "解除仅收录？";
    const lead = archive
      ? "仍可在曲库中找到和播放这些歌曲。将同时取消它们的红心和多推荐类似，恢复推荐时不会自动找回这些偏好。"
      : "这些歌曲可以重新参与推荐。暂停推荐、不喜欢和歌手屏蔽仍然生效。";
    openConfirmModal(target + question, detail + lead, () => {
      if (state !== personalAccount()) return;
      return changePersonalPreference(first, "archiveOnly", archive, album ? { scope: "album" } : { ids });
    });
  }

  function showPersonalSelection(dialog, tracks, track, state) {
    const selected = new Set([personalTrackId(track)]);
    const head = document.createElement("header");
    head.append(homeText("strong", "批量管理"), homeButton("取消", () => dialog.close()));
    const tools = document.createElement("div");
    tools.className = "pref-select-tools";
    const count = homeText("small", "");
    count.setAttribute("aria-live", "polite");
    const all = homeButton("全选", () => {
      const select = selected.size !== tracks.size;
      selected.clear();
      for (const input of list.querySelectorAll("input")) {
        input.checked = select;
        if (select) selected.add(Number(input.value));
      }
      sync();
    });
    all.disabled = tracks.size > 1000;
    tools.append(count, all);
    const list = document.createElement("div");
    list.className = "pref-select-list";
    for (const [id, item] of tracks) {
      const row = document.createElement("label");
      const check = document.createElement("input");
      check.type = "checkbox";
      check.value = String(id);
      check.checked = selected.has(id);
      check.onchange = () => {
        if (check.checked) selected.add(id);
        else selected.delete(id);
        sync();
      };
      const copy = document.createElement("span");
      copy.append(homeText("strong", item.title || "未命名曲目"),
        homeText("small", [item.artist, item.album, personalFeedbackStatus(personalFlags(item))].filter(Boolean).join(" · ")));
      row.append(check, copy);
      list.append(row);
    }
    const foot = document.createElement("footer");
    const apply = value => {
      dialog.close();
      confirmPersonalArchive(state, [...selected].map(id => tracks.get(id)), value);
    };
    const archive = homeButton("设为仅收录", () => apply(true), "primary");
    const restore = homeButton("解除仅收录", () => apply(false), "subtle");
    foot.append(restore, archive);
    function sync() {
      count.textContent = `当前列表 ${tracks.size} 首 · 已选 ${selected.size} 首` + (tracks.size > 1000 ? "（最多 1000 首）" : "");
      all.textContent = selected.size === tracks.size ? "清空" : "全选";
      archive.disabled = restore.disabled = !selected.size || selected.size > 1000;
    }
    sync();
    dialog.classList.add("pref-select");
    dialog.replaceChildren(head, tools, list, foot);
    head.querySelector("button").focus();
  }

  function soundDescription(sound) {
    return [Number.isSafeInteger(sound?.bpm) && sound.bpm > 0 && "约 " + sound.bpm + " BPM",
      ...(Array.isArray(sound?.tags) ? sound.tags : [])].filter(Boolean).join(" · ");
  }

  function openSongLearning(track, state, back, soundMode = false) {
    const id = personalTrackId(track);
    const supported = () => soundMode ? state.soundSupported : state.deepSupported;
    if (!id || state !== personalAccount() || !supported()) return;
    if (state.profilePending) return toast("正在保存反馈，请稍后再试", "i-info");
    state.dialog?.close();
    const dialog = state.dialog = document.createElement("dialog");
    dialog.className = "personal-feedback song-learning";
    dialog.setAttribute("aria-label", soundMode ? "听感反馈" : "调整这首歌的推荐");
    const current = () => state === personalAccount() && state.dialog === dialog && dialog.open;
    const header = document.createElement("header");
    const title = homeText("strong", track.title || "未命名曲目");
    const close = homeButton("", () => dialog.close(), "icon-btn", "close");
    close.setAttribute("aria-label", "关闭歌曲反馈");
    header.append(title, close);
    dialog.append(header);
    if (!soundMode && track.reason) {
      const reason = document.createElement("div");
      reason.className = "song-reason";
      reason.append(homeText("small", track.recSection ? "为什么推荐" : "这首歌的记录"), homeText("span", track.reason));
      dialog.append(reason);
    }
    if (state.dnaSupported && Array.isArray(track.enhanced?.tags) && track.enhanced.tags.length) {
      const tags = homeText("small", track.enhanced.tags.join(" · "));
      tags.className = "dna-song-tags";
      dialog.append(tags);
    }
    const content = document.createElement("div");
    content.className = "song-questions";
    dialog.append(content);
    const destination = soundMode ? "听感画像" : "学习管理";
    const note = homeText("small", "反馈不改变红心和推荐比例，可在「" + destination + "」中撤销。");
    note.setAttribute("role", "status");
    const buttons = [];
    async function choose(signal) {
      if (!current() || state.profilePending) return;
      if (!supported()) {
        note.textContent = "此服务器暂不支持该反馈，请重新加载。";
        return;
      }
      if ((signal === "sceneMore" || signal === "sceneLess") && !state.scene?.enabled) {
        note.textContent = "场景推荐已关闭，请在音乐画像中开启。";
        return;
      }
      for (const button of buttons) button.disabled = true;
      dialog.setAttribute("aria-busy", "true");
      note.textContent = "正在保存…";
      try {
        const response = await requestMusicProfile(state, { edit: soundMode ? "sound" : "deep", id, signal });
        if (!response) return;
        if (current()) dialog.close();
        toast(response.refreshed ? "反馈已保存，可在「" + destination + "」撤销" : "反馈已保存，请刷新页面获取新推荐", "i-check");
      } catch (error) {
        if (current()) note.textContent = error.message || "未能保存反馈，请重试";
      } finally {
        if (current()) {
          for (const button of buttons) button.disabled = false;
          dialog.setAttribute("aria-busy", "false");
        }
      }
    }
    function group(label, options) {
      const row = document.createElement("div");
      row.className = "song-choices";
      for (const [signal, caption, hint] of options) {
        const button = homeButton("", () => choose(signal), "ghost");
        button.append(homeText("span", caption));
        if (hint) {
          button.append(homeText("small", hint));
          button.setAttribute("aria-label", caption);
          button.setAttribute("aria-description", hint);
        }
        if (soundMode && label === "我喜欢") button.setAttribute("aria-label", "喜欢" + caption);
        button.dataset.signal = signal;
        buttons.push(button);
        row.append(button);
      }
      content.append(homeText("small", label), row);
    }
    async function soundQuestions() {
      // Library and playback snapshots need not include analysis. Probe only
      // on explicit demand, without replacing the user's home or seed.
      let sound = track.sound;
      if (!sound) {
        const original = note.textContent;
        note.textContent = "正在查看这首歌的听感分析…";
        try {
          const data = await personalRequest(state, "personal-home", {
            section: "fromTrack", seedId: id, soundFilter: "all", limit: 1
          });
          if (!current()) return;
          if (data.soundSupported && supported()) sound = data.seedSound;
          note.textContent = original;
        } catch {
          if (current()) note.textContent = "暂时无法读取听感分析，请稍后再试。";
          return;
        }
      }
      if (!sound) {
        note.textContent = "这首歌还没有听感分析，完成后就能反馈节奏、音色和动态等偏好。";
        return;
      }
      const analysis = document.createElement("div");
      analysis.className = "song-reason";
      analysis.append(homeText("small", "这首歌的听感"), homeText("span", soundDescription(sound)));
      const meters = document.createElement("div");
      meters.className = "sound-meters";
      for (const [key, name] of [["energy", "能量"], ["brightness", "亮度"], ["bass", "低频"],
          ["dynamics", "动态"], ["pulse", "节拍"], ["shape", "起伏"]]) {
        const value = sound[key];
        if (!Number.isFinite(value) || value < 0 || value > 100) continue;
        const meter = homeText("span", name);
        meter.style.setProperty("--score", value + "%");
        meter.setAttribute("role", "meter");
        meter.setAttribute("aria-label", name);
        meter.setAttribute("aria-valuenow", String(Math.round(value)));
        meter.title = name + " " + Math.round(value) + " / 100";
        meters.append(meter);
      }
      analysis.append(meters);
      content.append(analysis);
      group("我喜欢", [
        ["tempo", "这种节奏"], ["tone", "这种音色"], ["bass", "这种低频"],
        ["dynamics", "这种动态"], ["quiet", "这种安静感"], ["overall", "整体听感"]
      ]);
      group("不合口味", [
        ["noisy", "太吵"], ["fast", "太快"], ["heavy", "低频太重"], ["flat", "太单调"],
        ["today", "今天不想听这种", "24 小时内少推荐"]
      ]);
    }
    if (!soundMode) {
      group("这首歌", [
        ["more", "就喜欢这种感觉", "多推荐相近音乐"], ["later", "暂时不想听", "24 小时内少播"],
        ["tired", "最近听腻了", "14 天内逐渐恢复"], ["ignorePlay", "忽略最近一次播放", "仅限已记录的播放"]
      ]);
      group([track.artist || track.albumArtist, track.genre].filter(Boolean).join(" · ") || "歌手与曲风",
        [["lessArtist", "少推荐这位歌手"], ["lessStyle", "少推荐这种曲风"]]);
      if (state.scene?.enabled) {
        group(state.scene.label || "当前时段", [["sceneMore", "此时多听这类"], ["sceneLess", "此时少听这类"]]);
      }
    }
    const foot = document.createElement("footer");
    if (back) {
      const previous = homeButton("返回", back);
      buttons.push(previous);
      foot.append(previous);
    }
    if (!soundMode && state.soundSupported) {
      const next = homeButton("听感反馈", () => openSongLearning(track, state,
        () => openSongLearning(track, state, back), true));
      buttons.push(next);
      foot.append(next);
    }
    const manage = homeButton(soundMode ? "听感画像" : "管理反馈", () => openMusicProfile(state, soundMode ? "sound" : "manage"), "ghost");
    buttons.push(manage);
    foot.append(manage);
    dialog.append(note, foot);
    dialog.onkeydown = event => event.stopPropagation();
    dialog.onclose = () => {
      if (state.dialog === dialog) state.dialog = null;
      dialog.remove();
    };
    document.body.append(dialog);
    dialog.showModal();
    if (soundMode) return soundQuestions();
  }

  function openPersonalFeedback(track, trigger, state) {
    if (state !== personalAccount() || !personalFeedbackAvailable(state, track)) return;
    state.dialog?.close();
    const dialog = state.dialog = document.createElement("dialog");
    dialog.className = "personal-feedback";
    dialog.setAttribute("aria-label", "推荐设置");
    const header = document.createElement("header");
    const title = document.createElement("span");
    title.append(homeText("strong", track.title || "未命名曲目"), homeText("small", [track.artist, track.album].filter(Boolean).join(" · ")));
    const close = homeButton("", () => dialog.close(), "icon-btn", "close");
    close.setAttribute("aria-label", "关闭推荐设置");
    header.append(title, close);
    dialog.append(header);
    const flags = personalFlags(track);
    const addAction = (label, icon, hint, action) => {
      const button = homeButton("", () => {
        if (state !== personalAccount()) return;
        return action();
      }, "ghost pref-action", icon);
      const copy = homeText("span", label);
      if (hint) copy.append(homeText("small", hint));
      button.append(copy);
      dialog.append(button);
      return button;
    };
    const versions = trackVersionInfo(track);
    if (state.deepSupported && personalTrackId(track)) {
      addAction(track.recSection && track.reason ? "为什么推荐这首歌" : "调整这首歌的推荐", "sliders",
        track.reason || "调整歌手、曲风和时段偏好", () =>
          openSongLearning(track, state, () => openPersonalFeedback(track, trigger, state)));
    }
    if (state.learning && personalTrackId(track)) {
      const discover = filter => {
        if (state !== personalAccount() || !dialog.open || (filter && !state.soundSupported)) return;
        dialog.close();
        state.pendingSeed = { id: personalTrackId(track), title: track.title, ...(filter && { filter }) };
        showView("home");
        $("homeDiscoverBody")?.querySelector(".personal-home")?.scrollIntoView({ block: "start" });
      };
      if (state.soundSupported) {
        addAction("听感反馈", "sparkles", soundDescription(track.sound) || "查看听感分析，调整节奏、音色等偏好",
          () => openSongLearning(track, state, () => openPersonalFeedback(track, trigger, state), true));
        addAction("找听感相似的歌", "search", "", () => discover("all"));
        const filters = document.createElement("div");
        filters.className = "sound-filters";
        for (const [filter, label] of Object.entries(personalSoundFilters)) {
          if (filter === "all") continue;
          const button = homeButton(label, () => discover(filter));
          button.dataset.soundFilter = filter;
          filters.append(button);
        }
        dialog.append(filters);
        if (radioOwner(state, state.radio)) {
          const start = addAction("以此歌开台", "radio", state.radio.run ? "调整后续推荐，保留当前曲目和手动队列" : "按这首歌的听感连续选曲", () => {
            dialog.close();
            return startSeededRadio(state, { soundSeedId: personalTrackId(track) });
          });
          start.disabled = !!state.radio.job;
        }
      } else {
        addAction("从这首歌出发", "radio", "从曲库里找相近的歌", () => discover());
      }
    }
    if (versions.count > 1) {
      addAction(`显示所有版本（${versions.count}）`, "disc",
        versions.selected ? "当前是偏爱版本" : "切换播放或设置偏爱版本", () => {
          dialog.close();
          openTrackVersions(track);
        });
    }
    for (const [field, value, icon, label, hint, disabled] of personalFeedbackOptions(track, flags)) {
      const button = addAction(label, icon, hint, () => {
        dialog.close();
        changePersonalPreference(track, field, value);
      });
      button.disabled = !!disabled;
    }
    const album = track.album?.trim();
    if (album && !/^(未知|未知专辑|未知唱片|unknown( album)?)$/i.test(album) && (track.albumArtist || track.artist)) {
      addAction(flags.archiveOnly ? "整张专辑解除仅收录" : "整张专辑仅收录", "album", album, () => {
        dialog.close();
        confirmPersonalArchive(state, [track], !flags.archiveOnly, true);
      });
    }
    const tracks = personalListTracks(trigger, state);
    if (tracks.size > 1) addAction("批量管理", "queue", "选择列表中的歌曲，设置或解除仅收录",
      () => showPersonalSelection(dialog, tracks, track, state));
    dialog.onkeydown = event => event.stopPropagation();
    dialog.onclick = event => {
      if (event.target !== dialog) return;
      const box = dialog.getBoundingClientRect();
      if (event.clientX < box.left || event.clientX > box.right || event.clientY < box.top || event.clientY > box.bottom) dialog.close();
    };
    dialog.onclose = () => {
      if (state.dialog === dialog) state.dialog = null;
      dialog.remove();
    };
    document.body.append(dialog);
    dialog.showModal();
  }
