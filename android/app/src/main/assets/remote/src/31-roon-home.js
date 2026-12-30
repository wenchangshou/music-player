  // 今日听音室. Library snapshots and the current output can belong to
  // different devices. Only the live queue is safe to resume with toggle.
  let homeDiscoverSeed = Math.floor(Date.now() / 3600000);
  let homeRevision = 0;
  let homeTick;
  let homeFeaturedKey = "";
  let homeSelectedShelf = "recentAlbums";

  function homeListeningNow(state, previous, remoteOutput) {
    const live = state?.nowPlaying || state?.queue?.[state.index];
    if (live) return { track: live, queued: true, playing: !!state.playing, live: true };
    if (!previous?.track) return null;
    const queued = !remoteOutput && state?.queueTotal == null && !state?.queue && previous.queueTotal > 0;
    return {
      track: previous.track, queued, playing: queued && !!previous.playing,
      pos: queued ? (previous.positionMs || 0) / 1000 : 0,
      dur: (previous.durationMs || 0) / 1000 || previous.track.duration
    };
  }

  function homeClassical(tab, filter = {}) {
    restoreClassicalRoute(new URLSearchParams());
    libraryTab = "classical";
    Object.assign(classicalWebState, { tab }, filter);
    showView("library");
  }

  function homeLibrary(category, { album, playlist, artist } = {}) {
    // home-discover describes the server library with a unified remote.
    if (unifiedPage && central) setLibraryScope("cloud");
    restoreClassicalRoute(new URLSearchParams());
    libraryTab = "local";
    localSubCat = category;
    localAlphaFilter = "";
    localFilters = createEmptyLocalFilters();
    if (artist) localFilters.artist = artist;
    if (category === "albums") localSortByCat.albums = "added";
    if (lyricsMissingOnly) {
      lyricsMissingOnly = false;
      $("btnLyricsMissing").setAttribute("aria-pressed", "false");
      $("btnLibTools").style.borderColor = $("btnLibTools").style.color = "";
    }
    localSubnavButtons.forEach(b => b.setAttribute("aria-current", String(b.dataset.localCat === category)));
    showView("library", true, !!(album || playlist));
    if (album || playlist) {
      window.scrollTo({ top: 0 });
      if ($("libraryHistoryView")) $("libraryHistoryView").hidden = true;
      if (playlist) openSmartPlaylistDetail(playlist);
      else openAlbumDetail({ ...album, includeClassical: true });
    }
  }

  function homeButton(label, onClick, css = "ghost", icon = "") {
    const button = document.createElement("button");
    button.type = "button";
    button.className = css;
    if (icon) button.innerHTML = `<svg class="icon" aria-hidden="true"><use href="#i-${icon}"/></svg>`;
    if (label) button.append(label);
    button.onclick = onClick;
    return button;
  }

  function homeCover(item, size = 320, lazy = false) {
    const art = document.createElement("span");
    art.className = "home-art";
    art.setAttribute("aria-hidden", "true");
    const image = document.createElement("img");
    image.alt = "";
    art.append(image);
    applyArtwork(art, image, getArtworkUrl(item, size), item.title || item.name);
    if (lazy) image.loading = "lazy";
    return art;
  }

  function homeText(tag, text) {
    const el = document.createElement(tag);
    el.textContent = text;
    el.title = text;
    return el;
  }

  function homeFeature(host, catalogue, album) {
    const works = (catalogue.spotlight?.length ? catalogue.spotlight : catalogue.works || []).filter(w => w?.key && w.title);
    const composers = (catalogue.composers || []).filter(c => c?.key && c.name);
    const items = works.length ? works : composers.length ? composers.slice(0, 8) : album ? [album] : [];
    if (!items.length) return false;
    const day = new Date().getDate() - 1;
    let i = items.findIndex(w => w.key === homeFeaturedKey);
    if (i < 0) i = day % items.length;
    host.className = "home-feature";
    host.innerHTML = '<div class="home-score"></div><div class="home-feature-copy" aria-live="polite"></div><div class="home-flip"></div>';
    const copy = host.querySelector(".home-feature-copy");
    const pager = host.querySelector(".home-flip");
    const position = document.createElement("span");
    function paint() {
      const item = items[i];
      const work = !!works.length;
      const isAlbum = item === album;
      if (!isAlbum) homeFeaturedKey = item.key;
      const name = splitBilingualName(work ? item.composer : item.name);
      const title = work ? guideDisplayTitle(item) : item.title || name.primary;
      const composer = work ? item.composerKey : item.key;
      const profile = () => homeClassical("works", { composerKey: composer });
      const open = isAlbum ? () => homeLibrary("albums", { album })
        : work ? () => homeClassical("works", { workKey: item.key }) : profile;
      const artwork = homeButton("", open, "home-sleeve");
      artwork.setAttribute("aria-label", "查看" + title);
      const art = homeCover(item, 640);
      art.dataset.letter = isAlbum ? letterOf(title) : name.primary;
      artwork.append(art);
      host.querySelector(".home-score").replaceChildren(artwork);
      const label = homeText("div", isAlbum ? "唱片推荐" : work ? "古典选听" : "作曲家选听");
      label.className = "home-caption";
      if (work && composer) label.append(homeButton(name.primary, profile, "home-credit"));
      const heading = document.createElement("h3");
      const detail = homeButton(title, open, "home-feature-title");
      detail.title = title;
      heading.append(detail);
      const credit = isAlbum ? item.artist : work ? item.performerLine : name.secondary;
      const facts = isAlbum ? [item.count && item.count + " 首曲目", item.year, item.audioBadge] : work
        ? [item.movementCount && item.movementCount + " 乐章", classicalDuration(item.duration), item.year, item.hiRes && "Hi-Res"]
        : [item.era, item.years, item.workCount && item.workCount + " 部作品"];
      const actions = document.createElement("div");
      actions.className = "home-actions";
      if (work) {
        const play = homeButton("整部播放", () => playClassicalWork(play, () => item), "primary", "play");
        actions.append(play, homeButton(item.versionCount > 1 ? `对比 ${item.versionCount} 个版本` : "查看乐章", open, "subtle"));
      } else if (isAlbum) actions.append(homeButton("查看专辑", open, "primary", "album"));
      else actions.append(homeButton("查看作品", open, "primary", "classical"));
      copy.replaceChildren(label, heading);
      if (credit) copy.append(homeText("p", credit));
      copy.append(homeText("small", facts.filter(Boolean).join(" · ")), actions);
      position.textContent = `${i + 1} / ${items.length}`;
    }
    if (items.length > 1) {
      const step = (delta, label) => {
        const b = homeButton("", () => { i = (i + items.length + delta) % items.length; paint(); }, "icon-btn", "back");
        b.setAttribute("aria-label", label);
        return b;
      };
      pager.append(step(-1, "上一条古典选听"), position, step(1, "下一条古典选听"));
    }
    paint();
    return true;
  }

  function homeClassicalIndex(nav, catalogue) {
    const stats = catalogue.stats || {};
    const links = [
      ["古典音乐馆", "composers", null, {}, "classical"],
      ["作品图鉴", "guide"],
      ["作曲家", "composers", stats.composers],
      ["演绎者", "performers", stats.performers],
      ["多版本作品", "works", catalogue.focusCounts?.multiOnly?.works, { multiOnly: true, sort: "versions" }]
    ];
    nav.replaceChildren();
    for (const [name, tab, count, filters, icon] of links) {
      const button = homeButton(name, () => homeClassical(tab, filters), "ghost", icon);
      if (count > 0) button.append(homeText("span", Number(count).toLocaleString()));
      nav.append(button);
    }
  }

  function homeContinue(host, previous, alternative) {
    let lastKey = null;
    function update() {
      const now = homeListeningNow(lastState, previous, central);
      const track = now?.track || alternative;
      host.hidden = !track;
      if (!track) { lastKey = null; return; }
      const key = [pieceKey(track), track.title, now?.live, now?.playing, now?.queued].join("|");
      if (key !== lastKey) {
        lastKey = key;
        const label = !now ? "唱片推荐" : now.playing ? "正在聆听" : now.queued ? "继续聆听" : "上次聆听";
        const head = homeText("h3", label);
        head.append(homeButton("最近播放", () => {
          restoreClassicalRoute(new URLSearchParams());
          libraryTab = "recent";
          showView("library");
        }));
        const jump = () => {
          if (!now) return homeLibrary("albums", { album: track });
          const current = homeListeningNow(lastState, previous, central);
          if (!current || pieceKey(current.track) !== pieceKey(track)) return update();
          if (!current.queued) playTracks([track]);
          else if (!current.playing) togglePlay();
          showView("player");
        };
        const row = homeButton("", jump, "home-now-song");
        const meta = document.createElement("span");
        meta.append(homeText("strong", track.title || "未命名曲目"), homeText("small", [track.artist, track.album].filter(Boolean).join(" · ")));
        row.append(homeCover(track), meta);
        const progress = document.createElement("div");
        progress.className = "home-progress";
        progress.innerHTML = '<progress max="1" aria-label="播放进度"></progress><span></span>';
        progress.hidden = true;
        const labelPlay = !now ? "查看专辑" : now.playing ? "播放舞台" : now.queued ? "继续播放" : "重新播放";
        const play = homeButton(labelPlay, jump, "subtle", !now ? "album" : now.playing ? "player" : "play");
        play.id = "btnHomeResume";
        host.replaceChildren(head, row, progress, play);
      }
      if (now) {
        const { pos, dur } = now.live ? livePlaybackProgress() : now;
        const meter = host.querySelector(".home-progress");
        meter.hidden = !(dur > 0 && now.queued);
        if (!meter.hidden) {
          meter.querySelector("progress").value = Math.max(0, Math.min(pos / dur, 1));
          meter.querySelector("span").textContent = formatTime(pos) + " / " + formatTime(dur);
        }
      }
    }
    update();
    clearInterval(homeTick);
    homeTick = setInterval(() => {
      if (activeView !== "home" || !host.isConnected) clearInterval(homeTick);
      else if (!document.hidden) update();
    }, 1000);
  }

  function homeAlbums(host, library) {
    const shelves = [
      ["recentAlbums", "最近入库"],
      ["dustyGems", "尘封好碟"],
      ["unplayedAlbums", "未听专辑"],
    ].filter(([key]) => library[key]?.length);
    if (!shelves.length) return;
    if (!shelves.some(([key]) => key === homeSelectedShelf)) homeSelectedShelf = shelves[0][0];
    host.hidden = false;
    host.innerHTML = '<div class="home-shelf-top"><div></div><div></div></div><div class="home-records"></div>';
    const [tabs, actions, grid] = host.querySelectorAll(".home-shelf-top > div, .home-records");
    const shuffle = homeButton("换一批", async () => {
      shuffle.disabled = true;
      try {
        const res = await call("library", { action: "home-discover", seed: Math.floor(Math.random() * 1e9) });
        if (!grid.isConnected) return;
        if (res.unplayedAlbums?.length) library.unplayedAlbums = res.unplayedAlbums;
        if (res.dustyGems?.length) library.dustyGems = res.dustyGems;
        if (res.spotlights?.length) {
          library.spotlights = res.spotlights;
          const spHost = document.querySelector("#homeDiscoverBody .home-spotlights");
          if (spHost) homeSpotlights(spHost, library.spotlights);
        }
        paint();
      } catch (err) { toast(err.message || "暂时无法更换专辑", "i-info"); }
      finally { shuffle.disabled = false; }
    }, "ghost", "refresh");
    actions.append(shuffle, homeButton("全部专辑", () => homeLibrary("albums"), "ghost home-more", "back"));
    function paint() {
      [...tabs.children].forEach((btn, i) => btn.setAttribute("aria-pressed", String(shelves[i][0] === homeSelectedShelf)));
      shuffle.hidden = homeSelectedShelf !== "unplayedAlbums" && homeSelectedShelf !== "dustyGems";
      grid.replaceChildren();
      for (const album of library[homeSelectedShelf]) {
        const card = homeButton("", () => homeLibrary("albums", { album }), "home-album");
        card.append(homeCover(album, 320, true), homeText("strong", album.title || "未命名专辑"),
          homeText("small", [album.artist, album.year].filter(Boolean).join(" · ")));
        if (album.gemTag) {
          const pill = homeText("span", album.gemTag);
          pill.className = "home-gem-tag";
          card.append(pill);
        }
        grid.append(card);
      }
      grid.scrollLeft = 0;
    }
    for (const [key, title] of shelves) {
      tabs.append(homeButton(title, () => { homeSelectedShelf = key; paint(); }, "home-tab"));
    }
    paint();
  }

  function homeSpotlights(host, spotlights) {
    if (!host) return;
    host.replaceChildren();
    if (!Array.isArray(spotlights) || !spotlights.length) {
      host.hidden = true;
      return;
    }
    host.hidden = false;
    for (const sp of spotlights) {
      if (!sp?.albums?.length) continue;
      const sec = document.createElement("section");
      const head = document.createElement("div");
      head.className = "home-spotlight-head";
      const h3 = homeText("h3", sp.title || "馆藏漫游");
      const sub = homeText("small", sp.subtitle || "");
      head.append(h3, sub);
      const grid = document.createElement("div");
      grid.className = "home-records";
      for (const album of sp.albums) {
        const card = homeButton("", () => homeLibrary("albums", { album }), "home-album");
        card.append(
          homeCover(album, 320, true),
          homeText("strong", album.title || "未命名专辑"),
          homeText("small", [album.artist, album.year].filter(Boolean).join(" · "))
        );
        grid.append(card);
      }
      sec.append(head, grid);
      host.append(sec);
    }
  }

  function homeCollections(host, playlists, artists) {
    host.replaceChildren();
    if (playlists.length) {
      const section = document.createElement("section");
      section.innerHTML = "<h3>智能歌单</h3><div class='home-mixes'></div>";
      const grid = section.lastElementChild;
      for (const item of playlists) {
        const button = homeButton("", () => homeLibrary("playlists", { playlist: item }), "home-mix");
        button.title = item.subtitle || item.title;
        const copy = document.createElement("span");
        copy.append(homeText("strong", item.title), homeText("small", item.count + " 首曲目"));
        button.append(homeCover(item, 160, true), copy);
        grid.append(button);
      }
      host.append(section);
    }
    if (artists?.length) {
      const section = document.createElement("section");
      section.innerHTML = "<h3>常听艺人<small>近 30 天</small></h3><div class='home-chart'></div>";
      artists.forEach((artist, i) => {
        const button = homeButton("", () => homeLibrary("albums", { artist: artist.name }), "home-rank");
        button.append(homeText("span", String(i + 1).padStart(2, "0")), homeText("strong", artist.name), homeText("small", artist.plays + " 次"));
        section.lastElementChild.append(button);
      });
      host.append(section);
    }
  }

  async function homeLibraryData() {
    try {
      const res = await call("library", { action: "home-discover", seed: homeDiscoverSeed });
      if (res?.libraryStats || res?.recentAlbums || res?.continueListening) return res;
    } catch (err) {
      if (webPlayerMode || unifiedPage) throw err;
    }
    // Older paired players support the local album catalogue only.
    const local = await call("library", { action: "local", category: 1, limit: 8, sort: "added" });
    return {
      libraryStats: { albums: local.total },
      recentAlbums: (local.groups || []).map(a => ({ ...a, artist: a.artist || a.detail, isLocal: true }))
    };
  }

  async function loadHomeDiscover(forceSeed = null) {
    const body = $("homeDiscoverBody");
    if (!body) return;
    const rev = ++homeRevision;
    clearInterval(homeTick);
    if (forceSeed != null) homeDiscoverSeed = forceSeed;
    body.innerHTML = `
      <header class="home-head">
        <div class="page-title-group"><h2>今日听音室</h2><small></small></div>
        <div class="home-tools"></div>
      </header>
      <section class="personal-home" aria-label="我的音乐" hidden></section>
      <section class="home-front" aria-label="选听与播放">
        <div class="home-feature home-wait" role="status">正在整理今日选听…</div>
        <div class="home-now" hidden></div>
      </section>
      <nav class="home-index" aria-label="古典音乐馆"></nav>
      <section class="home-shelf" hidden aria-label="专辑"></section>
      <div class="home-spotlights" hidden aria-label="年代与厂牌漫游"></div>
      <div class="home-lower"></div>
      <div class="home-stats"></div>`;
    const find = selector => body.querySelector(selector);
    find("header small").textContent = new Date().toLocaleDateString("zh-CN", { month: "long", day: "numeric", weekday: "long" });
    const tools = find(".home-tools");
    for (const [id, title, icon, handler] of [
      ["QuickJump", "快速找歌", "search", () => openQuickSearchModal()],
      ["OpenHistory", "聆听历史", "refresh", () => homeLibrary("history")],
      ["Poster", "听音报告", "insights", () => openListeningPosterModal(30)],
      ["MoodPlaylist", "心境歌单", "sparkles", () => openMoodPlaylistStudio()]
    ]) {
      const button = homeButton(title, handler, id === "MoodPlaylist" ? "subtle" : "ghost", icon);
      button.id = "btnHome" + id;
      button.title = title;
      button.setAttribute("aria-label", title);
      tools.append(button);
    }
    homeClassicalIndex(find(".home-index"), {});
    body.setAttribute("aria-busy", "true");
    if (webPlayerMode || unifiedPage) loadPersonalHome(find(".personal-home"));
    const smart = loadSmartPlaylists(true);
    const [music, classical] = await Promise.allSettled([
      homeLibraryData().then(library => {
        if (rev === homeRevision && activeView === "home") {
          homeAlbums(find(".home-shelf"), library);
          homeSpotlights(find(".home-spotlights"), library.spotlights);
        }
        return library;
      }),
      call("library", { action: "classical", tab: "composers", compact: true })
    ]);
    if (rev !== homeRevision || activeView !== "home") return;
    body.removeAttribute("aria-busy");
    const library = music.value || {};
    const catalogue = classical.value || {};
    const hero = find(".home-feature");
    const firstAlbum = library.unplayedAlbums?.[0] || library.recentAlbums?.[0];
    hero.removeAttribute("role");
    const hasFeature = homeFeature(hero, catalogue, firstAlbum);
    if (!hasFeature) {
      hero.className = "home-feature home-empty";
      const failed = classical.status === "rejected" || music.status === "rejected";
      const title = failed ? "部分馆藏未能载入" : "欢迎来到听音室";
      const message = failed ? "请检查播放器和曲库连接。" : "添加音源后，这里会展示你的专辑和古典作品。";
      hero.replaceChildren(homeText("h3", title), homeText("p", message));
      if (failed) hero.append(homeButton("重新载入", () => loadHomeDiscover(), "subtle", "refresh"));
      else if (isStreamingServerMode()) hero.append(homeButton("音源管理", () => openSourcesModal(), "subtle", "folder"));
      else hero.append(homeButton("浏览曲库", () => homeLibrary("albums"), "subtle", "library"));
    }
    homeClassicalIndex(find(".home-index"), catalogue);
    homeContinue(find(".home-now"), library.continueListening, catalogue.stats?.works ? firstAlbum : null);
    const stats = library.libraryStats || {};
    const footer = find(".home-stats");
    if (hasFeature && (music.status === "rejected" || classical.status === "rejected")) {
      footer.append(music.status === "rejected" ? "曲库暂时不可用" : "古典馆暂时不可用", homeButton("重试", () => loadHomeDiscover(), "ghost", "refresh"));
    } else {
      for (const [value, label] of [[stats.albums, " 张专辑"], [stats.tracks, " 首曲目"], [stats.hiresCount, " 首 Hi-Res / DSD"], [stats.unplayedCount, " 首未听"]]) {
        if (value != null) footer.append(homeText("span", Number(value).toLocaleString() + label));
      }
    }
    const playlists = await smart;
    if (rev === homeRevision && activeView === "home") {
      homeCollections(find(".home-lower"), playlists.filter(p => p.count > 0), library.topArtists);
    }
  }

  $("tabNavHome")?.addEventListener("click", () => showView("home"));
