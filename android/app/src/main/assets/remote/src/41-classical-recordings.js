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

  // ── Roon-inspired Classical Extras: Version Sort, Act/Book Grouping, Booklets, Recording Notes ──

  function recordingYearNumber(perf) {
    const raw = String(perf?.year || perf?.editionMeta || "");
    const m = raw.match(/\b(19\d{2}|20\d{2})\b/);
    return m ? Number(m[1]) : 0;
  }

  function recordingAudioRank(perf) {
    const badge = String(perf?.audioBadge || "").toUpperCase();
    if (badge.includes("DSD")) return 500000;
    const rate = badge.match(/(\d+(?:\.\d+)?)\s*KHZ/);
    const bit = badge.match(/(\d+)\s*-?BIT/);
    const sr = rate ? Math.round(parseFloat(rate[1]) * 1000) : 0;
    const bd = bit ? parseInt(bit[1], 10) : 16;
    return (perf?.hiRes ? 100000 : 0) + bd * 1000 + Math.floor(sr / 100);
  }

  function sortClassicalRecordings(versions, mode) {
    const arr = versions.slice();
    if (!mode || mode === "default") return arr;
    const byPrefTie = (a, b) => (b.preferred ? 1 : 0) - (a.preferred ? 1 : 0);
    if (mode === "duration_asc") {
      arr.sort((a, b) => {
        const da = a.duration > 0 ? a.duration : 1e9;
        const db = b.duration > 0 ? b.duration : 1e9;
        return da - db || byPrefTie(a, b);
      });
    } else if (mode === "duration_desc") {
      arr.sort((a, b) => (b.duration || 0) - (a.duration || 0) || byPrefTie(a, b));
    } else if (mode === "year_asc") {
      arr.sort((a, b) => {
        const ya = recordingYearNumber(a) || 9999;
        const yb = recordingYearNumber(b) || 9999;
        return ya - yb || byPrefTie(a, b);
      });
    } else if (mode === "year_desc") {
      arr.sort((a, b) => recordingYearNumber(b) - recordingYearNumber(a) || byPrefTie(a, b));
    } else if (mode === "hires") {
      arr.sort((a, b) => recordingAudioRank(b) - recordingAudioRank(a) || byPrefTie(a, b));
    }
    return arr;
  }

  function extractTrackSectionGroup(track) {
    const texts = [track?.title, track?.part, track?.movementLabel].filter(Boolean).map(String);
    for (const txt of texts) {
      const mAct = txt.match(/\b(?:Act|Akt|Atto|Tableau)\s+([IVX]+|\d+)\b/i);
      if (mAct) return "Act " + mAct[1].toUpperCase();
      const mCnAct = txt.match(/第\s*([一二三四五六七八九十\d]+)\s*幕/);
      if (mCnAct) return "第" + mCnAct[1] + "幕";
      const mBook = txt.match(/\b(?:Book|Part|Parte|Teil)\s+([IVX]+|\d+)\b/i);
      if (mBook) return mBook[0].replace(/\s+/g, " ");
      if (/\b(?:Prologue|Prologo|Vorspiel)\b/i.test(txt)) return "序幕 · Prologue";
      if (/\b(?:Epilogue|Epilogo)\b/i.test(txt)) return "尾声 · Epilogue";
    }
    const disc = Number(track?.discNumber || track?.disc || 0);
    if (disc > 0) return `Disc ${disc}`;
    return "";
  }

  function openBookletViewer(bookletOrList, initialIndex = 0) {
    const booklets = (Array.isArray(bookletOrList) ? bookletOrList : [bookletOrList]).filter(b => b && b.url);
    if (!booklets.length) return;
    $("bookletOverlay")?.remove();
    const tok = typeof key === "string" ? key : "";
    const buildUrl = b => {
      const sep = b.url.includes("?") ? "&" : "?";
      return tok ? `${b.url}${sep}token=${encodeURIComponent(tok)}` : b.url;
    };
    let activeIdx = Math.max(0, Math.min(booklets.length - 1, Number(initialIndex) || 0));
    const ov = document.createElement("div");
    ov.id = "bookletOverlay";
    ov.className = "cg-overlay";
    const sheet = document.createElement("section");
    sheet.className = "bk-sheet";
    sheet.setAttribute("role", "dialog");
    sheet.setAttribute("aria-modal", "true");
    sheet.setAttribute("aria-label", booklets[activeIdx].name || "唱片小册子");
    const head = document.createElement("div");
    head.className = "cg-head";
    const title = document.createElement("strong");
    title.className = "cg-title";
    const btns = document.createElement("div");
    btns.style.cssText = "display:flex;gap:8px;align-items:center;";
    const openTab = document.createElement("a");
    openTab.target = "_blank";
    openTab.rel = "noopener noreferrer";
    openTab.className = "bk-ext-link";
    openTab.textContent = "新窗口打开";
    const closeBtn = document.createElement("button");
    closeBtn.type = "button";
    closeBtn.className = "subtle";
    closeBtn.textContent = "关闭";
    const close = () => {
      document.removeEventListener("keydown", onKey);
      ov.remove();
    };
    const onKey = e => { if (e.key === "Escape") close(); };
    closeBtn.onclick = close;
    btns.append(openTab, closeBtn);
    head.append(title, btns);

    let switcher = null;
    const tabBtns = [];
    if (booklets.length > 1) {
      switcher = document.createElement("div");
      switcher.className = "bk-switcher";
      switcher.setAttribute("role", "tablist");
      switcher.setAttribute("aria-label", "切换唱片小册子 PDF");
      booklets.forEach((bk, idx) => {
        const b = document.createElement("button");
        b.type = "button";
        b.className = "bk-tab";
        b.setAttribute("role", "tab");
        b.textContent = `${idx + 1}. ${bk.name || `小册子 ${idx + 1}`}`;
        b.title = bk.name || `小册子 ${idx + 1}`;
        b.onclick = () => selectBooklet(idx);
        tabBtns.push(b);
        switcher.appendChild(b);
      });
    }

    const frame = document.createElement("iframe");
    frame.className = "bk-frame";

    function selectBooklet(idx) {
      activeIdx = Math.max(0, Math.min(booklets.length - 1, idx));
      const cur = booklets[activeIdx];
      const fullUrl = buildUrl(cur);
      const countPrefix = booklets.length > 1 ? ` (${activeIdx + 1}/${booklets.length})` : "";
      title.textContent = `📖 ${cur.name || "唱片小册子 (PDF)"}${countPrefix}`;
      sheet.setAttribute("aria-label", cur.name || "唱片小册子");
      openTab.href = fullUrl;
      frame.src = fullUrl;
      frame.title = cur.name || "PDF Booklet";
      tabBtns.forEach((btn, i) => {
        const isAct = i === activeIdx;
        btn.classList.toggle("active", isAct);
        btn.setAttribute("aria-selected", String(isAct));
      });
    }

    selectBooklet(activeIdx);
    if (switcher) sheet.append(head, switcher, frame);
    else sheet.append(head, frame);
    ov.appendChild(sheet);
    ov.addEventListener("click", e => { if (e.target === ov) close(); });
    document.addEventListener("keydown", onKey);
    document.body.appendChild(ov);
  }

  function openRecordingNoteModal(perf, onSaved) {
    $("recNoteOverlay")?.remove();
    const ov = document.createElement("div");
    ov.id = "recNoteOverlay";
    ov.className = "cg-overlay";
    const sheet = document.createElement("section");
    sheet.className = "output-sheet";
    sheet.style.maxWidth = "520px";
    sheet.setAttribute("role", "dialog");
    sheet.setAttribute("aria-modal", "true");
    sheet.setAttribute("aria-label", "私人听感笔记");
    const head = document.createElement("div");
    head.className = "output-head";
    const hTitle = document.createElement("div");
    const strong = document.createElement("strong");
    strong.textContent = "📝 私人听感笔记";
    const sub = document.createElement("div");
    sub.className = "output-sub-kicker";
    sub.textContent = [perf.performerLine, perf.album].filter(Boolean).join(" · ");
    hTitle.append(strong, sub);
    const closeBtn = document.createElement("button");
    closeBtn.type = "button";
    closeBtn.className = "output-close";
    closeBtn.textContent = "✕";
    const close = () => {
      document.removeEventListener("keydown", onKey);
      ov.remove();
    };
    const onKey = e => { if (e.key === "Escape") close(); };
    closeBtn.onclick = close;
    head.append(hTitle, closeBtn);

    let curRating = Number(perf.userRating || 0);
    const starRow = document.createElement("div");
    starRow.className = "rec-note-stars";
    const starLbl = document.createElement("span");
    starLbl.textContent = "版本评分：";
    starRow.appendChild(starLbl);
    const starBtns = [];
    const syncStars = () => {
      starBtns.forEach((b, i) => {
        const active = i + 1 <= curRating;
        b.textContent = active ? "★" : "☆";
        b.className = "rec-star-btn" + (active ? " active" : "");
      });
    };
    for (let i = 1; i <= 5; i++) {
      const sb = document.createElement("button");
      sb.type = "button";
      sb.title = `${i} 星`;
      sb.onclick = () => { curRating = curRating === i ? 0 : i; syncStars(); };
      starBtns.push(sb);
      starRow.appendChild(sb);
    }
    syncStars();

    const ta = document.createElement("textarea");
    ta.className = "rec-note-input";
    ta.rows = 4;
    ta.maxLength = 1000;
    ta.placeholder = "记下你对这一版的听感（例如：慢板张力极佳、录音现场感通透、羽管键琴颗粒感清晰…）";
    ta.value = perf.userNote || "";

    const foot = document.createElement("div");
    foot.className = "output-foot";
    const clearBtn = document.createElement("button");
    clearBtn.type = "button";
    clearBtn.textContent = "清除笔记";
    const saveBtn = document.createElement("button");
    saveBtn.type = "button";
    saveBtn.className = "primary";
    saveBtn.style.cssText = "background:var(--accent);color:var(--accent-ink);border-color:transparent;";
    saveBtn.textContent = "保存笔记";

    const commit = async (noteVal, ratingVal) => {
      saveBtn.disabled = clearBtn.disabled = true;
      try {
        const res = await call("library", {
          action: "classical-recording-note",
          workKey: perf.sourceWorkKey,
          recordingKey: perf.recordingKey || perf.albumKey,
          note: noteVal,
          rating: ratingVal
        });
        perf.userNote = res.note || "";
        perf.userRating = Number(res.rating || 0);
        toast(perf.userNote || perf.userRating ? "已保存听感笔记" : "已清除听感笔记", "i-check");
        close();
        if (typeof onSaved === "function") onSaved(perf);
      } catch (err) {
        toast(err.message || "保存失败", "i-trash");
      } finally {
        saveBtn.disabled = clearBtn.disabled = false;
      }
    };
    clearBtn.onclick = () => commit("", 0);
    saveBtn.onclick = () => commit(ta.value.trim(), curRating);

    foot.append(clearBtn, saveBtn);
    sheet.append(head, starRow, ta, foot);
    ov.appendChild(sheet);
    ov.addEventListener("click", e => { if (e.target === ov) close(); });
    document.addEventListener("keydown", onKey);
    document.body.appendChild(ov);
    ta.focus();
  }

  function openClassicalNotesHubModal(onOpenWork) {
    $("classicalNotesHubOverlay")?.remove();
    const ov = document.createElement("div");
    ov.id = "classicalNotesHubOverlay";
    ov.className = "cg-overlay";
    const sheet = document.createElement("section");
    sheet.className = "output-sheet";
    sheet.style.maxWidth = "680px";
    sheet.setAttribute("role", "dialog");
    sheet.setAttribute("aria-modal", "true");
    sheet.setAttribute("aria-label", "我的古典听感笔记");

    const head = document.createElement("div");
    head.className = "output-head";
    const hTitle = document.createElement("div");
    const strong = document.createElement("strong");
    strong.textContent = "📝 我的古典听感笔记";
    const sub = document.createElement("div");
    sub.className = "output-sub-kicker";
    sub.textContent = "所有写过笔记或评星的录音版本 · 点击直接跳转作品详情";
    hTitle.append(strong, sub);
    const closeBtn = document.createElement("button");
    closeBtn.type = "button";
    closeBtn.className = "output-close";
    closeBtn.textContent = "✕";
    const close = () => {
      document.removeEventListener("keydown", onKey);
      ov.remove();
    };
    const onKey = e => { if (e.key === "Escape") close(); };
    closeBtn.onclick = close;
    head.append(hTitle, closeBtn);

    let minRating = 0;
    const bar = document.createElement("div");
    bar.style.cssText = "display:flex;flex-wrap:wrap;gap:8px;align-items:center;margin:10px 0;";
    const pillsWrap = document.createElement("div");
    pillsWrap.className = "ver-sort-bar";
    pillsWrap.style.margin = "0";
    const qInput = document.createElement("input");
    qInput.type = "search";
    qInput.placeholder = "搜索作品、作曲家、指挥或笔记关键词…";
    qInput.style.cssText = "flex:1;min-width:180px;height:32px;border-radius:999px;border:1px solid var(--border);background:var(--surface-2);color:var(--ink);padding:0 12px;font-size:12.5px;";
    bar.append(pillsWrap, qInput);

    const listEl = document.createElement("div");
    listEl.style.cssText = "display:flex;flex-direction:column;gap:8px;max-height:62vh;overflow-y:auto;padding-right:2px;";

    const loadList = async () => {
      listEl.innerHTML = `<div class="muted" style="padding:20px;text-align:center;">正在载入听感笔记…</div>`;
      try {
        const res = await call("library", {
          action: "classical-notes-list",
          minRating,
          query: qInput.value.trim()
        });
        const items = Array.isArray(res?.items) ? res.items : [];
        listEl.innerHTML = "";
        if (!items.length) {
          const empty = document.createElement("div");
          empty.className = "muted";
          empty.style.cssText = "padding:24px 12px;text-align:center;";
          empty.textContent = minRating || qInput.value.trim()
            ? "当前筛选条件下没有匹配的听感笔记。"
            : "还没有录音听感笔记。打开任意古典作品详情，点击录音卡片上的「📝 笔记」即可记录。";
          listEl.appendChild(empty);
          return;
        }
        items.forEach(item => {
          const card = document.createElement("div");
          card.style.cssText = "padding:10px 12px;border-radius:10px;border:1px solid var(--border);background:var(--surface-2);display:flex;gap:10px;align-items:flex-start;";
          const body = document.createElement("div");
          body.style.cssText = "flex:1;min-width:0;";
          const top = document.createElement("div");
          top.style.cssText = "display:flex;align-items:center;gap:6px;flex-wrap:wrap;";
          const wt = document.createElement("strong");
          wt.style.cssText = "font-size:13.5px;cursor:pointer;";
          wt.textContent = item.workTitle || item.workKey;
          wt.onclick = () => { close(); if (typeof onOpenWork === "function") onOpenWork(item.workKey); };
          top.appendChild(wt);
          if (item.rating > 0) {
            const st = document.createElement("span");
            st.style.cssText = "color:var(--accent);font-size:12px;";
            st.textContent = "★".repeat(Math.min(5, item.rating));
            top.appendChild(st);
          }
          const meta = document.createElement("div");
          meta.className = "muted";
          meta.style.cssText = "font-size:11.5px;margin-top:2px;";
          meta.textContent = [item.composer, item.performerLine, item.album, item.year, item.audioBadge].filter(Boolean).join(" · ");
          body.append(top, meta);
          if (item.note) {
            const nq = document.createElement("div");
            nq.className = "ver-user-note";
            nq.style.marginTop = "6px";
            nq.textContent = item.note;
            body.appendChild(nq);
          }
          const acts = document.createElement("div");
          acts.style.cssText = "display:flex;flex-direction:column;gap:5px;flex:none;";
          const openBtn = document.createElement("button");
          openBtn.type = "button";
          openBtn.className = "subtle";
          openBtn.style.cssText = "font-size:11.5px;padding:3px 9px;";
          openBtn.textContent = "查看作品";
          openBtn.onclick = () => { close(); if (typeof onOpenWork === "function") onOpenWork(item.workKey); };
          const editBtn = document.createElement("button");
          editBtn.type = "button";
          editBtn.className = "subtle";
          editBtn.style.cssText = "font-size:11.5px;padding:3px 9px;";
          editBtn.textContent = "编辑";
          editBtn.onclick = () => openRecordingNoteModal({
            sourceWorkKey: item.workKey,
            recordingKey: item.recordingKey,
            albumKey: item.albumKey,
            performerLine: item.performerLine,
            album: item.album,
            userNote: item.note,
            userRating: item.rating
          }, () => loadList());
          acts.append(openBtn, editBtn);
          card.append(body, acts);
          listEl.appendChild(card);
        });
      } catch (err) {
        listEl.innerHTML = `<div class="muted" style="padding:20px;text-align:center;">载入失败：${esc(err.message || "未知错误")}</div>`;
      }
    };

    const renderPills = () => {
      pillsWrap.innerHTML = "";
      [[0, "全部"], [4, "★4+"], [5, "★5"]].forEach(([val, lbl]) => {
        const p = document.createElement("button");
        p.type = "button";
        p.className = "ver-sort-pill" + (minRating === val ? " active" : "");
        p.textContent = lbl;
        p.onclick = () => { minRating = val; renderPills(); loadList(); };
        pillsWrap.appendChild(p);
      });
    };
    renderPills();
    let searchTimer = null;
    qInput.addEventListener("input", () => {
      clearTimeout(searchTimer);
      searchTimer = setTimeout(loadList, 220);
    });

    sheet.append(head, bar, listEl);
    ov.appendChild(sheet);
    ov.addEventListener("click", e => { if (e.target === ov) close(); });
    document.addEventListener("keydown", onKey);
    document.body.appendChild(ov);
    loadList();
  }
