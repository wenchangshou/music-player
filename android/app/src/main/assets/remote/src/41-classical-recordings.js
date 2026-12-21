  // An alias links recordings for browsing. The owning work and original track
  // objects are still used for preferences, album navigation and playback.
  function sameGuideWork(work, entry) {
    const ref = guideRecordingReference(work);
    return Boolean(ref?.code && ref.entry === entry);
  }

  function recordingTrackIds(tracks) {
    if (!tracks?.length) return null;
    const ids = tracks.map(t => String(t.id ?? ""));
    return ids.every(id => id && id !== "0") ? ids : null;
  }

  function joinedClassicalRecordings(primary, related = []) {
    const source = guideRecordingReference(primary);
    const groups = [primary];
    const owners = new Set([primary.key]);
    if (source?.code) {
      for (const work of related) {
        if (owners.has(work.key) || !sameGuideWork(work, source.entry)) continue;
        owners.add(work.key);
        groups.push(work);
      }
    }
    const seen = new Set(), versions = [];
    for (const group of groups) {
      const code = guideRecordingReference(group)?.code;
      for (const perf of group.performances || []) {
        const ids = recordingTrackIds(perf.tracks);
        // A recordingKey can repeat on the same release across works.
        // Deduplicate using the original track identities.
        if (ids) {
          const signature = JSON.stringify(ids.sort());
          if (seen.has(signature)) continue;
          seen.add(signature);
        }
        versions.push({ ...perf, sourceWorkKey: group.key, guideCode: code });
      }
    }
    const joined = new Set(versions.map(p => p.sourceWorkKey)).size > 1;
    if (!joined) for (const p of versions) p.guideCode = "";
    return { versions, joined };
  }

  function classicalPreference(perf) {
    return {
      action: "classical-prefer",
      workKey: perf.sourceWorkKey,
      recordingKey: perf.preferred ? "" : perf.recordingKey,
      albumKey: perf.preferred ? "" : perf.albumKey
    };
  }

  function prioritizeRecording(versions, state) {
    const { performerKey, label, hiRes, recordingStart } = state;
    const selected = versions.findIndex(p => recordingStart
      ? String(p.tracks?.[0]?.id) === recordingStart
      : (!performerKey || p.credits?.some(c => c.key === performerKey)) &&
        (!label || p.label === label) && (!hiRes || p.hiRes));
    if (selected > 0) versions.unshift(...versions.splice(selected, 1));
  }

  async function classicalComposerWorks(composerKey) {
    const result = await call("library", { action: "classical", compact: true, tab: "works", composerKey });
    return result.works || [];
  }

  async function readClassicalWorks(keys, current) {
    const wanted = [...new Set(keys.filter(Boolean))];
    const found = new Map();
    for (let offset = 0; offset < wanted.length && current(); offset += 16) {
      const batch = wanted.slice(offset, offset + 16);
      let response;
      if (batch.length > 1) {
        // Older paired players ignore workKeys and return a list, or reject it.
        try {
          response = await call("library", { action: "classical", workKeys: batch, compact: true, tab: "works" });
        } catch { /* fall through to single-work reads */ }
      }
      if (Array.isArray(response?.workDetails)) {
        for (const w of response.workDetails) {
          if (batch.includes(w.key) && w.performances?.length) found.set(w.key, w);
        }
      } else {
        for (const key of batch) {
          if (!current()) break;
          try {
            const w = await call("library", { action: "classical", workKey: key });
            if (w.key === key && w.performances?.length) found.set(key, w);
          } catch { /* keep all available versions */ }
        }
      }
    }
    return { works: wanted.map(key => found.get(key)).filter(Boolean), partial: found.size < wanted.length };
  }

  async function classicalWorkView(key, current) {
    const primary = await call("library", { action: "classical", workKey: key });
    const ref = guideRecordingReference(primary);
    let related = [], partial = false;
    if (current() && (ref?.joinByTitle || ref?.entry.codes.length > 1) && primary.performances?.length) {
      try {
        const rows = await classicalComposerWorks(ref.entry.composer.key);
        const keys = rows.filter(row => row.key !== key && sameGuideWork(row, ref.entry)).map(row => row.key);
        ({ works: related, partial } = await readClassicalWorks(keys, current));
      } catch { partial = true; }
    }
    return { primary, partial, ...joinedClassicalRecordings(primary, related) };
  }

  function classicalCycleParts(cycle) {
    return cycle.parts.map(part => ({
      ...part,
      entry: classicalGuide.numbers.get(cycle.composerKey + ":" + guideNumber(part.code))
    }));
  }

  function hasCycleCode(track, entry) {
    // The library can infer a work from the album or tempo. Such an inference
    // is useful for browsing but cannot justify building a complete set.
    const fields = [track.work, track.title, track.origTitle, track.orig_title];
    const numbers = fields.flatMap(field => field
      ? Array.from(String(field).normalize("NFKC").matchAll(new RegExp(guideCodePattern, "gi")), m => guideNumber(m[0]))
      : []);
    return numbers.length > 0 && numbers.every(n => entry.codes.includes(n));
  }

  function cycleEditions(cycle, works) {
    const parts = classicalCycleParts(cycle);
    const editions = new Map();
    for (const [index, part] of parts.entries()) {
      const groups = works.filter(w => sameGuideWork(w, part.entry));
      if (!groups.length) return [];
      const { versions } = joinedClassicalRecordings(groups[0], groups.slice(1));
      for (const perf of versions) {
        if (perf.rehearsal || perf.tracks?.length !== part.movements) continue;
        const ids = recordingTrackIds(perf.tracks);
        if (!ids || new Set(ids).size !== part.movements) continue;
        const take = perf.recordingKey || perf.albumKey;
        const artist = perf.performerLine || perf.tracks[0].albumArtist || perf.tracks[0].artist;
        if (!take || !artist) continue;
        if (!perf.tracks.every(t => hasCycleCode(t, part.entry))) continue;
        const numbered = perf.tracks.map(describeClassicalMovement);
        if (!numbered.every(m => m.number > 0)) continue;
        numbered.sort((a, b) => a.number - b.number);
        if (!numbered.every((m, i) => m.number === i + 1)) continue;
        const key = JSON.stringify([take, perf.albumKey, artist]);
        if (!editions.has(key)) editions.set(key, { artist, parts: Array(parts.length).fill(null) });
        const edition = editions.get(key);
        // Two possible takes for one part cannot be paired unambiguously.
        if (edition.parts[index]) edition.ambiguous = true;
        edition.parts[index] = { ...part, perf, tracks: numbered.map(m => m.track) };
      }
    }
    const complete = [];
    for (const edition of editions.values()) {
      if (edition.ambiguous || edition.parts.includes(null)) continue;
      const tracks = edition.parts.flatMap(part => part.tracks);
      if (new Set(recordingTrackIds(tracks)).size !== tracks.length) continue;
      const duration = tracks.every(t => t.duration > 0) ? tracks.reduce((s, t) => s + Number(t.duration), 0) : 0;
      complete.push({ ...edition, tracks, duration });
    }
    return complete;
  }

  function showClassicalCycle(cycle) {
    classicalWebState.workKey = classicalWebState.recordingStart = "";
    classicalWebState.cycleKey = cycle.key;
    loadLibrary();
  }

  function appendCycleLinks(host, composer, visible, links) {
    for (const cycle of guideCycles) {
      if (cycle.composerKey !== composer.key) continue;
      const parts = classicalCycleParts(cycle);
      if (!parts.some(p => visible.includes(p.entry?.work)) || !parts.every(p => links.has(p.entry?.work))) continue;
      const link = guideButton("cycle-link", "", () => showClassicalCycle(cycle));
      link.innerHTML = '<svg class="icon"><use href="#i-album"/></svg>';
      link.append(guideEl("strong", "", "《" + cycle.title + "》整套连播"),
        guideEl("span", "", parts.map(p => p.label).join("　/　")),
        guideEl("span", "", "选择录音"));
      link.insertAdjacentHTML("beforeend", '<svg class="icon"><use href="#i-back"/></svg>');
      host.appendChild(link);
    }
  }

  function cycleVersionCard(cycle, edition) {
    const first = edition.parts[0].perf;
    const card = guideEl("article", "cycle-edition");
    const cover = guideButton("cycle-art", "", () => openClassicalAlbumDetail({
      classicalKey: first.albumKey || first.album, title: first.album, cover: first.cover, performerLine: edition.artist
    }));
    cover.setAttribute("aria-label", "查看专辑 · " + first.album);
    cover.appendChild(shelfCover(first.cover, first.album, false));
    const header = guideEl("div", "cycle-record");
    const spec = [first.album, recordingDateText(first), first.audioBadge].filter(Boolean).join(" · ");
    header.append(guideEl("h3", "", edition.artist), guideEl("small", "", spec));
    const actions = guideEl("div", "cycle-actions");
    const start = async () => {
      play.disabled = true;
      try { await playTracks(edition.tracks, false, 0, cycle.title + " · " + edition.tracks.length + " 个乐章"); }
      finally { play.disabled = false; }
    };
    const play = guideButton("primary", "整套播放", () => {
      const modes = [lastState?.shuffle && "随机播放", lastState?.repeat === 2 && "单曲循环"].filter(Boolean);
      if (!modes.length) return start();
      openConfirmModal("按乐章顺序播放《" + cycle.title + "》？", "将关闭" + modes.join("和") + "，从第一乐章开始播放。", start);
    });
    play.insertAdjacentHTML("afterbegin", '<svg class="icon"><use href="#i-play"/></svg>');
    play.setAttribute("aria-label", "整套播放 · " + edition.artist);
    actions.append(guideEl("span", "", classicalDuration(edition.duration)), play);
    if (cloudPlaylistScope()) actions.append(guideButton("subtle", "加入云端歌单", () => chooseCloudPlaylist(edition.tracks)));
    const sequence = guideEl("div", "cycle-parts");
    for (const part of edition.parts) {
      const open = guideButton("cycle-part", "", () => {
        showClassicalWork({ key: part.perf.sourceWorkKey }, part.perf.tracks[0].id);
      });
      open.setAttribute("aria-label", "对比《" + part.label + "》· " + edition.artist);
      open.title = "进入《" + part.label + "》乐章对照";
      open.append(guideEl("strong", "", part.label), guideEl("span", "", classicalDuration(part.perf.duration)));
      sequence.appendChild(open);
    }
    card.append(cover, header, actions, sequence);
    return card;
  }

  async function renderClassicalCycle(container, cycle, rev, nav) {
    const current = () => rev === libraryRevision;
    const backBar = guideEl("div", "shelf-nav");
    const back = guideButton("subtle", "返回", () => backFromClassicalDetail("cycle"));
    back.insertAdjacentHTML("afterbegin", '<svg class="icon"><use href="#i-back"/></svg>');
    backBar.appendChild(back);
    const parts = classicalCycleParts(cycle);
    const composer = parts[0].entry.composer;
    const hero = guideEl("section", "cycle-intro");
    const copy = guideEl("div", "cycle-name");
    copy.append(guideButton("guide-link", composer.name + "　/　" + composer.latin,
      () => nav({ tab: "works", composerKey: composer.key })),
      guideEl("h2", "", cycle.title), guideEl("p", "", parts.map(p => p.label).join("　·　")));
    const summary = guideEl("div", "cycle-about");
    const count = parts.reduce((n, part) => n + part.movements, 0);
    summary.append(guideEl("strong", "", parts.length + " 部作品　/　" + count + " 个乐章"),
      guideEl("p", "", "整套播放采用同一录音版本。点选单部作品，可逐乐章对比不同演绎。"));
    hero.append(guidePortrait(composer), copy, summary);
    const status = guideEl("p", "guide-empty", "正在核对馆藏中的完整录音…");
    status.setAttribute("role", "status");
    $("libraryCountText").textContent = "整套连播";
    container.replaceChildren(backBar, hero, status);

    let rows;
    try {
      rows = await classicalComposerWorks(composer.key);
    } catch {
      if (current()) {
        status.textContent = "暂时无法读取馆藏　";
        status.appendChild(guideButton("guide-link", "重试", () => loadLibrary()));
      }
      return;
    }
    if (!current()) return;
    const keys = rows.filter(row => parts.some(part => sameGuideWork(row, part.entry))).map(row => row.key);
    const { works, partial } = await readClassicalWorks(keys, current);
    if (!current()) return;
    const editions = cycleEditions(cycle, works);
    status.remove();
    if (partial) {
      const warning = guideEl("div", "cycle-warning", "部分录音未能载入　");
      warning.appendChild(guideButton("guide-link", "重新载入", () => loadLibrary()));
      container.appendChild(warning);
    }
    if (!editions.length) {
      const empty = guideEl("div", "guide-empty", "暂未找到每部作品都收齐、乐章顺序明确的同版录音。");
      empty.appendChild(guideButton("guide-link", "浏览单部作品", () => nav({ tab: "guide", composerKey: composer.key })));
      container.appendChild(empty);
      return;
    }
    const head = guideEl("div", "classical-section-head");
    head.append(guideEl("h3", "", "完整录音"), guideEl("span", "", "共 " + editions.length + " 套"));
    container.appendChild(head);
    for (const edition of editions) container.appendChild(cycleVersionCard(cycle, edition));
  }
