  // Personal data belongs to the server account, even when another device
  // is playing. Device-local negative IDs can refer to unrelated songs.
  let personalSession;
  const personalControls = new WeakMap();

  function personalAccount() {
    const username = central ? cloudAccountUsername : webAuthUsername;
    if (!personalSession || personalSession.key !== key || personalSession.username !== username) {
      personalSession?.dialog?.close();
      personalSession?.stopSeen?.();
      // The scene copy can reveal listening habits before the next account's
      // first home request completes, even when both use a cookie session.
      personalSession?.host?.replaceChildren();
      if (personalSession?.radio) detachPersonalRadio(personalSession);
      const pause = $("miniLearningPaused");
      if (pause) {
        pause.hidden = true;
        pause.onclick = null;
      }
      personalSession = {
        key, username, supported: null, version: 0, read: 0, reading: 0, pending: new Set(), changes: new Map(),
        favorites: null, archive: null, section: "mix", offset: 0, expanded: false
      };
    }
    return personalSession;
  }

  function personalTrackId(track) {
    if (!webPlayerMode && !(unifiedPage && central && (track?.cloudId || track?.fromCloud || track?.kind === "cloud"))) return 0;
    const id = Number(track?.cloudId || track?.id);
    return Number.isSafeInteger(id) && id < 0 ? id : 0;
  }

  function personalFeedbackAvailable(state, track) {
    return state.advanced ?? (typeof track.disliked === "boolean" && typeof track.artistMuted === "boolean");
  }

  function personalTrackFlags(track) {
    return {
      favorite: !!track.favorite, archiveOnly: !!track.archiveOnly, snoozedUntil: Number(track.snoozedUntil || 0),
      disliked: !!track.disliked, similar: !!track.similar, artistMuted: !!track.artistMuted
    };
  }

  function personalFlags(track) {
    const id = personalTrackId(track);
    if (id) {
      const state = personalAccount();
      if (state.changes.has(id)) return state.changes.get(id);
      if (state.favorites) return {
        favorite: state.favorites.has(id), archiveOnly: state.archive.has(id),
        snoozedUntil: Number(state.snoozedUntil[id] || 0), disliked: state.disliked.has(id),
        similar: state.similar.has(id), artistMuted: state.mutedArtists.has(id)
      };
    }
    return personalTrackFlags(track);
  }

  function paintPersonalControls(heart, archive, track) {
    const id = personalTrackId(track);
    const state = id && personalAccount();
    const flags = personalFlags(track);
    const { favorite, archiveOnly } = flags;
    const busy = !!state && (state.pending.has(id) || !!state.groupWrite);
    heart.disabled = busy;
    heart.setAttribute("aria-pressed", String(favorite));
    heart.classList.toggle("is-fav", favorite);
    heart.querySelector("use")?.setAttribute("href", favorite ? "#i-heart-fill" : "#i-heart");
    heart.title = favorite ? "取消喜欢" : archiveOnly || flags.disliked ? "加入我喜欢，解除仅收录和不喜欢" : "加入我喜欢";
    heart.setAttribute("aria-label", heart.title);
    if (!archive) return;
    archive.disabled = busy;
    archive.hidden = !state || !(state.supported ?? (typeof track.archiveOnly === "boolean"));
    archive.setAttribute("aria-pressed", String(archiveOnly));
    const advanced = !!state && personalFeedbackAvailable(state, track);
    archive.classList.toggle("personal-feedback-trigger", advanced);
    if (advanced) {
      const status = personalFeedbackStatus(flags);
      archive.textContent = "⋯";
      archive.title = ["推荐设置", status].filter(Boolean).join(" · ");
      archive.setAttribute("aria-haspopup", "dialog");
      archive.setAttribute("aria-label", archive.title);
      archive.dataset.status = status;
      const badge = heart.closest?.(".track-row")?.querySelector(".personal-note");
      if (badge) {
        badge.hidden = !status;
        badge.textContent = status;
      }
      return;
    }
    archive.textContent = archiveOnly ? "恢复推荐" : "仅收录";
    archive.title = archiveOnly ? "已设为仅收录，点击恢复推荐" :
      "保留在曲库，停止推荐" + (favorite ? "，同时取消喜欢" : "");
    archive.setAttribute("aria-label", archive.textContent + "，" + archive.title);
  }

  function syncPersonalControls(id = 0) {
    const state = personalAccount();
    const selector = id ? '[data-personal-id="' + id + '"]' : "[data-personal-id]";
    for (const heart of document.querySelectorAll(selector)) {
      const item = personalControls.get(heart);
      if (item?.state === state) paintPersonalControls(heart, item.archive, item.track);
    }
    const current = lastState?.nowPlaying || lastState?.queue?.[lastState.index];
    if (personalTrackId(current) && (!id || personalTrackId(current) === id)) {
      const heart = $("fsBtnFavorite");
      if (heart) paintPersonalControls(heart, null, current);
    }
  }

  function personalRequest(state, action, fields = {}) {
    const clock = action === "personal-home" || action === "personal-profile" || action === "personal-radio"
      ? {
        utcOffset: -new Date().getTimezoneOffset(),
        ...(webPlayerMode && typeof isDesktopExclusiveUsbDeck === "function" && isDesktopExclusiveUsbDeck() && { hiFi: true })
      } : {};
    return call("library", { action, ...fields, ...clock, ...(state.username && { expectedUsername: state.username }) });
  }

  // Piggyback on normal playback polling. A slow request, a preference write
  // or a background tab can defer a refresh to the next poll without a timer.
  async function refreshPersonalRevision(revision) {
    if (typeof revision !== "string" || !revision || (!webPlayerMode && !unifiedPage) || document.hidden) return;
    const state = personalAccount();
    if (state.supported === false || state.reading || state.pending.size || state.tuningPending || state.profilePending) return;
    if ((!state.revision && !state.lastPoll) || revision === state.revision || revision === state.lastPoll) {
      state.lastPoll = revision;
      return;
    }
    if (state.retryAfter > Date.now()) return;
    const host = activeView === "home" && $("homeDiscoverBody")?.querySelector(".personal-home");
    if (!host && !document.querySelector("[data-personal-id]") && !$("fullscreenPlayer")?.classList.contains("active")
        && $("quickSearchModal")?.hidden !== false && !state.versionPicker && !state.tuning) return;
    smartPlaylistsCache = [];
    try {
      if (host) await loadPersonalHome(host, true, true);
      else await readPersonalHome(state);
      state.lastPoll = revision;
    } catch {
      // A failed background refresh must not replace an already useful list.
      state.retryAfter = Date.now() + 6000;
    }
  }

  async function readPersonalHome(state, page) {
    const before = state.version;
    const read = ++state.read;
    let result;
    state.reading++;
    try { result = await personalRequest(state, "personal-home", page); }
    finally { state.reading--; }
    if (state !== personalAccount()) return null;
    if (state.version !== before && state.read === read) return readPersonalHome(state, page);
    // Old servers return only {ok:true} for an unknown library action.
    if (!Array.isArray(result.favoriteIds) || !Array.isArray(result.archiveIds)) {
      if (read !== state.read) return null;
      if (state.radio) detachPersonalRadio(state);
      state.profileDialog?.close();
      state.deepSupported = false;
      state.soundSupported = false;
      state.dnaSupported = false;
      state.scene = null;
      state.supported = false;
      return null;
    }
    if (read === state.read) {
      state.supported = true;
      state.learning = result.learningSupported === true;
      state.deepSupported = !!state.username && state.learning && result.deepSupported === true;
      state.soundSupported = !!state.username && state.learning && result.soundSupported === true;
      state.dnaSupported = !!state.username && state.learning && result.dnaSupported === true;
      state.scene = state.deepSupported && typeof result.scene?.enabled === "boolean" ? result.scene : null;
      state.effectiveMix = state.learning ? result.effectiveMix : null;
      if (!state.learning) state.profileDialog?.close();
      state.revision = result.personalRevision;
      if (state.radio) checkRadioFilters(state, result);
      state.favorites = new Set(result.favoriteIds.map(Number));
      state.archive = new Set(result.archiveIds.map(Number));
      state.advanced = Array.isArray(result.dislikedIds) && Array.isArray(result.similarIds) && Array.isArray(result.mutedArtistIds);
      state.snoozedUntil = result.snoozedUntil || {};
      state.similar = new Set((result.similarIds || []).map(Number));
      state.disliked = new Set((result.dislikedIds || []).map(Number));
      state.mutedArtists = new Set((result.mutedArtistIds || []).map(Number));
      state.changes.clear();
      syncPersonalControls();
      syncPersonalTuning(state, result.tuning);
      if (typeof syncPersonalRadio === "function") syncPersonalRadio(state, result);
      state.profileDialog?.refresh(result.personalRevision);
      if (typeof syncTrackVersionIndex === "function") syncTrackVersionIndex(state, result);
    }
    return result;
  }

  async function changePersonalPreference(track, field, requested, group = {}) {
    const id = personalTrackId(track);
    const state = personalAccount();
    const grouped = !!(group.scope || group.ids);
    if ((grouped || !["favorite", "archiveOnly"].includes(field)) && (!id || !personalFeedbackAvailable(state, track))) return;
    if (id && (state.pending.has(id) || state.groupWrite || (grouped && state.pending.size))) return;
    if (id) state.pending.add(id);
    if (grouped) state.groupWrite = true;
    try {
      if (id) syncPersonalControls(grouped ? 0 : id);
      if (id && ((grouped && state.advanced == null) || (state.supported == null && typeof track.archiveOnly !== "boolean"))) {
        await readPersonalHome(state);
        if (state !== personalAccount()) return;
        if (grouped && !state.advanced) throw new Error("此服务器暂不支持批量设置");
      }
      const value = requested ?? !personalFlags(track)[field];
      let res;
      if (id && state.supported !== false) {
        res = await personalRequest(state, "personal-preference", { id, [field]: value, ...group });
        if (!res?.ok || Number(res.id) !== id || typeof res.archiveOnly !== "boolean") {
          throw new Error(res?.error || "服务器未确认偏好");
        }
      } else {
        if (field !== "favorite") return;
        // Legacy servers and paired players only implement the favorite toggle.
        res = await trackCall(track, "library", { action: "local-favorite", id: track.id });
        if (!id && res?.ok && res.favorite == null) {
          if (state === personalAccount()) toast("已更新设备上的喜欢状态", "i-heart");
          return;
        }
      }
      if (state !== personalAccount()) return;
      if (typeof res?.favorite !== "boolean") throw new Error("播放器未确认喜欢状态");
      const update = personalTrackFlags(res);
      Object.assign(track, personalFeedbackAvailable(state, track) ? update :
        { favorite: update.favorite, archiveOnly: update.archiveOnly });
      if (id) {
        state.version++;
        state.changes.set(id, update);
        if (field === "favorite" && !grouped && state.radio) noteRadioFavorite(state, id, update.favorite);
        if (state.radio && value && ["archiveOnly", "disliked", "artistMuted", "snoozeDays"].includes(field)) {
          invalidateRadioPicks(state);
        }
        smartPlaylistsCache = [];
        const host = $("homeDiscoverBody")?.querySelector(".personal-home");
        if ((host && activeView === "home") || personalFeedbackAvailable(state, track)) {
          try {
            if (host && activeView === "home") await loadPersonalHome(host, true, true);
            else await readPersonalHome(state);
          }
          catch {
            if (state === personalAccount()) toast("偏好已保存，请刷新列表以同步状态", "i-info");
            return;
          }
        }
      } else if (lastState?.nowPlaying?.id === track.id) {
        Object.assign(lastState.nowPlaying, update);
        updateFsSignalInfo(lastState);
      }
      if (state === personalAccount()) toast(personalFeedbackResult(field, update, grouped ? res.affected : 0), "i-check");
    } catch (err) {
      if (state === personalAccount()) toast(err.message || "未能更新偏好", "i-info");
    } finally {
      if (id) {
        if (grouped) state.groupWrite = false;
        state.pending.delete(id);
        if (state === personalAccount()) syncPersonalControls(grouped ? 0 : id);
      }
    }
  }

  function bindPersonalControls(heart, archive, track) {
    const id = personalTrackId(track);
    const state = personalAccount();
    if (id) {
      // A new library query may reflect a change from another player since
      // the last home visit. Locally rendered home snapshots use the ID sets.
      if (!track.reason && typeof track.archiveOnly === "boolean" && typeof track.favorite === "boolean") {
        const old = personalFlags(track);
        const flags = personalTrackFlags(track);
        if (Object.keys(flags).some(field => old[field] !== flags[field])) state.changes.set(id, flags);
      }
      heart.dataset.personalId = String(id);
      personalControls.set(heart, { track, archive, state });
    }
    const change = async field => {
      if (state !== personalAccount()) return;
      await changePersonalPreference(track, field);
      if (!id && state === personalAccount()) paintPersonalControls(heart, archive, track);
    };
    heart.classList.remove("hover-only");
    heart.onclick = () => change("favorite");
    archive.onclick = async () => {
      if (state !== personalAccount()) return;
      if (id && personalFeedbackAvailable(state, track)) {
        // A direct link to the library can bypass the capability snapshot.
        // Never guess the new server version from the presence of a track.
        if (state.username && state.supported == null && !state.reading) {
          await readPersonalHome(state).catch(() => {});
          if (state !== personalAccount() || !archive.isConnected || state.dialog?.open) return;
        }
        openPersonalFeedback(track, archive, state);
      } else return change("archiveOnly");
    };
    paintPersonalControls(heart, archive, track);
  }

  const personalSections = [
    ["mix", "随心听", "给喜欢的歌点个红心，或从全部歌曲开始听。"],
    ["frequent", "最近常听", "近 30 天里，在不同日子反复听的歌会出现在这里。"],
    ["favorites", "我喜欢", "在歌曲旁点亮红心，就能在这里找到它。"],
    ["rediscover", "好久没听", "这里会列出至少 60 天没听的红心歌曲和常听曲目。"],
    ["recent", "最近播放", "在任一设备登录同一账号，最近听过的歌会同步到这里。"]
  ];
  const personalModes = [
    ["familiar", "听我喜欢的", "点亮歌曲旁的红心，或多听几次喜欢的歌。"],
    personalSections[0],
    ["explore", "探索我的曲库", "暂时没有适合探索的曲目。可以在全部歌曲里换换口味。"]
  ];
  const personalNow = ["now", "此刻想听", "听过更多歌曲后，会结合你在这个时段的偏好来推荐。"];
  const personalSoundGems = ["soundGems", "藏在曲库里的好歌", "有了更多听感分析和收听记录后，这里会出现与你口味相近的冷门曲目。"];
  const personalSoundFilters = { all: "全部相似", artist: "不同歌手", fresh: "未听过", hifi: "发烧录音" };
  const dnaPlaylists = [
    ["potential", "你的潜在最爱", "继续听喜欢的音乐，系统会从曲库里挑出最多 5 首可能打动你的歌。"],
    ["missed", "你可能错过的好歌", "还没有合适的曲目。多听几首喜欢的歌，让推荐熟悉你的口味。"],
    ["years", "那些年你很喜欢的歌", "听歌记录积累得更久后，这里会出现值得重温的老歌。"],
    ["newVoices", "同样感觉不同歌手", "暂时没有找到风格相近的其他歌手。"],
    ["secondChance", "值得再听一次", "暂时没有适合再听一次的歌曲。"]
  ];
  const learningPlaylists = [
    ["rising", "最近迷上了", "近来比以前更常听的歌曲会出现在这里。"],
    ["forYou", "你可能会爱上", "根据你常听的音乐，从曲库挑选还没听过的歌。"],
    ["fromTrack", "从这首歌出发", "先播放一首喜欢的歌，或在歌曲旁点 ⋯ 指定一首。"]
  ];
  const personalPlaylists = [
    ["memories", "智能重温", "约半年前或一年前常主动听，近 60 天没听的歌曲会出现在这里。"],
    ["daily", "每日私人精选", "多听一些歌，明天再来看看你的精选。"],
    ["repeat", "最近单曲循环", "最近反复播放的歌曲会出现在这里。"],
    ["gems", "曲库宝藏", "给喜欢的歌点亮红心，帮助挑出库中可能合你口味的曲目。"],
    ["newPicks", "最近入库值得听", "暂时没有符合你喜好的新入库歌曲。"],
    ["night", "深夜聆听", "夜间听过的歌多一些后，这里会有更多选择。"],
    ["hifi", "私人 Hi-Fi 精选", "暂时没有符合你喜好的高音质曲目。"],
    ["oldAlbums", "好久没听的专辑", "暂时没有适合重温的专辑。"]
  ];
  const personalExcluded = ["excluded", "已排除", "没有被排除的歌曲。点歌曲旁的 ⋯ 可以调整推荐。"];

  // Count visible recommendations, not fetched pages or hidden rows. A vote
  // belongs to one batch, even after expanding the list or switching tabs.
  function observePersonalSongs(state, host, rows, section, batchId) {
    if (typeof IntersectionObserver !== "function" || !state.username ||
        typeof batchId !== "string" || !/^[A-Za-z0-9_-]{1,128}$/.test(batchId)) return;
    const seen = state.seen ||= new Set();
    const visible = new Set();
    const tag = id => batchId + "/" + section + "/" + id;
    let timer;
    const observer = new IntersectionObserver(entries => {
      for (const e of entries) {
        if (e.isIntersecting && e.intersectionRatio >= .5) visible.add(e.target);
        else visible.delete(e.target);
      }
      schedule();
    }, { threshold: .5 });
    function schedule() {
      clearTimeout(timer);
      if (!visible.size || document.hidden || activeView !== "home") return;
      timer = setTimeout(() => {
        if (!host.isConnected || personalAccount() !== state || state.stopSeen !== stop) return stop();
        if (document.hidden || activeView !== "home" || state.dialog?.open || learningPauseText(state.tuning)) return;
        const ids = [...visible].filter(row => row.isConnected).map(row => rows.get(row))
          .filter(id => id && !seen.has(tag(id))).slice(0, 30);
        if (!ids.length) return;
        for (const id of ids) seen.add(tag(id));
        while (seen.size > 600) seen.delete(seen.values().next().value);
        personalRequest(state, "personal-seen", { section, batchId, ids })
          .catch(() => { for (const id of ids) seen.delete(tag(id)); });
      }, 650);
    }
    function stop() {
      clearTimeout(timer);
      observer.disconnect();
      document.removeEventListener("visibilitychange", schedule);
      if (state.stopSeen === stop) state.stopSeen = null;
    }
    state.stopSeen = stop;
    document.addEventListener("visibilitychange", schedule);
    for (const row of rows.keys()) observer.observe(row);
  }

  function renderPersonalHome(host, state, data) {
    const extended = Array.isArray(data.familiar) && Array.isArray(data.explore);
    const modes = state.learning && Array.isArray(data.now) ? [personalNow, ...personalModes] : personalModes;
    const playlists = state.learning ? [...learningPlaylists, ...personalPlaylists] : personalPlaylists;
    const rising = ["rising", "最近越来越喜欢", learningPlaylists[0][2]];
    if (state.dnaSupported) playlists[0] = rising;
    if (state.soundSupported) playlists.unshift(personalSoundGems);
    if (state.dnaSupported) playlists.unshift(...dnaPlaylists);
    const sections = extended
      ? [...modes, ...personalSections.slice(1), ...playlists, personalExcluded].filter(([id]) => Array.isArray(data[id]))
      : personalSections;
    if (!sections.some(([id]) => id === state.section)) {
      state.section = "mix";
      state.offset = 0;
      state.expanded = false;
    }
    const section = state.section;
    const [, label, empty] = sections.find(item => item[0] === section);
    const tracks = data.tracks || data[section] || [];
    // Playback uses the server's backwards-compatible attribution. Exposure
    // still identifies the visible shelf, independently of the linked server.
    const dnaShelf = state.dnaSupported && dnaPlaylists.some(([id]) => id === section);
    const recSection = dnaShelf ? tracks[0]?.recSection : section === "soundGems" ? "gems" : section;
    const total = data.total ?? data.counts?.[section] ?? tracks.length;
    // An unrelated listening event may update another tab. Keep focused
    // buttons and loaded artwork intact if this page did not change.
    const signature = JSON.stringify([section, state.offset, state.expanded, total, tracks, state.tuning, state.seed,
      state.learning, state.effectiveMix, state.deepSupported, state.scene, !!state.radio, state.soundSupported, data.soundFallback,
      state.dnaSupported, data.personalSyncSupported, sections.map(([id]) => id)]);
    state.homeData = data;
    if (host === state.host && state.signature === signature) return;
    state.host = host;
    state.signature = signature;
    function selectSection(id) {
      if (personalAccount() !== state) return;
      state.section = id;
      state.offset = 0;
      state.expanded = false;
      state.seed = null;
      if (id === "fromTrack") {
        const track = lastState?.nowPlaying || lastState?.queue?.[lastState.index];
        if (personalTrackId(track)) state.seed = { id: personalTrackId(track), title: track.title };
        return loadPersonalHome(host, true);
      }
      renderPersonalHome(host, state, { ...state.homeData, tracks: null, total: null });
    }
    function sectionButton([id, title]) {
      const tab = homeButton(title, () => selectSection(id), "ghost");
      tab.setAttribute("aria-pressed", String(section === id));
      tab.dataset.section = id;
      return tab;
    }
    const nav = document.createElement("nav");
    nav.className = extended ? "personal-nav personal-modes" : "personal-nav";
    nav.setAttribute("aria-label", extended ? "听歌模式" : "我的音乐");
    for (const item of extended ? modes : personalSections) nav.append(sectionButton(item));
    const all = homeButton("全部歌曲", () => homeLibrary("songs"), "ghost personal-all", "library");
    const head = document.createElement("div");
    head.className = "personal-head";
    const playLabel = section === "mix" && !extended ? "播放随心听" : (tracks.length < total ? "播放本页" : "立即播放");
    const play = homeButton(playLabel, () => {
      if (personalAccount() === state) playTracks(tracks, false, 0, "", "auto", state.learning ? recSection : "");
    }, "primary", "play");
    play.disabled = !tracks.length;
    play.hidden = section === "excluded";
    if (extended) {
      head.classList.add("personal-extended");
      const shortcuts = document.createElement("nav");
      shortcuts.className = "personal-shortcuts";
      shortcuts.setAttribute("aria-label", "收藏与历史");
      for (const item of personalSections.slice(1)) shortcuts.append(sectionButton(item));
      if (Array.isArray(data.excluded)) shortcuts.append(sectionButton(personalExcluded));
      const picker = document.createElement("select");
      picker.setAttribute("aria-label", "智能歌单");
      const placeholder = homeText("option", "智能歌单");
      placeholder.value = "";
      placeholder.disabled = true;
      picker.append(placeholder);
      picker.className = "personal-playlists";
      for (const [id, title] of playlists) {
        if (!Array.isArray(data[id])) continue;
        const option = homeText("option", title);
        option.value = id;
        picker.append(option);
      }
      picker.value = playlists.some(([id]) => id === section) ? section : "";
      picker.classList.toggle("is-active", !!picker.value);
      picker.onchange = () => selectSection(picker.value);
      head.append(nav, play, picker, all, shortcuts);
      if (state.learning) {
        head.classList.add("personal-learning");
        const profile = homeButton("我的音乐画像", () => openMusicProfile(state), "ghost personal-profile-entry", "user");
        profile.setAttribute("aria-haspopup", "dialog");
        shortcuts.append(profile);
        if (state.dnaSupported) {
          const picks = document.createElement("nav");
          picks.className = "personal-dna-picks";
          picks.setAttribute("aria-label", "私人推荐歌单");
          for (const item of [...dnaPlaylists, rising]) {
            if (Array.isArray(data[item[0]])) picks.append(sectionButton(item));
          }
          head.append(picks);
        }
        if (state.scene?.enabled && state.scene.label && (section === "now" || section === "mix")) {
          const scene = homeButton("", () => openMusicProfile(state, "scene"), "ghost personal-scene");
          scene.setAttribute("aria-haspopup", "dialog");
          scene.append(homeText("strong", state.scene.label),
            homeText("span", state.scene.hint || "查看场景偏好和常连听的歌曲"));
          head.append(scene);
        }
        if (section === "fromTrack" && state.seed) {
          const origin = homeText("small", "从「" + (state.seed.title || "未命名曲目") + "」出发");
          origin.className = "personal-seed";
          head.append(origin);
          if (state.soundSupported) {
            const filters = document.createElement("nav");
            filters.className = "sound-filters";
            filters.setAttribute("aria-label", "听感相似筛选");
            for (const [filter, label] of Object.entries(personalSoundFilters)) {
              const selected = (state.seed.filter || "all") === filter;
              const button = homeButton(label, () => {
                if (personalAccount() !== state || !state.soundSupported || !state.seed || selected) return;
                state.seed = { ...state.seed, filter };
                state.offset = 0;
                state.expanded = false;
                return loadPersonalHome(host, true);
              });
              button.setAttribute("aria-pressed", String(selected));
              button.dataset.soundFilter = filter;
              filters.append(button);
            }
            head.append(filters);
            if (data.soundFallback) {
              const hint = homeText("small", "听感分析尚未完成，先按歌手、曲风等信息找相似歌曲。");
              hint.className = "sound-fallback";
              head.append(hint);
            }
          }
        }
      }
      if (state.tuning) appendPersonalTuning(state, head, shortcuts);
      if (data.personalSyncSupported === true && state.username) {
        const sync = homeButton("跨服同步", () => openPersonalSync(state), "ghost personal-sync-entry", "cloud");
        sync.setAttribute("aria-haspopup", "dialog");
        shortcuts.append(sync);
      }
    } else {
      head.append(play, nav, all);
    }

    const grid = document.createElement("div");
    grid.className = "personal-grid";
    const candidates = new Map();
    const visible = state.expanded ? tracks : tracks.slice(0, 6);
    let albumKey;
    visible.forEach((track, index) => {
      const grouped = section === "oldAlbums";
      if (grouped) {
        const album = [track.album, track.albumArtist || track.artist].filter(Boolean).join(" · ");
        if (album !== albumKey) {
          albumKey = album;
          grid.append(homeText("h4", album || "未命名专辑"));
        }
      }
      const row = document.createElement("div");
      row.className = "personal-song";
      const start = homeButton("", () => {
        if (personalAccount() !== state) return;
        if (section === "excluded") playTracks([track]);
        else if (state.learning) playTracks(tracks, false, index, "", "", recSection);
        else playTracks(tracks, false, index);
      }, "personal-start");
      const title = track.title || "未命名曲目";
      start.setAttribute("aria-label", "播放 " + title + " " + (track.artist || ""));
      const copy = document.createElement("span");
      copy.append(homeText("strong", title));
      const context = [track.artist, !grouped && track.album].filter(Boolean).join(" · ");
      if (context) copy.append(homeText("small", context));
      const reason = track.reason || (section === "excluded" && personalFeedbackStatus(personalFlags(track)));
      if (reason) copy.append(homeText("em", reason));
      start.append(homeCover(track, 160, true), copy);
      const heart = homeButton("", null, "icon-btn", "heart");
      const archive = homeButton("", null, "ghost personal-archive");
      bindPersonalControls(heart, archive, track);
      row.append(start);
      appendVersionButton(row, track);
      row.append(heart, archive);
      grid.append(row);
      if (state.learning && recSection && track.recSection === recSection && track.recBatch === data.batchId &&
          Number.isSafeInteger(track.id) && track.id < 0) candidates.set(row, track.id);
    });

    const foot = document.createElement("div");
    foot.className = "personal-foot";
    if (!visible.length) foot.append(homeText("span", section === "fromTrack" && state.seed && state.soundSupported
      ? "没有符合条件的相似歌曲，试试其他筛选或换一首歌。" : empty));
    else {
      foot.append(homeText("span", state.offset || visible.length < total
        ? `${state.offset + 1}–${state.offset + visible.length} / ${total} 首` : `${label} · ${total} 首`));
      if (tracks.length > 6) {
        foot.append(homeButton(state.expanded ? "收起" : "展开", () => {
          state.expanded = !state.expanded;
          renderPersonalHome(host, state, state.homeData);
        }));
      }
      const step = offset => {
        state.offset = offset;
        state.expanded = true;
        loadPersonalHome(host, true);
        host.scrollIntoView({ block: "start" });
      };
      if (state.offset > 0) foot.append(homeButton("上一页", () => step(Math.max(0, state.offset - 30))));
      if (state.offset + tracks.length < total) foot.append(homeButton("下一页", () => step(state.offset + tracks.length)));
    }
    const scroll = host.querySelector(".personal-dna-picks")?.scrollLeft || 0;
    host.replaceChildren(...(state.radio ? [state.radio.panel] : []), head, grid, foot);
    host.hidden = false;
    const picks = head.querySelector(".personal-dna-picks");
    if (picks) {
      const active = picks.querySelector('[aria-pressed="true"]');
      picks.scrollLeft = active ? active.offsetLeft - (picks.clientWidth - active.offsetWidth) / 2 : scroll;
    }
    state.stopSeen?.();
    if (candidates.size) observePersonalSongs(state, host, candidates, dnaShelf ? section : recSection, data.batchId);
  }

  async function loadPersonalHome(host, keep = false, background = false) {
    const state = personalAccount();
    if (!keep) {
      state.signature = null;
      state.seed = state.pendingSeed;
      state.pendingSeed = null;
      state.section = state.seed ? "fromTrack" : "mix";
      state.offset = 0;
      state.expanded = false;
    }
    const request = state.request = {};
    const current = () => request === state.request && state === personalAccount() && host.isConnected && activeView === "home";
    const page = state.offset || state.seed ? {
      section: state.section, offset: state.offset, limit: 30, ...(state.seed && { seedId: state.seed.id }),
      ...(state.seed && state.soundSupported && { soundFilter: state.seed.filter || "all" })
    } : undefined;
    try {
      const data = await readPersonalHome(state, page);
      if (!current() || !data) return;
      if (page && (page.section !== state.section || page.offset !== state.offset)) {
        renderPersonalHome(host, state, { ...data, tracks: null, total: null });
        return;
      }
      if (page?.offset && !data.tracks?.length) {
        state.offset = 0;
        return loadPersonalHome(host, true, background);
      }
      renderPersonalHome(host, state, data);
    } catch (err) {
      if (!current()) return;
      if (background) throw err;
      state.signature = null;
      host.hidden = false;
      host.replaceChildren(homeButton("我的音乐加载失败，点击重试", () => loadPersonalHome(host, true), "ghost", "refresh"));
    }
  }
