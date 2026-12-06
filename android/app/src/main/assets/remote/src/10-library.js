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
        classicalWebState = { tab: "composers", composerKey: "", performerKey: "", workKey: "", era: "", form: "", label: "", hiRes: false, multiOnly: false, focusOpen: false };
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
  let localFilters = { genre: "", country: "", artist: "", decade: "", hiRes: false };
  let localFacetsCache = null;
  let localBookmarksCache = [];
  let openFacetField = "";

  const FACET_META = {
    genre: { key: "genres", prefix: "流派", allLabel: "全部流派", useAlbums: true },
    country: { key: "countries", prefix: "国家/地区", allLabel: "全部国家/地区", useAlbums: true },
    artist: { key: "artists", prefix: "歌手", allLabel: "全部歌手", useAlbums: false },
    decade: { key: "decades", prefix: "年代", allLabel: "全部年代", useAlbums: false },
  };

  function hasActiveLocalFilters() {
    return Boolean(localFilters.genre || localFilters.country || localFilters.artist || localFilters.decade || localFilters.hiRes);
  }

  function localFilterSignature() {
    return `${localFilters.genre}|${localFilters.country}|${localFilters.artist}|${localFilters.decade}|${localFilters.hiRes ? 1 : 0}`;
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
    const hiResBtn = $("btnFacetHiRes");
    if (hiResBtn) {
      const hrCnt = Number(localFacetsCache?.hiResCount || 0);
      hiResBtn.hidden = hrCnt === 0 && !localFilters.hiRes;
      hiResBtn.classList.toggle("active", Boolean(localFilters.hiRes));
      hiResBtn.setAttribute("aria-pressed", String(Boolean(localFilters.hiRes)));
      hiResBtn.textContent = hrCnt > 0 ? `Hi-Res / DSD (${hrCnt})` : "Hi-Res / DSD";
    }
    const saveBmBtn = $("btnSaveLocalBookmark");
    if (saveBmBtn) saveBmBtn.hidden = !hasActiveLocalFilters();
    const resetBtn = $("btnResetLibFilters");
    if (resetBtn) resetBtn.hidden = !hasActiveLocalFilters();

    renderLocalBookmarkStrip();

    const chips = $("libGenreChips");
    if (chips) {
      chips.querySelectorAll(".facet-chip").forEach(btn => {
        btn.setAttribute("aria-pressed", String((btn.dataset.genreValue || "") === localFilters.genre));
      });
    }
  }

  function renderLocalBookmarkStrip() {
    const strip = $("localBookmarkStrip");
    if (!strip) return;
    if (!Array.isArray(localBookmarksCache) || !localBookmarksCache.length) {
      strip.hidden = true;
      strip.replaceChildren();
      return;
    }
    strip.hidden = false;
    strip.replaceChildren();
    const lbl = document.createElement("span");
    lbl.className = "bookmark-strip-label";
    lbl.textContent = "书签";
    strip.appendChild(lbl);
    localBookmarksCache.forEach(bm => {
      const pill = document.createElement("div");
      pill.className = "bookmark-pill";
      const nameSpan = document.createElement("span");
      nameSpan.textContent = `★ ${bm.name}`;
      nameSpan.onclick = () => {
        localFilters = {
          genre: bm.genre || "",
          country: bm.country || "",
          artist: bm.artist || "",
          decade: bm.decade || "",
          hiRes: Boolean(bm.hiRes)
        };
        if (bm.sub && (bm.sub === "albums" || bm.sub === "songs") && localSubCat !== bm.sub) {
          localSubCat = bm.sub;
          localSubnavButtons.forEach(b => b.setAttribute("aria-current", String(b.dataset.localCat === bm.sub)));
        }
        closeAllFacetPopovers();
        syncLocalFacetBar();
        loadLibrary();
      };
      const delSpan = document.createElement("span");
      delSpan.className = "bookmark-pill-del";
      delSpan.textContent = "✕";
      delSpan.title = "删除书签";
      delSpan.onclick = async e => {
        e.stopPropagation();
        try {
          const r = await call("library", { action: "local-bookmarks", op: "delete", id: bm.id });
          localBookmarksCache = r.bookmarks || [];
          renderLocalBookmarkStrip();
          toast(`已删除书签：${bm.name}`);
        } catch (err) {
          toast(err.message, "i-trash");
        }
      };
      pill.append(nameSpan, delSpan);
      strip.appendChild(pill);
    });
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
          if (localFilters.hiRes) req.hiRes = true;
          const res = await call("library", req);
          if (rev !== libraryRevision) return;
          if (Array.isArray(res.localBookmarks)) localBookmarksCache = res.localBookmarks;
          if (res.facets) {
            populateLocalFacets(res.facets);
            syncLocalFacetBar();
          } else {
            renderLocalBookmarkStrip();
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
          if (localFilters.hiRes) req.hiRes = true;
          const res = await call("library", req);
          if (rev !== libraryRevision) return;
          if (Array.isArray(res.localBookmarks)) localBookmarksCache = res.localBookmarks;
          if (res.facets) {
            populateLocalFacets(res.facets);
            syncLocalFacetBar();
          } else {
            renderLocalBookmarkStrip();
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
      metaParts.push(`${tracks.length} 首歌曲`);
      if (durStr) metaParts.push(durStr);
      const heroMeta = $("albumHeroMeta");
      heroMeta.replaceChildren();
      heroMeta.appendChild(document.createTextNode(metaParts.join(" · ")));
      if (isLocal && (albumGenre || albumCountry || album.year)) {
        const links = document.createElement("div");
        links.className = "album-credit-links";
        if (albumGenre) {
          const b = document.createElement("button");
          b.type = "button";
          b.className = "ed-link-pill";
          b.innerHTML = `<span>${escapeHtml(albumGenre)}</span><span class="pill-sub">流派</span>`;
          b.onclick = () => { localFilters = { genre: albumGenre, country: "", artist: "", decade: "", hiRes: false }; applyLocalQuickFilter("genre", ""); localFilters.genre = albumGenre; syncLocalFacetBar(); loadLibrary(); };
          links.appendChild(b);
        }
        if (albumCountry) {
          const b = document.createElement("button");
          b.type = "button";
          b.className = "ed-link-pill";
          b.innerHTML = `<span>${escapeHtml(albumCountry)}</span><span class="pill-sub">地区</span>`;
          b.onclick = () => { localFilters = { genre: "", country: albumCountry, artist: "", decade: "", hiRes: false }; applyLocalQuickFilter("country", ""); localFilters.country = albumCountry; syncLocalFacetBar(); loadLibrary(); };
          links.appendChild(b);
        }
        const yrNum = parseInt(String(album.year || "").slice(0, 4), 10);
        if (Number.isFinite(yrNum) && yrNum >= 1900 && yrNum <= 2030) {
          const dec = yrNum < 1970 ? "1960s及以前" : `${Math.floor(yrNum / 10) * 10}s`;
          const b = document.createElement("button");
          b.type = "button";
          b.className = "ed-link-pill";
          b.innerHTML = `<span>${escapeHtml(dec)}</span><span class="pill-sub">年代</span>`;
          b.onclick = () => { localFilters = { genre: "", country: "", artist: "", decade: dec, hiRes: false }; applyLocalQuickFilter("decade", ""); localFilters.decade = dec; syncLocalFacetBar(); loadLibrary(); };
          links.appendChild(b);
        }
        heroMeta.appendChild(links);
      }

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

    const exitDetailToClassical = patch => {
      detailStack = [];
      currentDetail = null;
      currentDetailTracks = [];
      $("libraryDetailView").hidden = true;
      if ($("albumAiCuratorCard")) $("albumAiCuratorCard").hidden = true;
      libraryTab = "classical";
      classicalWebState = {
        tab: "works",
        composerKey: "",
        performerKey: "",
        workKey: "",
        albumKey: "",
        alpha: "",
        role: "",
        era: "",
        form: "",
        label: "",
        hiRes: false,
        multiOnly: false,
        focusOpen: false,
        ...patch
      };
      syncRouteToHash(true);
      loadLibrary();
    };

    const renderClassicalSubtitle = (compText, compKey, perfLine, detailObj) => {
      const subWrap = $("albumHeroSubtitle");
      subWrap.replaceChildren();
      const composersArr = Array.isArray(detailObj?.composers) && detailObj.composers.length
        ? detailObj.composers
        : (compText ? [{ key: compKey || "", name: compText }] : []);
      composersArr.forEach((c, i) => {
        if (i > 0) subWrap.appendChild(document.createTextNode(" / "));
        if (c.key) {
          const link = document.createElement("a");
          link.textContent = c.name;
          link.addEventListener("click", e => {
            e.preventDefault();
            exitDetailToClassical({ tab: "works", composerKey: c.key });
          });
          subWrap.appendChild(link);
        } else {
          subWrap.appendChild(document.createTextNode(c.name));
        }
      });
      if (perfLine && !(Array.isArray(detailObj?.credits) && detailObj.credits.length)) {
        if (composersArr.length) subWrap.appendChild(document.createTextNode(" · "));
        const perfSpan = document.createElement("span");
        perfSpan.style.color = "var(--muted)";
        perfSpan.style.fontWeight = "500";
        perfSpan.textContent = perfLine;
        subWrap.appendChild(perfSpan);
      }
      if (!composersArr.length && !perfLine) {
        subWrap.textContent = "古典唱片";
      }
      const credits = Array.isArray(detailObj?.credits) ? detailObj.credits : [];
      const extraEra = detailObj?.era || "";
      const extraLabel = detailObj?.label || "";
      if (credits.length || extraEra || extraLabel) {
        const linksRow = document.createElement("div");
        linksRow.className = "album-credit-links";
        credits.slice(0, 8).forEach(cr => {
          const pill = document.createElement("button");
          pill.type = "button";
          pill.className = "ed-link-pill";
          pill.innerHTML = `<span>${escapeHtml(cr.name)}</span>` + (cr.role ? `<span class="pill-sub">${escapeHtml(cr.role)}</span>` : "");
          pill.onclick = () => exitDetailToClassical({ tab: "works", performerKey: cr.key });
          linksRow.appendChild(pill);
        });
        if (extraLabel) {
          const lbPill = document.createElement("button");
          lbPill.type = "button";
          lbPill.className = "ed-link-pill";
          lbPill.innerHTML = `<span>${escapeHtml(extraLabel)}</span><span class="pill-sub">厂牌</span>`;
          lbPill.onclick = () => exitDetailToClassical({ tab: "albums", label: extraLabel, focusOpen: true });
          linksRow.appendChild(lbPill);
        }
        if (extraEra) {
          const eraPill = document.createElement("button");
          eraPill.type = "button";
          eraPill.className = "ed-link-pill";
          eraPill.innerHTML = `<span>${escapeHtml(extraEra)}</span><span class="pill-sub">时期</span>`;
          eraPill.onclick = () => exitDetailToClassical({ tab: "albums", era: extraEra });
          linksRow.appendChild(eraPill);
        }
        subWrap.appendChild(linksRow);
      }
    };

    renderClassicalSubtitle(album.composer || "", album.composerKey || "", album.performerLine || "", album);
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
      renderClassicalSubtitle(finalComp, finalCompKey, finalPerf, detail);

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

  if ($("btnFacetHiRes")) {
    $("btnFacetHiRes").addEventListener("click", () => {
      localFilters.hiRes = !localFilters.hiRes;
      syncLocalFacetBar();
      loadLibrary();
    });
  }

  if ($("btnSaveLocalBookmark")) {
    $("btnSaveLocalBookmark").addEventListener("click", async () => {
      const parts = [
        localFilters.genre,
        localFilters.country,
        localFilters.artist,
        localFilters.decade,
        localFilters.hiRes ? "Hi-Res" : ""
      ].filter(Boolean);
      const suggested = parts.join(" · ") || "我的曲库筛选";
      const name = window.prompt("保存当前标准库 Focus 筛选为书签：", suggested);
      if (!name || !name.trim()) return;
      try {
        const r = await call("library", {
          action: "local-bookmarks",
          op: "save",
          name: name.trim(),
          sub: localSubCat,
          genre: localFilters.genre || "",
          country: localFilters.country || "",
          artist: localFilters.artist || "",
          decade: localFilters.decade || "",
          hiRes: Boolean(localFilters.hiRes)
        });
        localBookmarksCache = r.bookmarks || [];
        renderLocalBookmarkStrip();
        toast(`已保存标准库书签：${name.trim()}`, "i-star");
      } catch (err) {
        toast(err.message || "保存书签失败", "i-trash");
      }
    });
  }

  if ($("btnResetLibFilters")) {
    $("btnResetLibFilters").addEventListener("click", () => {
      localFilters = { genre: "", country: "", artist: "", decade: "", hiRes: false };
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
    role: "",
    era: "",
    form: "",
    label: "",
    hiRes: false,
    multiOnly: false,
    focusOpen: false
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

    const navToClassical = patch => {
      classicalWebState = {
        ...classicalWebState,
        composerKey: "",
        performerKey: "",
        workKey: "",
        alpha: "",
        role: "",
        era: "",
        form: "",
        label: "",
        hiRes: false,
        multiOnly: false,
        focusOpen: false,
        ...patch
      };
      syncRouteToHash(true);
      loadLibrary();
    };

    // 1. Work Multi-Recording Comparison View (Roon Compositions / Versions Style)
    if (classicalWebState.workKey) {
      const work = await call("library", { action: "classical", workKey: classicalWebState.workKey, query });
      if (rev !== libraryRevision) return;
      container.replaceChildren();
      const perfs = work.performances || [];
      $("libraryTitle").textContent = work.title || "古典作品";
      $("libraryCountText").textContent = `${work.composer || ""} · ${perfs.length} 个录音版本`;

      const backBar = document.createElement("div");
      backBar.className = "shelf-nav";
      const backBtn = document.createElement("button");
      backBtn.className = "subtle";
      backBtn.innerHTML = `<svg class="icon" style="width:15px;height:15px;"><use href="#i-back"/></svg> 返回作品目录`;
      backBtn.onclick = () => { classicalWebState.workKey = ""; loadLibrary(); };
      backBar.appendChild(backBtn);
      container.appendChild(backBar);

      // Editorial Work Summary Header (Clickable Composer + Era/Form + Duration Spread)
      const workHead = document.createElement("div");
      workHead.className = "work-editorial-header";
      const wEyebrow = document.createElement("div");
      wEyebrow.className = "ed-eyebrow";
      if (work.composer) {
        const compPill = document.createElement("button");
        compPill.type = "button";
        compPill.className = "ed-link-pill active";
        compPill.textContent = work.composer;
        if (work.composerKey) {
          compPill.onclick = () => navToClassical({ tab: "works", composerKey: work.composerKey });
        }
        wEyebrow.appendChild(compPill);
      }
      if (work.era) {
        const eraPill = document.createElement("button");
        eraPill.type = "button";
        eraPill.className = "ed-link-pill";
        eraPill.textContent = work.era;
        eraPill.onclick = () => navToClassical({ tab: "works", era: work.era });
        wEyebrow.appendChild(eraPill);
      }
      if (work.form) {
        const formPill = document.createElement("button");
        formPill.type = "button";
        formPill.className = "ed-link-pill";
        formPill.textContent = work.form;
        formPill.onclick = () => navToClassical({ tab: "works", form: work.form, focusOpen: true });
        wEyebrow.appendChild(formPill);
      }
      const wTitle = document.createElement("h2");
      wTitle.className = "ed-title";
      wTitle.textContent = work.title || "古典作品";
      const wStats = document.createElement("div");
      wStats.className = "ed-stats";
      const durs = perfs.map(p => Number(p.duration || 0)).filter(d => d > 0);
      const statLine = [`共 ${perfs.length} 个馆藏录音`];
      if (durs.length >= 2) {
        const minD = Math.min(...durs);
        const maxD = Math.max(...durs);
        statLine.push(minD === maxD ? `时长 ${clock(minD)}` : `演奏时长区间 ${clock(minD)} – ${clock(maxD)}`);
      } else if (durs.length === 1) {
        statLine.push(`总时长 ${clock(durs[0])}`);
      }
      wStats.textContent = statLine.join(" · ");
      workHead.append(wEyebrow, wTitle, wStats);
      container.appendChild(workHead);

      // Route H: AI Multi-Version Comparison Review (when >= 2 recordings in collection)
      if (perfs.length >= 2) {
        const aiCard = document.createElement("section");
        aiCard.className = "ai-compare-card";
        const aiHead = document.createElement("div");
        aiHead.className = "ai-compare-head";
        const aiTitle = document.createElement("div");
        aiTitle.className = "ai-compare-title";
        aiTitle.textContent = `✨ AI 馆藏版本横向对比点评（${perfs.length} 版）`;
        const aiBtns = document.createElement("div");
        aiBtns.style.cssText = "display:flex; gap:8px; align-items:center;";
        const aiRunBtn = document.createElement("button");
        aiRunBtn.type = "button";
        aiRunBtn.className = "subtle";
        aiRunBtn.textContent = "生成版本对比";
        const aiRegenBtn = document.createElement("button");
        aiRegenBtn.type = "button";
        aiRegenBtn.className = "ghost";
        aiRegenBtn.style.fontSize = "12px";
        aiRegenBtn.textContent = "重新生成";
        aiRegenBtn.hidden = true;
        aiBtns.append(aiRunBtn, aiRegenBtn);
        aiHead.append(aiTitle, aiBtns);
        const aiBody = document.createElement("div");
        aiBody.className = "ai-compare-body";
        aiBody.hidden = true;
        aiCard.append(aiHead, aiBody);

        const formatAiCompare = txt => {
          const safe = escapeHtml(String(txt || "").trim());
          return safe
            .replace(/\*\*(.+?)\*\*/g, "<strong>$1</strong>")
            .replace(/^###\s*(.+)$/gm, "<strong>$1</strong>");
        };

        const runAiCompare = async (force = false) => {
          aiRunBtn.disabled = true;
          aiRegenBtn.disabled = true;
          aiBody.hidden = false;
          aiBody.textContent = "正在分析馆藏各录音版本的指挥、乐团、厂牌与演奏时长差异…";
          try {
            let r = await call("library", { action: "classical-compare-ai", workKey: work.key, force });
            if (rev !== libraryRevision) return;
            if (r.job) {
              for (let tries = 0; tries < 75; tries++) {
                await new Promise(ok => setTimeout(ok, 900));
                if (rev !== libraryRevision) return;
                r = await call("library", { action: "classical-compare-ai", job: r.job });
                if (r.done || r.content || r.error) break;
              }
            }
            if (r.error) throw new Error(r.error);
            const text = r.content || r.reply || "";
            if (!text) throw new Error("AI 返回内容为空");
            aiBody.innerHTML = formatAiCompare(text);
            aiRunBtn.hidden = true;
            aiRegenBtn.hidden = false;
          } catch (err) {
            aiBody.textContent = `生成失败：${err.message}`;
          } finally {
            aiRunBtn.disabled = false;
            aiRegenBtn.disabled = false;
          }
        };
        aiRunBtn.onclick = () => runAiCompare(false);
        aiRegenBtn.onclick = () => runAiCompare(true);
        container.appendChild(aiCard);
      }

      perfs.forEach((perf, idx) => {
        const card = document.createElement("section");
        card.className = "shelf-score" + (perf.preferred ? " is-preferred" : "");
        const header = document.createElement("header");
        header.appendChild(shelfCover(perf.cover, perf.performerLine || perf.album || work.title, false));
        const meta = document.createElement("div");
        meta.style.minWidth = "0";
        const titleEl = document.createElement("div");
        titleEl.className = "shelf-title";
        if (perf.preferred) {
          const prefTag = document.createElement("span");
          prefTag.className = "ver-badge-pref";
          prefTag.textContent = "★ 首选版本";
          titleEl.appendChild(prefTag);
        }
        const version = perfs.length > 1 ? `录音 ${idx + 1} · ` : "";
        titleEl.appendChild(document.createTextNode(version + (perf.performerLine || perf.album || "未知演绎")));
        meta.appendChild(titleEl);

        // Structured Comparison Spec Row (Duration + Year + Clickable Label + Audio Spec)
        const specRow = document.createElement("div");
        specRow.className = "ver-spec-row";
        if (perf.duration > 0) {
          const durChip = document.createElement("span");
          durChip.className = "ver-dur-chip";
          durChip.textContent = clock(perf.duration);
          specRow.appendChild(durChip);
        }
        if (perf.year) {
          const yr = document.createElement("span");
          yr.textContent = `${perf.year}年`;
          specRow.appendChild(yr);
        }
        if (perf.label) {
          const lbBtn = document.createElement("button");
          lbBtn.type = "button";
          lbBtn.className = "ed-link-pill";
          lbBtn.textContent = perf.label;
          lbBtn.onclick = () => navToClassical({ tab: "albums", label: perf.label, focusOpen: true });
          specRow.appendChild(lbBtn);
        }
        if (perf.audioBadge) {
          const ab = document.createElement("span");
          ab.className = "comp-era-pill";
          ab.style.marginTop = "0";
          ab.textContent = perf.audioBadge;
          specRow.appendChild(ab);
        }
        if (perf.album && perf.album !== "未知专辑") {
          const al = document.createElement("span");
          al.textContent = perf.album;
          specRow.appendChild(al);
        }
        meta.appendChild(specRow);

        // Hyperlinked Credits Row (Conductors / Soloists / Ensembles)
        if (Array.isArray(perf.credits) && perf.credits.length > 0) {
          const credRow = document.createElement("div");
          credRow.className = "ver-credits-row";
          perf.credits.slice(0, 6).forEach(cr => {
            const pill = document.createElement("button");
            pill.type = "button";
            pill.className = "ed-link-pill";
            pill.innerHTML = `<span>${escapeHtml(cr.name)}</span>` + (cr.role ? `<span class="pill-sub">${escapeHtml(cr.role)}</span>` : "");
            pill.onclick = () => navToClassical({ tab: "works", performerKey: cr.key });
            credRow.appendChild(pill);
          });
          meta.appendChild(credRow);
        }

        const actionsWrap = document.createElement("div");
        actionsWrap.style.cssText = "display:flex; gap:8px; align-items:center; flex-wrap:wrap;";
        if (perfs.length > 1 && perf.albumKey) {
          const prefBtn = document.createElement("button");
          prefBtn.type = "button";
          prefBtn.className = "subtle ver-pref-btn" + (perf.preferred ? " active" : "");
          prefBtn.textContent = perf.preferred ? "★ 已设首选" : "☆ 设为首选";
          prefBtn.onclick = async () => {
            try {
              await call("library", {
                action: "classical-prefer",
                workKey: work.key,
                albumKey: perf.preferred ? "" : perf.albumKey
              });
              toast(perf.preferred ? "已取消首选版本" : "已设为该作品首选版本", "i-star");
              loadLibrary();
            } catch (e) {
              toast(e.message || "设置失败", "i-trash");
            }
          };
          actionsWrap.appendChild(prefBtn);
        }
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

      // Route D: Cross-Source Streaming Versions (Qobuz / TIDAL)
      const svPlats = ["qobuz", "tidal"].filter(p => typeof isSearchPlatformAllowed !== "function" || isSearchPlatformAllowed(p));
      if (svPlats.length > 0) {
        const svBox = document.createElement("section");
        svBox.className = "streaming-versions-section";
        const svHead = document.createElement("div");
        svHead.className = "sv-head";
        const svLeft = document.createElement("div");
        svLeft.innerHTML = `<div class="sv-title">流媒体更多录音版本（Qobuz / TIDAL）</div><div class="sv-sub">与本地馆藏互补，点击唱片可直接试听或一键加入下载入库</div>`;
        const svCtrls = document.createElement("div");
        svCtrls.className = "sv-controls";
        const svInput = document.createElement("input");
        svInput.type = "search";
        svInput.className = "sv-query-input";
        svInput.value = work.streamingQuery || work.title || "";
        svInput.placeholder = "输入作曲家与作品编号…";
        const svBtn = document.createElement("button");
        svBtn.type = "button";
        svBtn.className = "primary";
        svBtn.textContent = "检索名版";
        svCtrls.append(svInput, svBtn);
        svHead.append(svLeft, svCtrls);
        const svStatus = document.createElement("div");
        svStatus.className = "sv-sub";
        svStatus.style.marginTop = "10px";
        const svGrid = document.createElement("div");
        svGrid.className = "sv-grid";
        svGrid.hidden = true;
        svBox.append(svHead, svStatus, svGrid);

        const runSvSearch = async () => {
          const qText = svInput.value.trim();
          if (!qText) return;
          svBtn.disabled = true;
          svBtn.textContent = "检索中…";
          svStatus.textContent = `正在并行检索 ${svPlats.map(p => p.toUpperCase()).join(" / ")}：“${qText}”…`;
          svGrid.replaceChildren();
          svGrid.hidden = true;
          try {
            const results = await Promise.allSettled(
              svPlats.map(p => call("library", { action: `${p}-collections`, kind: "ALBUM", query: qText }).then(r => ({ plat: p, items: r.collections || [] })))
            );
            const merged = [];
            results.forEach(r => {
              if (r.status === "fulfilled") {
                r.value.items.slice(0, 8).forEach(it => merged.push({ ...it, _plat: r.value.plat, source: r.value.plat, kind: r.value.plat, isLocal: false }));
              }
            });
            if (!merged.length) {
              svStatus.textContent = "未检索到匹配的流媒体专辑，可尝试微调关键词（如改用英文作曲家姓氏 + 作品号）。";
            } else {
              svStatus.textContent = `找到 ${merged.length} 张流媒体录音唱片：`;
              svGrid.hidden = false;
              merged.forEach(item => {
                const card = document.createElement("button");
                card.type = "button";
                card.className = "sv-card";
                card.appendChild(shelfCover(getArtworkUrl(item, 320), item.title, false));
                const info = document.createElement("div");
                info.style.minWidth = "0";
                info.innerHTML = `
                  <div class="sv-card-title">${escapeHtml(item.title || "")}</div>
                  <div class="sv-card-meta">${escapeHtml(item.artist || item.subtitle || "")}</div>
                  <span class="sv-plat-tag">${item._plat === "qobuz" ? "Qobuz" : "TIDAL"}</span>
                `;
                card.appendChild(info);
                card.onclick = () => openAlbumDetail(item);
                svGrid.appendChild(card);
              });
            }
          } catch (err) {
            svStatus.textContent = `检索失败：${err.message}`;
          } finally {
            svBtn.disabled = false;
            svBtn.textContent = "检索名版";
          }
        };
        svBtn.onclick = runSvSearch;
        svInput.addEventListener("keydown", e => { if (e.key === "Enter") { e.preventDefault(); runSvSearch(); } });
        container.appendChild(svBox);
      }
      return;
    }

    // 2. Main 4-Tab Classical Hall (作曲家 / 专辑 / 作品目录 / 指挥与乐团)
    const currentTab = classicalWebState.tab || "composers";
    const allowFocus = !classicalWebState.composerKey && !classicalWebState.performerKey && currentTab !== "performers";
    const activeEra = allowFocus ? (classicalWebState.era || "") : "";
    const activeForm = (allowFocus || Boolean(classicalWebState.composerKey)) ? (classicalWebState.form || "") : "";
    const activeLabel = allowFocus ? (classicalWebState.label || "") : "";
    const activeHiRes = allowFocus ? Boolean(classicalWebState.hiRes) : false;
    const activeMultiOnly = ((allowFocus && currentTab === "works") || Boolean(classicalWebState.composerKey))
      ? Boolean(classicalWebState.multiOnly)
      : false;
    const res = await call("library", {
      action: "classical",
      tab: currentTab,
      composerKey: classicalWebState.composerKey,
      performerKey: classicalWebState.performerKey,
      era: activeEra,
      form: activeForm,
      label: activeLabel,
      hiRes: activeHiRes,
      multiOnly: activeMultiOnly,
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

    const hasFocusFilters = () => Boolean(
      classicalWebState.era || classicalWebState.form || classicalWebState.label || classicalWebState.hiRes || (activeTab === "works" && classicalWebState.multiOnly)
    );

    const renderClassicalEraBar = bucketKey => {
      if (res.filterTitle) return;
      const order = Array.isArray(res.eraOrder) && res.eraOrder.length
        ? res.eraOrder
        : ["巴洛克", "古典主义", "浪漫主义", "印象与现代"];
      const counts = (res.eraCounts && res.eraCounts[bucketKey]) || {};
      const total = (res.eraTotals && typeof res.eraTotals[bucketKey] === "number")
        ? res.eraTotals[bucketKey]
        : 0;
      const eraChips = [];
      for (const e of order) {
        const n = Number(counts[e] || 0);
        if (n > 0 || classicalWebState.era === e) eraChips.push([e, e, n]);
      }

      const formOrder = Array.isArray(res.formOrder) ? res.formOrder : [];
      const formCounts = (res.formCounts && res.formCounts[bucketKey]) || {};
      const formChips = [];
      for (const f of formOrder) {
        const n = Number(formCounts[f] || 0);
        if (n > 0 || classicalWebState.form === f) formChips.push([f, f, n]);
      }

      const labelList = Array.isArray(res.labelCounts && res.labelCounts[bucketKey])
        ? res.labelCounts[bucketKey]
        : [];
      const hiResCount = Number(res.focusCounts?.hiRes?.[bucketKey] || 0);
      const multiCount = Number(res.focusCounts?.multiOnly?.works || 0);

      const extraCount = (classicalWebState.form ? 1 : 0)
        + (classicalWebState.label ? 1 : 0)
        + (classicalWebState.hiRes ? 1 : 0)
        + (bucketKey === "works" && classicalWebState.multiOnly ? 1 : 0);

      if (!eraChips.length && !formChips.length && !labelList.length && !hiResCount && !multiCount) return;

      const wrap = document.createElement("div");
      wrap.className = "classical-focus-wrap";

      // Route E: Roon Focus Bookmarks Strip
      const savedBookmarks = Array.isArray(res.bookmarks) ? res.bookmarks : [];
      if (savedBookmarks.length > 0) {
        const bmStrip = document.createElement("div");
        bmStrip.className = "bookmark-strip";
        const bmLbl = document.createElement("span");
        bmLbl.className = "bookmark-strip-label";
        bmLbl.textContent = "书签";
        bmStrip.appendChild(bmLbl);
        savedBookmarks.forEach(bm => {
          const pill = document.createElement("div");
          pill.className = "bookmark-pill";
          const nameSpan = document.createElement("span");
          nameSpan.textContent = `★ ${bm.name}`;
          nameSpan.onclick = () => navToClassical({
            tab: bm.tab || currentTab,
            era: bm.era || "",
            form: bm.form || "",
            label: bm.label || "",
            hiRes: Boolean(bm.hiRes),
            multiOnly: Boolean(bm.multiOnly),
            focusOpen: Boolean(bm.form || bm.label || bm.hiRes || bm.multiOnly)
          });
          const delSpan = document.createElement("span");
          delSpan.className = "bookmark-pill-del";
          delSpan.textContent = "✕";
          delSpan.title = "删除书签";
          delSpan.onclick = async e => {
            e.stopPropagation();
            try {
              await call("library", { action: "classical-bookmarks", op: "delete", id: bm.id });
              toast(`已删除书签：${bm.name}`);
              loadLibrary();
            } catch (err) {
              toast(err.message, "i-trash");
            }
          };
          pill.append(nameSpan, delSpan);
          bmStrip.appendChild(pill);
        });
        wrap.appendChild(bmStrip);
      }

      const saveCurrentBookmark = async () => {
        const parts = [
          classicalWebState.era,
          classicalWebState.form,
          classicalWebState.label,
          classicalWebState.hiRes ? "Hi-Res" : "",
          classicalWebState.multiOnly ? "多版本" : ""
        ].filter(Boolean);
        const suggested = parts.join(" · ") || "古典精选";
        const name = window.prompt("保存当前 Focus 筛选为书签名称：", suggested);
        if (!name || !name.trim()) return;
        try {
          await call("library", {
            action: "classical-bookmarks",
            op: "save",
            name: name.trim(),
            tab: activeTab,
            era: classicalWebState.era || "",
            form: classicalWebState.form || "",
            label: classicalWebState.label || "",
            hiRes: Boolean(classicalWebState.hiRes),
            multiOnly: Boolean(classicalWebState.multiOnly)
          });
          toast(`已保存 Focus 书签：${name.trim()}`, "i-star");
          loadLibrary();
        } catch (err) {
          toast(err.message || "保存书签失败", "i-trash");
        }
      };

      const bar = document.createElement("div");
      bar.className = "classical-era-bar";
      bar.setAttribute("role", "tablist");
      bar.setAttribute("aria-label", "按历史时期与 Focus 筛选");
      [["", "全部时期", total], ...eraChips].forEach(([val, label, count]) => {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = (classicalWebState.era || "") === val ? "active" : "";
        const txt = document.createElement("span");
        txt.textContent = label;
        btn.appendChild(txt);
        if (count > 0) {
          const cnt = document.createElement("span");
          cnt.className = "era-count";
          cnt.textContent = String(count);
          btn.appendChild(cnt);
        }
        btn.onclick = () => {
          classicalWebState.era = val;
          classicalWebState.alpha = "";
          syncRouteToHash(true);
          loadLibrary();
        };
        bar.appendChild(btn);
      });

      const hasDrawer = formChips.length > 0 || labelList.length > 0 || hiResCount > 0 || (bucketKey === "works" && multiCount > 0);
      if (hasDrawer) {
        const toggle = document.createElement("button");
        toggle.type = "button";
        toggle.className = "focus-toggle-btn" + (classicalWebState.focusOpen || extraCount > 0 ? " active" : "");
        toggle.innerHTML = `<span>Focus 筛选</span>`
          + (extraCount > 0 ? `<span class="focus-toggle-badge">${extraCount}</span>` : "")
          + `<span style="font-size:10px;opacity:0.75;">${classicalWebState.focusOpen ? "▲" : "▼"}</span>`;
        toggle.onclick = () => {
          classicalWebState.focusOpen = !classicalWebState.focusOpen;
          loadLibrary();
        };
        bar.appendChild(toggle);
      }
      wrap.appendChild(bar);

      // Active Focus removable chips (shown cleanly when drawer is collapsed)
      if (extraCount > 0 && !classicalWebState.focusOpen) {
        const activeStrip = document.createElement("div");
        activeStrip.className = "focus-active-strip";
        const addActiveChip = (text, onRemove) => {
          const c = document.createElement("button");
          c.type = "button";
          c.className = "focus-active-chip";
          c.textContent = `${text} ✕`;
          c.onclick = () => {
            onRemove();
            classicalWebState.alpha = "";
            syncRouteToHash(true);
            loadLibrary();
          };
          activeStrip.appendChild(c);
        };
        if (classicalWebState.form) addActiveChip(`体裁：${classicalWebState.form}`, () => { classicalWebState.form = ""; });
        if (classicalWebState.label) addActiveChip(`厂牌：${classicalWebState.label}`, () => { classicalWebState.label = ""; });
        if (classicalWebState.hiRes) addActiveChip("Hi-Res / DSD", () => { classicalWebState.hiRes = false; });
        if (bucketKey === "works" && classicalWebState.multiOnly) addActiveChip("多版本作品", () => { classicalWebState.multiOnly = false; });
        if (extraCount + (classicalWebState.era ? 1 : 0) > 1) {
          const resetBtn = document.createElement("button");
          resetBtn.type = "button";
          resetBtn.className = "focus-reset-btn";
          resetBtn.textContent = "重置全部";
          resetBtn.onclick = () => {
            classicalWebState.era = "";
            classicalWebState.form = "";
            classicalWebState.label = "";
            classicalWebState.hiRes = false;
            classicalWebState.multiOnly = false;
            classicalWebState.alpha = "";
            syncRouteToHash(true);
            loadLibrary();
          };
          activeStrip.appendChild(resetBtn);
        }
        wrap.appendChild(activeStrip);
      }

      // Expandable Roon Focus Panel
      if (hasDrawer && classicalWebState.focusOpen) {
        const panel = document.createElement("div");
        panel.className = "classical-focus-panel";

        const makeChip = (label, count, active, onClick) => {
          const btn = document.createElement("button");
          btn.type = "button";
          if (active) btn.className = "active";
          const txt = document.createElement("span");
          txt.textContent = label;
          btn.appendChild(txt);
          if (typeof count === "number" && count > 0) {
            const cnt = document.createElement("span");
            cnt.className = "era-count";
            cnt.textContent = String(count);
            btn.appendChild(cnt);
          }
          btn.onclick = onClick;
          return btn;
        };

        if (formChips.length > 0) {
          const row = document.createElement("div");
          row.className = "focus-row";
          const lbl = document.createElement("div");
          lbl.className = "focus-row-label";
          lbl.textContent = "体裁";
          const chips = document.createElement("div");
          chips.className = "focus-chips";
          chips.appendChild(makeChip("全部", null, !classicalWebState.form, () => {
            classicalWebState.form = "";
            classicalWebState.alpha = "";
            syncRouteToHash(true);
            loadLibrary();
          }));
          formChips.forEach(([val, label, count]) => {
            chips.appendChild(makeChip(label, count, classicalWebState.form === val, () => {
              classicalWebState.form = classicalWebState.form === val ? "" : val;
              classicalWebState.alpha = "";
              syncRouteToHash(true);
              loadLibrary();
            }));
          });
          row.append(lbl, chips);
          panel.appendChild(row);
        }

        if (labelList.length > 0 || classicalWebState.label) {
          const row = document.createElement("div");
          row.className = "focus-row";
          const lbl = document.createElement("div");
          lbl.className = "focus-row-label";
          lbl.textContent = "厂牌";
          const chips = document.createElement("div");
          chips.className = "focus-chips";
          chips.appendChild(makeChip("全部", null, !classicalWebState.label, () => {
            classicalWebState.label = "";
            classicalWebState.alpha = "";
            syncRouteToHash(true);
            loadLibrary();
          }));
          const shownLabels = [...labelList];
          if (classicalWebState.label && !shownLabels.some(x => x.name === classicalWebState.label)) {
            shownLabels.unshift({ name: classicalWebState.label, count: 0 });
          }
          shownLabels.slice(0, 14).forEach(item => {
            chips.appendChild(makeChip(item.name, item.count, classicalWebState.label === item.name, () => {
              classicalWebState.label = classicalWebState.label === item.name ? "" : item.name;
              classicalWebState.alpha = "";
              syncRouteToHash(true);
              loadLibrary();
            }));
          });
          row.append(lbl, chips);
          panel.appendChild(row);
        }

        if (hiResCount > 0 || classicalWebState.hiRes || (bucketKey === "works" && (multiCount > 0 || classicalWebState.multiOnly)) || hasFocusFilters()) {
          const row = document.createElement("div");
          row.className = "focus-row";
          const lbl = document.createElement("div");
          lbl.className = "focus-row-label";
          lbl.textContent = "品质";
          const chips = document.createElement("div");
          chips.className = "focus-chips";
          if (hiResCount > 0 || classicalWebState.hiRes) {
            chips.appendChild(makeChip("Hi-Res / DSD", hiResCount, Boolean(classicalWebState.hiRes), () => {
              classicalWebState.hiRes = !classicalWebState.hiRes;
              classicalWebState.alpha = "";
              syncRouteToHash(true);
              loadLibrary();
            }));
          }
          if (bucketKey === "works" && (multiCount > 0 || classicalWebState.multiOnly)) {
            chips.appendChild(makeChip("仅看多版本作品", multiCount, Boolean(classicalWebState.multiOnly), () => {
              classicalWebState.multiOnly = !classicalWebState.multiOnly;
              syncRouteToHash(true);
              loadLibrary();
            }));
          }
          if (hasFocusFilters()) {
            const bmSaveBtn = document.createElement("button");
            bmSaveBtn.type = "button";
            bmSaveBtn.className = "focus-reset-btn";
            bmSaveBtn.style.color = "var(--accent)";
            bmSaveBtn.textContent = "☆ 存为书签";
            bmSaveBtn.onclick = saveCurrentBookmark;
            chips.appendChild(bmSaveBtn);

            const resetBtn = document.createElement("button");
            resetBtn.type = "button";
            resetBtn.className = "focus-reset-btn";
            resetBtn.textContent = "✕ 重置 Focus";
            resetBtn.onclick = () => {
              classicalWebState.era = "";
              classicalWebState.form = "";
              classicalWebState.label = "";
              classicalWebState.hiRes = false;
              classicalWebState.multiOnly = false;
              classicalWebState.alpha = "";
              syncRouteToHash(true);
              loadLibrary();
            };
            chips.appendChild(resetBtn);
          }
          row.append(lbl, chips);
          panel.appendChild(row);
        }

        wrap.appendChild(panel);
      }

      container.appendChild(wrap);
    };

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
          role: "",
          era: id === "performers" ? "" : (classicalWebState.era || ""),
          form: id === "performers" ? "" : (classicalWebState.form || ""),
          label: id === "performers" ? "" : (classicalWebState.label || ""),
          hiRes: id === "performers" ? false : Boolean(classicalWebState.hiRes),
          multiOnly: id === "works" ? Boolean(classicalWebState.multiOnly) : false,
          focusOpen: id === "performers" ? false : Boolean(classicalWebState.focusOpen)
        };
        syncRouteToHash(true);
        loadLibrary();
      };
      nav.appendChild(b);
    });

    const rightControls = document.createElement("div");
    rightControls.className = "shelf-nav-right";
    const insightsBtn = document.createElement("button");
    insightsBtn.type = "button";
    insightsBtn.className = "subtle";
    insightsBtn.textContent = "聆听画像";
    insightsBtn.title = "查看古典聆听时长、常听作曲家与时期/体裁分布";
    insightsBtn.onclick = () => openClassicalInsightsModal(navToClassical);
    rightControls.appendChild(insightsBtn);
    const radioBtn = document.createElement("button");
    radioBtn.type = "button";
    radioBtn.className = "subtle";
    radioBtn.innerHTML = `<svg class="icon" style="width:15px;height:15px;"><use href="#i-sparkles"/></svg> 古典电台`;
    radioBtn.title = "基于当前聆听脉络，挑选一部完整的关联古典作品入队播放";
    radioBtn.onclick = async () => {
      try {
        const playOnServer = webPlayerMode || !central;
        const rr = await call("library", { action: "classical-radio", play: playOnServer });
        if (playOnServer && rr?.state) renderPlayback(rr.state);
        else if (Array.isArray(rr?.tracks) && rr.tracks.length) await playTracks(rr.tracks, false, 0);
        toast(`📻 古典电台：${[rr.composer?.split(" · ")[0], rr.workTitle].filter(Boolean).join(" · ")}`, "i-sparkles");
      } catch (err) {
        toast(`古典电台启动失败：${err.message}`, "i-trash");
      }
    };
    rightControls.appendChild(radioBtn);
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

    if (res.composerProfile && res.composerProfile.key) {
      const cp = res.composerProfile;
      const { primary, secondary } = splitBilingualName(cp.name);
      const hero = document.createElement("section");
      hero.className = "classical-editorial-hero";
      hero.appendChild(shelfCover(cp.cover, primary, false));

      const body = document.createElement("div");
      body.className = "ed-body";

      const topRow = document.createElement("div");
      topRow.className = "ed-top-row";
      const headLeft = document.createElement("div");
      const eye = document.createElement("div");
      eye.className = "ed-eyebrow";
      eye.appendChild(document.createTextNode("作曲家档案"));
      if (cp.era) {
        const eraPill = document.createElement("button");
        eraPill.type = "button";
        eraPill.className = "ed-link-pill active";
        eraPill.textContent = cp.years ? `${cp.era} · ${cp.years}` : cp.era;
        eraPill.onclick = () => navToClassical({ tab: "composers", era: cp.era });
        eye.appendChild(eraPill);
      }
      const h2 = document.createElement("h2");
      h2.className = "ed-title";
      h2.textContent = primary;
      headLeft.append(eye, h2);
      if (secondary) {
        const orig = document.createElement("div");
        orig.className = "ed-orig";
        orig.textContent = secondary;
        headLeft.appendChild(orig);
      }

      const backBtn = document.createElement("button");
      backBtn.type = "button";
      backBtn.className = "ghost";
      backBtn.style.cssText = "font-size:12.5px; color:var(--accent);";
      backBtn.textContent = "✕ 返回全部馆藏";
      backBtn.onclick = () => navToClassical({ tab: "composers" });
      topRow.append(headLeft, backBtn);
      body.appendChild(topRow);

      const statLine = document.createElement("div");
      statLine.className = "ed-stats";
      statLine.textContent = [
        `${cp.workCount || 0} 部作品`,
        `${cp.albumCount || 0} 张专辑`,
        `${cp.trackCount || 0} 个乐章`,
        cp.multiVersionCount ? `${cp.multiVersionCount} 部多版本` : "",
        cp.hiResCount ? `${cp.hiResCount} 部 Hi-Res` : ""
      ].filter(Boolean).join(" · ");
      body.appendChild(statLine);

      // Actions: 作品 / 专辑 + 多版本开关
      const actions = document.createElement("div");
      actions.className = "ed-actions";
      [
        ["works", `作品 (${stats.works || 0})`],
        ["albums", `专辑 (${stats.albums || 0})`]
      ].forEach(([mode, text]) => {
        const pill = document.createElement("button");
        pill.type = "button";
        pill.className = activeTab === mode ? "primary" : "subtle";
        pill.style.cssText = "padding:4px 12px; font-size:12.5px;";
        pill.textContent = text;
        pill.onclick = () => {
          classicalWebState.tab = mode;
          syncRouteToHash(true);
          loadLibrary();
        };
        actions.appendChild(pill);
      });
      if (cp.multiVersionCount > 0) {
        const multiBtn = document.createElement("button");
        multiBtn.type = "button";
        multiBtn.className = "ed-link-pill" + (classicalWebState.multiOnly ? " active" : "");
        multiBtn.textContent = `仅看多版本 (${cp.multiVersionCount})`;
        multiBtn.onclick = () => {
          classicalWebState.multiOnly = !classicalWebState.multiOnly;
          classicalWebState.tab = "works";
          syncRouteToHash(true);
          loadLibrary();
        };
        actions.appendChild(multiBtn);
      }
      if (cp.streamingQuery) {
        const streamBtn = document.createElement("button");
        streamBtn.type = "button";
        streamBtn.className = "ed-link-pill";
        streamBtn.textContent = "Qobuz / TIDAL 探索 ↗";
        streamBtn.onclick = () => {
          currentSearchSource = "qobuz,tidal";
          currentSearchKind = "ALBUM";
          $("globalSearchInput").value = cp.streamingQuery;
          syncSearchSourceControls();
          document.querySelectorAll("[data-search-kind]").forEach(b => b.setAttribute("aria-current", String(b.dataset.searchKind === "ALBUM")));
          showView("search");
          executeGlobalSearch();
        };
        actions.appendChild(streamBtn);
      }
      body.appendChild(actions);

      // Composer Forms quick filter
      if (Array.isArray(cp.forms) && cp.forms.length > 1) {
        const fRow = document.createElement("div");
        fRow.className = "ed-link-row";
        const fl = document.createElement("span");
        fl.className = "ed-link-label";
        fl.textContent = "作品体裁";
        fRow.appendChild(fl);
        const allF = document.createElement("button");
        allF.type = "button";
        allF.className = "ed-link-pill" + (!classicalWebState.form ? " active" : "");
        allF.textContent = "全部";
        allF.onclick = () => { classicalWebState.form = ""; syncRouteToHash(true); loadLibrary(); };
        fRow.appendChild(allF);
        cp.forms.forEach(f => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "ed-link-pill" + (classicalWebState.form === f.name ? " active" : "");
          btn.innerHTML = `<span>${escapeHtml(f.name)}</span><span class="pill-sub">${f.count}</span>`;
          btn.onclick = () => {
            classicalWebState.form = classicalWebState.form === f.name ? "" : f.name;
            classicalWebState.tab = "works";
            syncRouteToHash(true);
            loadLibrary();
          };
          fRow.appendChild(btn);
        });
        body.appendChild(fRow);
      }

      // Hyperlinked Top Performers
      if (Array.isArray(cp.topPerformers) && cp.topPerformers.length > 0) {
        const pRow = document.createElement("div");
        pRow.className = "ed-link-row";
        const pl = document.createElement("span");
        pl.className = "ed-link-label";
        pl.textContent = "代表演绎";
        pRow.appendChild(pl);
        cp.topPerformers.slice(0, 8).forEach(tp => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "ed-link-pill";
          const shortN = splitBilingualName(tp.name).primary;
          btn.innerHTML = `<span>${escapeHtml(shortN)}</span>` + (tp.role ? `<span class="pill-sub">${escapeHtml(tp.role)}</span>` : "");
          btn.onclick = () => navToClassical({ tab: "works", performerKey: tp.key });
          pRow.appendChild(btn);
        });
        body.appendChild(pRow);
      }

      // Hyperlinked Labels
      if (Array.isArray(cp.labels) && cp.labels.length > 0) {
        const lRow = document.createElement("div");
        lRow.className = "ed-link-row";
        const ll = document.createElement("span");
        ll.className = "ed-link-label";
        ll.textContent = "唱片厂牌";
        lRow.appendChild(ll);
        cp.labels.slice(0, 6).forEach(lb => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "ed-link-pill";
          btn.innerHTML = `<span>${escapeHtml(lb.name)}</span><span class="pill-sub">${lb.count}</span>`;
          btn.onclick = () => navToClassical({ tab: "albums", label: lb.name, focusOpen: true });
          lRow.appendChild(btn);
        });
        body.appendChild(lRow);
      }

      hero.appendChild(body);
      container.appendChild(hero);
    } else if (res.performerProfile && res.performerProfile.key) {
      const pp = res.performerProfile;
      const { primary, secondary } = splitBilingualName(pp.name);
      const hero = document.createElement("section");
      hero.className = "classical-editorial-hero";
      hero.appendChild(shelfCover(pp.cover, primary, false));

      const body = document.createElement("div");
      body.className = "ed-body";

      const topRow = document.createElement("div");
      topRow.className = "ed-top-row";
      const headLeft = document.createElement("div");
      const eye = document.createElement("div");
      eye.className = "ed-eyebrow";
      eye.textContent = pp.role ? `演绎家档案 · ${pp.role}` : "演绎家档案";
      const h2 = document.createElement("h2");
      h2.className = "ed-title";
      h2.textContent = primary;
      headLeft.append(eye, h2);
      if (secondary) {
        const orig = document.createElement("div");
        orig.className = "ed-orig";
        orig.textContent = secondary;
        headLeft.appendChild(orig);
      }
      const backBtn = document.createElement("button");
      backBtn.type = "button";
      backBtn.className = "ghost";
      backBtn.style.cssText = "font-size:12.5px; color:var(--accent);";
      backBtn.textContent = "✕ 返回全部馆藏";
      backBtn.onclick = () => navToClassical({ tab: "performers" });
      topRow.append(headLeft, backBtn);
      body.appendChild(topRow);

      const statLine = document.createElement("div");
      statLine.className = "ed-stats";
      statLine.textContent = `${pp.workCount || 0} 部作品 · ${pp.albumCount || 0} 张专辑 · ${pp.trackCount || 0} 个乐章`;
      body.appendChild(statLine);

      const actions = document.createElement("div");
      actions.className = "ed-actions";
      [
        ["works", `作品 (${stats.works || 0})`],
        ["albums", `专辑 (${stats.albums || 0})`]
      ].forEach(([mode, text]) => {
        const pill = document.createElement("button");
        pill.type = "button";
        pill.className = activeTab === mode ? "primary" : "subtle";
        pill.style.cssText = "padding:4px 12px; font-size:12.5px;";
        pill.textContent = text;
        pill.onclick = () => {
          classicalWebState.tab = mode;
          syncRouteToHash(true);
          loadLibrary();
        };
        actions.appendChild(pill);
      });
      body.appendChild(actions);

      if (Array.isArray(pp.topComposers) && pp.topComposers.length > 0) {
        const cRow = document.createElement("div");
        cRow.className = "ed-link-row";
        const cl = document.createElement("span");
        cl.className = "ed-link-label";
        cl.textContent = "常演绎作曲家";
        cRow.appendChild(cl);
        pp.topComposers.slice(0, 8).forEach(tc => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "ed-link-pill";
          const shortN = splitBilingualName(tc.name).primary;
          btn.innerHTML = `<span>${escapeHtml(shortN)}</span><span class="pill-sub">${tc.workCount}</span>`;
          btn.onclick = () => navToClassical({ tab: "works", composerKey: tc.key });
          cRow.appendChild(btn);
        });
        body.appendChild(cRow);
      }

      if (Array.isArray(pp.labels) && pp.labels.length > 0) {
        const lRow = document.createElement("div");
        lRow.className = "ed-link-row";
        const ll = document.createElement("span");
        ll.className = "ed-link-label";
        ll.textContent = "合作厂牌";
        lRow.appendChild(ll);
        pp.labels.slice(0, 6).forEach(lb => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "ed-link-pill";
          btn.innerHTML = `<span>${escapeHtml(lb.name)}</span><span class="pill-sub">${lb.count}</span>`;
          btn.onclick = () => navToClassical({ tab: "albums", label: lb.name, focusOpen: true });
          lRow.appendChild(btn);
        });
        body.appendChild(lRow);
      }

      hero.appendChild(body);
      container.appendChild(hero);
    } else if (res.filterTitle) {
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
        classicalWebState.era = "";
        classicalWebState.form = "";
        classicalWebState.label = "";
        classicalWebState.hiRes = false;
        classicalWebState.multiOnly = false;
        syncRouteToHash(true);
        loadLibrary();
      };
      strip.append(left, clearBtn);
      container.appendChild(strip);
    }

    // Tab A: 作曲家 (Historical Era Bar + Featured Masters Showcase + A-Z Concert Programme Directory)
    if (activeTab === "composers") {
      renderClassicalEraBar("composers");
      const allComposers = res.composers || [];
      if (!allComposers.length) {
        const empty = document.createElement("div");
        empty.style.cssText = "padding:48px 0; text-align:center; color:var(--muted);";
        empty.textContent = classicalWebState.era ? `「${classicalWebState.era}」时期暂无匹配的作曲家` : "暂无匹配的作曲家";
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
        const featTitle = classicalWebState.era ? `${classicalWebState.era} · 核心名家` : "核心名家";
        featHead.innerHTML = `<h3>${featTitle}</h3><span>按馆藏作品与乐章规模精选</span>`;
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
          if (c.era) {
            const eraEl = document.createElement("span");
            eraEl.className = "comp-era-pill";
            eraEl.textContent = c.years ? `${c.era} · ${c.years}` : c.era;
            body.appendChild(eraEl);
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
      const dirTitle = classicalWebState.era ? `${classicalWebState.era} · 作曲家名录` : "全部名录";
      dirHead.innerHTML = `<h3>${dirTitle}</h3><span>共 ${allComposers.length} 位 · 按姓氏首字母检索</span>`;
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
        if (secondary || c.era) {
          const metaRow = document.createElement("div");
          metaRow.className = "comp-dir-meta-row";
          if (secondary) {
            const origEl = document.createElement("span");
            origEl.className = "comp-dir-orig";
            origEl.textContent = secondary;
            metaRow.appendChild(origEl);
          }
          if (c.era) {
            const eraEl = document.createElement("span");
            eraEl.className = "comp-era-pill";
            eraEl.textContent = c.years ? `${c.era} · ${c.years}` : c.era;
            metaRow.appendChild(eraEl);
          }
          names.appendChild(metaRow);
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
      renderClassicalEraBar("albums");
      let albums = Array.isArray(res.albums) ? res.albums : null;
      if (!albums) {
        const fallbackWorks = await call("library", {
          action: "classical",
          tab: "works",
          composerKey: classicalWebState.composerKey,
          performerKey: classicalWebState.performerKey,
          era: activeEra,
          form: activeForm,
          label: activeLabel,
          hiRes: activeHiRes,
          query
        });
        if (rev !== libraryRevision) return;
        albums = deriveClassicalAlbumsFromWorks(fallbackWorks.works || []);
      }

      if (!albums.length) {
        const empty = document.createElement("div");
        empty.style.cssText = "padding:48px 0; text-align:center; color:var(--muted);";
        empty.textContent = hasFocusFilters() ? "当前 Focus 筛选条件下暂无匹配的专辑" : "暂无匹配的专辑";
        container.appendChild(empty);
        return;
      }

      const normalizedAlbums = albums.map(a => ({
        ...a,
        classicalKey: a.key || a.title,
        artist: a.composer || a.performerLine || "古典专辑",
        detail: [a.composer, a.performerLine, a.label].filter(Boolean).join(" · "),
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
      renderClassicalEraBar("works");
      const worksList = res.works || [];
      if (!worksList.length) {
        const empty = document.createElement("div");
        empty.style.cssText = "padding:48px 0; text-align:center; color:var(--muted);";
        empty.textContent = hasFocusFilters() ? "当前 Focus 筛选条件下暂无匹配的作品" : "暂无匹配的作品";
        container.appendChild(empty);
        return;
      }
      const list = document.createElement("div");
      list.className = "shelf-works-list";
      container.appendChild(list);
      paintShelf(list, worksList, rev, w => {
        const row = document.createElement("div");
        row.className = "shelf-row";
        row.appendChild(shelfCover(w.cover, w.title, false));
        const info = document.createElement("div");
        info.style.minWidth = "0";
        const comp = document.createElement("span");
        comp.className = "shelf-kicker";
        comp.textContent = [w.composer, w.era, w.form].filter(Boolean).join(" · ");
        const title = document.createElement("span");
        title.className = "shelf-title";
        title.textContent = w.title;
        const sub = document.createElement("span");
        sub.className = "shelf-meta";
        const parts = [];
        if (w.preferredAlbumKey) parts.push("★ 首选版本");
        if (w.versionCount > 1) parts.push(`${w.versionCount} 个录音版本`);
        parts.push(`${w.movementCount} 乐章`);
        if (w.performerLine && (w.versionCount === 1 || w.preferredAlbumKey)) parts.push(w.performerLine);
        if (w.label && (w.versionCount === 1 || w.preferredAlbumKey)) parts.push(w.label);
        if (w.hiRes) parts.push("Hi-Res");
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


  async function openClassicalInsightsModal(navFn) {
    const modal = $("classicalInsightsModal");
    const body = $("classicalInsightsBody");
    if (!modal || !body) return;
    body.innerHTML = `<div style="padding:36px 0;text-align:center;color:var(--muted);font-size:13px;">正在生成古典聆听画像…</div>`;
    modal.hidden = false;
    const jump = patch => {
      modal.hidden = true;
      if (typeof navFn === "function") navFn(patch);
    };
    try {
      const data = await call("library", { action: "classical-insights" });
      body.replaceChildren();
      const col = data.collection || {};
      const hasHistory = Number(data.totalPlays || 0) > 0;

      const kpis = document.createElement("div");
      kpis.className = "insights-kpis";
      const kpiItems = hasHistory
        ? [
            [String(data.totalPlays || 0), "古典播放次数"],
            [`${data.totalMinutes || 0} 分`, "累计古典时长"],
            [String(data.distinctWorks || 0), "已听作品数"],
            [String(col.works || 0), "馆藏作品总数"]
          ]
        : [
            [String(col.composers || 0), "馆藏作曲家"],
            [String(col.albums || 0), "古典专辑数"],
            [String(col.works || 0), "馆藏作品数"],
            [String(col.tracks || 0), "馆藏乐章数"]
          ];
      kpiItems.forEach(([v, l]) => {
        const box = document.createElement("div");
        box.className = "insights-kpi";
        box.innerHTML = `<div class="insights-kpi-val">${escapeHtml(v)}</div><div class="insights-kpi-lbl">${escapeHtml(l)}</div>`;
        kpis.appendChild(box);
      });
      body.appendChild(kpis);

      const renderBars = (title, items, valKey, unit, onPick) => {
        if (!Array.isArray(items) || !items.length) return;
        const sec = document.createElement("div");
        const h = document.createElement("div");
        h.className = "insights-section-title";
        h.textContent = title;
        sec.appendChild(h);
        const maxV = Math.max(1, ...items.map(i => Number(i[valKey] || 0)));
        items.forEach(it => {
          const val = Number(it[valKey] || 0);
          const pct = Math.max(4, Math.round((val / maxV) * 100));
          const row = document.createElement("button");
          row.type = "button";
          row.className = "insights-bar-row";
          row.innerHTML = `
            <span>${escapeHtml(it.name)}</span>
            <div class="insights-bar-track"><div class="insights-bar-fill" style="width:${pct}%"></div></div>
            <span class="insights-bar-val">${val} ${unit}</span>
          `;
          row.onclick = () => onPick(it);
          sec.appendChild(row);
        });
        body.appendChild(sec);
      };

      if (hasHistory && (data.eras || []).length) {
        renderBars("我的历史时期偏好（点击进入）", data.eras, "minutes", "分钟", it => jump({ tab: "composers", era: it.name }));
      } else {
        renderBars("馆藏历史时期分布（点击进入）", col.eras || [], "works", "部作品", it => jump({ tab: "composers", era: it.name }));
      }

      if (hasHistory && (data.forms || []).length) {
        renderBars("我的体裁偏好（点击进入）", data.forms, "minutes", "分钟", it => jump({ tab: "works", form: it.name, focusOpen: true }));
      } else {
        renderBars("馆藏体裁分布（点击进入）", col.forms || [], "works", "部作品", it => jump({ tab: "works", form: it.name, focusOpen: true }));
      }

      const topC = hasHistory && (data.topComposers || []).length ? data.topComposers : (col.topComposers || []);
      if (topC.length) {
        const sec = document.createElement("div");
        sec.innerHTML = `<div class="insights-section-title">${hasHistory ? "常听作曲家" : "馆藏核心作曲家"}</div>`;
        const pills = document.createElement("div");
        pills.style.cssText = "display:flex; flex-wrap:wrap; gap:6px;";
        topC.forEach(c => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "ed-link-pill";
          const shortN = splitBilingualName(c.name).primary;
          const sub = hasHistory ? `${c.minutes}分` : `${c.workCount}部`;
          btn.innerHTML = `<span>${escapeHtml(shortN)}</span><span class="pill-sub">${escapeHtml(sub)}</span>`;
          btn.onclick = () => jump({ tab: "works", composerKey: c.key });
          pills.appendChild(btn);
        });
        sec.appendChild(pills);
        body.appendChild(sec);
      }

      if (Array.isArray(data.recentWorks) && data.recentWorks.length) {
        const sec = document.createElement("div");
        sec.innerHTML = `<div class="insights-section-title">最近聆听的古典作品</div>`;
        const pills = document.createElement("div");
        pills.style.cssText = "display:flex; flex-wrap:wrap; gap:6px;";
        data.recentWorks.forEach(rw => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "ed-link-pill";
          btn.textContent = `${(rw.composer || "").split(" · ")[0]} · ${rw.title}`;
          btn.onclick = () => jump({ tab: "works", workKey: rw.workKey });
          pills.appendChild(btn);
        });
        sec.appendChild(pills);
        body.appendChild(sec);
      }
    } catch (err) {
      body.innerHTML = `<div style="padding:36px 0;text-align:center;color:var(--muted);">加载失败：${escapeHtml(err.message)}</div>`;
    }
  }
  if ($("btnCloseInsights")) {
    $("btnCloseInsights").addEventListener("click", () => { $("classicalInsightsModal").hidden = true; });
  }
  if ($("classicalInsightsModal")) {
    $("classicalInsightsModal").addEventListener("click", e => {
      if (e.target === $("classicalInsightsModal")) $("classicalInsightsModal").hidden = true;
    });
  }
