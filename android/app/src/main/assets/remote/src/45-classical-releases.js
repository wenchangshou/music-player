  // Only an identity resolved by the serving library can bind a disc.
  const discIndex = new Map(classicalReleases.map(d => [d.id, d]));
  function discFor(row) {
    const disc = discIndex.get(row.releaseId);
    return disc && (!row.label || guideFold(row.label) === guideFold(disc.label)) ? disc : null;
  }

  function recordingDateText(row) {
    const recorded = discFor(row)?.recorded;
    return [recorded && "专辑录音 " + recorded, row.year && String(row.year) !== recorded && "标签年份 " + row.year]
      .filter(Boolean).join(" · ");
  }

  function discDecades(recorded) {
    if (!recorded) return ["unknown"];
    const years = new Set();
    for (const part of recorded.split("、")) {
      const [start, end = start] = part.split("–").map(Number);
      for (let decade = Math.floor(start / 10) * 10; decade <= end; decade += 10) years.add(String(decade));
    }
    return [...years];
  }

  function appendDiscNote(host, row) {
    const disc = discFor(row);
    if (!disc) return;
    const note = guideEl("div", "disc-note", disc.note || "");
    for (const [caption, url] of [["唱片资料 ↗", disc.source], ["录音资料 ↗", disc.recordedSource]]) {
      if (!/^https:\/\//i.test(url)) continue;
      const a = guideEl("a", "", caption);
      a.href = url;
      a.rel = "noopener noreferrer";
      a.target = "_blank";
      note.appendChild(a);
    }
    host.appendChild(note);
  }

  function discMatches(row, query, label, decade) {
    if (!row.label || (label && label !== row.label)) return false;
    const disc = discFor(row);
    if (decade && !discDecades(disc?.recorded).includes(decade)) return false;
    const aliases = { "Deutsche Grammophon": "DG 德意志留声机", "Sony Classical": "索尼古典",
      "Warner Classics": "华纳古典", "Decca Classics": "迪卡", "RCA Red Seal": "红印" };
    const words = [row.label, aliases[row.label], row.title, row.performerLine, row.composer, row.year,
      disc?.recorded, ...(disc?.artists || [])].map(guideFold);
    return query.split(/\s+/).map(guideFold).every(t => words.some(w => w.includes(t)));
  }

  function renderClassicalReleases(container, albums, query, navigate) {
    $("librarySearchInput").placeholder = "搜索厂牌、专辑、演绎者或年份";
    const { discLabel, discDecade } = classicalWebState;
    const all = albums.filter(a => a.label);
    const labels = new Map();
    const decades = new Set();
    for (const a of all) {
      labels.set(a.label, (labels.get(a.label) || 0) + 1);
      for (const decade of discDecades(discFor(a)?.recorded)) decades.add(decade);
    }
    const rows = all.filter(a => discMatches(a, query, discLabel, discDecade));
    rows.sort((a,b) => (discFor(a)?.recorded || "z").localeCompare(discFor(b)?.recorded || "z"));
    $("libraryCountText").textContent = new Set(rows.map(a => a.label)).size + " 家厂牌 · " + rows.length + " 张专辑";
    const bar = guideEl("div", "disc-filters");
    function select(key, title, choices) {
      const control = guideEl("select", "");
      control.setAttribute("aria-label", title);
      control.add(new Option(title, ""));
      const current = classicalWebState[key];
      if (current && !choices.some(([v]) => v === current)) choices.push([current, current]);
      for (const [v, text] of choices) control.add(new Option(text, v));
      control.value = current || "";
      control.onchange = () => { classicalWebState[key] = control.value; loadLibrary(); };
      bar.appendChild(control);
    }
    select("discLabel", "全部厂牌", [...labels].sort((a,b) => b[1]-a[1]).map(([k,n]) => [k, k + " · " + n]));
    select("discDecade", "全部录音年代", [...decades].sort().map(d => [d, d === "unknown" ? "录音时间待考" : d + " 年代"]));
    if (query || discLabel || discDecade) bar.appendChild(guideButton("subtle", "重置", () => navigate({ tab:"labels" })));
    container.appendChild(bar);
    if (!rows.length) {
      container.appendChild(guideEl("p", "disc-caption", all.length ? "没有符合条件的唱片" : "当前曲库尚无厂牌资料"));
      return;
    }
    const list = guideEl("div", "disc-list");
    for (const row of rows) {
      const card = guideEl("article", "disc-item");
      const open = () => openClassicalAlbumDetail({ ...row, classicalKey:row.key });
      const art = guideButton("disc-art", "", open);
      art.setAttribute("aria-label", "查看 " + row.title);
      art.appendChild(shelfCover(row.cover, row.title, false));
      const copy = guideEl("div", "disc-copy");
      copy.append(guideEl("div", "disc-imprint", row.label), guideButton("disc-title", row.title, open),
        guideEl("div", "disc-caption", [row.performerLine, recordingDateText(row), row.trackCount && row.trackCount + " 轨"].filter(Boolean).join(" · ")));
      appendDiscNote(copy, row);
      card.append(art, copy);
      list.appendChild(card);
    }
    container.appendChild(list);
  }
