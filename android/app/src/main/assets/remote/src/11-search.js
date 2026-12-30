  // --- Global Search System ---
  const searchPlatforms = [...document.querySelectorAll("[data-search-platform]")];
  const aiSearchButton = document.querySelector('[data-search-src="ai"]');

  function isSearchPlatformAllowed(plat) {
    if (!webPlayerMode || plat === "local") return true;
    if (typeof webAuthPerms !== "object" || !webAuthPerms) return true;
    if (plat === "tidal") return Boolean(webAuthPerms.allowTidal);
    if (plat === "qobuz") return Boolean(webAuthPerms.allowQobuz);
    if (plat === "netease") return Boolean(webAuthPerms.allowNetease);
    return true;
  }

  function allowedSearchInputs() {
    return searchPlatforms.filter(input => isSearchPlatformAllowed(input.dataset.searchPlatform));
  }

  function syncSearchSourceControls() {
    const isAi = currentSearchSource === "ai";
    const allowed = allowedSearchInputs();
    const selected = new Set(isAi ? [] : searchSources());
    searchPlatforms.forEach(input => {
      const ok = isSearchPlatformAllowed(input.dataset.searchPlatform);
      input.disabled = !ok;
      input.checked = ok && selected.has(input.dataset.searchPlatform);
    });
    $("searchAllSources").checked = allowed.length > 0 && selected.size === allowed.length;
    $("searchAllSources").indeterminate = selected.size > 0 && selected.size < allowed.length;
    aiSearchButton.setAttribute("aria-current", String(isAi));
    $("aiInspirationChips").hidden = !isAi;
    $("searchKindTabs").hidden = false;
    document.querySelector('[data-search-kind="PLAYLIST"]').hidden = isAi;
    updateSearchPlaceholder();
  }

  function selectSearchPlatforms() {
    const allowed = allowedSearchInputs();
    const selected = allowed.filter(input => input.checked).map(input => input.dataset.searchPlatform);
    currentSearchSource = selected.length === allowed.length ? "all" : selected.join(",") || "none";
    syncSearchSourceControls();
    clearSearchResults();
    syncRouteToHash(true);
  }

  searchPlatforms.forEach(input => input.addEventListener("change", selectSearchPlatforms));
  $("searchAllSources").addEventListener("change", event => {
    allowedSearchInputs().forEach(input => { input.checked = event.target.checked; });
    selectSearchPlatforms();
  });
  aiSearchButton.addEventListener("click", () => {
    currentSearchSource = "ai";
    syncSearchSourceControls();
    renderAiMoodRadioChips("aiMoodRadioChipsSearch");
    updateAiNowPlayingSeed();
    executeGlobalSearch();
  });

  // Like the app: songs, albums, playlists and artists, from TIDAL, NetEase and the local library.
  let currentSearchKind = "TRACK";
  let searchRevision = 0;
  let searchDetail = null;
  const KIND_NAMES = { TRACK: "歌曲", ALBUM: "专辑", PLAYLIST: "歌单", ARTIST: "艺人" };
  const SOURCE_NAMES = { tidal: "TIDAL", qobuz: "Qobuz", netease: "网易云", local: "本地" };
  // 播放器未登录 Qobuz 时，「全部源」静默跳过它，只在单独选 Qobuz 时提示。
  const QOBUZ_SIGNED_OUT = /请先.*(?:登录\s*Qobuz|Qobuz.*登录)/i;

  function updateSearchPlaceholder() {
    const input = $("globalSearchInput");
    if (!input) return;
    const isAi = currentSearchSource === "ai";
    if (isAi) {
      if (currentSearchKind === "TRACK") {
        input.placeholder = "AI 寻歌（单曲）：用自然语言描述曲风、情绪或高光声学细节（如：大提琴松香泛音、低频瞬态试音单曲）…";
      } else if (currentSearchKind === "ARTIST") {
        input.placeholder = "AI 寻艺人：描述大师风范、演奏乐器或艺术流派（如：类似久石让的现代配乐大师、清冷北欧小号手）…";
      } else {
        input.placeholder = "AI 寻唱片（专辑）：描述母带录音、编曲风格或听音场景（如：ECM空间感爵士名盘、80年代模拟磁带录音）…";
      }
    } else {
      input.placeholder = `搜索${KIND_NAMES[currentSearchKind] || "音乐"}（支持流派、国家/地区、年代，如「日本 后摇」）…`;
    }
  }

  const searchKindButtons = document.querySelectorAll("[data-search-kind]");
  searchKindButtons.forEach(btn => {
    btn.addEventListener("click", () => {
      searchKindButtons.forEach(b => b.setAttribute("aria-current", "false"));
      btn.setAttribute("aria-current", "true");
      currentSearchKind = btn.dataset.searchKind;
      updateSearchPlaceholder();
      executeGlobalSearch();
    });
  });

  $("globalSearchForm").addEventListener("submit", e => {
    e.preventDefault();
    executeGlobalSearch();
  });

  function clearSearchResults() {
    ++searchRevision;
    searchDetail = null;
    resetSearchLayout();
  }

  $("globalSearchInput").addEventListener("input", clearSearchResults);

  function searchSources() {
    const platforms = Object.keys(SOURCE_NAMES).filter(isSearchPlatformAllowed);
    if (currentSearchSource === "all") return platforms;
    const selected = currentSearchSource.split(",");
    const out = platforms.filter(platform => selected.includes(platform));
    return out.length ? out : (currentSearchSource === "none" ? [] : (platforms.includes("local") ? ["local"] : platforms));
  }

  function searchMessage(text, danger = false) {
    const list = $("searchTrackList");
    list.hidden = false;
    list.replaceChildren();
    const li = document.createElement("li");
    li.style.cssText = `text-align:center; padding:30px; color:var(${danger ? "--danger" : "--muted"});`;
    li.textContent = text;
    list.appendChild(li);
  }

  function resetSearchLayout() {
    if (typeof personalAccount === "function") {
      const state = personalAccount();
      state.refreshSearchVersions = state.deferredVersionSearch = null;
    }
    $("searchSourceStatus").replaceChildren();
    $("searchResultFilter").hidden = true;
    $("searchResultSource").onchange = null;
    $("searchAlbumAiCuratorCard").hidden = true;
    $("searchDetailBar").hidden = !searchDetail;
    $("btnSearchDownloadAlbum").hidden = true;
    $("searchCardsTitle").hidden = true;
    $("searchTracksTitle").hidden = true;
    $("searchCardsGrid").hidden = true;
    $("searchCardsGrid").replaceChildren();
    $("searchTrackList").hidden = false;
    $("searchTrackList").replaceChildren();
    if ($("aiCuratorBanner")) $("aiCuratorBanner").hidden = true;
    if ($("aiTurnBadge")) $("aiTurnBadge").hidden = true;
    if ($("btnAiResetTuning")) $("btnAiResetTuning").hidden = true;
    selectedAiCardIds.clear();
    updateAiSelectedCount();
  }

  // Albums, artists and local playlists of the local library that match the search.
  async function localCollections(kind, q) {
    if (kind === "PLAYLIST") {
      const res = await call("library", { action: "local", query: q, limit: 1 });
      const term = q.toLowerCase();
      return (res.playlists || []).filter(name => name.toLowerCase().includes(term))
        .map(name => ({ id: name, title: name, subtitle: "本地歌单", playlist: name }));
    }
    if (kind === "ALBUM") {
      const res = await call("library", { action: "local", category: 1, query: q, limit: 100 });
      return (res.groups || []).map(g => {
        const subParts = [];
        if (g.detail) subParts.push(g.detail);
        if (g.year) subParts.push(g.year);
        if (g.count) subParts.push(`${g.count}首`);
        return {
          id: g.id,
          groupId: g.id,
          title: g.title,
          artist: g.detail || "",
          subtitle: subParts.join(" · "),
          cover: g.cover,
          artwork_id: g.artwork_id,
          year: g.year || "",
          genre: g.genre || "",
          country: g.country || "",
          count: g.count || 0,
          isLocal: true,
          ...(g.includeClassical ? { includeClassical: true } : {}),
        };
      });
    }
    if (kind === "ARTIST") {
      const res = await call("library", { action: "local", category: 3, query: q, limit: 100 });
      return (res.groups || []).map(g => ({
        id: g.id,
        title: g.title,
        subtitle: `${g.count || 0} 首本地歌曲`,
        cover: g.cover,
        artwork_id: g.artwork_id,
        isLocal: true,
        ...(g.includeClassical ? { includeClassical: true } : {}),
      }));
    }
    return [];
  }

  async function executeGlobalSearch() {
    const q = $("globalSearchInput").value.trim();
    const rev = ++searchRevision;
    searchDetail = null;
    resetSearchLayout();
    if (!q) return;

    if (currentSearchSource === "ai") {
      await executeAiSearch(q, rev);
      return;
    }

    const kind = currentSearchKind;
    const sources = searchSources();
    if (!sources.length) {
      searchMessage("请至少勾选一个搜索平台");
      return;
    }
    const allSources = sources.length > 1;
    const queue = [];
    const batches = new Map();
    const status = $("searchSourceStatus");
    const trackList = $("searchTrackList");
    const cardGrid = $("searchCardsGrid");
    const filter = $("searchResultSource");
    filter.replaceChildren(new Option("全部来源", ""), ...sources.map(source => new Option(SOURCE_NAMES[source], source)));
    $("searchResultFilter").hidden = !allSources;

    function appendResults(items, append) {
      if (kind === "TRACK") {
        queue.push(...items);
        renderTrackRows(items, trackList, append, queue);
      } else {
        trackList.hidden = true;
        cardGrid.hidden = false;
        renderCollectionCards(items, kind, cardGrid, item => openSearchCollection(item, kind), append);
      }
    }

    function renderEmptyIfDone() {
      if (trackList.childElementCount && !trackList.hidden || cardGrid.childElementCount && !cardGrid.hidden) return;
      if (Array.from(status.children).some(row => row.dataset.pending === "true")) return;
      searchMessage(filter.value ? `${SOURCE_NAMES[filter.value]}没有相关${KIND_NAMES[kind]}`
        : `没有找到相关${KIND_NAMES[kind]}`);
    }

    filter.onchange = () => {
      trackList.replaceChildren();
      trackList.hidden = false;
      cardGrid.replaceChildren();
      cardGrid.hidden = true;
      queue.length = 0;
      const visible = filter.value ? (batches.get(filter.value) || []) : [...batches.values()].flat();
      if (visible.length) appendResults(visible, false);
      else renderEmptyIfDone();
    };

    // Each source keeps its own retry control. Completed batches append after the visible rows,
    // so late results cannot move a song under a pointer or reset the current album slide.
    async function loadSource(source, row) {
      if (rev !== searchRevision) return;
      row.dataset.pending = "true";
      row.textContent = `${SOURCE_NAMES[source]} 检索中…`;
      let items;
      try {
        if (kind === "TRACK") {
          const action = source === "local" ? "local" : `${source}-search`;
          const request = { action, query: q };
          if (source === "local") groupLocalSongSearch(request);
          items = (await call("library", request)).tracks || [];
          if (request.groupVersions && rev === searchRevision) {
            watchGlobalVersionResults(request, rev, updated => {
              const next = updated.map(item => ({ ...item, searchSourceName: SOURCE_NAMES.local }));
              const previous = batches.get("local");
              batches.set("local", next);
              const option = Array.from(filter.options).find(item => item.value === "local");
              if (option) option.textContent = `${SOURCE_NAMES.local}（${next.length}）`;
              if ((!filter.value || filter.value === "local") && versionRowsChanged(previous, next)) filter.onchange();
            });
          }
        } else {
          items = source === "local" ? await localCollections(kind, q)
            : (await call("library", { action: `${source}-collections`, kind, query: q })).collections || [];
        }
      } catch (err) {
        if (rev !== searchRevision) return;
        row.dataset.pending = "false";
        if (source !== "qobuz" || !allSources || !QOBUZ_SIGNED_OUT.test(err.message)) {
          row.textContent = `${SOURCE_NAMES[source]} · ${err.message}`;
          const retry = document.createElement("button");
          retry.type = "button";
          retry.className = "ghost";
          retry.textContent = "重试";
          retry.setAttribute("aria-label", `重试 ${SOURCE_NAMES[source]}`);
          retry.addEventListener("click", () => loadSource(source, row), { once: true });
          row.appendChild(retry);
          return;
        }
        items = [];
      }
      if (rev !== searchRevision) return;
      row.remove();
      const tagged = items.map(item => ({ ...item, searchSourceName: SOURCE_NAMES[source],
        ...(kind === "TRACK" ? {} : { source, sourceName: SOURCE_NAMES[source] }) }));
      batches.set(source, tagged);
      const option = Array.from(filter.options).find(item => item.value === source);
      option.textContent = `${SOURCE_NAMES[source]}（${tagged.length}）`;
      if (tagged.length && (!filter.value || filter.value === source)) {
        const append = kind === "TRACK" ? queue.length > 0 : cardGrid.childElementCount > 0;
        appendResults(tagged, append);
      } else {
        renderEmptyIfDone();
      }
    }

    await Promise.all(sources.map(source => {
      const row = document.createElement("div");
      row.dataset.searchStatus = source;
      status.appendChild(row);
      return loadSource(source, row);
    }));
  }

  async function openSearchCollection(item, kind) {
    if (kind === "ARTIST") {
      const source = item.source || "local";
      const sourceName = item.searchSourceName || (source === "netease" ? "网易云" : source === "qobuz" ? "Qobuz" : source === "tidal" ? "TIDAL" : "本地音乐");
      detailStack = [];
      showView("library", false, true);
      openArtistDetail({
        ...item,
        source,
        kind: source,
        sourceName,
        isLocal: source === "local"
      }, { fromSearch: true });
      return;
    }
    const rev = ++searchRevision;
    searchDetail = { item, kind };
    resetSearchLayout();
    if ($("searchAlbumAiCuratorCard")) $("searchAlbumAiCuratorCard").hidden = true;
    $("searchDetailTitle").textContent = `${KIND_NAMES[kind]} · ${item.title || item.name || ""}`;
    // Whole albums (TIDAL, Qobuz and 网易云), 网易云 playlists and an artist's albums download on the device, as in the app.
    const online = item.source === "tidal" || item.source === "netease" || item.source === "qobuz";
    const downloadLabel = !online ? ""
      : kind === "ALBUM" ? `下载整张专辑`
      : kind === "PLAYLIST" && (item.source === "netease" || webPlayerMode) ? `下载整个歌单`
      : kind === "ARTIST" ? `下载该艺人的专辑` : "";
    $("btnSearchDownloadAlbum").hidden = !downloadLabel;
    if (downloadLabel) $("btnSearchDownloadAlbum").innerHTML = `<svg class="icon"><use href="#i-download"/></svg> ${downloadLabel}`;
    window.scrollTo({ top: 0 });
    searchMessage("正在加载…");
    try {
      let tracks = [];
      let albums = [];
      if (item.source === "local") {
        if (item.tracks) {
          tracks = item.tracks;
        } else if (kind === "ALBUM" && item.groupId) {
          tracks = (await call("library", {
            action: "local",
            category: 1,
            group: item.groupId,
            ...(item.includeClassical ? { includeClassical: true } : {}),
            limit: 500
          })).tracks || [];
        } else {
          tracks = (await call("library", { action: "local", playlist: item.playlist, query: "" })).tracks || [];
        }
      } else {
        const id = String(item.id || item.uuid);
        const requests = [call("library", { action: `${item.source}-collection`, kind, collection: id })];
        if (kind === "ARTIST") {
          requests.push(call("library", { action: `${item.source}-artist-albums`, collection: id }).catch(() => ({ collections: [] })));
        }
        const [page, releases] = await Promise.all(requests);
        tracks = page.tracks || [];
        albums = ((releases && releases.collections) || []).map(album => ({ ...album, source: item.source }));
      }
      if (rev !== searchRevision) return;
      searchDetail.albums = albums;
      $("searchTrackList").replaceChildren();
      if (albums.length) {
        $("searchCardsTitle").textContent = "专辑";
        $("searchCardsTitle").hidden = false;
        $("searchCardsGrid").hidden = false;
        renderCollectionCards(albums, "ALBUM", $("searchCardsGrid"), album => openSearchCollection(album, "ALBUM"));
      }
      if (kind === "ARTIST" && tracks.length) {
        $("searchTracksTitle").textContent = "热门歌曲";
        $("searchTracksTitle").hidden = false;
      }
      if (kind === "ALBUM") {
        tracks = albumTrackOrder(tracks);
        renderAlbumTracks(tracks, $("searchTrackList"));
      } else if (tracks.length || !albums.length) {
        renderTrackRows(tracks, $("searchTrackList"), false);
      }
      if (kind === "ALBUM" && typeof renderAlbumDetailCurator === "function") {
        renderAlbumDetailCurator(item, tracks, "searchAlbum", () => rev === searchRevision);
      }
    } catch (err) {
      if (rev === searchRevision) searchMessage(err.message, true);
    }
  }

  $("btnSearchBack").addEventListener("click", () => {
    if ($("searchAlbumAiCuratorCard")) $("searchAlbumAiCuratorCard").hidden = true;
    executeGlobalSearch();
  });

  $("btnSearchDownloadAlbum").addEventListener("click", () => {
    if (!searchDetail) return;
    const { item, kind } = searchDetail;
    const name = item.title || item.name || "";
    const source = item.source === "netease" ? { source: "netease", title: name }
      : item.source === "qobuz" ? { source: "qobuz" } : {};
    if (kind === "ALBUM") {
      downloadAlbumWithEditionPicker(item, source);
    } else if (kind === "PLAYLIST") {
      previewAndDownload(`歌单「${name}」`, { playlist: String(item.uuid || item.id), ...source });
    } else if (kind === "ARTIST") {
      chooseArtistDownloads(name, searchDetail.albums || [], item.source);
    }
  });

