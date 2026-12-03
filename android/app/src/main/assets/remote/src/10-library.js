  // --- Music Library System ---
  function formatTotalDuration(seconds) {
    if (!seconds || seconds <= 0) return "";
    const h = Math.floor(seconds / 3600);
    const m = Math.floor((seconds % 3600) / 60);
    if (h > 0) return `${h} 小时 ${m} 分钟`;
    return `${m} 分钟`;
  }

  const libNavButtons = document.querySelectorAll("[data-lib]");
  libNavButtons.forEach(btn => {
    btn.addEventListener("click", () => {
      libraryTab = btn.dataset.lib;
      currentCollection = null;
      currentGroup = null;
      currentPlaylist = "";
      detailStack = [];
      currentDetail = null;
      currentDetailTracks = [];
      if (libraryTab === "classical") {
        classicalWebState = { tab: "composers", composerKey: "", performerKey: "", workKey: "" };
        $("librarySearchInput").value = "";
      }
      if (activeView !== "library") {
        showView("library", false, true);
      } else {
        syncNavSelection("library");
      }
      syncRouteToHash();
      loadLibrary();
    });
  });

  const localSubnavButtons = document.querySelectorAll("[data-local-cat]");
  localSubnavButtons.forEach(btn => {
    btn.addEventListener("click", () => {
      localSubnavButtons.forEach(b => b.setAttribute("aria-current", "false"));
      btn.setAttribute("aria-current", "true");
      localSubCat = btn.dataset.localCat;
      $("localCategorySelect").value = "";
      detailStack = [];
      currentDetail = null;
      currentDetailTracks = [];
      currentPlaylist = "";
      syncRouteToHash();
      loadLibrary();
    });
  });

  $("localCategorySelect").addEventListener("change", e => {
    const val = e.target.value;
    if (!val) return;
    localSubnavButtons.forEach(b => b.setAttribute("aria-current", "false"));
    localSubCat = val;
    detailStack = [];
    currentDetail = null;
    currentDetailTracks = [];
    currentPlaylist = "";
    syncRouteToHash();
    loadLibrary();
  });

  async function playTracks(tracks, shuffle = false, index = 0) {
    if (!tracks || !tracks.length) return;
    try {
      const items = tracks.map(t => ({
        id: t.id,
        // Cloud library songs are found in the device's synced cloud catalogue, not its files.
        kind: central && t.fromCloud ? "cloud" : t.kind,
        source: t.source,
        title: t.title,
        artist: t.artist,
        album: t.album,
        cover: t.cover,
        duration: t.duration,
        lossless: t.lossless,
        qualityLabel: t.qualityLabel,
        bitDepth: t.bitDepth,
        sampleRate: t.sampleRate,
      }));
      const res = await call("library", { action: "play-list", tracks: items, shuffle, index });
      if (res && res.queue) renderPlayback(res);
      const title = tracks[index]?.title || tracks[0]?.title;
      toast(shuffle ? "已开始随机播放" : `开始播放「${title}」`);
    } catch (err) {
      toast(`播放失败：${err.message}`, "i-trash");
    }
  }

  function renderStreamingSignInPrompt(platformLabel, errMsg) {
    const box = $("libraryCardsView");
    const list = $("libraryTrackList");
    list.hidden = true;
    box.hidden = false;
    box.replaceChildren();
    const wrap = document.createElement("div");
    wrap.style.cssText = "grid-column:1/-1; max-width:460px; margin:32px auto; padding:26px 24px; border-radius:14px; background:var(--surface); border:1px solid var(--border); text-align:center;";
    wrap.innerHTML = `
      <div style="font-size:16px; font-weight:700; margin-bottom:8px;">连接 ${platformLabel} 无损流媒体</div>
      <p style="font-size:13px; color:var(--muted); line-height:1.6; margin-bottom:16px;"></p>
      <button type="button" class="primary" style="padding:8px 18px;">🌐 配置海外代理与流媒体账号</button>
    `;
    wrap.querySelector("p").textContent = errMsg || `登录 ${platformLabel} 账号后即可在线浏览、无损直放，并一键归档下载至本地目录、WebDAV 或 Samba。`;
    wrap.querySelector("button").addEventListener("click", () => {
      if (typeof openStreamingModal === "function") openStreamingModal();
    });
    box.appendChild(wrap);
  }

  let lastRenderedLibraryKey = "";
  let localFilters = { genre: "", country: "", artist: "", decade: "" };
  let localFacetsCache = null;
  let openFacetField = "";

  const FACET_META = {
    genre: { key: "genres", prefix: "流派", allLabel: "全部流派", useAlbums: true },
    country: { key: "countries", prefix: "国家/地区", allLabel: "全部国家/地区", useAlbums: true },
    artist: { key: "artists", prefix: "歌手", allLabel: "全部歌手", useAlbums: false },
    decade: { key: "decades", prefix: "年代", allLabel: "全部年代", useAlbums: false },
  };

  function hasActiveLocalFilters() {
    return Boolean(localFilters.genre || localFilters.country || localFilters.artist || localFilters.decade);
  }

  function localFilterSignature() {
    return `${localFilters.genre}|${localFilters.country}|${localFilters.artist}|${localFilters.decade}`;
  }

  function facetDisplayValue(field, val) {
    if (!val) return "全部";
    if (val === "__empty__") return "未分类流派";
    const meta = FACET_META[field];
    const items = (localFacetsCache && meta && localFacetsCache[meta.key]) || [];
    const hit = items.find(it => String(it.value || "") === val);
    return (hit && hit.label) ? hit.label : val;
  }

  function closeAllFacetPopovers() {
    openFacetField = "";
    document.querySelectorAll("#facetComboRow .facet-combo").forEach(box => {
      const btn = box.querySelector(".facet-combo-trigger");
      const pop = box.querySelector(".facet-popover");
      if (btn) btn.setAttribute("aria-expanded", "false");
      if (pop) pop.hidden = true;
    });
  }

  function renderFacetPopoverList(field, keyword = "") {
    const box = document.querySelector(`#facetComboRow .facet-combo[data-facet-field="${field}"]`);
    if (!box) return;
    const listEl = box.querySelector(".facet-popover-list");
    if (!listEl) return;
    const meta = FACET_META[field];
    const items = (localFacetsCache && meta && localFacetsCache[meta.key]) || [];
    const q = String(keyword || "").trim().toLowerCase();
    const useAlbums = Boolean(meta && meta.useAlbums && localSubCat === "albums");
    const curVal = localFilters[field] || "";

    const frag = document.createDocumentFragment();
    if (!q) {
      const allOpt = document.createElement("button");
      allOpt.type = "button";
      allOpt.className = "facet-popover-opt";
      allOpt.dataset.optValue = "";
      allOpt.setAttribute("aria-selected", String(!curVal));
      const n = document.createElement("span");
      n.className = "facet-popover-opt-name";
      n.textContent = meta ? meta.allLabel : "全部";
      allOpt.appendChild(n);
      frag.appendChild(allOpt);
    }

    const matched = items.filter(it => {
      if (!q) return true;
      const hay = `${it.label || ""} ${it.value || ""} ${it.search || ""}`.toLowerCase();
      return hay.includes(q);
    });

    for (const it of matched.slice(0, 120)) {
      const val = String(it.value ?? "");
      if (!val) continue;
      const opt = document.createElement("button");
      opt.type = "button";
      opt.className = "facet-popover-opt";
      opt.dataset.optValue = val;
      opt.setAttribute("aria-selected", String(val === curVal));
      const n = document.createElement("span");
      n.className = "facet-popover-opt-name";
      n.textContent = String(it.label || val);
      opt.appendChild(n);
      const cnt = useAlbums && it.albums > 0 ? it.albums : it.count;
      if (cnt > 0) {
        const c = document.createElement("span");
        c.className = "facet-popover-opt-cnt";
        c.textContent = String(cnt);
        opt.appendChild(c);
      }
      frag.appendChild(opt);
    }

    if (q && !matched.length) {
      const customBtn = document.createElement("button");
      customBtn.type = "button";
      customBtn.className = "facet-popover-opt";
      customBtn.dataset.optValue = keyword.trim();
      customBtn.setAttribute("aria-selected", "false");
      const n = document.createElement("span");
      n.className = "facet-popover-opt-name";
      n.textContent = `按「${keyword.trim()}」筛选`;
      customBtn.appendChild(n);
      frag.appendChild(customBtn);
    }

    listEl.replaceChildren(frag);
  }

  function openFacetPopover(field) {
    const wasOpen = openFacetField === field;
    closeAllFacetPopovers();
    if (wasOpen) return;
    const box = document.querySelector(`#facetComboRow .facet-combo[data-facet-field="${field}"]`);
    if (!box) return;
    openFacetField = field;
    const btn = box.querySelector(".facet-combo-trigger");
    const pop = box.querySelector(".facet-popover");
    const input = box.querySelector(".facet-popover-search");
    if (btn) btn.setAttribute("aria-expanded", "true");
    if (pop) pop.hidden = false;
    if (input) input.value = "";
    renderFacetPopoverList(field, "");
    if (input && window.matchMedia && !window.matchMedia("(pointer: coarse)").matches) {
      setTimeout(() => input.focus(), 10);
    }
  }

  function syncLocalFacetBar() {
    const bar = $("localFacetBar");
    if (!bar) return;
    const detailOpen = Boolean($("libraryDetailView") && !$("libraryDetailView").hidden);
    const inSupportedLocal = libraryTab === "local" && !lyricsMissingOnly && (localSubCat === "albums" || localSubCat === "songs") && !detailOpen;
    const hasData = Boolean(localFacetsCache || hasActiveLocalFilters());
    bar.hidden = !(inSupportedLocal && hasData);
    if (bar.hidden) closeAllFacetPopovers();

    for (const field of Object.keys(FACET_META)) {
      const box = document.querySelector(`#facetComboRow .facet-combo[data-facet-field="${field}"]`);
      if (!box) continue;
      const val = localFilters[field] || "";
      const trigger = box.querySelector(".facet-combo-trigger");
      const labelEl = box.querySelector(".facet-combo-label");
      const clearEl = box.querySelector(".facet-combo-clear");
      if (trigger) trigger.classList.toggle("active-filter", Boolean(val));
      if (labelEl) labelEl.textContent = `${FACET_META[field].prefix}：${facetDisplayValue(field, val)}`;
      if (clearEl) clearEl.hidden = !val;
    }
    const resetBtn = $("btnResetLibFilters");
    if (resetBtn) resetBtn.hidden = !hasActiveLocalFilters();

    const chips = $("libGenreChips");
    if (chips) {
      chips.querySelectorAll(".facet-chip").forEach(btn => {
        btn.setAttribute("aria-pressed", String((btn.dataset.genreValue || "") === localFilters.genre));
      });
    }
  }

  function populateLocalFacets(facets) {
    if (!facets || typeof facets !== "object") return;
    localFacetsCache = facets;
    const useAlbums = localSubCat === "albums";
    if (openFacetField) {
      const box = document.querySelector(`#facetComboRow .facet-combo[data-facet-field="${openFacetField}"]`);
      const q = box?.querySelector(".facet-popover-search")?.value || "";
      renderFacetPopoverList(openFacetField, q);
    }

    const chips = $("libGenreChips");
    if (chips) {
      const realGenres = (facets.genres || []).filter(g => g.value && g.value !== "__empty__").slice(0, 14);
      const frag = document.createDocumentFragment();
      if (realGenres.length > 0) {
        const allBtn = document.createElement("button");
        allBtn.type = "button";
        allBtn.className = "facet-chip";
        allBtn.dataset.genreValue = "";
        allBtn.setAttribute("aria-pressed", String(!localFilters.genre));
        allBtn.textContent = "全部流派";
        frag.appendChild(allBtn);
        for (const g of realGenres) {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "facet-chip";
          btn.dataset.genreValue = g.value;
          btn.setAttribute("aria-pressed", String(localFilters.genre === g.value));
          const cnt = useAlbums && g.albums > 0 ? g.albums : g.count;
          btn.textContent = g.label || g.value;
          if (cnt > 0) {
            const cspan = document.createElement("span");
            cspan.className = "chip-count";
            cspan.textContent = String(cnt);
            btn.appendChild(cspan);
          }
          frag.appendChild(btn);
        }
      }
      chips.replaceChildren(frag);
      chips.hidden = !realGenres.length;
    }
  }

  function applyLocalQuickFilter(field, value, targetSubCat = "") {
    if (!["genre", "country", "artist", "decade"].includes(field)) return;
    const val = String(value || "").trim();
    localFilters[field] = localFilters[field] === val ? "" : val;
    closeAllFacetPopovers();
    if (libraryTab !== "local") libraryTab = "local";
    if (targetSubCat && localSubCat !== targetSubCat) {
      localSubCat = targetSubCat;
      localSubnavButtons.forEach(b => b.setAttribute("aria-current", String(b.dataset.localCat === targetSubCat)));
    } else if (localSubCat !== "albums" && localSubCat !== "songs") {
      localSubCat = "albums";
      localSubnavButtons.forEach(b => b.setAttribute("aria-current", String(b.dataset.localCat === "albums")));
    }
    if (detailStack.length > 0) {
      detailStack = [];
      currentDetail = null;
      currentDetailTracks = [];
      $("libraryDetailView").hidden = true;
    }
    if (activeView !== "library") showView("library", false, true);
    syncLocalFacetBar();
    loadLibrary();
  }

  async function loadLibrary(append = false) {
    if (typeof syncLibraryScopeToggle === "function") syncLibraryScopeToggle();
    const rev = ++libraryRevision;
    const nextViewKey = libraryTab === "local"
      ? `local:${localSubCat}:${lyricsMissingOnly ? 1 : 0}:${localFilterSignature()}`
      : libraryTab;
    const switchingTab = !append && Boolean(lastRenderedLibraryKey) && lastRenderedLibraryKey !== nextViewKey;
    if (switchingTab) {
      applyAlbumView($("libraryCardsView"), false);
      $("libraryCardsView").replaceChildren();
      $("libraryTrackList").replaceChildren();
      if ($("libraryCountText")) $("libraryCountText").textContent = "加载中…";
    }
    lastRenderedLibraryKey = nextViewKey;
    syncNavSelection(activeView);
    document.querySelector(".library-header").hidden = false;
    const subnavBar = $("librarySubnavBar") || document.querySelector(".library-subnav-bar");
    subnavBar.hidden = !(libraryTab === "local" || libraryTab === "tidal-collections" || libraryTab === "qobuz");
    syncLocalFacetBar();
    if ($("mobileLibSources")) $("mobileLibSources").hidden = libraryTab === "classical";
    if ($("libToolsWrap")) $("libToolsWrap").hidden = libraryTab !== "local";
    if ($("libToolsMenu")) $("libToolsMenu").hidden = true;
    $("libraryDetailView").hidden = true;
    $("btnLibBack").hidden = !currentCollection && !detailStack.length;
    $("btnDownloadAlbum").hidden = true;
    if ($("btnManageSourcesLib")) $("btnManageSourcesLib").hidden = !isStreamingServerMode() || (libraryTab !== "local" && libraryTab !== "classical");
    if ($("btnStreamingHubLib")) $("btnStreamingHubLib").hidden = !isStreamingServerMode() || !["tidal-favorites", "tidal-collections", "qobuz", "netease"].includes(libraryTab);
    if ($("btnManageSourcesMenu")) $("btnManageSourcesMenu").hidden = !isStreamingServerMode();
    $("localControls").hidden = libraryTab !== "local";
    $("localSubnavPills").hidden = libraryTab !== "local";
    $("btnScanLibrary").hidden = libraryTab !== "local";
    $("tidalControls").hidden = !(libraryTab === "tidal-collections" || libraryTab === "qobuz");
    const showQuickPlayAll = libraryTab !== "classical" && (
      libraryTab === "recent" ||
      libraryTab === "tidal-favorites" ||
      (libraryTab === "local" && (localSubCat === "songs" || lyricsMissingOnly))
    );
    $("btnPlayAllLib").hidden = !showQuickPlayAll;
    $("btnShuffleAllLib").hidden = !showQuickPlayAll;
    if ($("librarySearchInput")) {
      $("librarySearchInput").placeholder = libraryTab === "classical"
        ? "筛选作曲家、作品、指挥或乐团…"
        : "搜索曲目、专辑、艺人、流派或国家…";
    }
    if (libraryTab !== "classical") {
      $("libraryCardsView").style.display = "";
      $("libraryCardsView").classList.remove("shelf-host");
    }

    const previousNext = libraryNext;
    libraryNext = -1;
    $("btnLibMore").hidden = !append;
    $("btnLibMore").disabled = true;
    const libraryMain = document.querySelector(".library-main");
    if (!append) {
      hideLibraryAiBanner();
      libraryOffset = 0;
      libraryMain?.classList.add("is-loading");
    }

    try {
      if (libraryTab === "local" && lyricsMissingOnly) {
        $("libraryTitle").textContent = "缺少歌词的歌曲";
        $("libraryTrackList").hidden = false;
        $("libraryCardsView").hidden = true;
        const res = await call("library", {
          action: "lyrics-missing",
          query: $("librarySearchInput").value.trim(),
          offset: libraryOffset
        });
        if (rev !== libraryRevision) return;
        $("libraryCountText").textContent = `${res.total || 0} 首没有 .lrc 歌词文件`;
        renderTrackRows(res.tracks || [], $("libraryTrackList"), append);
        libraryNext = res.next ?? -1;
      }
      else if (libraryTab === "local") {
        $("localSort").hidden = localSubCat !== "songs";
        $("playlistSelect").hidden = localSubCat !== "songs" && localSubCat !== "playlists";
        $("btnNewPlaylist").hidden = localSubCat !== "playlists";
        $("btnDeletePlaylist").hidden = !currentPlaylist || localSubCat !== "songs";

        if (localSubCat === "songs") {
          $("libraryTitle").textContent = currentPlaylist ? `歌单 · ${currentPlaylist}` : "本地歌曲";
          $("libraryTrackList").hidden = false;
          $("libraryCardsView").hidden = true;
          const req = {
            action: "local",
            query: $("librarySearchInput").value.trim(),
            playlist: currentPlaylist,
            sort: $("localSort").value,
            offset: libraryOffset
          };
          if (localFilters.genre) req.genre = localFilters.genre;
          if (localFilters.country) req.country = localFilters.country;
          if (localFilters.artist) req.artist = localFilters.artist;
          if (localFilters.decade) req.decade = localFilters.decade;
          const res = await call("library", req);
          if (rev !== libraryRevision) return;

          if (res.facets) {
            populateLocalFacets(res.facets);
            syncLocalFacetBar();
          }

          if (res.playlists) {
            localPlaylistsCache = res.playlists;
            const sel = $("playlistSelect");
            sel.innerHTML = `<option value="">全部歌曲</option>` + res.playlists.map(p => `<option value="${p}">${p}</option>`).join("");
            sel.value = currentPlaylist;
          }

          if (res.total !== undefined) {
            $("libraryCountText").textContent = hasActiveLocalFilters() ? `筛选结果 ${res.total} 首` : `共 ${res.total} 首`;
          }
          renderTrackRows(res.tracks || [], $("libraryTrackList"), append);
          libraryNext = res.next ?? -1;
          if (!append && !currentPlaylist && !hasActiveLocalFilters()) {
            updateLibraryAiSearch($("librarySearchInput").value.trim(), res.total ?? (res.tracks || []).length, rev);
          }
        }
        else if (localSubCat === "albums") {
          $("libraryTitle").textContent = "本地专辑";
          $("libraryTrackList").hidden = true;
          $("libraryCardsView").hidden = false;
          const req = {
            action: "local",
            category: 1,
            query: $("librarySearchInput").value.trim(),
            offset: libraryOffset
          };
          if (localFilters.genre) req.genre = localFilters.genre;
          if (localFilters.country) req.country = localFilters.country;
          if (localFilters.artist) req.artist = localFilters.artist;
          if (localFilters.decade) req.decade = localFilters.decade;
          const res = await call("library", req);
          if (rev !== libraryRevision) return;
          if (res.facets) {
            populateLocalFacets(res.facets);
            syncLocalFacetBar();
          }
          if (res.total !== undefined) {
            $("libraryCountText").textContent = hasActiveLocalFilters() ? `筛选结果 ${res.total} 张专辑` : `共 ${res.total} 张专辑`;
          }
          renderAlbumGridCards(res.groups || [], $("libraryCardsView"), undefined, append);
          libraryNext = res.next ?? -1;
        }
        else if (localSubCat === "artists") {
          $("libraryTitle").textContent = "本地艺人";
          $("libraryTrackList").hidden = true;
          $("libraryCardsView").hidden = false;
          const res = await call("library", {
            action: "local",
            category: 3,
            query: $("librarySearchInput").value.trim(),
            offset: libraryOffset
          });
          if (rev !== libraryRevision) return;
          if (res.total !== undefined) {
            $("libraryCountText").textContent = `共 ${res.total} 位艺人`;
          }
          renderArtistGridCards(res.groups || [], $("libraryCardsView"), undefined, append);
          libraryNext = res.next ?? -1;
        }
        else if (localSubCat === "playlists") {
          $("libraryTitle").textContent = "本地歌单";
          $("libraryTrackList").hidden = true;
          $("libraryCardsView").hidden = false;
          const res = await call("library", { action: "local", offset: 0 });
          if (rev !== libraryRevision) return;
          if (res.playlists) localPlaylistsCache = res.playlists;
          renderPlaylistGridCards(localPlaylistsCache, $("libraryCardsView"));
        }
        else if (localSubCat === "ai-recommend") {
          $("libraryTitle").textContent = "✨ 猜你喜欢 · 个性化推荐";
          $("libraryTrackList").hidden = true;
          $("libraryCardsView").hidden = false;
          await executeAiCuratedLibrary(rev);
        }
        else if (localSubCat === "4" || localSubCat === "5" || localSubCat === "6") {
          const catMap = { "4": "专辑艺人", "5": "音乐流派", "6": "发行年份" };
          const name = catMap[localSubCat] || "分类";
          $("libraryTitle").textContent = `本地 · ${name}`;
          $("libraryTrackList").hidden = true;
          $("libraryCardsView").hidden = false;
          const res = await call("library", {
            action: "local",
            category: parseInt(localSubCat),
            query: $("librarySearchInput").value.trim(),
            offset: libraryOffset
          });
          if (rev !== libraryRevision) return;
          let groups = res.groups || [];
          if (localSubCat === "5") {
            groups = enrichGenreGroups(groups);
          }
          if (res.total !== undefined) {
            $("libraryCountText").textContent = `共 ${groups.length} 个${name}`;
          }
          renderGeneralGroupCards(groups, name, $("libraryCardsView"), append);
          libraryNext = res.next ?? -1;
        }
      }
      else if (libraryTab === "classical") {
        $("libraryTitle").textContent = "古典音乐馆";
        $("libraryTrackList").hidden = true;
        $("libraryCardsView").hidden = false;
        await renderClassicalWebZone(rev);
      }
      else if (libraryTab === "recent") {
        $("libraryTitle").textContent = "最近播放";
        $("libraryTrackList").hidden = false;
        $("libraryCardsView").hidden = true;
        const res = await call("library", { action: "recent" });
        if (rev !== libraryRevision) return;
        renderTrackRows(res.tracks || [], $("libraryTrackList"), false);
      }
      else if (libraryTab === "tidal-favorites") {
        $("libraryTitle").textContent = "TIDAL 收藏歌曲";
        $("libraryTrackList").hidden = false;
        $("libraryCardsView").hidden = true;
        const res = await call("library", { action: "tidal-favorites", offset: libraryOffset });
        if (rev !== libraryRevision) return;
        renderTrackRows(res.tracks || [], $("libraryTrackList"), append);
        libraryNext = res.next ?? -1;
      }
      else if (libraryTab === "tidal-collections") {
        const kind = $("tidalCollectionKind").value;
        const kindNames = { ALBUM: "精选专辑", ARTIST: "热门艺人", PLAYLIST: "官方歌单" };
        $("libraryTitle").textContent = `TIDAL · ${kindNames[kind] || "唱片集"}`;
        $("libraryTrackList").hidden = true;
        $("libraryCardsView").hidden = false;

        const res = await call("library", {
          action: "tidal-collections",
          kind,
          query: $("librarySearchInput").value.trim(),
          offset: libraryOffset
        });
        if (rev !== libraryRevision) return;
        renderCollectionCards(res.collections || [], kind, $("libraryCardsView"));
      }
      else if (libraryTab === "qobuz") {
        const kind = $("tidalCollectionKind").value;
        const kindNames = { ALBUM: "Hi-Res 臻选新碟", ARTIST: "热门艺人", PLAYLIST: "官方歌单" };
        $("libraryTitle").textContent = `Qobuz · ${kindNames[kind] || "唱片集"}`;
        $("libraryTrackList").hidden = true;
        $("libraryCardsView").hidden = false;
        const res = await call("library", {
          action: "qobuz-collections",
          kind,
          query: $("librarySearchInput").value.trim(),
          offset: libraryOffset,
        });
        if (rev !== libraryRevision) return;
        renderCollectionCards(res.collections || [], kind, $("libraryCardsView"));
      }
      else if (libraryTab === "netease") {
        $("libraryTitle").textContent = "网易云音乐 · 推荐与搜索";
        const q = $("librarySearchInput").value.trim();
        if (q) {
          $("libraryTrackList").hidden = false;
          $("libraryCardsView").hidden = true;
          const res = await call("library", { action: "netease-search", query: q, offset: libraryOffset });
          if (rev !== libraryRevision) return;
          renderTrackRows(res.tracks || [], $("libraryTrackList"), append);
        } else {
          $("libraryTrackList").hidden = true;
          $("libraryCardsView").hidden = false;
          const res = await call("library", { action: "netease-recommended" }).catch(() => ({ collections: [] }));
          if (rev !== libraryRevision) return;
          renderCollectionCards(res.collections || [], "PLAYLIST", $("libraryCardsView"));
        }
      }
    } catch (err) {
      if (rev !== libraryRevision) return;
      if (append) libraryNext = previousNext;
      if (webPlayerMode && ["tidal-favorites", "tidal-collections", "qobuz"].includes(libraryTab)) {
        const pName = libraryTab === "qobuz" ? "Qobuz" : "TIDAL";
        renderStreamingSignInPrompt(pName, err.message);
      } else {
        toast(err.message, "i-trash");
      }
    }
    if (rev === libraryRevision) {
      $("btnLibMore").disabled = false;
      $("btnLibMore").hidden = libraryNext < 0;
      document.querySelector(".library-main")?.classList.remove("is-loading");
      if (!append) restoreScrollForView("library");
    }
  }

  $("btnLibMore").addEventListener("click", () => {
    if (libraryNext < 0) return;
    libraryOffset = libraryNext;
    loadLibrary(true);
  });
  let libraryFilterTimer = null;
  $("librarySearchInput").addEventListener("input", () => {
    clearTimeout(libraryFilterTimer);
    libraryFilterTimer = setTimeout(() => {
      if (!currentCollection && !detailStack.length) loadLibrary();
    }, 350);
  });

  // The device plays its own copy of a song, found by id; only NetEase songs, which it cannot
  // look up by id, carry their title, artist and cover.
  function songRequest(track, mode) {
    const request = { action: "song", id: track.id, mode };
    const fromCloud = central && track.fromCloud;
    if (fromCloud || track.kind === "netease" || track.kind === "qobuz" || (webPlayerMode && track.id > 0)) {
      request.track = {
        id: track.id,
        kind: fromCloud ? "cloud" : track.kind,
        source: track.source,
        title: track.title,
        artist: track.artist,
        album: track.album,
        cover: track.cover,
        duration: track.duration,
        lossless: track.lossless,
        qualityLabel: track.qualityLabel,
      };
    }
    return request;
  }

  function renderTrackRows(tracks, container, append = false, queue = tracks) {
    if (!append) container.replaceChildren();
    if (!tracks.length && !append) {
      container.innerHTML = `<li style="text-align:center; padding:40px; color:var(--muted);">暂无曲目</li>`;
      return;
    }
    const frag = document.createDocumentFragment();
    const firstIndex = queue.length - tracks.length;
    tracks.forEach((track, idx) => {
      const li = createTrackRow(track, () => {
        if (queue.length > 1) {
          playTracks(queue, false, firstIndex + idx);
        } else {
          call("library", songRequest(track, "play"))
            .then(res => {
              if (res && res.queue) renderPlayback(res);
              toast(`开始播放「${track.title}」`);
            })
            .catch(err => toast(`播放失败：${err.message}`, "i-trash"));
        }
      });
      frag.appendChild(li);
    });
    container.appendChild(frag);
  }

  function createTrackRow(track, onPlay, options = {}) {
    const li = document.createElement("li");
    li.className = "track-row";
    const isAlbum = !!options.isAlbumView;
    const trackNum = options.trackIndex ?? track.trackNumber;

    li.innerHTML = `
      <div class="track-num" ${!isAlbum ? "hidden" : ""}></div>
      <div class="track-thumb" ${isAlbum ? "hidden" : ""}><img alt=""></div>
      <div class="track-info">
        <div class="track-title-wrap"><span class="track-title"></span></div>
        <div class="track-subtitle"></div>
      </div>
      <div class="track-duration"></div>
      <div class="track-actions">
        <button type="button" class="icon-btn btn-dl-track hover-only" title="下载到手机" hidden><svg class="icon"><use href="#i-download"/></svg></button>
        <button type="button" class="icon-btn btn-lyrics hover-only" title="歌词" hidden><svg class="icon"><use href="#i-lyrics"/></svg></button>
        <button type="button" class="icon-btn btn-add-next hover-only" title="下一首播放"><svg class="icon"><use href="#i-next"/></svg></button>
        <button type="button" class="icon-btn btn-add-fav hover-only" title="喜欢"><svg class="icon"><use href="#i-heart"/></svg></button>
        <button type="button" class="icon-btn btn-add-playlist hover-only" title="加入歌单"><svg class="icon"><use href="#i-plus"/></svg></button>
        <button type="button" class="icon-btn btn-more-actions" title="更多操作" aria-expanded="false">⋯</button>
      </div>
    `;

    if (isAlbum) {
      li.querySelector(".track-num").textContent = trackNum || "";
    } else {
      const cover = getArtworkUrl(track, 160);
      applyArtwork(li.querySelector(".track-thumb"), li.querySelector(".track-thumb img"), cover, track.title);
    }

    const titleWrap = li.querySelector(".track-title-wrap");
    if (track.searchSourceName) titleWrap.prepend(searchSourceBadge(track.searchSourceName));
    li.querySelector(".track-title").textContent = track.title || "未知曲目";
    const regInfo = formatRegionInfo(track);
    if (regInfo) {
      const rb = document.createElement("span");
      rb.className = "badge-tag";
      rb.textContent = regInfo.label;
      rb.title = regInfo.tooltip;
      titleWrap.appendChild(rb);
    }

    const spec = (depth, rate) => depth > 0 && rate > 0 ? `${depth} bit / ${rate / 1000} kHz` : "";
    const tidal = track.kind === "tidal";
    const exact = tidal ? spec(track.bitDepth, track.sampleRate) : "";
    const quality = track.kind === "qobuz" && track.bitDepth
      ? (track.bitDepth > 16 ? `Hi-Res ${track.bitDepth}/${+(track.sampleRate / 1000).toFixed(1)}` : "CD")
      : exact || track.qualityLabel;
    if (tidal && !exact && (isAlbum || quality)) {
      const badge = document.createElement("button");
      badge.type = "button";
      badge.className = "badge-tag";
      badge.textContent = quality || "音质";
      badge.title = "查询 TIDAL 最高可用流的实际位深和采样率";
      badge.addEventListener("click", async event => {
        event.stopPropagation();
        badge.disabled = true;
        badge.textContent = "查询中…";
        try {
          const result = await call("library", { action: "tidal-audio-spec", id: track.id });
          const value = spec(result.bitDepth, result.sampleRate);
          if (!value) {
            toast("TIDAL 未返回这首歌曲的完整音频规格");
            badge.textContent = quality || "音质";
            badge.disabled = false;
            return;
          }
          track.bitDepth = result.bitDepth;
          track.sampleRate = result.sampleRate;
          const label = document.createElement("span");
          label.className = "badge-tag";
          label.textContent = value;
          badge.replaceWith(label);
        } catch (error) {
          badge.textContent = quality || "音质";
          badge.disabled = false;
          toast(`查询音质失败：${error.message}`);
        }
      });
      titleWrap.appendChild(badge);
    } else if (quality) {
      const badge = document.createElement("span");
      badge.className = "badge-tag";
      badge.textContent = quality;
      titleWrap.appendChild(badge);
    }

    const localSpec = (() => {
      if (track.kind !== "local" && !track.audioBadge && !track.audioSummary) return "";
      const parts = [];
      if (track.audioFormat === "DSD" && track.sampleRate > 0) {
        parts.push(`${+(track.sampleRate / 1e6).toFixed(2)} MHz`);
      } else if (track.bitDepth > 0 && track.sampleRate > 0) {
        parts.push(`${track.bitDepth} bit / ${+(track.sampleRate / 1000).toFixed(1)} kHz`);
      } else if (track.sampleRate > 0) {
        parts.push(`${+(track.sampleRate / 1000).toFixed(1)} kHz`);
      }
      if (track.bitrate >= 1000) {
        parts.push(`${Math.round(track.bitrate / 1000)} kbps`);
      }
      return parts.join(" · ");
    })();

    if (track.audioBadge) {
      const badge = document.createElement("span");
      badge.className = "badge-tag";
      badge.textContent = track.audioBadge;
      if (track.audioSummary) badge.title = track.audioSummary;
      titleWrap.appendChild(badge);
    } else if (localSpec) {
      const specBadge = document.createElement("span");
      specBadge.className = "badge-tag";
      specBadge.textContent = localSpec;
      if (track.audioSummary) specBadge.title = track.audioSummary;
      titleWrap.appendChild(specBadge);
    } else if (track.lossless) {
      const badge = document.createElement("span");
      badge.className = "badge-tag";
      badge.textContent = "无损";
      titleWrap.appendChild(badge);
    }

    const subtitleEl = li.querySelector(".track-subtitle");
    let subText = "";
    if (isAlbum) {
      subText = track.artist || "";
    } else {
      subText = `${track.artist || "未知艺人"}${track.album ? " · " + track.album : ""}`;
    }
    subtitleEl.textContent = subText;

    if (track.genre) {
      const gTag = document.createElement("span");
      gTag.className = "track-genre-tag";
      gTag.textContent = track.genre;
      gTag.title = `按流派「${track.genre}」筛选`;
      if (track.kind === "local") {
        gTag.addEventListener("click", e => {
          e.stopPropagation();
          applyLocalQuickFilter("genre", track.genre, "songs");
        });
      }
      subtitleEl.appendChild(gTag);
    }
    if (!isAlbum && track.country && track.kind === "local") {
      const rTag = document.createElement("span");
      rTag.className = "track-region-tag";
      rTag.textContent = track.country;
      rTag.title = `按地区「${track.country}」筛选`;
      rTag.addEventListener("click", e => {
        e.stopPropagation();
        applyLocalQuickFilter("country", track.country, "songs");
      });
      subtitleEl.appendChild(rTag);
    }

    if (track.kind === "local" && track.lyrics && track.lyrics !== "saved") {
      const state = document.createElement("span");
      state.className = `lyrics-state ${track.lyrics}`;
      state.textContent = track.lyrics === "missing" ? " · 缺歌词" : " · 无歌词";
      subtitleEl.appendChild(state);
    }

    if (track.duration && track.duration > 0) {
      li.querySelector(".track-duration").textContent = formatTime(track.duration);
    }

    // Online tracks enqueue to server/phone downloader; local/cloud-library tracks download original file directly.
    const canDownloadOnline = !track.isLocal && track.id > 0 && track.kind !== "local"
      && track.kind !== "webdav" && track.kind !== "smb";
    const canDownloadLocal = isStreamingServerMode()
      && (track.isLocal || track.kind === "local")
      && Number(track.id) < 0
      && (!webPlayerMode || webAuthIsAdmin || webAuthPerms.allowDownload);
    if (canDownloadOnline || canDownloadLocal) {
      const btnDl = li.querySelector(".btn-dl-track");
      btnDl.hidden = false;
      btnDl.title = canDownloadLocal
        ? "下载原盘音频到本机"
        : (webPlayerMode ? "下载无损音源至存储目录" : "下载到手机");
      btnDl.addEventListener("click", () => {
        if (canDownloadLocal) {
          downloadLocalTrackFile(track);
          return;
        }
        toast("正在发送下载请求…");
        const request = track.kind === "netease" ? { netease: [track], quality: "BEST" }
          : track.kind === "qobuz" ? { source: "qobuz", ids: [track.id], quality: "BEST" }
          : { ids: [track.id], quality: "BEST" };
        call("download", request)
          .then(res => {
            const dst = webPlayerMode ? "媒体库下载队列" : "手机下载队列";
            toast(`已将「${track.title}」加入${dst}`, "i-music");
            if (res && res.jobs && typeof loadDownloads === "function") loadDownloads(res);
          })
          .catch(err => toast(`下载失败：${err.message}`, "i-trash"));
      });
    }

    if (track.kind === "local") {
      const btnLyrics = li.querySelector(".btn-lyrics");
      btnLyrics.hidden = false;
      if (track.lyrics !== "saved") {
        btnLyrics.classList.add("needed");
        btnLyrics.classList.remove("hover-only");
      }
      btnLyrics.title = track.lyrics === "saved" ? "更换歌词" : "下载歌词";
      btnLyrics.addEventListener("click", () => openLyricsPicker(track));
    }

    li.querySelector(".btn-add-next").addEventListener("click", () => {
      call("library", songRequest(track, "next"));
      toast(`已设为下一首播放：${track.title}`);
    });

    if (track.kind === "qobuz" || track.kind === "netease") li.querySelector(".btn-add-fav").hidden = true;
    li.querySelector(".btn-add-fav").addEventListener("click", () => {
      if (track.isLocal) {
        call("library", { action: "local-favorite", id: track.id });
        toast("已更新本地喜欢");
      } else {
        call("library", { action: "tidal-favorite", id: track.id, enabled: true });
        toast("已收藏到 TIDAL");
      }
    });

    li.querySelector(".btn-add-playlist").addEventListener("click", () => {
      openCustomModal("加入歌单", `将「${track.title}」添加到歌单：`, currentPlaylist || "我的最爱", playlistName => {
        if (!playlistName) return;
        call("library", { action: "playlist-add", id: track.id, playlist: playlistName });
        toast(`已添加到歌单：${playlistName}`);
      });
    });

    // Phones fold the less used actions behind ⋯ so the title keeps the width.
    const more = li.querySelector(".btn-more-actions");
    more.addEventListener("click", () => {
      const open = li.classList.toggle("actions-open");
      more.setAttribute("aria-expanded", String(open));
    });

    li.addEventListener("click", e => {
      if (e.target.closest(".track-actions")) return;
      onPlay();
    });

    return li;
  }

  function albumTrackOrder(tracks) {
    const number = (value, fallback) => {
      const parsed = Number(String(value ?? "").split("/")[0].trim());
      return Number.isInteger(parsed) && parsed > 0 ? parsed : fallback;
    };
    return tracks.map((track, index) => ({
      track, index, disc: number(track.discNumber, 1), position: number(track.trackNumber, Infinity)
    })).sort((a, b) => a.disc - b.disc || a.position - b.position || a.index - b.index)
      .map(entry => entry.track);
  }

  function renderAlbumTracks(tracks, container) {
    container.replaceChildren();
    if (!tracks.length) {
      container.innerHTML = `<li style="text-align:center; padding:40px; color:var(--muted);">暂无曲目</li>`;
      return;
    }

    const discSet = new Set(tracks.map(t => t.discNumber || 1));
    const hasMultipleDiscs = discSet.size > 1;

    let currentDisc = null;
    const frag = document.createDocumentFragment();

    tracks.forEach((track, index) => {
      const discNum = track.discNumber || 1;
      if (hasMultipleDiscs && discNum !== currentDisc) {
        currentDisc = discNum;
        const discLi = document.createElement("li");
        discLi.className = "disc-divider";
        discLi.innerHTML = `<svg class="icon"><use href="#i-music"/></svg> <span></span>`;
        discLi.querySelector("span").textContent = `光盘 ${discNum}`;
        frag.appendChild(discLi);
      }

      const row = createTrackRow(track, () => {
        playTracks(tracks, false, index);
      }, { isAlbumView: true, trackIndex: track.trackNumber || index + 1 });

      frag.appendChild(row);
    });

    container.appendChild(frag);
  }

  function renderAlbumGridCards(albums, container, onOpen, append = false) {
    if (append && !albums.length) return;
    if (!append) {
      container.replaceChildren();
      applyAlbumView(container, true);
    }
    if (!albums.length) {
      container.innerHTML = `<div style="grid-column:1/-1; text-align:center; padding:40px; color:var(--muted);">暂无专辑</div>`;
      return;
    }
    const frag = document.createDocumentFragment();
    albums.forEach(album => {
      const card = document.createElement("div");
      card.className = "card-item";
      card.innerHTML = `
        <div class="card-artwork">
          <img alt="">
          <div class="card-play-overlay">
            <button type="button" class="btn-card-play" title="播放专辑"><svg class="icon"><use href="#i-play"/></svg></button>
          </div>
        </div>
        <div class="card-title"></div>
        <div class="card-subtitle"></div>
      `;
      card.querySelector(".card-title").textContent = album.title || "未知专辑";
      const subParts = [];
      if (album.detail || album.artist) subParts.push(album.detail || album.artist);
      if (album.audioBadge) subParts.push(album.audioBadge);
      if (album.year) subParts.push(album.year);
      if (album.count) subParts.push(`${album.count}首`);
      card.querySelector(".card-subtitle").textContent = subParts.join(" · ");

      if (album.genre || album.country) {
        const tagsWrap = document.createElement("div");
        tagsWrap.className = "card-tags";
        const isLocalAlbum = album.isLocal !== false && album.kind !== "tidal" && album.kind !== "qobuz" && album.kind !== "netease" && !album.classicalKey;
        if (album.genre) {
          const g = document.createElement("span");
          g.className = "card-tag genre";
          g.textContent = album.genre;
          if (isLocalAlbum) {
            g.title = `按流派「${album.genre}」筛选专辑`;
            g.addEventListener("click", e => {
              e.stopPropagation();
              applyLocalQuickFilter("genre", album.genre, "albums");
            });
          }
          tagsWrap.appendChild(g);
        }
        if (album.country) {
          const c = document.createElement("span");
          c.className = "card-tag region";
          c.textContent = album.country;
          if (isLocalAlbum) {
            c.title = `按地区「${album.country}」筛选专辑`;
            c.addEventListener("click", e => {
              e.stopPropagation();
              applyLocalQuickFilter("country", album.country, "albums");
            });
          }
          tagsWrap.appendChild(c);
        }
        card.appendChild(tagsWrap);
      }

      applyArtwork(card.querySelector(".card-artwork"), card.querySelector(".card-artwork img"), getArtworkUrl(album, 320), album.title);

      const playBtn = card.querySelector(".btn-card-play");
      playBtn.addEventListener("click", async e => {
        e.stopPropagation();
        toast(`正在播放「${album.title}」…`);
        try {
          if (album.classicalKey) {
            if (Array.isArray(album.tracks) && album.tracks.length) {
              playTracks(albumTrackOrder(album.tracks), false, 0);
            } else {
              const res = await call("library", { action: "classical", albumKey: album.classicalKey });
              playTracks(albumTrackOrder(res.tracks || []), false, 0);
            }
          } else if (album.isLocal !== false && album.kind !== "tidal" && album.kind !== "netease") {
            const res = await call("library", { action: "local", category: 1, group: album.id, limit: 500 });
            playTracks(res.tracks || [], false);
          } else {
            const action = album.kind === "netease" ? "netease-collection" : "tidal-collection";
            const res = await call("library", { action, kind: "ALBUM", collection: String(album.id || album.uuid) });
            playTracks(res.tracks || [], false);
          }
        } catch (err) {
          toast(`播放失败：${err.message}`, "i-trash");
        }
      });

      card.addEventListener("click", () => {
        if (onOpen) onOpen(album);
        else openAlbumDetail(album);
      });

      frag.appendChild(card);
    });
    container.appendChild(frag);
    updateSlideCounter(container);
  }

  function renderArtistGridCards(artists, container, onOpen, append = false) {
    if (append && !artists.length) return;
    if (!append) {
      container.replaceChildren();
      applyAlbumView(container, true);
    }
    if (!artists.length) {
      container.innerHTML = `<div style="grid-column:1/-1; text-align:center; padding:40px; color:var(--muted);">暂无艺人</div>`;
      return;
    }
    const frag = document.createDocumentFragment();
    artists.forEach(artist => {
      const card = document.createElement("div");
      card.className = "card-item";
      card.innerHTML = `
        <div class="card-artwork artist">
          <img alt="">
        </div>
        <div class="card-title" style="text-align:center;"></div>
        <div class="card-subtitle" style="text-align:center;"></div>
      `;
      const name = artist.title || artist.name || "未知艺人";
      card.querySelector(".card-title").textContent = name;
      card.querySelector(".card-subtitle").textContent = artist.count ? `${artist.count} 首歌曲` : "艺人";

      applyArtwork(card.querySelector(".card-artwork"), card.querySelector(".card-artwork img"), getArtworkUrl(artist, 320), name);

      card.addEventListener("click", () => {
        if (onOpen) onOpen(artist);
        else openArtistDetail(artist);
      });

      frag.appendChild(card);
    });
    container.appendChild(frag);
  }

  function renderPlaylistGridCards(playlists, container) {
    container.replaceChildren();
    const frag = document.createDocumentFragment();

    const allCard = document.createElement("div");
    allCard.className = "card-item";
    allCard.innerHTML = `
      <div class="card-artwork">
        <div class="card-play-overlay">
          <button type="button" class="btn-card-play"><svg class="icon"><use href="#i-play"/></svg></button>
        </div>
      </div>
      <div class="card-title">全部歌曲</div>
      <div class="card-subtitle">本地曲库完整列表</div>
    `;
    allCard.querySelector(".card-artwork").dataset.letter = "♪";
    allCard.addEventListener("click", () => {
      localSubCat = "songs";
      currentPlaylist = "";
      document.querySelectorAll("[data-local-cat]").forEach(b => {
        b.setAttribute("aria-current", String(b.dataset.localCat === "songs"));
      });
      syncRouteToHash();
      loadLibrary();
    });
    frag.appendChild(allCard);

    (playlists || []).forEach(name => {
      const card = document.createElement("div");
      card.className = "card-item";
      card.innerHTML = `
        <div class="card-artwork">
          <img alt="">
          <div class="card-play-overlay">
            <button type="button" class="btn-card-play"><svg class="icon"><use href="#i-play"/></svg></button>
          </div>
        </div>
        <div class="card-title"></div>
        <div class="card-subtitle" style="display:flex; justify-content:space-between; align-items:center;">
          <span>歌单</span>
          <button type="button" class="icon-btn btn-del-p hover-only" style="width:24px; height:24px; color:var(--danger);" title="删除歌单"><svg class="icon"><use href="#i-trash"/></svg></button>
        </div>
      `;
      card.querySelector(".card-title").textContent = name;
      applyArtwork(card.querySelector(".card-artwork"), card.querySelector(".card-artwork img"), "", name);

      card.querySelector(".btn-del-p").addEventListener("click", e => {
        e.stopPropagation();
        openCustomModal("删除歌单", `确定要删除歌单「${name}」吗？输入 YES 确认：`, "", async val => {
          if (val === "YES") {
            await call("library", { action: "delete", playlist: name, confirmed: true });
            toast(`已删除歌单「${name}」`);
            loadLibrary();
          }
        });
      });

      card.addEventListener("click", () => {
        localSubCat = "songs";
        currentPlaylist = name;
        document.querySelectorAll("[data-local-cat]").forEach(b => {
          b.setAttribute("aria-current", String(b.dataset.localCat === "songs"));
        });
        syncRouteToHash();
        loadLibrary();
      });

      frag.appendChild(card);
    });

    container.appendChild(frag);
  }

  function renderGeneralGroupCards(groups, categoryName, container, append = false) {
    if (append && !groups.length) return;
    if (!append) {
      container.replaceChildren();
      applyAlbumView(container, true);
    }
    if (!groups.length) {
      container.innerHTML = `<div style="grid-column:1/-1; text-align:center; padding:40px; color:var(--muted);">暂无内容</div>`;
      return;
    }
    const frag = document.createDocumentFragment();
    groups.forEach(g => {
      const card = document.createElement("div");
      card.className = "card-item";
      card.innerHTML = `
        <div class="card-artwork">
          <img alt="" loading="lazy" decoding="async">
        </div>
        <div class="card-title"></div>
        <div class="card-subtitle"></div>
      `;
      card.querySelector(".card-title").textContent = g.title || "未知";
      card.querySelector(".card-subtitle").textContent = `${g.count} 首 · ${categoryName}`;
      applyArtwork(card.querySelector(".card-artwork"), card.querySelector(".card-artwork img"), getArtworkUrl(g, 320), g.title);

      card.addEventListener("click", async () => {
        detailStack.push({ type: "group", data: g, categoryName });
        currentDetail = { type: "group", data: g, categoryName };

        $("libraryDetailView").hidden = false;
        $("libraryCardsView").hidden = true;
        $("libraryTrackList").hidden = true;
        $("btnLibMore").hidden = true;
        $("btnLibBack").hidden = false;
        $("artistAlbumsSection").hidden = true;
        $("detailTracksTitle").hidden = false;
        $("detailTracksTitle").textContent = `${categoryName} · ${g.title}`;

        const heroArt = $("albumHeroArtwork");
        heroArt.classList.remove("artist");
        applyArtwork(heroArt, heroArt.querySelector("img"), getArtworkUrl(g, 640), g.title);
        $("albumHeroTag").textContent = categoryName;
        $("albumHeroTitle").textContent = g.title;
        $("albumHeroSubtitle").textContent = "";
        $("albumHeroMeta").textContent = `${g.count} 首歌曲`;
        $("btnDetailDownload").hidden = true;

        const res = await call("library", {
          action: "local",
          category: parseInt(localSubCat),
          group: g.id,
          limit: 500
        });
        currentDetailTracks = res.tracks || [];
        renderTrackRows(currentDetailTracks, $("detailTrackList"), false);
      });

      frag.appendChild(card);
    });
    container.appendChild(frag);
  }

  const REGION_LABELS = {
    US: "美区", JP: "日区", GB: "英区", UK: "英区", FR: "法区", DE: "德区",
    AU: "澳区", CA: "加区", NZ: "新西兰区", NL: "荷区", BE: "比区", CH: "瑞区",
    IT: "意区", ES: "西区", SE: "瑞典区", NO: "挪威区", DK: "丹麦区", FI: "芬兰区",
    AT: "奥区", IE: "爱尔兰区", BR: "巴西区", MX: "墨区", AR: "阿区", CL: "智利区",
    CO: "哥区", HK: "港区", TW: "台区", SG: "新坡区", KR: "韩区"
  };

  function formatRegionInfo(item) {
    if (!item) return null;
    const raw = Array.isArray(item.regions) && item.regions.length
      ? item.regions
      : (item.region ? [item.region] : []);
    const list = [...new Set(raw.map(r => String(r || "").trim().toUpperCase()).filter(Boolean))];
    if (!list.length) return null;
    const label = list.length === 1
      ? (REGION_LABELS[list[0]] ? `${REGION_LABELS[list[0]]} ${list[0]}` : `${list[0]}区`)
      : `${list.join("/")}区`;
    const tooltip = "可用地区：" + list.map(c => REGION_LABELS[c] ? `${REGION_LABELS[c]} (${c})` : c).join(" · ");
    return { label, tooltip, list };
  }

  function localTrackFilename(track, contentType) {
    const clean = s => String(s || "").replace(/[\\/:*?"<>|\r\n]+/g, "_").trim();
    const base = [clean(track?.artist), clean(track?.title)].filter(Boolean).join(" - ") || `track_${Math.abs(Number(track?.id || 0))}`;
    const ct = String(contentType || "").toLowerCase();
    const fmt = String(track?.audioFormat || "").toLowerCase();
    const ext = ct.includes("flac") || fmt.includes("flac") ? ".flac"
      : ct.includes("mp4") || ct.includes("m4a") || ct.includes("aac") ? ".m4a"
      : ct.includes("mpeg") || ct.includes("mp3") ? ".mp3"
      : ct.includes("wav") ? ".wav"
      : ct.includes("ogg") ? ".ogg"
      : ct.includes("dsf") || fmt.includes("dsd") ? ".dsf"
      : ".flac";
    return base.toLowerCase().endsWith(ext) ? base : base + ext;
  }

  async function downloadLocalTrackFile(track) {
    const tid = Number(track?.id || 0);
    if (!tid) return;
    const url = `/api/stream/${tid}?raw=1&download=1`;
    toast(`正在准备下载「${track.title || "曲目"}」…`);
    try {
      const headRes = await fetch(url, { method: "HEAD", credentials: "same-origin" });
      if (headRes.ok) {
        const a = document.createElement("a");
        a.href = url;
        a.download = localTrackFilename(track, headRes.headers.get("content-type"));
        a.style.display = "none";
        document.body.appendChild(a);
        a.click();
        a.remove();
        toast(`已开始下载「${track.title || "曲目"}」`, "i-music");
        return;
      }
      if (headRes.status === 403) {
        toast("当前账号未获下载授权，请联系管理员开启", "i-trash");
        return;
      }
      if (headRes.status === 401 && key) {
        const res = await fetch(url, { headers: { Authorization: `Bearer ${key}` } });
        if (res.status === 403) {
          toast("当前账号未获下载授权，请联系管理员开启", "i-trash");
          return;
        }
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        const blob = await res.blob();
        const blobUrl = URL.createObjectURL(blob);
        const a = document.createElement("a");
        a.href = blobUrl;
        a.download = localTrackFilename(track, res.headers.get("content-type") || blob.type);
        a.style.display = "none";
        document.body.appendChild(a);
        a.click();
        a.remove();
        setTimeout(() => URL.revokeObjectURL(blobUrl), 60000);
        toast(`已下载「${track.title || "曲目"}」`, "i-music");
        return;
      }
      throw new Error(`HTTP ${headRes.status}`);
    } catch (err) {
      toast(`下载失败：${err.message || err}`, "i-trash");
    }
  }

  function searchSourceBadge(name) {
    const badge = document.createElement("span");
    badge.className = "search-result-source";
    badge.textContent = name;
    return badge;
  }

  function renderCollectionCards(collections, kind, container, onOpen, append = false) {
    if (!append) {
      container.replaceChildren();
      applyAlbumView(container, true);
    }
    if (!collections.length) {
      container.innerHTML = `<div style="grid-column:1/-1; text-align:center; padding:40px; color:var(--muted);">暂无内容</div>`;
      return;
    }
    const frag = document.createDocumentFragment();
    collections.forEach(item => {
      const card = document.createElement("div");
      card.className = "card-item";
      const isArtist = kind === "ARTIST";
      const cover = getArtworkUrl(item, 320);
      card.innerHTML = `
        <div class="card-artwork ${isArtist ? "artist" : ""}">
          <img alt="">
          <div class="card-play-overlay">
            <button type="button" class="btn-card-play"><svg class="icon"><use href="#i-play"/></svg></button>
          </div>
        </div>
        <div class="card-title"></div>
        <div class="card-subtitle"></div>
      `;
      const title = card.querySelector(".card-title");
      title.textContent = item.title || item.name || "";
      if (item.searchSourceName) title.before(searchSourceBadge(item.searchSourceName));
      const kindName = isArtist ? "艺人" : kind === "PLAYLIST" ? "歌单" : "专辑";
      card.querySelector(".card-subtitle").textContent =
        (item.sourceName && !item.searchSourceName ? item.sourceName + " · " : "") + (item.subtitle || kindName);
      const regInfo = formatRegionInfo(item);
      if ((!isArtist && (item.genre || item.country)) || regInfo) {
        const tagsWrap = document.createElement("div");
        tagsWrap.className = "card-tags";
        if (regInfo) {
          const rTag = document.createElement("span");
          rTag.className = "card-tag region";
          rTag.textContent = regInfo.label;
          rTag.title = regInfo.tooltip;
          tagsWrap.appendChild(rTag);
        }
        if (!isArtist && item.genre) {
          const g = document.createElement("span");
          g.className = "card-tag genre";
          g.textContent = item.genre;
          tagsWrap.appendChild(g);
        }
        if (!isArtist && item.country) {
          const c = document.createElement("span");
          c.className = "card-tag region";
          c.textContent = item.country;
          tagsWrap.appendChild(c);
        }
        card.appendChild(tagsWrap);
      }
      applyArtwork(card.querySelector(".card-artwork"), card.querySelector(".card-artwork img"), cover, item.title || item.name);
      card.addEventListener("click", () => {
        if (onOpen) return onOpen(item);
        if (kind === "ALBUM") {
          openAlbumDetail({ ...item, isLocal: false });
        } else if (kind === "ARTIST") {
          openArtistDetail({ ...item, isLocal: false });
        } else {
          currentCollection = item;
          openCollectionTracks(item, kind);
        }
      });
      frag.appendChild(card);
    });
    container.appendChild(frag);
    updateSlideCounter(container);
  }

  async function openAlbumDetail(album) {
    const rev = ++libraryRevision;
    detailStack.push({ type: "album", data: album });
    currentDetail = { type: "album", data: album };

    document.querySelector(".library-header").hidden = true;
    document.querySelector(".library-subnav-bar").hidden = true;
    if ($("localFacetBar")) $("localFacetBar").hidden = true;
    $("libraryDetailView").hidden = false;
    $("libraryCardsView").hidden = true;
    $("libraryTrackList").hidden = true;
    $("btnLibMore").hidden = true;
    $("artistAlbumsSection").hidden = true;
    if ($("albumAiCuratorCard")) $("albumAiCuratorCard").hidden = true;
    $("detailTracksTitle").hidden = true;
    $("detailTrackList").replaceChildren();

    const heroArt = $("albumHeroArtwork");
    const heroImg = heroArt.querySelector("img");
    heroArt.classList.remove("artist");
    applyArtwork(heroArt, heroImg, getArtworkUrl(album, 640), album.title);

    const source = album.source || (album.kind && album.kind !== "local" ? album.kind : (album.isLocal === false ? "tidal" : "local"));
    const isLocal = source === "local";
    const sourceLabel = album.sourceName || (source === "netease" ? "网易云" : source === "qobuz" ? "Qobuz" : "TIDAL");
    $("albumHeroTag").textContent = isLocal ? "专辑 · 本地音乐" : `专辑 · ${sourceLabel}`;
    $("albumHeroTitle").textContent = album.title || "未知专辑";

    const artistWrap = $("albumHeroSubtitle");
    artistWrap.replaceChildren();
    const artistName = album.artist || album.detail || "未知艺人";
    if (artistName && artistName !== "未知艺人") {
      const artistLink = document.createElement("a");
      artistLink.textContent = artistName;
      artistLink.addEventListener("click", e => {
        e.preventDefault();
        openArtistDetail({ id: album.artist_id || 0, title: artistName, isLocal, source, kind: source, sourceName: sourceLabel });
      });
      artistWrap.appendChild(artistLink);
    } else {
      artistWrap.textContent = artistName;
    }

    $("albumHeroMeta").textContent = "正在加载曲目…";
    const canDownloadAlbum = !isLocal && Boolean(album.id || album.uuid);
    $("btnDetailDownload").hidden = !canDownloadAlbum;
    if (canDownloadAlbum) {
      $("btnDetailDownload").innerHTML = `<svg class="icon"><use href="#i-download"/></svg> ${webPlayerMode ? "整张专辑归档下载" : "下载整张专辑到手机"}`;
    }

    try {
      let tracks = [];
      if (isLocal) {
        const res = await call("library", {
          action: "local",
          category: 1,
          group: album.id,
          limit: 500
        });
        if (rev !== libraryRevision) return;
        tracks = res.tracks || [];
      } else {
        const action = `${source}-collection`;
        const res = await call("library", {
          action,
          kind: "ALBUM",
          collection: String(album.id || album.uuid)
        });
        if (rev !== libraryRevision) return;
        tracks = res.tracks || [];
      }
      tracks = albumTrackOrder(tracks);
      currentDetailTracks = tracks;

      let totalDuration = 0;
      for (const t of tracks) if (t.duration) totalDuration += t.duration;
      const durStr = formatTotalDuration(totalDuration);
      const albumGenre = album.genre || tracks.find(t => t.genre)?.genre || "";
      const albumCountry = album.country || tracks.find(t => t.country)?.country || "";
      const metaParts = [];
      if (album.year) metaParts.push(`${album.year}年`);
      if (albumGenre) metaParts.push(albumGenre);
      if (albumCountry) metaParts.push(albumCountry);
      metaParts.push(`${tracks.length} 首歌曲`);
      if (durStr) metaParts.push(durStr);
      $("albumHeroMeta").textContent = metaParts.join(" · ");

      renderAlbumTracks(tracks, $("detailTrackList"));
      if (typeof renderAlbumDetailCurator === "function") {
        renderAlbumDetailCurator(album, tracks, "album", () => rev === libraryRevision);
      }
    } catch (err) {
      $("albumHeroMeta").textContent = `加载失败：${err.message}`;
      toast(err.message, "i-trash");
    }
  }

  function renderClassicalAlbumTracks(tracks, container, albumTitle = "") {
    container.replaceChildren();
    if (!tracks.length) {
      container.innerHTML = `<li style="text-align:center; padding:40px; color:var(--muted);">暂无曲目</li>`;
      return;
    }

    const discSet = new Set(tracks.map(t => t.discNumber || 1));
    const hasMultipleDiscs = discSet.size > 1;
    const workTitles = [...new Set(tracks.map(t => (t.workTitle || "").trim()).filter(Boolean))];
    const showWorkHeaders = workTitles.length > 1 || (
      workTitles.length === 1 &&
      workTitles[0].toLowerCase() !== String(albumTitle || "").trim().toLowerCase() &&
      tracks.length > 1
    );

    let currentDisc = null;
    let currentWork = null;
    const frag = document.createDocumentFragment();

    tracks.forEach((track, index) => {
      const discNum = track.discNumber || 1;
      if (hasMultipleDiscs && discNum !== currentDisc) {
        currentDisc = discNum;
        currentWork = null;
        const discLi = document.createElement("li");
        discLi.className = "disc-divider";
        discLi.innerHTML = `<svg class="icon"><use href="#i-music"/></svg> <span></span>`;
        discLi.querySelector("span").textContent = `光盘 ${discNum}`;
        frag.appendChild(discLi);
      }

      const workName = (track.workTitle || "").trim();
      if (showWorkHeaders && workName && workName !== currentWork) {
        currentWork = workName;
        const workLi = document.createElement("li");
        workLi.className = "work-group-divider";
        const titleSpan = document.createElement("span");
        titleSpan.className = "work-group-title";
        titleSpan.textContent = workName;
        workLi.appendChild(titleSpan);
        if (track.workKey) {
          const linkBtn = document.createElement("button");
          linkBtn.type = "button";
          linkBtn.className = "work-group-link";
          linkBtn.textContent = "作品版本 ›";
          linkBtn.addEventListener("click", () => {
            detailStack = [];
            currentDetail = null;
            currentDetailTracks = [];
            $("libraryDetailView").hidden = true;
            if ($("albumAiCuratorCard")) $("albumAiCuratorCard").hidden = true;
            classicalWebState.workKey = track.workKey;
            loadLibrary();
          });
          workLi.appendChild(linkBtn);
        }
        frag.appendChild(workLi);
      }

      const displayTrack = (showWorkHeaders && track.movementLabel)
        ? { ...track, title: track.movementLabel }
        : track;
      const row = createTrackRow(displayTrack, () => {
        playTracks(tracks, false, index);
      }, { isAlbumView: true, trackIndex: track.trackNumber || index + 1 });

      frag.appendChild(row);
    });

    container.appendChild(frag);
  }

  async function openClassicalAlbumDetail(album) {
    const rev = ++libraryRevision;
    const entry = { type: "classical-album", data: album };
    detailStack.push(entry);
    currentDetail = entry;

    document.querySelector(".library-header").hidden = true;
    document.querySelector(".library-subnav-bar").hidden = true;
    if ($("localFacetBar")) $("localFacetBar").hidden = true;
    $("libraryDetailView").hidden = false;
    $("libraryCardsView").hidden = true;
    $("libraryTrackList").hidden = true;
    $("btnLibMore").hidden = true;
    $("artistAlbumsSection").hidden = true;
    if ($("albumAiCuratorCard")) $("albumAiCuratorCard").hidden = true;
    $("detailTracksTitle").hidden = true;
    $("detailTrackList").replaceChildren();
    $("btnDetailDownload").hidden = true;
    window.scrollTo({ top: 0 });

    const heroArt = $("albumHeroArtwork");
    const heroImg = heroArt.querySelector("img");
    heroArt.classList.remove("artist");
    applyArtwork(heroArt, heroImg, getArtworkUrl(album, 640), album.title);

    $("albumHeroTag").textContent = "专辑 · 古典音乐馆";
    $("albumHeroTitle").textContent = album.title || "未知专辑";

    const renderClassicalSubtitle = (compText, compKey, perfLine) => {
      const subWrap = $("albumHeroSubtitle");
      subWrap.replaceChildren();
      if (compText) {
        if (compKey) {
          const compLink = document.createElement("a");
          compLink.textContent = compText;
          compLink.addEventListener("click", e => {
            e.preventDefault();
            detailStack = [];
            currentDetail = null;
            currentDetailTracks = [];
            $("libraryDetailView").hidden = true;
            if ($("albumAiCuratorCard")) $("albumAiCuratorCard").hidden = true;
            classicalWebState.composerKey = compKey;
            classicalWebState.performerKey = "";
            classicalWebState.workKey = "";
            loadLibrary();
          });
          subWrap.appendChild(compLink);
        } else {
          subWrap.appendChild(document.createTextNode(compText));
        }
      }
      if (perfLine) {
        if (compText) subWrap.appendChild(document.createTextNode(" · "));
        const perfSpan = document.createElement("span");
        perfSpan.style.color = "var(--muted)";
        perfSpan.style.fontWeight = "500";
        perfSpan.textContent = perfLine;
        subWrap.appendChild(perfSpan);
      }
      if (!compText && !perfLine) {
        subWrap.textContent = "古典唱片";
      }
    };

    renderClassicalSubtitle(album.composer || "", album.composerKey || "", album.performerLine || "");
    $("albumHeroMeta").textContent = "正在加载曲目…";

    try {
      let detail = album;
      if (!Array.isArray(album.tracks) || !album.tracks.length) {
        detail = await call("library", {
          action: "classical",
          albumKey: album.classicalKey || album.key || album.title
        });
        if (rev !== libraryRevision) return;
      }
      const tracks = albumTrackOrder(detail.tracks || []);
      currentDetailTracks = tracks;

      const finalTitle = detail.title && detail.title !== "未找到专辑" ? detail.title : (album.title || "未知专辑");
      $("albumHeroTitle").textContent = finalTitle;
      const finalComp = detail.composer || album.composer || "";
      const finalCompKey = detail.composerKey || album.composerKey || "";
      const finalPerf = detail.performerLine || album.performerLine || "";
      renderClassicalSubtitle(finalComp, finalCompKey, finalPerf);

      const bestCover = detail.cover || album.cover || getArtworkUrl(tracks[0], 640);
      if (bestCover) applyArtwork(heroArt, heroImg, bestCover, finalTitle);

      let totalDuration = detail.duration || 0;
      if (!totalDuration) {
        for (const t of tracks) if (t.duration) totalDuration += t.duration;
      }
      const durStr = formatTotalDuration(totalDuration);
      const year = detail.year || album.year || "";
      const workCount = detail.workCount || album.workCount || 0;
      const badge = detail.audioBadge || album.audioBadge || "";
      const metaParts = [];
      if (year) metaParts.push(`${year}年`);
      if (workCount > 1) metaParts.push(`${workCount} 部作品`);
      metaParts.push(`${tracks.length} 首曲目`);
      if (durStr) metaParts.push(durStr);
      if (badge) metaParts.push(badge);
      $("albumHeroMeta").textContent = metaParts.join(" · ");

      renderClassicalAlbumTracks(tracks, $("detailTrackList"), finalTitle);
      if (typeof renderAlbumDetailCurator === "function") {
        const curatorAlbum = {
          ...album,
          title: finalTitle,
          artist: [finalComp, finalPerf].filter(Boolean).join(" · ") || "古典音乐"
        };
        renderAlbumDetailCurator(curatorAlbum, tracks, "album", () => rev === libraryRevision);
      }
    } catch (err) {
      $("albumHeroMeta").textContent = `加载失败：${err.message}`;
      toast(err.message, "i-trash");
    }
  }

  async function openArtistDetail(artist, options = {}) {
    const rev = ++libraryRevision;
    const fromSearch = Boolean(options.fromSearch || (detailStack.length > 0 && detailStack[0].fromSearch));
    const entry = { type: "artist", data: artist, fromSearch: Boolean(options.fromSearch) };
    detailStack.push(entry);
    currentDetail = entry;

    document.querySelector(".library-header").hidden = true;
    document.querySelector(".library-subnav-bar").hidden = true;
    if ($("localFacetBar")) $("localFacetBar").hidden = true;
    $("libraryDetailView").hidden = false;
    $("libraryCardsView").hidden = true;
    $("libraryTrackList").hidden = true;
    $("btnLibMore").hidden = true;
    $("artistAlbumsSection").hidden = true;
    if ($("albumAiCuratorCard")) $("albumAiCuratorCard").hidden = true;

    const source = artist.source || (artist.kind && artist.kind !== "local" ? artist.kind : (artist.isLocal === false ? "tidal" : "local"));
    const isLocal = source === "local";
    const sourceLabel = artist.sourceName || (source === "netease" ? "网易云" : source === "qobuz" ? "Qobuz" : "TIDAL");

    $("detailTracksTitle").hidden = false;
    $("detailTracksTitle").textContent = isLocal ? "全部歌曲" : "热门歌曲";
    $("detailTrackList").replaceChildren();
    $("artistAlbumsGrid").replaceChildren();

    const heroArt = $("albumHeroArtwork");
    const heroImg = heroArt.querySelector("img");
    heroArt.classList.add("artist");
    applyArtwork(heroArt, heroImg, getArtworkUrl(artist, 640), artist.title || artist.name);

    $("albumHeroTag").textContent = isLocal ? "艺人 · 本地音乐" : `艺人 · ${sourceLabel}`;
    $("albumHeroTitle").textContent = artist.title || artist.name || "未知艺人";
    $("albumHeroSubtitle").replaceChildren();
    $("albumHeroMeta").textContent = "正在加载专辑与歌曲…";
    $("btnDetailDownload").hidden = true;
    window.scrollTo({ top: 0 });

    try {
      let albums = [];
      let tracks = [];
      if (isLocal) {
        const artistName = artist.title || artist.name || "";
        const [albumRes, trackRes] = await Promise.all([
          call("library", { action: "local", category: 1, artist: artistName, limit: 100 }),
          call("library", { action: "local", artist: artistName, limit: 500 })
        ]);
        if (rev !== libraryRevision) return;
        albums = (albumRes.groups || []).map(g => ({
          ...g,
          artist: artistName,
          isLocal: true,
          source: "local"
        }));
        tracks = trackRes.tracks || [];
      } else {
        const id = String(artist.id || artist.uuid);
        const [albumRes, trackRes] = await Promise.all([
          call("library", { action: `${source}-artist-albums`, collection: id }).catch(() => ({ collections: [] })),
          call("library", { action: `${source}-collection`, kind: "ARTIST", collection: id })
        ]);
        if (rev !== libraryRevision) return;
        albums = (albumRes.collections || []).map(c => ({ ...c, kind: source, source, sourceName: sourceLabel, isLocal: false }));
        tracks = trackRes.tracks || [];
      }
      currentDetailTracks = tracks;
      entry.albums = albums;
      entry.source = source;

      $("albumHeroMeta").textContent = `${albums.length} 张专辑 · ${tracks.length} 首歌曲`;
      if (!isLocal && albums.length > 0) {
        $("btnDetailDownload").hidden = false;
        $("btnDetailDownload").innerHTML = `<svg class="icon"><use href="#i-download"/></svg> 下载该艺人的专辑到手机`;
      }

      if (albums.length > 0) {
        $("artistAlbumsSection").hidden = false;
        renderAlbumGridCards(albums, $("artistAlbumsGrid"), album => openAlbumDetail(album));
      }

      $("detailTracksTitle").hidden = !tracks.length;
      renderTrackRows(tracks, $("detailTrackList"), false);
    } catch (err) {
      $("albumHeroMeta").textContent = `加载失败：${err.message}`;
      toast(err.message, "i-trash");
    }
  }

  function goBackDetail() {
    if (detailStack.length > 1) {
      detailStack.pop();
      const prev = detailStack.pop();
      if (prev.type === "album") openAlbumDetail(prev.data);
      else if (prev.type === "classical-album") openClassicalAlbumDetail(prev.data);
      else if (prev.type === "artist") openArtistDetail(prev.data, { fromSearch: prev.fromSearch });
    } else {
      const root = detailStack[0];
      const returnToSearch = Boolean(root && root.fromSearch);
      detailStack = [];
      currentDetail = null;
      currentDetailTracks = [];
      document.querySelector(".library-header").hidden = false;
      document.querySelector(".library-subnav-bar").hidden = !(libraryTab === "local" || libraryTab === "tidal-collections" || libraryTab === "qobuz");
      $("libraryDetailView").hidden = true;
      if ($("albumAiCuratorCard")) $("albumAiCuratorCard").hidden = true;
      $("btnLibBack").hidden = true;
      if (returnToSearch) {
        showView("search", false);
        restoreScrollForView("search");
      } else {
        loadLibrary();
      }
    }
  }

  async function openCollectionTracks(collection, kind) {
    $("libraryTitle").textContent = collection.title || collection.name;
    $("libraryTrackList").hidden = false;
    $("libraryCardsView").hidden = true;
    $("btnLibBack").hidden = false;
    $("btnDownloadAlbum").hidden = !(kind === "ALBUM" || (kind === "PLAYLIST" && (libraryTab === "netease" || webPlayerMode)));
    currentCollectionKind = kind;

    const action = libraryTab === "netease" ? "netease-collection" : libraryTab === "qobuz" ? "qobuz-collection" : "tidal-collection";
    const res = await call("library", { action, kind, collection: collection.id || collection.uuid });
    const tracks = res.tracks || [];
    if (kind === "ALBUM") renderAlbumTracks(albumTrackOrder(tracks), $("libraryTrackList"));
    else renderTrackRows(tracks, $("libraryTrackList"), false);
  }

  let currentCollectionKind = "";
  $("btnDownloadAlbum").addEventListener("click", () => {
    if (!currentCollection) return;
    const id = String(currentCollection.id || currentCollection.uuid);
    const name = currentCollection.title || currentCollection.name || "";
    const extra = libraryTab === "netease" ? { source: "netease", title: name }
      : libraryTab === "qobuz" ? { source: "qobuz" } : {};
    if (currentCollectionKind === "PLAYLIST") previewAndDownload(`歌单「${name}」`, { playlist: id, ...extra });
    else previewAndDownload(`专辑「${name}」`, { album: id, ...extra });
  });

  $("btnDetailPlayAll").addEventListener("click", () => playTracks(currentDetailTracks, false));
  $("btnDetailShuffle").addEventListener("click", () => playTracks(currentDetailTracks, true));
  $("btnDetailBack").addEventListener("click", goBackDetail);
  $("btnLibBack").addEventListener("click", () => {
    if (detailStack.length > 0) goBackDetail();
    else if (currentCollection) {
      currentCollection = null;
      loadLibrary();
    }
  });

  $("btnDetailDownload").addEventListener("click", () => {
    if (!currentDetail || !currentDetail.data) return;
    const item = currentDetail.data;
    const name = item.title || item.name || "";
    const src = currentDetail.source || item.source || (item.kind && item.kind !== "local" ? item.kind : "tidal");
    const extra = src === "netease" ? { source: "netease", title: name }
      : src === "qobuz" ? { source: "qobuz" } : {};
    if (currentDetail.type === "artist") {
      const ids = (currentDetail.albums || []).map(a => String(a.id || a.uuid)).filter(Boolean);
      if (!ids.length) {
        toast("还没有读到该艺人的专辑，请稍后再试");
        return;
      }
      const chosen = ids.slice(0, 20);
      const more = ids.length > chosen.length ? `（共 ${ids.length} 张，每次最多下载前 20 张）` : "";
      previewAndDownload(`「${name}」的 ${chosen.length} 张专辑${more}`,
        { albums: chosen, ...(src === "netease" || src === "qobuz" ? { source: src } : {}) });
      return;
    }
    previewAndDownload(`专辑「${name}」`, { album: String(item.id || item.uuid), ...extra });
  });

  $("btnScanLibrary").addEventListener("click", async () => {
    const btn = $("btnScanLibrary");
    btn.disabled = true;
    toast("正在重新扫描音乐库…");
    try {
      let res = await call("library-scan", {});
      // 手机在后台扫描（大曲库可能要几分钟），这里每 2 秒问一次进度。
      const deadline = Date.now() + 15 * 60 * 1000;
      while (res.running && Date.now() < deadline) {
        await new Promise(r => setTimeout(r, 2000));
        res = await call("library-scan", { status: true });
      }
      if (res.running) throw new Error("扫描仍在进行，请稍后刷新曲库");
      if (res.error) throw new Error(res.error);
      toast(`扫描完成，共 ${res.scanned || 0} 首歌曲`, "i-music");
      loadLibrary();
    } catch (err) {
      toast(`扫描失败：${err.message}`, "i-trash");
    } finally {
      btn.disabled = false;
    }
  });

  $("playlistSelect").addEventListener("change", e => {
    currentPlaylist = e.target.value;
    syncRouteToHash();
    loadLibrary();
  });
  $("localSort").addEventListener("change", () => loadLibrary());
  $("tidalCollectionKind").addEventListener("change", () => loadLibrary());

  document.querySelectorAll("#facetComboRow .facet-combo").forEach(box => {
    const field = box.dataset.facetField;
    const trigger = box.querySelector(".facet-combo-trigger");
    const searchInput = box.querySelector(".facet-popover-search");
    const listEl = box.querySelector(".facet-popover-list");

    if (trigger) {
      trigger.addEventListener("click", e => {
        const clearBtn = e.target.closest("[data-clear-facet]");
        if (clearBtn) {
          e.stopPropagation();
          localFilters[field] = "";
          closeAllFacetPopovers();
          syncLocalFacetBar();
          loadLibrary();
          return;
        }
        openFacetPopover(field);
      });
    }

    if (searchInput) {
      searchInput.addEventListener("input", () => {
        renderFacetPopoverList(field, searchInput.value);
      });
      searchInput.addEventListener("keydown", e => {
        if (e.key === "Escape") {
          e.preventDefault();
          closeAllFacetPopovers();
          return;
        }
        if (e.key === "Enter") {
          e.preventDefault();
          const firstOpt = listEl?.querySelector(".facet-popover-opt");
          const val = firstOpt ? (firstOpt.dataset.optValue || "") : searchInput.value.trim();
          localFilters[field] = val;
          closeAllFacetPopovers();
          syncLocalFacetBar();
          loadLibrary();
        }
      });
    }

    if (listEl) {
      listEl.addEventListener("click", e => {
        const opt = e.target.closest(".facet-popover-opt");
        if (!opt) return;
        localFilters[field] = opt.dataset.optValue || "";
        closeAllFacetPopovers();
        syncLocalFacetBar();
        loadLibrary();
      });
    }
  });

  document.addEventListener("click", e => {
    if (openFacetField && !e.target.closest("#facetComboRow .facet-combo")) {
      closeAllFacetPopovers();
    }
  });

  if ($("btnResetLibFilters")) {
    $("btnResetLibFilters").addEventListener("click", () => {
      localFilters = { genre: "", country: "", artist: "", decade: "" };
      closeAllFacetPopovers();
      syncLocalFacetBar();
      loadLibrary();
    });
  }

  if ($("libGenreChips")) {
    $("libGenreChips").addEventListener("click", e => {
      const chip = e.target.closest(".facet-chip");
      if (!chip) return;
      const val = chip.dataset.genreValue || "";
      localFilters.genre = localFilters.genre === val ? "" : val;
      closeAllFacetPopovers();
      syncLocalFacetBar();
      loadLibrary();
    });
  }

  $("btnNewPlaylist").addEventListener("click", () => {
    openCustomModal("新建本地歌单", "请输入新歌单名称：", "", async name => {
      if (!name) return;
      await call("library", { action: "create", playlist: name });
      toast(`已创建歌单「${name}」`);
      currentPlaylist = name;
      localSubCat = "songs";
      localSubnavButtons.forEach(b => b.setAttribute("aria-current", String(b.dataset.localCat === "songs")));
      loadLibrary();
    });
  });

  $("btnDeletePlaylist").addEventListener("click", () => {
    if (!currentPlaylist) return;
    openCustomModal("删除歌单", `确定要删除歌单「${currentPlaylist}」吗？输入 YES 确认：`, "", async val => {
      if (val === "YES") {
        await call("library", { action: "delete", playlist: currentPlaylist, confirmed: true });
        toast(`已删除歌单「${currentPlaylist}」`);
        currentPlaylist = "";
        loadLibrary();
      }
    });
  });

  $("btnPlayAllLib").addEventListener("click", () => {
    if (!$("libraryDetailView").hidden) {
      $("btnDetailPlayAll").click();
      return;
    }
    const items = Array.from($("libraryTrackList").children);
    if (items.length > 0) items[0].click();
  });

  $("btnShuffleAllLib").addEventListener("click", () => {
    if (!$("libraryDetailView").hidden) {
      $("btnDetailShuffle").click();
      return;
    }
    const rows = Array.from($("libraryTrackList").children);
    if (rows.length > 0) {
      const randomIndex = Math.floor(Math.random() * rows.length);
      rows[randomIndex].click();
    }
  });

  async function loadRadio(trackId, title) {
    libraryTab = "tidal-radio";
    $("libraryTitle").textContent = `歌曲电台 · ${title}`;
    $("libraryTrackList").hidden = false;
    $("libraryCardsView").hidden = true;
    const res = await call("library", { action: "tidal-radio", id: trackId });
    renderTrackRows(res.tracks || [], $("libraryTrackList"), false);
  }

  let classicalWebState = {
    tab: "composers",
    composerKey: "",
    performerKey: "",
    workKey: "",
    albumKey: "",
    alpha: "",
    role: ""
  };
  let shelfPaint = 0;

  function paintShelf(parent, items, rev, render) {
    const token = ++shelfPaint;
    let index = 0;
    const step = () => {
      if (token !== shelfPaint || rev !== libraryRevision) return;
      const frag = document.createDocumentFragment();
      const end = Math.min(index + 48, items.length);
      for (; index < end; index++) frag.appendChild(render(items[index], index));
      parent.appendChild(frag);
      if (index < items.length) requestAnimationFrame(step);
    };
    step();
  }

  function shelfCover(url, title, round) {
    const artBox = document.createElement("div");
    artBox.className = round ? "card-artwork artist shelf-cover" : "card-artwork shelf-cover";
    const img = document.createElement("img");
    img.alt = "";
    artBox.appendChild(img);
    applyArtwork(artBox, img, url || "", title);
    return artBox;
  }

  function clock(seconds) {
    if (!seconds) return "";
    return `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, "0")}`;
  }

  function splitBilingualName(raw) {
    const text = String(raw || "").trim();
    if (!text) return { primary: "未知", secondary: "" };
    const cjkLatin = /^([\u4e00-\u9fff·•、，\s]+?)\s*[·•]\s*([A-Za-z\u00C0-\u024F0-9.\-'\s,&]+)$/.exec(text);
    if (cjkLatin) {
      return {
        primary: cjkLatin[1].trim().replace(/\s*[·•]\s*/g, "·"),
        secondary: cjkLatin[2].trim()
      };
    }
    const paren = /^(.+?)\s*[（(]([^）)]+)[）)]$/.exec(text);
    if (paren) {
      return { primary: paren[1].trim(), secondary: paren[2].trim() };
    }
    if (text.includes(" · ")) {
      const idx = text.lastIndexOf(" · ");
      return { primary: text.slice(0, idx).trim(), secondary: text.slice(idx + 3).trim() };
    }
    return { primary: text, secondary: "" };
  }

  function composerSurnameInitial(raw) {
    const { primary, secondary } = splitBilingualName(raw);
    const latinSource = secondary || primary;
    const words = latinSource
      .normalize("NFD")
      .replace(/[\u0300-\u036f]/g, "")
      .match(/[A-Za-z]{2,}/g);
    if (words && words.length > 0) {
      return words[words.length - 1][0].toUpperCase();
    }
    if (/[\u4e00-\u9fff]/.test(primary)) return "华";
    const ch = latinSource.trim()[0]?.toUpperCase() || "#";
    return /[A-Z]/.test(ch) ? ch : "#";
  }

  const ENSEMBLE_NOISE = /\b(symphony|orchestra|philharmonic|chorale|choir|quartet|ensemble|trio|academy|sinfonietta|consort|camerata)\b/i;

  function isCanonicalMaster(comp) {
    const text = String(comp?.name || "");
    if (!text || ENSEMBLE_NOISE.test(text) || /^traditional$/i.test(text)) return false;
    return text.includes("·") || /[\u4e00-\u9fff]/.test(text);
  }

  function deriveClassicalAlbumsFromWorks(works) {
    const map = new Map();
    for (const w of works || []) {
      const tracks = w.primaryTracks || [];
      for (const t of tracks) {
        const albumTitle = (t.album || "").trim();
        if (!albumTitle) continue;
        let entry = map.get(albumTitle);
        if (!entry) {
          entry = {
            key: albumTitle,
            title: albumTitle,
            composer: (w.composer || "").split(" · ")[0],
            performerLine: w.performerLine || t.artist || "",
            year: t.year || "",
            audioBadge: t.audioBadge || "",
            cover: t.cover || w.cover || "",
            workKeys: new Set(),
            tracks: []
          };
          map.set(albumTitle, entry);
        }
        entry.workKeys.add(w.key);
        if (!entry.tracks.some(x => x.id === t.id)) entry.tracks.push(t);
      }
    }
    return [...map.values()].map(a => ({
      ...a,
      workCount: a.workKeys.size,
      trackCount: a.tracks.length
    }));
  }

  async function renderClassicalWebZone(rev) {
    const container = $("libraryCardsView");
    // Wipe any stale standard-library album cards BEFORE switching container to .shelf-host (display:block)
    if (container.querySelector(":scope > .card-item")) {
      container.replaceChildren();
    }
    applyAlbumView(container, false);
    container.classList.add("shelf-host");
    if (!container.childElementCount) {
      const loadingEl = document.createElement("div");
      loadingEl.style.cssText = "padding:48px 16px;text-align:center;color:var(--muted);font-size:13px;";
      loadingEl.textContent = "正在载入古典音乐馆…";
      container.appendChild(loadingEl);
    }
    const query = $("librarySearchInput").value.trim();

    // 1. Work Multi-Recording Comparison View
    if (classicalWebState.workKey) {
      const work = await call("library", { action: "classical", workKey: classicalWebState.workKey, query });
      if (rev !== libraryRevision) return;
      container.replaceChildren();
      $("libraryTitle").textContent = work.title || "古典作品";
      $("libraryCountText").textContent = `${work.composer || ""} · ${(work.performances || []).length} 个录音版本`;

      const backBar = document.createElement("div");
      backBar.className = "shelf-nav";
      const backBtn = document.createElement("button");
      backBtn.className = "subtle";
      backBtn.innerHTML = `<svg class="icon" style="width:15px;height:15px;"><use href="#i-back"/></svg> 返回作品目录`;
      backBtn.onclick = () => { classicalWebState.workKey = ""; loadLibrary(); };
      backBar.appendChild(backBtn);
      container.appendChild(backBar);

      (work.performances || []).forEach((perf, idx) => {
        const card = document.createElement("section");
        card.className = "shelf-score";
        const header = document.createElement("header");
        header.appendChild(shelfCover(perf.cover, perf.performerLine || perf.album || work.title, false));
        const meta = document.createElement("div");
        meta.style.minWidth = "0";
        const titleEl = document.createElement("div");
        titleEl.className = "shelf-title";
        const version = (work.performances || []).length > 1 ? `录音 ${idx + 1} · ` : "";
        titleEl.textContent = version + (perf.performerLine || perf.album || "未知演绎");
        const subEl = document.createElement("div");
        subEl.className = "shelf-meta";
        subEl.textContent = [perf.editionMeta, formatTotalDuration(perf.duration)].filter(Boolean).join(" · ");
        meta.append(titleEl, subEl);
        const actionsWrap = document.createElement("div");
        actionsWrap.style.cssText = "display:flex; gap:8px; align-items:center; flex-wrap:wrap;";
        if (perf.album && perf.album !== "未知专辑") {
          const albBtn = document.createElement("button");
          albBtn.type = "button";
          albBtn.className = "subtle";
          albBtn.textContent = "查看专辑";
          albBtn.onclick = () => openClassicalAlbumDetail({
            classicalKey: perf.albumKey || perf.album,
            title: perf.album,
            composer: (work.composer || "").split(" · ")[0],
            composerKey: work.composerKey || "",
            performerLine: perf.performerLine || "",
            cover: perf.cover || ""
          });
          actionsWrap.appendChild(albBtn);
        }
        const playBtn = document.createElement("button");
        playBtn.className = "primary";
        playBtn.innerHTML = `<svg class="icon"><use href="#i-play"/></svg> 整曲连播`;
        playBtn.onclick = () => playTracks(perf.tracks || [], false, 0);
        actionsWrap.appendChild(playBtn);
        header.append(meta, actionsWrap);
        card.appendChild(header);
        (perf.tracks || []).forEach((t, mIdx) => {
          const row = document.createElement("button");
          row.type = "button";
          row.className = "shelf-move";
          const left = document.createElement("span");
          left.textContent = `${String(mIdx + 1).padStart(2, "0")}  ${t.movementLabel || t.title}`;
          const right = document.createElement("small");
          right.textContent = clock(t.duration);
          row.append(left, right);
          row.onclick = () => playTracks(perf.tracks || [], false, mIdx);
          card.appendChild(row);
        });
        container.appendChild(card);
      });
      return;
    }

    // 2. Main 4-Tab Classical Hall (作曲家 / 专辑 / 作品目录 / 指挥与乐团)
    const currentTab = classicalWebState.tab || "composers";
    const res = await call("library", {
      action: "classical",
      tab: currentTab,
      composerKey: classicalWebState.composerKey,
      performerKey: classicalWebState.performerKey,
      query
    });
    if (rev !== libraryRevision) return;
    container.replaceChildren();
    const stats = res.stats || {};
    const statParts = [
      `${stats.works || 0} 部作品`,
      stats.albums ? `${stats.albums} 张专辑` : "",
      `${stats.composers || 0} 位作曲家`,
      `${stats.tracks || 0} 个乐章`
    ].filter(Boolean);
    $("libraryCountText").textContent = statParts.join(" · ");

    const activeTab = res.filterTitle && currentTab !== "albums" ? "works" : currentTab;

    const nav = document.createElement("div");
    nav.className = "shelf-nav";
    [
      ["composers", "作曲家"],
      ["albums", "专辑"],
      ["works", "作品目录"],
      ["performers", "指挥与乐团"]
    ].forEach(([id, label]) => {
      const b = document.createElement("button");
      b.type = "button";
      b.className = "classical-tab-btn" + (!res.filterTitle && activeTab === id ? " active" : "");
      b.textContent = label;
      b.onclick = () => {
        classicalWebState = {
          tab: id,
          composerKey: "",
          performerKey: "",
          workKey: "",
          alpha: "",
          role: ""
        };
        syncRouteToHash(true);
        loadLibrary();
      };
      nav.appendChild(b);
    });

    const rightControls = document.createElement("div");
    rightControls.className = "shelf-nav-right";
    if ((res.shuffledTracks || []).length > 0) {
      const shuf = document.createElement("button");
      shuf.type = "button";
      shuf.className = "subtle";
      shuf.innerHTML = `<svg class="icon" style="width:15px;height:15px;"><use href="#i-shuffle"/></svg> 随机一部作品`;
      shuf.onclick = () => playTracks(res.shuffledTracks, false, 0);
      rightControls.appendChild(shuf);
    }
    nav.appendChild(rightControls);
    container.appendChild(nav);

    if (res.filterTitle) {
      const strip = document.createElement("div");
      strip.className = "status-strip";
      strip.style.marginBottom = "20px";
      const left = document.createElement("div");
      left.style.cssText = "display:flex; align-items:center; gap:10px; flex-wrap:wrap;";
      const label = document.createElement("span");
      label.style.fontWeight = "650";
      label.textContent = `当前筛选：${res.filterTitle}`;
      left.appendChild(label);

      [
        ["works", `作品 (${stats.works || 0})`],
        ["albums", `专辑 (${stats.albums || 0})`]
      ].forEach(([mode, text]) => {
        const pill = document.createElement("button");
        pill.type = "button";
        pill.className = activeTab === mode ? "primary" : "subtle";
        pill.style.padding = "3px 11px";
        pill.style.fontSize = "12px";
        pill.textContent = text;
        pill.onclick = () => {
          classicalWebState.tab = mode;
          syncRouteToHash(true);
          loadLibrary();
        };
        left.appendChild(pill);
      });

      const clearBtn = document.createElement("button");
      clearBtn.type = "button";
      clearBtn.className = "ghost";
      clearBtn.style.fontSize = "12.5px";
      clearBtn.style.color = "var(--accent)";
      clearBtn.textContent = "✕ 查看全部馆藏";
      clearBtn.onclick = () => {
        classicalWebState.composerKey = "";
        classicalWebState.performerKey = "";
        loadLibrary();
      };
      strip.append(left, clearBtn);
      container.appendChild(strip);
    }

    // Tab A: 作曲家 (Featured Masters Showcase + A-Z Concert Programme Directory)
    if (activeTab === "composers") {
      const allComposers = res.composers || [];
      if (!allComposers.length) {
        const empty = document.createElement("div");
        empty.style.cssText = "padding:48px 0; text-align:center; color:var(--muted);";
        empty.textContent = "暂无匹配的作曲家";
        container.appendChild(empty);
        return;
      }

      const openComposer = c => {
        classicalWebState.composerKey = c.key;
        classicalWebState.tab = "works";
        loadLibrary();
      };

      // Top Featured Masters (only when not filtering by search query or letter)
      if (!query && !classicalWebState.alpha && allComposers.length > 4) {
        const canonical = allComposers.filter(isCanonicalMaster);
        const featured = (canonical.length >= 4 ? canonical : allComposers).slice(0, 8);

        const featHead = document.createElement("div");
        featHead.className = "classical-section-head";
        featHead.innerHTML = `<h3>核心名家</h3><span>按馆藏作品与乐章规模精选</span>`;
        container.appendChild(featHead);

        const featGrid = document.createElement("div");
        featGrid.className = "composer-featured-grid";
        featured.forEach(c => {
          const { primary, secondary } = splitBilingualName(c.name);
          const card = document.createElement("button");
          card.type = "button";
          card.className = "composer-featured-card";
          card.appendChild(shelfCover(c.cover, primary, false));
          const body = document.createElement("div");
          body.className = "composer-featured-body";
          const cnEl = document.createElement("span");
          cnEl.className = "comp-cn";
          cnEl.textContent = primary;
          body.appendChild(cnEl);
          if (secondary) {
            const origEl = document.createElement("span");
            origEl.className = "comp-orig";
            origEl.textContent = secondary;
            body.appendChild(origEl);
          }
          const statEl = document.createElement("span");
          statEl.className = "comp-stat";
          statEl.textContent = `${c.workCount} 部作品 · ${c.trackCount} 个乐章`;
          body.appendChild(statEl);
          card.appendChild(body);
          card.onclick = () => openComposer(c);
          featGrid.appendChild(card);
        });
        container.appendChild(featGrid);
      }

      // Alphabetical Surname Index Bar + Full Directory
      const dirHead = document.createElement("div");
      dirHead.className = "classical-section-head";
      dirHead.innerHTML = `<h3>全部名录</h3><span>共 ${allComposers.length} 位 · 按姓氏首字母检索</span>`;
      container.appendChild(dirHead);

      const withInitial = allComposers.map(c => ({ ...c, initial: composerSurnameInitial(c.name) }));
      const availableLetters = [...new Set(withInitial.map(c => c.initial))].sort((a, b) => {
        if (a === "华") return 1;
        if (b === "华") return -1;
        if (a === "#") return 1;
        if (b === "#") return -1;
        return a.localeCompare(b);
      });

      if (availableLetters.length > 1) {
        const alphaBar = document.createElement("div");
        alphaBar.className = "composer-alpha-bar";
        [["", "全部"], ...availableLetters.map(l => [l, l])].forEach(([val, label]) => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = (classicalWebState.alpha || "") === val ? "active" : "";
          btn.textContent = label;
          btn.onclick = () => {
            classicalWebState.alpha = val;
            loadLibrary();
          };
          alphaBar.appendChild(btn);
        });
        container.appendChild(alphaBar);
      }

      const filteredComposers = classicalWebState.alpha
        ? withInitial.filter(c => c.initial === classicalWebState.alpha)
        : withInitial;

      const dirGrid = document.createElement("div");
      dirGrid.className = "composer-dir-grid";
      container.appendChild(dirGrid);
      paintShelf(dirGrid, filteredComposers, rev, c => {
        const { primary, secondary } = splitBilingualName(c.name);
        const row = document.createElement("button");
        row.type = "button";
        row.className = "composer-dir-row";
        const names = document.createElement("div");
        names.className = "comp-dir-names";
        const cnEl = document.createElement("span");
        cnEl.className = "comp-dir-cn";
        cnEl.textContent = primary;
        names.appendChild(cnEl);
        if (secondary) {
          const origEl = document.createElement("span");
          origEl.className = "comp-dir-orig";
          origEl.textContent = secondary;
          names.appendChild(origEl);
        }
        const countEl = document.createElement("span");
        countEl.className = "comp-dir-count";
        countEl.textContent = `${c.workCount} 部 · ${c.trackCount} 乐章`;
        row.append(names, countEl);
        row.onclick = () => openComposer(c);
        return row;
      });
    }
    // Tab B: 指挥与乐团 (Role Filter + Clean Directory)
    else if (activeTab === "performers") {
      const allPerformers = res.performers || [];
      const roles = [...new Set(allPerformers.map(p => p.role).filter(Boolean))];
      if (roles.length > 1) {
        const roleBar = document.createElement("div");
        roleBar.className = "performer-role-bar";
        [["", "全部角色"], ...roles.map(r => [r, r])].forEach(([val, label]) => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = (classicalWebState.role || "") === val ? "active" : "";
          btn.textContent = label;
          btn.onclick = () => {
            classicalWebState.role = val;
            loadLibrary();
          };
          roleBar.appendChild(btn);
        });
        container.appendChild(roleBar);
      }

      const visiblePerformers = classicalWebState.role
        ? allPerformers.filter(p => p.role === classicalWebState.role)
        : allPerformers;

      const grid = document.createElement("div");
      grid.className = "performer-dir-grid";
      container.appendChild(grid);
      paintShelf(grid, visiblePerformers, rev, p => {
        const { primary, secondary } = splitBilingualName(p.name);
        const row = document.createElement("button");
        row.type = "button";
        row.className = "performer-dir-row";
        const names = document.createElement("div");
        names.className = "comp-dir-names";
        const role = document.createElement("span");
        role.className = "shelf-kicker";
        role.textContent = p.role || "演绎者";
        const cnEl = document.createElement("span");
        cnEl.className = "comp-dir-cn";
        cnEl.textContent = primary;
        names.append(role, cnEl);
        if (secondary) {
          const origEl = document.createElement("span");
          origEl.className = "comp-dir-orig";
          origEl.textContent = secondary;
          names.appendChild(origEl);
        }
        const countEl = document.createElement("span");
        countEl.className = "comp-dir-count";
        countEl.textContent = `${p.workCount} 部作品`;
        row.append(names, countEl);
        row.onclick = () => {
          classicalWebState.performerKey = p.key;
          classicalWebState.tab = "works";
          loadLibrary();
        };
        return row;
      });
    }
    // Tab C: 专辑 (Matches 本地曲库 -> 专辑: Grid/List/Slides + Frameless Sleeves + Hero Detail)
    else if (activeTab === "albums") {
      let albums = Array.isArray(res.albums) ? res.albums : null;
      if (!albums) {
        const fallbackWorks = await call("library", {
          action: "classical",
          tab: "works",
          composerKey: classicalWebState.composerKey,
          performerKey: classicalWebState.performerKey,
          query
        });
        if (rev !== libraryRevision) return;
        albums = deriveClassicalAlbumsFromWorks(fallbackWorks.works || []);
      }

      const normalizedAlbums = albums.map(a => ({
        ...a,
        classicalKey: a.key || a.title,
        artist: a.composer || a.performerLine || "古典专辑",
        detail: [a.composer, a.performerLine].filter(Boolean).join(" · "),
        count: a.trackCount || (Array.isArray(a.tracks) ? a.tracks.length : 0),
        isLocal: true,
        source: "local"
      }));

      const host = document.createElement("div");
      host.className = "classical-album-host";
      const grid = document.createElement("div");
      grid.className = "cards-grid";
      host.appendChild(grid);
      container.appendChild(host);
      renderAlbumGridCards(normalizedAlbums, grid, openClassicalAlbumDetail);
    }
    // Tab D: 作品目录 (Clean Frameless Editorial Rows)
    else {
      const list = document.createElement("div");
      list.className = "shelf-works-list";
      container.appendChild(list);
      paintShelf(list, res.works || [], rev, w => {
        const row = document.createElement("div");
        row.className = "shelf-row";
        row.appendChild(shelfCover(w.cover, w.title, false));
        const info = document.createElement("div");
        info.style.minWidth = "0";
        const comp = document.createElement("span");
        comp.className = "shelf-kicker";
        comp.textContent = w.composer || "";
        const title = document.createElement("span");
        title.className = "shelf-title";
        title.textContent = w.title;
        const sub = document.createElement("span");
        sub.className = "shelf-meta";
        const parts = [];
        if (w.versionCount > 1) parts.push(`${w.versionCount} 个录音版本`);
        parts.push(`${w.movementCount} 乐章`);
        if (w.performerLine && w.versionCount === 1) parts.push(w.performerLine);
        sub.textContent = parts.join(" · ");
        info.append(comp, title, sub);
        const playBtn = document.createElement("button");
        playBtn.className = "subtle shelf-play";
        playBtn.innerHTML = `<svg class="icon" style="width:14px;height:14px;"><use href="#i-play"/></svg> 整曲播放`;
        playBtn.onclick = e => {
          e.stopPropagation();
          playTracks(w.primaryTracks || [], false, 0);
        };
        row.append(info, playBtn);
        row.addEventListener("click", () => {
          classicalWebState.workKey = w.key;
          loadLibrary();
        });
        return row;
      });
    }
  }

