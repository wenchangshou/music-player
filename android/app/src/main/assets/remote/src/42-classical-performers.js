  // Co-credits belong to a recording, never to all versions of the same work.
  function performerCatalogue(profile, state, query) {
    const recordings = [], partners = new Map(), composers = new Map(), seen = new Set();
    const count = (map, item) => {
      const old = map.get(item.key);
      if (old) old.count++;
      else map.set(item.key, { ...item, count: 1 });
    };
    for (const row of profile.recordings || []) {
      if (!row.workKey || !row.recordingKey) continue;
      const credits = new Map((row.credits || []).filter(c => c.key && c.name).map(c => [c.key, c]));
      if (!credits.has(profile.key)) continue;
      const id = JSON.stringify([row.workKey, row.recordingKey]);
      if (seen.has(id)) continue;
      seen.add(id);
      credits.delete(profile.key);
      if (!row.rehearsal) {
        for (const other of credits.values()) count(partners, other);
        if (row.composerKey && row.composerKey !== "unknown" && row.composer)
          count(composers, { key: row.composerKey, name: row.composer });
      }
      recordings.push({ ...row, key: row.workKey, partners: [...credits.values()] });
    }
    const words = query.trim().split(/\s+/).map(guideFold).filter(Boolean);
    const visible = recordings.filter(r => {
      if (state.partnerKey && !r.partners.some(p => p.key === state.partnerKey)) return false;
      if (state.repertoireKey && r.composerKey !== state.repertoireKey) return false;
      if (!words.length) return true;
      const terms = [r.title, guideDisplayTitle(r), r.composer, r.album, r.label, r.year, r.performerLine,
        ...r.partners.map(p => p.name)].filter(Boolean).map(guideFold);
      return words.every(word => terms.some(t => t.includes(word)));
    });
    const albums = new Map();
    for (const r of visible) {
      if (!r.albumKey) continue;
      if (!albums.has(r.albumKey)) albums.set(r.albumKey, { ...r, count: 0 });
      albums.get(r.albumKey).count++;
    }
    const ranked = map => [...map.values()].sort((a,b) => b.count - a.count || a.name.localeCompare(b.name, "zh-CN"));
    return { recordings, visible, albums: [...albums.values()], partners: ranked(partners), composers: ranked(composers) };
  }

  function performerRecordingRow(item, albumMode) {
    const row = guideEl("article", "credit-record");
    const openAlbum = () => openClassicalAlbumDetail({
      classicalKey: item.albumKey, title: item.album, cover: item.cover, performerLine: item.performerLine
    });
    const openWork = () => showClassicalWork(item, item.firstTrackId);
    const title = albumMode ? item.album : guideDisplayTitle(item) || item.title;
    const cover = guideButton("credit-art", "", item.albumKey ? openAlbum : openWork);
    cover.appendChild(shelfCover(item.cover, item.album || title, false));
    cover.setAttribute("aria-label", item.albumKey ? "查看专辑 · " + item.album : "查看作品 · " + title);
    const text = guideButton("credit-text", "", albumMode ? openAlbum : openWork);
    const line = albumMode ? [item.label, recordingDateText(item), item.count + " 份录音"]
      : [item.composer && splitBilingualName(item.composer).primary, item.rehearsal && "排练", item.album, recordingDateText(item)];
    text.append(guideEl("strong", "", title), guideEl("small", "", line.filter(Boolean).join(" · ")));
    row.append(cover, text);
    if (albumMode) {
      row.appendChild(guideButton("guide-link", "查看专辑", openAlbum));
    } else {
      const play = guideButton("icon-btn shelf-play", "", () => playClassicalWork(play, () => item));
      play.innerHTML = '<svg class="icon"><use href="#i-play"/></svg>';
      play.setAttribute("aria-label", "播放 · " + title + " · " + item.album);
      row.append(guideEl("span", "credit-time", classicalDuration(item.duration)), play);
    }
    return row;
  }

  function renderPerformerCatalogue(host, profile, query, rev, nav) {
    const state = classicalWebState;
    const view = performerCatalogue(profile, state, query);
    const albumMode = state.tab === "albums";
    const set = patch => { Object.assign(classicalWebState, patch); loadLibrary(); };
    const { primary, secondary } = splitBilingualName(profile.name);
    $("librarySearchInput").placeholder = "在参演录音中搜索";
    $("libraryCountText").textContent = "演绎者档案";
    const bio = artistBioFor(profile);
    if (bio) renderArtistBio(host, profile, bio, view, nav);
    else {
      const hero = guideEl("section", "credit-hero");
      const art = guideEl("div", "credit-stack");
      const covers = [...new Set(view.recordings.map(r => r.cover).filter(Boolean))].slice(0, 3);
      for (const cover of covers.reverse()) art.appendChild(shelfCover(cover, primary, false));
      if (!covers.length) art.appendChild(shelfCover(profile.cover, primary, false));
      const info = guideEl("div", "credit-info");
      const line = guideEl("div", "ed-eyebrow", profile.role || "演绎者");
      line.appendChild(guideButton("guide-link", "返回名录", () => nav({ tab: "performers", role: state.role })));
      info.append(line, guideEl("h2", "", primary));
      if (secondary) info.appendChild(guideEl("div", "ed-orig", secondary));
      const stats = [new Set(view.recordings.map(r => r.key)).size + " 部作品",
        view.recordings.length + " 份录音", profile.albumCount + " 张专辑"];
      info.appendChild(guideEl("p", "", stats.join("　·　")));
      hero.append(art, info);
      host.appendChild(hero);
    }

    function facet(label, choices, field) {
      if (!choices.length && !state[field]) return;
      const box = guideEl("div", "credit-facet");
      box.appendChild(guideEl("span", "", label));
      const buttons = guideEl("div", "credit-options");
      const selected = choices.find(x => x.key === state[field]);
      const top = choices.slice(0, 4);
      if (selected && !top.includes(selected)) top.splice(3, 1, selected);
      for (const item of top) {
        const active = item === selected;
        const button = guideButton("ed-link-pill", splitBilingualName(item.name).primary,
          () => set({[field]: active ? "" : item.key}));
        button.title = [item.name, item.role, item.count + " 份录音"].filter(Boolean).join(" · ");
        button.setAttribute("aria-pressed", String(active));
        button.appendChild(guideEl("span", "pill-sub", item.count));
        buttons.appendChild(button);
      }
      if (choices.length > top.length) {
        const more = guideEl("select", "credit-more");
        more.setAttribute("aria-label", label + " · 全部");
        more.add(new Option("全部 " + choices.length, ""));
        for (const c of choices) more.add(new Option(c.name + " · " + c.count, c.key));
        more.onchange = () => set({ [field]: more.value });
        buttons.appendChild(more);
      }
      if (selected) {
        const partner = field === "partnerKey";
        const open = guideButton("guide-link credit-open", "查看" + splitBilingualName(selected.name).primary + "档案",
          () => nav({ tab: "works", [partner ? "performerKey" : "composerKey"]: selected.key }));
        buttons.appendChild(open);
      }
      box.appendChild(buttons);
      host.appendChild(box);
    }
    facet("合作演绎", view.partners, "partnerKey");
    facet("常演作曲家", view.composers, "repertoireKey");
    const head = guideEl("div", "credit-tabs");
    for (const [tab, caption] of [["works", "录音 " + view.visible.length], ["albums", "专辑 " + view.albums.length]]) {
      const button = guideButton("classical-tab-btn" + (state.tab === tab ? " active" : ""), caption, () => set({tab}));
      button.setAttribute("aria-current", String(state.tab === tab));
      head.appendChild(button);
    }
    if (state.partnerKey || state.repertoireKey || query) {
      head.appendChild(guideButton("guide-link", "清除筛选", () => {
        $("librarySearchInput").value = "";
        set({partnerKey: "", repertoireKey: ""});
      }));
    }
    const list = guideEl("div", "credit-recordings");
    host.append(head, list);
    const results = albumMode ? view.albums : view.visible;
    if (!results.length) list.appendChild(guideEl("p", "guide-empty", "当前条件下没有匹配的录音。"));
    else paintShelf(list, results, rev, item => performerRecordingRow(item, albumMode));
  }
