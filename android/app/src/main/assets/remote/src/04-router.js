  // --- Router & Location State Persistence System ---
  const STATE_STORAGE_KEY = "tidal-spa-location-state";
  let isRestoringState = false;

  function getStoredState() {
    try {
      const raw = localStorage.getItem(STATE_STORAGE_KEY);
      return raw ? JSON.parse(raw) : {};
    } catch { return {}; }
  }

  function saveStoredState(patch) {
    try {
      const cur = getStoredState();
      const updated = { ...cur, ...patch };
      localStorage.setItem(STATE_STORAGE_KEY, JSON.stringify(updated));
    } catch {}
  }

  function saveSpaSnapshot() {
    const cur = getStoredState();
    const data = {
      ...cur,
      view: activeView,
      player: { mode: isLyricsViewStage ? "lyrics" : "cover" },
      library: {
        tab: libraryTab,
        sub: libraryTab === "classical" && typeof classicalWebState !== "undefined" ? classicalWebState.tab : localSubCat,
        playlist: currentPlaylist,
        classical: libraryTab === "classical" ? classicalRouteParams().toString() : undefined
      },
      files: { root: fileCurrentRoot, path: fileCurrentPath },
      downloads: { filter: dlFilter, grouped: dlGrouped },
      scrolls: { ...(cur.scrolls || {}) }
    };
    if (activeView && !(activeView === "library" && libraryTab === "classical")) {
      data.scrolls[activeView] = window.scrollY || document.documentElement.scrollTop || 0;
    }
    saveStoredState(data);
  }

  const scrollPosMap = new Map();
  let scrollPersistTimer = null;
  function scheduleScrollPersist() {
    if (typeof setTimeout !== "function") {
      saveSpaSnapshot();
      return;
    }
    if (scrollPersistTimer) clearTimeout(scrollPersistTimer);
    scrollPersistTimer = setTimeout(() => {
      scrollPersistTimer = null;
      saveSpaSnapshot();
    }, 600);
  }
  function recordCurrentScroll(deferPersist = false) {
    if (activeView && !isRestoringState) {
      const pos = window.scrollY || document.documentElement.scrollTop || 0;
      if (activeView === "library" && libraryTab === "classical") {
        if (location.hash === buildRouteHash("library")) {
          history.replaceState({ ...history.state, classicalScroll: pos }, "");
        }
      } else {
        scrollPosMap.set(activeView, pos);
      }
      if (deferPersist) scheduleScrollPersist();
      else saveSpaSnapshot();
    }
  }
  window.addEventListener("pagehide", () => {
    if (scrollPersistTimer) {
      clearTimeout(scrollPersistTimer);
      scrollPersistTimer = null;
      saveSpaSnapshot();
    }
  });

  let scrollThrottleTimer = null;
  window.addEventListener("scroll", () => {
    if (scrollThrottleTimer) return;
    scrollThrottleTimer = setTimeout(() => {
      scrollThrottleTimer = null;
      recordCurrentScroll(true);
    }, activeView === "library" && libraryTab === "classical" ? 450 : 120);
  }, { passive: true });

  function restoreScrollForView(viewId) {
    const state = getStoredState();
    const pos = scrollPosMap.get(viewId) ?? state.scrolls?.[viewId] ?? 0;
    if (pos > 0) {
      isRestoringState = true;
      requestAnimationFrame(() => {
        window.scrollTo({ top: pos, behavior: "instant" });
        setTimeout(() => {
          window.scrollTo({ top: pos, behavior: "instant" });
          isRestoringState = false;
        }, 150);
      });
    }
  }

  // URLs and startup snapshots share the same allowlist. Omitted fields always
  // reset, including when going back to the unfiltered composer directory.
  const classicalRouteKeys = ["composerKey", "performerKey", "workKey", "albumKey", "era", "form", "label", "alpha", "role", "sort", "guideScope", "cycleKey", "recordingStart", "partnerKey", "repertoireKey", "discLabel", "discDecade"];
  const classicalRouteFlags = { hires: "hiRes", multi: "multiOnly", focus: "focusOpen", gallery: "galleryOpen" };

  function classicalRouteState(params = new URLSearchParams()) {
    const state = {};
    for (const k of classicalRouteKeys) state[k] = params.get(k) || "";
    for (const [name, key] of Object.entries(classicalRouteFlags)) state[key] = params.get(name) === "1";
    const sub = params.get("sub");
    state.tab = ["composers", "albums", "works", "performers", "guide", "labels"].includes(sub) ? sub
      : state.workKey || state.composerKey || state.performerKey ? "works"
      : state.albumKey ? "albums" : "composers";
    if (!["title", "duration", "versions", "preferred"].includes(state.sort)) state.sort = "";
    return state;
  }

  function classicalRouteParams() {
    const params = new URLSearchParams({ tab: "classical" });
    const { tab, workKey, albumKey } = classicalWebState;
    if (tab && (tab !== "composers" || workKey || albumKey)) params.set("sub", tab);
    for (const k of classicalRouteKeys) if (classicalWebState[k]) params.set(k, classicalWebState[k]);
    for (const [name, key] of Object.entries(classicalRouteFlags)) if (classicalWebState[key]) params.set(name, "1");
    const query = $("librarySearchInput").value.trim();
    if (query) params.set("q", query);
    return params;
  }

  function restoreClassicalRoute(params) {
    clearTimeout(libraryFilterTimer);
    detailStack = [];
    currentDetail = currentCollection = currentGroup = null;
    currentDetailTracks = [];
    currentPlaylist = "";
    classicalWebState = classicalRouteState(params);
    $("librarySearchInput").value = params.get("q") || "";
  }

  function backFromClassicalDetail(kind) {
    // Only traverse entries created here. A pasted URL must have a useful
    // parent even if the previous browser entry belongs to another site.
    if (history.state?.classicalBack) {
      history.back();
      return;
    }
    classicalWebState.albumKey = "";
    if (kind === "work") {
      classicalWebState.workKey = "";
      classicalWebState.recordingStart = "";
    }
    if (kind === "cycle") classicalWebState.cycleKey = "";
    restoreClassicalRoute(classicalRouteParams());
    syncRouteToHash(true);
    loadLibrary();
  }

  function restoreClassicalScroll(top, rev) {
    // Large shelves are painted in chunks. Wait only while the list grows.
    let height = -1;
    function restore() {
      if (rev !== libraryRevision || activeView !== "library") return;
      window.scrollTo({ top, behavior: "instant" });
      const next = document.documentElement.scrollHeight;
      if (window.scrollY < top && next > height) {
        height = next;
        requestAnimationFrame(restore);
      }
    }
    requestAnimationFrame(restore);
  }

  function buildRouteHash(viewId) {
    if (viewId === "player") {
      return isLyricsViewStage ? "#/player?mode=lyrics" : "#/player";
    }
    if (viewId === "library") {
      if (libraryTab === "classical") return `#/library?${classicalRouteParams()}`;
      const p = new URLSearchParams();
      if (libraryTab) p.set("tab", libraryTab);
      if (localSubCat && localSubCat !== "songs") p.set("sub", localSubCat);
      if (currentPlaylist) p.set("playlist", currentPlaylist);
      const qs = p.toString();
      return qs ? `#/library?${qs}` : "#/library";
    }
    if (viewId === "files") {
      const p = new URLSearchParams();
      if (fileCurrentRoot) p.set("root", fileCurrentRoot);
      if (fileCurrentPath) p.set("path", fileCurrentPath);
      const qs = p.toString();
      return qs ? `#/files?${qs}` : "#/files";
    }
    if (viewId === "downloads") {
      const p = new URLSearchParams();
      if (dlFilter && dlFilter !== "all") p.set("filter", dlFilter);
      if (!dlGrouped) p.set("grouped", "0");
      const qs = p.toString();
      return qs ? `#/downloads?${qs}` : "#/downloads";
    }
    if (viewId === "search") {
      const q = $("globalSearchInput")?.value?.trim();
      const p = new URLSearchParams();
      if (q) p.set("q", q);
      if (currentSearchSource && currentSearchSource !== "local") p.set("src", currentSearchSource);
      if (currentSearchKind !== "TRACK") p.set("kind", currentSearchKind);
      const qs = p.toString();
      return qs ? `#/search?${qs}` : "#/search";
    }
    return `#/${viewId}`;
  }

  function syncRouteToHash(replace = false) {
    if (sharedCode) return;
    const target = buildRouteHash(activeView);
    if (location.hash !== target) {
      if (replace) {
        history.replaceState(null, "", target);
      } else {
        const classicalBack = activeView === "library" && libraryTab === "classical"
          && (location.hash === "#/home" || (location.hash.startsWith("#/library?")
            && new URLSearchParams(location.hash.slice("#/library?".length)).get("tab") === "classical"));
        if (classicalBack) history.replaceState({ ...history.state, classicalScroll: window.scrollY }, "");
        // pushState doesn't dispatch hashchange, unlike setting location.hash.
        history.pushState(classicalBack ? { classicalBack: true } : null, "", target);
      }
    }
    saveSpaSnapshot();
  }

  function applyRouteFromHash(rawHash) {
    if (!rawHash || !rawHash.startsWith("#/")) {
      const snapshot = getStoredState();
      if (snapshot.view && ["home", "player", "library", "search", "files", "downloads"].includes(snapshot.view)) {
        restoreFromSnapshot(snapshot);
      } else {
        showView(webPlayerMode || unifiedPage ? "home" : "player", false);
        syncRouteToHash(true);
      }
      return;
    }

    const clean = rawHash.slice(2);
    const [viewPart, queryPart] = clean.split("?");
    const viewId = viewPart || "player";
    const params = new URLSearchParams(queryPart || "");

    if (viewId === "player") {
      const mode = params.get("mode");
      showView("player", false);
      switchStageMode(mode === "lyrics");
    } else if (viewId === "library") {
      const tab = params.get("tab") || "local";
      const sub = params.get("sub") || "";
      const pl = params.get("playlist") || "";
      if (libraryTab === "classical" && tab !== "classical") restoreClassicalRoute(new URLSearchParams());
      libraryTab = tab;
      if (tab === "classical") {
        restoreClassicalRoute(params);
      } else {
        localSubCat = sub || "songs";
        currentPlaylist = pl;
        document.querySelectorAll("[data-local-cat]").forEach(b => b.setAttribute("aria-current", String(b.dataset.localCat === localSubCat)));
      }
      document.querySelectorAll("[data-lib]").forEach(b => b.setAttribute("aria-current", String(b.dataset.lib === tab)));
      showView("library", false);
    } else if (viewId === "files") {
      const root = params.get("root");
      const path = params.get("path") || "";
      if (root) fileCurrentRoot = root;
      fileCurrentPath = path;
      showView("files", false);
    } else if (viewId === "downloads") {
      const filter = params.get("filter") || "all";
      const grouped = params.get("grouped") !== "0";
      dlFilter = filter;
      dlGrouped = grouped;
      document.querySelectorAll("[data-dl-filter]").forEach(b => b.setAttribute("aria-current", String(b.dataset.dlFilter === filter)));
      showView("downloads", false);
    } else if (viewId === "search") {
      const q = params.get("q") || "";
      const src = params.get("src") || "local";
      const requestedKind = params.get("kind");
      const kind = Object.prototype.hasOwnProperty.call(KIND_NAMES, requestedKind) ? requestedKind : "TRACK";
      if (q !== $("globalSearchInput").value.trim() || src !== currentSearchSource || kind !== currentSearchKind) clearSearchResults();
      $("globalSearchInput").value = q;
      currentSearchSource = src;
      currentSearchKind = kind;
      document.querySelectorAll("[data-search-kind]").forEach(button =>
        button.setAttribute("aria-current", String(button.dataset.searchKind === kind)));
      syncSearchSourceControls();
      showView("search", false);
    } else {
      showView(viewId, false);
    }

    saveSpaSnapshot();
  }

  function restoreFromSnapshot(snapshot) {
    if (!snapshot || !snapshot.view) {
      showView("player", false);
      syncRouteToHash(true);
      return;
    }
    const viewId = snapshot.view;
    if (snapshot.player?.mode) {
      isLyricsViewStage = (snapshot.player.mode === "lyrics");
    }
    if (snapshot.library) {
      libraryTab = snapshot.library.tab || "local";
      if (libraryTab === "classical") {
        restoreClassicalRoute(new URLSearchParams(snapshot.library.classical || { sub: snapshot.library.sub || "" }));
      } else {
        localSubCat = snapshot.library.sub || "songs";
        currentPlaylist = snapshot.library.playlist || "";
      }
      document.querySelectorAll("[data-lib]").forEach(b => b.setAttribute("aria-current", String(b.dataset.lib === libraryTab)));
      document.querySelectorAll("[data-local-cat]").forEach(b => b.setAttribute("aria-current", String(b.dataset.localCat === localSubCat)));
    }
    if (snapshot.files) {
      if (snapshot.files.root) fileCurrentRoot = snapshot.files.root;
      fileCurrentPath = snapshot.files.path || "";
    }
    if (snapshot.downloads) {
      dlFilter = snapshot.downloads.filter || "all";
      dlGrouped = (snapshot.downloads.grouped !== false);
      document.querySelectorAll("[data-dl-filter]").forEach(b => b.setAttribute("aria-current", String(b.dataset.dlFilter === dlFilter)));
    }
    showView(viewId, false);
    if (viewId === "player") {
      switchStageMode(isLyricsViewStage);
    }
    syncRouteToHash(true);
  }

  window.addEventListener("hashchange", () => {
    applyRouteFromHash(location.hash);
  });

  // --- Navigation & View Switching ---
  function syncNavSelection(viewId = activeView) {
    $("tabNavHome")?.setAttribute("aria-current", String(viewId === "home"));
    $("tabNavPlayer")?.setAttribute("aria-current", String(viewId === "player"));
    $("tabNavSearch")?.setAttribute("aria-current", String(viewId === "search"));
    $("tabNavFiles")?.setAttribute("aria-current", String(viewId === "files"));
    $("tabNavDownloads")?.setAttribute("aria-current", String(viewId === "downloads"));

    const cloudLists = viewId === "library" && libraryTab === "local" &&
      (localSubCat === "playlists" || !!currentPlaylist) && cloudPlaylistScope();
    $("tabNavPlaylists")?.setAttribute("aria-current", String(cloudLists));
    document.querySelectorAll(".app-sidebar [data-lib]").forEach(btn => {
      btn.setAttribute("aria-current", String(!cloudLists && viewId === "library" && btn.dataset.lib === libraryTab));
    });
    document.querySelectorAll("#mobileLibSources [data-lib]").forEach(btn => {
      btn.setAttribute("aria-current", String(btn.dataset.lib === libraryTab));
    });
    document.querySelectorAll("[data-mob-nav]").forEach(btn => {
      const target = btn.dataset.mobNav;
      const active =
        (target === "home" && viewId === "home") ||
        (target === "local" && viewId === "library" && libraryTab !== "classical") ||
        (target === "classical" && viewId === "library" && libraryTab === "classical") ||
        (target === "search" && viewId === "search") ||
        (target === "downloads" && viewId === "downloads") ||
        (target === "files" && viewId === "files");
      btn.setAttribute("aria-current", String(active));
    });
  }

  function showView(viewId, updateHash = true, skipLoad = false) {
    if (webPlayerMode) {
      if (viewId === "downloads" && (typeof webAuthPerms !== "object" || !webAuthPerms?.allowDownload)) {
        viewId = "library";
      }
      if (viewId === "library" && typeof isWebLibraryTabAllowed === "function" && !isWebLibraryTabAllowed(libraryTab)) {
        libraryTab = "local";
      }
    }
    if (activeView && activeView !== viewId) {
      recordCurrentScroll();
    }
    activeView = viewId;
    document.body.dataset.view = viewId;
    if ($("viewHome")) $("viewHome").hidden = viewId !== "home";
    $("viewPlayer").hidden = viewId !== "player";
    $("viewLibrary").hidden = viewId !== "library";
    $("viewSearch").hidden = viewId !== "search";
    $("viewFiles").hidden = viewId !== "files";
    $("viewDownloads").hidden = viewId !== "downloads";

    syncNavSelection(viewId);

    if (updateHash) {
      syncRouteToHash();
    }

    if (viewId === "home" && !skipLoad) {
      if (typeof loadHomeDiscover === "function") loadHomeDiscover();
      restoreScrollForView("home");
    }

    if (viewId === "library" && !skipLoad) {
      loadLibrary(false, !updateHash);
      if (!webPlayerMode) pollFill();
      renderAiMoodRadioChips("aiMoodRadioChipsLib");
    }
    if (viewId === "search") {
      if (typeof personalAccount === "function") personalAccount().deferredVersionSearch?.();
      renderAiMoodRadioChips("aiMoodRadioChipsSearch");
    }
    if (viewId === "files") loadFiles();
    if (viewId === "downloads") loadDownloads();
    if (viewId === "player") {
      if (typeof syncStageViewportLayout === "function") syncStageViewportLayout();
      const curTrack = lastState?.nowPlaying || lastState?.queue?.[lastState.index];
      if (curTrack && (isLyricsViewStage || window.innerWidth >= 960)) {
        fetchAndRenderLyrics(curTrack);
      }
      restoreScrollForView("player");
    }
  }

  $("tabNavPlayer").addEventListener("click", () => showView("player"));
  $("tabNavSearch").addEventListener("click", () => {
    showView("search");
    setTimeout(() => $("globalSearchInput").focus(), 100);
  });
  $("tabNavFiles").addEventListener("click", () => showView("files"));

  document.querySelectorAll("[data-mob-nav]").forEach(btn => {
    btn.addEventListener("click", () => {
      const target = btn.dataset.mobNav;
      if (target === "local") {
        if (libraryTab === "classical") {
          restoreClassicalRoute(new URLSearchParams());
          libraryTab = "local";
        }
        detailStack = [];
        currentCollection = null;
        showView("library");
      } else if (target === "classical") {
        libraryTab = "classical";
        restoreClassicalRoute(new URLSearchParams());
        showView("library");
      } else if (target === "search") {
        showView("search");
        setTimeout(() => $("globalSearchInput").focus(), 100);
      } else {
        showView(target);
      }
    });
  });

