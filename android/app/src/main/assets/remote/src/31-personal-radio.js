  // Defaults follow the account. Playback, exclusions and steering stay with
  // this local output, even if the same account has another receiver open.
  const personalStations = {
    smart: ["懂我电台", "按最近的口味，穿插熟悉和新鲜的歌"],
    favorites: ["偏爱电台", "多听红心和常常重播的歌"],
    gems: ["宝藏电台", "从曲库里找平时没注意到的歌"],
    nostalgia: ["怀旧电台", "重温很久没听的老朋友"],
    night: ["深夜电台", "跟着夜间的听歌习惯选曲"],
    classical: ["古典电台", "按作品顺序连听完整乐章"],
    hifi: ["发烧电台", "优先挑选高音质录音"]
  };
  const radioDirections = { switch: "换个口味", more: "继续这种感觉", explore: "多点新发现" };

  function validRadioPreference(value) {
    return value && Object.hasOwn(personalStations, value.mode) &&
      Number.isSafeInteger(value.version) && value.version >= 0;
  }

  function detachPersonalRadio(state) {
    const radio = state.radio;
    if (!radio) return;
    state.radio = null;
    radio.panel.remove();
    radio.dialog?.close();
    for (const id of ["miniRadio", "stageRadio", "fsRadio"]) {
      const el = $(id);
      if (el) { el.hidden = true; el.onclick = null; el.replaceChildren(); }
    }
  }

  function syncPersonalRadio(state, data) {
    if (central || !webPlayerMode || !state.username || data.radioSupported !== true || !validRadioPreference(data.radio)) {
      return detachPersonalRadio(state);
    }
    if (!state.radio) {
      const panel = document.createElement("section");
      panel.className = "personal-radio";
      panel.setAttribute("aria-label", "私人电台");
      state.radio = { panel, pref: data.radio, open: false, run: null };
    }
    const radio = state.radio;
    if (!state.soundSupported && radio.run) delete radio.run.soundSeedId;
    if (!state.dnaSupported && radio.run) delete radio.run.dnaKey;
    if (data.radio.version >= radio.pref.version) radio.pref = data.radio;
    if (Number.isSafeInteger(data.learningResetVersion) && data.learningResetVersion >= 0 &&
        data.learningResetVersion > (radio.resetVersion ?? -1)) {
      if (radio.resetVersion != null) clearRadioLearning(state);
      radio.resetVersion = data.learningResetVersion;
    }
    syncRadioPlayback(lastState);
  }

  // Drop uncommitted recommendations calculated before the privacy change.
  // Already heard IDs still prevent immediate repeats, independent of taste.
  function clearRadioLearning(state) {
    const radio = state.radio;
    if (!radio) return;
    if (radio.job && !radio.job.posting && radio.job.operation !== "stop") radio.job = null;
    if (radio.run) Object.assign(radio.run, {
      recent: [], skip: [], boost: [], streak: 0, switchNext: false, attempt: null
    });
    paintRadio(state);
  }

  // Account feedback can arrive here from Home, the cloud or this receiver.
  // Only replace automatic picks. A server-side commit preserves manual
  // entries, the current track and unfinished movements of a playing work.
  function checkRadioFilters(state, data) {
    const radio = state.radio;
    if (!radio || !state.archive) return;
    const now = Date.now() / 1000;
    const added = (ids, before) => ids?.some(id => !before.has(Number(id)));
    if (added(data.archiveIds, state.archive) || added(data.dislikedIds, state.disliked) ||
        added(data.mutedArtistIds, state.mutedArtists) ||
        Object.entries(data.snoozedUntil || {}).some(([id, until]) => until > now && !(state.snoozedUntil[id] > now))) {
      invalidateRadioPicks(state);
    }
  }

  function invalidateRadioPicks(state) {
    const radio = state.radio;
    if (radio.job && !radio.job.posting && radio.job.operation !== "stop") radio.job = null;
    if (radio.run) {
      radio.run.prune = true;
      radio.run.switchNext = false;
      radio.run.exhausted = false;
    }
  }

  function radioOwner(state, radio) {
    return !central && webPlayerMode && radio && state.radio === radio && state === personalAccount() &&
      (!lastState?.username || lastState.username.toLowerCase() === state.username.toLowerCase());
  }

  function radioAnchor(s) {
    const track = s?.nowPlaying || s?.queue?.[s.index];
    return {
      revision: s?.revision ?? s?.queueRevision,
      expectedTrackId: track?.id ?? 0,
      expectedIndex: s?.rawIndex ?? (s?.index >= 0 ? (s.queueOffset || 0) + s.index : -1)
    };
  }

  function sameRadioQueue(s, expected, session) {
    if (!s || (s.radioSession || "") !== session) return false;
    const current = radioAnchor(s);
    return Object.keys(current).every(key => current[key] === expected[key]);
  }

  // Only an audible play may influence this session. A poll, a paused deck
  // or an interrupted stream cannot vote. One play can have many checkpoints.
  function rememberRadioId(list, id, limit = 12) {
    if (!Number.isSafeInteger(id) || id >= 0) return;
    const at = list.indexOf(id);
    if (at >= 0) list.splice(at, 1);
    list.push(id);
    if (list.length > limit) list.shift();
  }

  function noteRadioListen(listen, body) {
    const state = personalSession;
    const run = state?.radio?.run;
    if (!run || listen.radioSession !== run.id || !radioOwner(state, state.radio) ||
        learningPauseText(state.tuning)) return;
    const { trackId, playedMs, durationMs, intent, endReason } = body;
    const valid = playedMs >= 3000 && (playedMs >= 30000 || (durationMs > 0 && playedMs >= durationMs / 2));
    if (!listen.radioCounted && playedMs >= 3000) {
      listen.radioCounted = true;
      if (intent === "replay" || (intent === "manual" && run.recent.includes(trackId))) {
        rememberRadioId(run.boost, trackId);
      }
      rememberRadioId(run.recent, trackId);
    }
    if (valid) run.streak = 0;
    else if (endReason === "skip" && playedMs > 0) {
      rememberRadioId(run.skip, trackId);
      if (++run.streak >= 2) {
        run.switchNext = true;
        run.streak = 0;
      }
    }
  }

  function noteRadioFavorite(state, id, liked) {
    const run = state.radio?.run;
    if (!run || learningPauseText(state.tuning)) return;
    if (liked) rememberRadioId(run.boost, id);
    else run.boost = run.boost.filter(tid => tid !== id);
  }

  function syncRadioPlayback(s) {
    if (central || !webPlayerMode || (!s?.radioSession && !personalSession?.radio)) return;
    const state = personalAccount();
    const radio = state.radio;
    if (!radio) {
      // Reopening an active receiver on the Queue page must also refill it.
      if (s?.radioSession && state.username && state.supported == null && !state.reading && !state.radioProbed) {
        state.radioProbed = true;
        readPersonalHome(state).catch(() => { state.radioProbed = false; });
      }
      return;
    }
    if (!radioOwner(state, radio)) return;
    const id = s?.radioSession;
    if (!id || !Object.hasOwn(personalStations, s.radioMode)) {
      if (radio.run) {
        radio.run = null;
        radio.dialog?.close();
      }
    } else {
      if (radio.run?.id !== id) {
        radio.run = { id, known: [], recent: [], skip: [], boost: [], streak: 0 };
      }
      const run = radio.run;
      run.mode = s.radioMode;
      if (run.mode !== "smart") {
        delete run.soundSeedId;
        delete run.dnaKey;
      }
      const { revision, expectedIndex, expectedTrackId } = radioAnchor(s);
      rememberRadioId(run.known, expectedTrackId, 512);
      const waiting = (s.queueTotal ?? s.queue?.length) - expectedIndex - 1;
      const point = revision + "/" + expectedIndex;
      if (learningPauseText(state.tuning)) {
        run.switchNext = false;
        run.streak = 0;
      }
      if (!radio.job && expectedIndex >= 0) {
        if (run.prune) {
          run.prune = false;
          requestRadio(state, "replace", run.mode, "", "filter");
        } else if (s.playing && run.switchNext) {
          run.switchNext = false;
          requestRadio(state, "replace", run.mode, "switch", "skip");
        } else if (s.playing && waiting <= 3 && !run.exhausted && run.attempt !== point) {
          run.attempt = point;
          requestRadio(state, "fill", run.mode, "", "refill");
        }
      }
    }
    paintRadio(state);
  }

  // Collect pending manual picks as well as the current track. Slim transport
  // snapshots can contain just one song while the queue page is still loading.
  async function radioExclusions(s, run, current, filtering, operation, transition) {
    const ids = [...(run?.known || [])];
    const { expectedIndex, revision } = radioAnchor(s);
    const total = s.queueTotal ?? s.queue?.length ?? 0;
    const from = Math.max(0, expectedIndex);
    const end = Math.min(total, from + 512);
    let offset = s.queueOffset || 0;
    let items = s.queue || [];
    const work = (s.nowPlaying || items[s.index])?.radioWork;
    for (let i = from; i < end && current(); i++) {
      if (i < offset || i >= offset + items.length) {
        const page = await call("queue", { offset: i, limit: Math.min(100, end - i) });
        if ((page.revision ?? page.queueRevision) !== revision || page.offset !== i || !page.items?.length) {
          throw new Error("播放队列已更新，请重试");
        }
        offset = i;
        items = page.items;
      }
      const track = items[i - offset];
      // After an exclusion the server may reuse unaffected automatic picks,
      // particularly in a small library. Never duplicate protected entries.
      const replaced = i > expectedIndex && track?.radioSession && (!work || track.radioWork !== work);
      // A fill follows the pending tail. Switching keeps manual entries and
      // unfinished movements only. Starting goes straight to the new opener.
      if (transition && (i === expectedIndex || operation === "fill" || (operation === "replace" && !replaced)) &&
          Number.isSafeInteger(track?.id) && track.id < 0) transition.transitionId = track.id;
      if (filtering && replaced) continue;
      rememberRadioId(ids, track?.id, 512);
    }
    return ids.reverse();
  }

  function startSeededRadio(state, source) {
    return requestRadio(state, state.radio?.run ? "replace" : "start", "smart", "", "", source);
  }

  async function requestRadio(state, operation, mode, steer = "", automatic = "", source = {}) {
    const radio = state.radio;
    if (!radioOwner(state, radio) || !Object.hasOwn(personalStations, mode)) return;
    const run = radio.run;
    const stopping = operation === "stop";
    const { soundSeedId: newSeed = 0, dnaKey: newDnaKey = "" } = source;
    if (newSeed && (!state.soundSupported || mode !== "smart" || !Number.isSafeInteger(newSeed) || newSeed >= 0)) return;
    if (newDnaKey && (!state.dnaSupported || mode !== "smart" || typeof newDnaKey !== "string" || newSeed)) return;
    // Keep the chosen song for refills and steering, but never carry a seed
    // across explicit station switches, stopped runs or account changes.
    const continuing = operation === "fill" || automatic || steer;
    const soundSeedId = newSeed || (state.soundSupported && continuing && mode === "smart" && run?.soundSeedId) || 0;
    const dnaKey = newDnaKey || (state.dnaSupported && continuing && mode === "smart" && run?.dnaKey) || "";
    if (!!run === (operation === "start") || (radio.job && (!stopping || radio.job.posting))) return;
    const snapshot = lastState;
    const anchor = radioAnchor(snapshot);
    const previous = run?.id || "";
    if (!Number.isSafeInteger(anchor.revision) || !sameRadioQueue(snapshot, anchor, previous)) {
      if (!automatic) toast("等待播放器连接，请稍后再试", "i-info");
      return;
    }
    const job = radio.job = { operation, mode };
    const owner = () => radioOwner(state, radio) && radio.job === job;
    const current = () => owner() && sameRadioQueue(lastState, anchor, previous);
    radio.notice = "";
    paintRadio(state);
    try {
      let tracks = [];
      if (!stopping) {
        const fields = { mode, steer };
        if (state.soundSupported && anchor.expectedTrackId < 0) fields.transitionId = anchor.expectedTrackId;
        fields.excludeIds = await radioExclusions(snapshot, run, current, automatic === "filter",
          operation, state.soundSupported ? fields : null);
        if (!current()) return;
        if (soundSeedId) fields.soundSeedId = soundSeedId;
        if (dnaKey) fields.dnaKey = dnaKey;
        if (anchor.expectedTrackId < 0) fields.seedId = anchor.expectedTrackId;
        if (run && !learningPauseText(state.tuning)) {
          fields.recentIds = [...run.recent];
          fields.skipIds = [...run.skip];
          fields.boostIds = [...run.boost];
        }
        const result = await personalRequest(state, "personal-radio", fields);
        if (!current()) return;
        if (!result?.ok || result.mode !== mode || !Array.isArray(result.tracks)) {
          throw new Error(result?.error || "电台暂不可用");
        }
        tracks = result.tracks;
        if (!tracks.length && automatic !== "filter") {
          if (operation === "fill") run.exhausted = true;
          radio.notice = operation === "fill" ? "本轮歌曲已全部加入，试试换台" : "没有更多合适的歌曲，试试换台";
          toast(radio.notice, "i-info");
          return;
        }
        if (tracks.some(t => !Number.isSafeInteger(t?.id) || t.id >= 0 || t.recSection !== "radio" ||
            t.recBatch !== result.batchId || !webRecommendation(t))) {
          throw new Error("电台曲目无效，请重试");
        }
      }
      // Hold the transport lock only for the commit. A manual play or a stop
      // during recommendation generation wins without waiting for the read.
      await withPlaybackCommand(async () => {
        if (!current()) return;
        job.posting = true;
        paintRadio(state);
        const radioSession = previous || listenUuid();
        const confirmSkip = operation === "start" ? prepareWebSkip("library", { action: "play-list" }) : null;
        const res = await personalRequest(state, "personal-radio", {
          edit: "queue", operation, mode, ...anchor, tracks, radioSession
        });
        if (!owner()) return;
        if ((!res?.slim && !Array.isArray(res?.queue)) || (res.radioSession || "") !== (stopping ? "" : radioSession) ||
            (res.username && res.username.toLowerCase() !== state.username.toLowerCase())) {
          throw new Error(res?.error || "播放器未确认电台操作");
        }
        if (!current()) { pollNow(); return; }
        invalidateRemoteCacheGroup("queue");
        radio.open = false;
        job.committed = true;
        confirmSkip?.(res);
        renderPlayback(res);
        if (radio.run?.id === radioSession) {
          radio.run.exhausted = !tracks.length;
          radio.run.soundSeedId = soundSeedId;
          radio.run.dnaKey = dnaKey;
        }
        if (stopping) toast("已停止电台，保留当前曲目和手动队列", "i-check");
        else if (operation === "replace" && automatic !== "filter") {
          toast(automatic ? "已根据连续跳过的歌曲调整后续推荐" : "已调整后续推荐，当前曲目继续播放", "i-check");
        }
      });
    } catch (err) {
      if (!owner()) return;
      if (err.status === 409) pollNow();
      radio.notice = err.message || "电台暂不可用，请稍后重试";
      if (!automatic) toast(radio.notice, "i-info");
    } finally {
      if (owner()) {
        if (!job.committed && !current()) {
          if (automatic === "filter" && run === radio.run) run.prune = true;
          if (!automatic) toast("播放队列已更改，本次电台操作已取消", "i-info");
        }
        radio.job = null;
        paintRadio(state);
      }
    }
  }

  async function saveRadioDefault(state, mode) {
    const radio = state.radio;
    if (!radioOwner(state, radio) || radio.saving || !Object.hasOwn(personalStations, mode)) return;
    radio.saving = true;
    paintRadio(state);
    try {
      const result = await personalRequest(state, "personal-radio", {
        edit: "default", mode, expectedVersion: radio.pref.version
      });
      if (!radioOwner(state, radio)) return;
      if (!result?.ok || !validRadioPreference(result.radio) || result.radio.mode !== mode) {
        throw new Error(result?.error || "默认电台未保存");
      }
      if (result.radio.version >= radio.pref.version) radio.pref = result.radio;
      state.version++;
      toast("默认电台已设为" + personalStations[radio.pref.mode][0], "i-check");
    } catch (err) {
      if (!radioOwner(state, radio)) return;
      if (err.status === 409) {
        await readPersonalHome(state).catch(() => {});
        if (radioOwner(state, radio)) toast("默认电台已在其他设备更改，请重新选择", "i-info");
      } else toast(err.message || "默认电台未保存", "i-info");
    } finally {
      if (radioOwner(state, radio)) {
        radio.saving = false;
        paintRadio(state);
      }
    }
  }

  function openRadioPanel(state) {
    const radio = state.radio;
    if (!radioOwner(state, radio) || !radio.run || radio.dialog?.open) return;
    state.dialog?.close();
    const dialog = radio.dialog = state.dialog = document.createElement("dialog");
    dialog.className = "personal-feedback radio-dialog";
    dialog.setAttribute("aria-label", "私人电台");
    const head = document.createElement("header");
    const close = homeButton("", () => dialog.close(), "icon-btn", "close");
    close.setAttribute("aria-label", "关闭");
    head.append(homeText("strong", "私人电台"), close);
    const panel = radio.dialogPanel = document.createElement("section");
    panel.className = "personal-radio";
    dialog.append(head, panel);
    dialog.onclose = () => {
      if (state.dialog === dialog) state.dialog = null;
      if (radio.dialog === dialog) radio.dialog = radio.dialogPanel = null;
      dialog.remove();
    };
    dialog.onkeydown = e => e.stopPropagation();
    document.body.append(dialog);
    dialog.showModal();
    radio.signature = null;
    paintRadio(state);
  }

  function paintRadio(state) {
    const radio = state.radio;
    if (!radioOwner(state, radio)) return;
    const { panel, run, job, pref, open, notice, saving } = radio;
    const mode = run?.mode || pref.mode;
    const [station, intro] = personalStations[mode];
    const name = run?.dnaKey ? "组合电台" : run?.soundSeedId ? "听感电台" : station;
    const track = lastState?.nowPlaying || lastState?.queue?.[lastState.index];
    const reason = run && (track?.recSection === "radio" ? track.reason : "手动加入的歌曲，播完继续电台");
    const signature = JSON.stringify([run?.id, mode, pref.mode, open, notice, saving,
      job?.operation, job?.posting, track?.id, track?.title, reason, state.deepSupported, run?.soundSeedId, run?.dnaKey]);
    if (radio.signature === signature) return;
    radio.signature = signature;

    function directions() {
      const row = document.createElement("div");
      row.className = "radio-actions";
      for (const [steer, label] of Object.entries(radioDirections)) {
        const b = homeButton(label, () => requestRadio(state, "replace", mode, steer));
        b.dataset.steer = steer;
        b.disabled = !!job;
        row.append(b);
      }
      return row;
    }

    function stationPanel(host) {
      const line = document.createElement("div");
      line.className = "radio-head";
      const picker = homeButton(open ? "收起" : run ? "换台" : "选择电台", () => {
        radio.open = !radio.open;
        paintRadio(state);
      }, "ghost radio-picker", "radio");
      picker.setAttribute("aria-expanded", String(open));
      if (run) {
        line.append(homeText("strong", name));
        const stop = homeButton("停止电台", () => requestRadio(state, "stop", mode), "ghost radio-stop");
        stop.disabled = !!job?.posting;
        stop.title = "保留当前曲目和手动加入的歌曲，停止自动续播";
        line.append(picker, stop);
      } else {
        const start = homeButton(job ? "正在选歌…" : "播放" + name,
          () => requestRadio(state, "start", mode), "primary radio-start", "play");
        start.disabled = !!job;
        line.append(start, homeText("small", intro), picker);
      }
      host.replaceChildren(line);
      if (run) {
        const info = document.createElement("div");
        info.className = "radio-track";
        if (track?.title) info.append(homeText("strong", track.title));
        info.append(homeText("small", reason || "按你的听歌偏好推荐"));
        if (state.deepSupported && personalTrackId(track)) {
          const feedback = homeButton("调整这首的推荐", () => openSongLearning(track, state), "ghost radio-feedback");
          feedback.setAttribute("aria-haspopup", "dialog");
          info.append(feedback);
        }
        host.append(info, directions());
      }
      if (notice || job) {
        const status = homeText("small", notice || (job.operation === "stop" ? "正在停止电台…" : "正在选歌…"));
        status.setAttribute("role", "status");
        if (run || notice) host.append(status);
      }
      if (!open) return;
      const list = document.createElement("div");
      list.className = "radio-stations";
      for (const [key, [title, detail]] of Object.entries(personalStations)) {
        const item = document.createElement("div");
        const play = homeButton("", () => requestRadio(state, run ? "replace" : "start", key), "ghost radio-choose");
        play.append(homeText("strong", title), homeText("small", detail));
        play.setAttribute("aria-label", (run ? "切换到" : "播放") + title);
        play.setAttribute("aria-pressed", String(key === run?.mode && !run?.soundSeedId && !run?.dnaKey));
        play.dataset.station = key;
        play.disabled = !!job;
        const save = homeButton(key === pref.mode ? "默认" : "设为默认",
          () => saveRadioDefault(state, key), "ghost radio-default");
        save.setAttribute("aria-label", title + (key === pref.mode ? "已设为默认" : "设为默认"));
        save.setAttribute("aria-pressed", String(key === pref.mode));
        save.disabled = !!saving || key === pref.mode;
        item.append(play, save);
        list.append(item);
      }
      host.append(list);
    }
    stationPanel(panel);
    if (radio.dialogPanel) stationPanel(radio.dialogPanel);
    for (const id of ["miniRadio", "stageRadio", "fsRadio"]) {
      const host = $(id);
      if (!host) continue;
      host.hidden = !run;
      if (!run) { host.replaceChildren(); continue; }
      const entry = homeButton(id === "miniRadio" ? "" : name, event => {
        event.stopPropagation();
        openRadioPanel(state);
      }, "ghost radio-entry", "radio");
      entry.setAttribute("aria-label", name + " · 调整或停止电台");
      entry.setAttribute("aria-haspopup", "dialog");
      entry.title = [name, reason].filter(Boolean).join(" · ");
      host.replaceChildren(entry);
      if (id !== "miniRadio") {
        if (reason) host.append(homeText("small", reason));
        host.append(directions());
      }
    }
  }
