  // Keep the catalogue key as the navigation and playback identity. Only
  // names explicitly supplied by the offline directory may bind a portrait.
  function buildArtistIndex(profiles) {
    const names = new Map();
    for (const profile of profiles) {
      const keys = new Set([profile.name, profile.latin, ...(profile.aliases || [])].map(guideFold));
      for (const key of keys) if (key) names.set(key, names.has(key) ? null : profile);
    }
    return names;
  }

  const artistNameIndex = buildArtistIndex(classicalArtists);

  function artistBioFor(row, index = artistNameIndex) {
    const byKey = index.get(guideFold(row.key));
    const byName = index.get(guideFold(row.name));
    if (byKey && byName && byKey !== byName) return null;
    return byKey || byName || null;
  }

  function artistSearchProfiles(query) {
    const tokens = query.trim().split(/\s+/).map(guideFold).filter(Boolean);
    if (!tokens.length) return [];
    return classicalArtists.filter(a => {
      const words = [a.latin, a.name, a.role, a.origin, ...a.aliases].map(guideFold);
      return tokens.every(t => words.some(w => w.includes(t)));
    });
  }

  function addArtistMatches(found, directory, profiles) {
    const matches = new Map(found.map(p => [p.key, p]));
    for (const p of directory) if (profiles.includes(artistBioFor(p))) matches.set(p.key, p);
    return [...matches.values()];
  }

  function artistArtwork(bio, size) {
    const holder = guideEl("span", "artist-photo " + size, bio.name[0]);
    holder.setAttribute("aria-hidden", "true");
    if (!bio.image) return holder;
    const img = guideEl("img", "");
    img.alt = "";
    img.loading = size === "feature" ? "eager" : "lazy";
    img.style.objectPosition = "50% " + (bio.image.position ?? 50) + "%";
    img.onerror = () => img.remove();
    img.src = "/classical/portraits/artist_" + bio.id + "." + (bio.image.ext || "jpg");
    holder.appendChild(img);
    return holder;
  }

  function profileSources(bio) {
    const details = guideEl("details", "artist-sources");
    const links = guideEl("div", "");
    function add(label, url) {
      if (!/^https?:\/\//.test(url)) return;
      const link = guideEl("a", "", label);
      link.href = url;
      link.target = "_blank";
      link.rel = "noopener noreferrer";
      links.appendChild(link);
    }
    details.appendChild(guideEl("summary", "", "资料与图片来源"));
    if (bio.image?.credit) details.appendChild(guideEl("p", "", bio.image.credit));
    add(bio.role === "乐团" ? "乐团资料" : "生平资料", bio.source);
    if (bio.image) {
      add("图片原页", bio.image.url);
      add(bio.image.license, bio.image.licenseUrl);
    }
    details.appendChild(links);
    return details;
  }

  function artistSelection(bio, candidates) {
    if (!bio.pick) return null;
    return candidates.find(r => !r.rehearsal && r.workKey === bio.pick.workKey &&
      (!bio.pick.movements || bio.pick.movements === r.movementCount) &&
      r.firstTrackId && r.recordingKey) || null;
  }

  // A compact row only carries the track count. Recheck the exact edition
  // before replacing playback, since the library may have changed meanwhile.
  function verifyArtistTake(pick, artistKey, detail, tracks) {
    if (detail.key !== pick.workKey || String(pick.firstTrackId) !== String(tracks[0]?.id)) return false;
    const version = detail.performances.find(p => p.recordingKey === pick.recordingKey && p.tracks === tracks);
    if (!version || version.rehearsal || !version.credits?.some(c => c.key === artistKey)) return false;
    const ids = recordingTrackIds(tracks);
    if (!ids || ids.length !== pick.movementCount || new Set(ids).size !== ids.length) return false;
    const work = guideEntryForRecording(detail)?.work;
    return !work?.movements || classicalCoverage(version, work).status === "complete";
  }

  function renderArtistBio(host, profile, bio, view, nav) {
    const hero = guideEl("section", "artist-story");
    const figure = guideEl("figure", "");
    figure.appendChild(artistArtwork(bio, "feature"));
    if (bio.image?.subject) figure.appendChild(guideEl("figcaption", "", bio.image.subject));
    const info = guideEl("div", "artist-info");
    const eyebrow = guideEl("div", "ed-eyebrow");
    eyebrow.append(guideEl("span", "", [bio.role, bio.origin, bio.years].join("　/　")),
      guideButton("guide-link", "返回名录", () => nav({tab: "performers", role: classicalWebState.role})));
    info.append(eyebrow, guideEl("h2", "ed-title", bio.name), guideEl("div", "ed-orig", bio.latin),
      guideEl("p", "artist-intro", bio.bio));
    const meta = guideEl("div", "artist-meta");
    meta.append(guideEl("span", "", [profile.workCount + " 部作品", view.recordings.length + " 份录音",
      profile.albumCount + " 张专辑"].join(" · ")), profileSources(bio));
    const cue = guideEl("div", "artist-cue");
    cue.append(guideEl("strong", "", "聆听提示"), guideEl("span", "", bio.listen));
    const pick = artistSelection(bio, view.visible);
    if (pick) {
      const play = guideButton("primary", bio.pick.title, () => playClassicalWork(play, () => pick,
        (detail, tracks) => verifyArtistTake(pick, profile.key, detail, tracks)));
      play.insertAdjacentHTML("afterbegin", '<svg class="icon"><use href="#i-play"/></svg>');
      play.setAttribute("aria-label", "播放 " + bio.pick.title + " · " + bio.name);
      play.title = pick.album || pick.title;
      cue.appendChild(play);
    }
    hero.append(figure, info, meta, cue);
    host.appendChild(hero);
  }

  function appendArtistGallery(host, people, open) {
    const map = new Map();
    for (const p of people) {
      const bio = artistBioFor(p);
      if (bio && !map.has(bio)) map.set(bio, p);
    }
    if (!map.size) return;
    const grid = guideEl("div", "artist-gallery");
    const head = guideEl("div", "classical-section-head guide-section artist-gallery-heading");
    head.append(guideEl("h3", "", "人物与乐团"), guideEl("span", "", map.size + " 份档案"));
    const expand = guideButton("guide-link", "", () => {
      classicalWebState.galleryOpen = !classicalWebState.galleryOpen;
      syncRouteToHash(true);
      toggle();
    });
    function toggle() {
      const all = !!classicalWebState.galleryOpen;
      grid.classList.toggle("expanded", all);
      expand.textContent = all ? "收起" : "展开全部";
      expand.setAttribute("aria-expanded", String(all));
    }
    toggle();
    head.appendChild(expand);
    for (const bio of classicalArtists) {
      const p = map.get(bio);
      if (!p) continue;
      const card = guideButton("artist-card", "", () => open(p));
      card.setAttribute("aria-label", "查看档案 · " + bio.name);
      const primary = splitBilingualName(p.name).primary;
      card.append(artistArtwork(bio, "tile"), guideEl("strong", "", primary),
        guideEl("small", "", bio.role + " · " + p.workCount + " 部作品"));
      grid.appendChild(card);
    }
    const directory = guideEl("div", "classical-section-head guide-section");
    directory.append(guideEl("h3", "", "馆藏演绎者"), guideEl("span", "", "共 " + people.length + " 条"));
    host.append(head, grid, directory);
    const update = () => {
      if (!grid.isConnected) return;
      const visible = getComputedStyle(grid).gridTemplateColumns.split(" ").length;
      expand.hidden = grid.children.length <= visible;
    };
    if (typeof ResizeObserver !== "undefined") {
      const observer = new ResizeObserver(() => grid.isConnected ? update() : observer.disconnect());
      observer.observe(grid);
    }
    requestAnimationFrame(update);
  }
