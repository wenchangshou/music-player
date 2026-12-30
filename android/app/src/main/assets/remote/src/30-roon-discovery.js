  // =========================================================================
  // 30-roon-discovery.js — Instant Discovery Suite (5 Features):
  //   1. Global Ctrl+K / ⌘K / "/" Spotlight Quick-Jump Palette
  //   2. Pinyin & Initials search UX
  //   3. Full-text Lyrics Search hits with snippet highlight
  //   4. Album & Artist A–Z / Pinyin Jump Bar + Multi-Dimensional Sorting
  //   5. Smart Dynamic Playlists Shelf & Detail View
  // =========================================================================

  let localAlphaFilter = "";
  let localSortByCat = { songs: "added", albums: "name", artists: "name", "4": "name" };
  let smartPlaylistsCache = [];
  let smartPlaylistsAccount;
  let quickSearchTimer = null;
  let quickSearchSeq = 0;
  let quickSearchItems = [];
  let quickSearchActiveIdx = 0;

  const SORT_OPTIONS_BY_CAT = {
    songs: [
      ["added", "按入库时间"],
      ["artist", "按艺人名称 (A–Z)"],
      ["album", "按专辑名称 (A–Z)"],
      ["title", "按歌曲名称 (A–Z)"],
      ["most_played", "按播放最多"],
      ["hires", "Hi-Res / DSD 优先"]
    ],
    albums: [
      ["name", "按名称 A–Z / 拼音"],
      ["added", "按最新入库"],
      ["year_desc", "按发行年份（新→旧）"],
      ["year_asc", "按发行年份（旧→新）"],
      ["most_played", "按播放最多"],
      ["hires", "Hi-Res / DSD 优先"],
      ["tracks_desc", "按曲目数最多"]
    ],
    artists: [
      ["name", "按名称 A–Z / 拼音"],
      ["added", "按最新入库"],
      ["most_played", "按播放最多"],
      ["hires", "Hi-Res / DSD 优先"],
      ["tracks_desc", "按曲目数最多"]
    ],
    "4": [
      ["name", "按名称 A–Z / 拼音"],
      ["added", "按最新入库"],
      ["most_played", "按播放最多"],
      ["tracks_desc", "按曲目数最多"]
    ]
  };

  function syncLocalSortOptions() {
    const sel = $("localSort");
    if (!sel) return;
    const opts = SORT_OPTIONS_BY_CAT[localSubCat];
    if (!opts) {
      sel.hidden = true;
      return;
    }
    sel.hidden = false;
    const desired = localSortByCat[localSubCat] || opts[0][0];
    const sig = `${localSubCat}:${opts.map(o => o[0]).join(",")}`;
    if (sel.dataset.sortSig !== sig) {
      sel.dataset.sortSig = sig;
      sel.innerHTML = opts.map(([v, lbl]) => `<option value="${v}">${lbl}</option>`).join("");
    }
    sel.value = opts.some(([v]) => v === desired) ? desired : opts[0][0];
  }

  function renderLocalAlphaBar(availableAlphas) {
    const bar = $("localAlphaBar");
    if (!bar) return;
    const detailOpen = Boolean($("libraryDetailView") && !$("libraryDetailView").hidden);
    const show = libraryTab === "local" && !lyricsMissingOnly && !detailOpen && (localSubCat === "albums" || localSubCat === "artists" || localSubCat === "4");
    if (!show) {
      bar.hidden = true;
      return;
    }
    const availSet = new Set(Array.isArray(availableAlphas) ? availableAlphas : []);
    if (!availSet.size && !localAlphaFilter) {
      bar.hidden = true;
      return;
    }
    bar.hidden = false;
    bar.replaceChildren();

    const letters = ["", ..."ABCDEFGHIJKLMNOPQRSTUVWXYZ".split(""), "#"];
    letters.forEach(ch => {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "alpha-pill" + (localAlphaFilter === ch ? " active" : "");
      if (ch && availSet.size && !availSet.has(ch) && localAlphaFilter !== ch) {
        btn.classList.add("is-empty");
        btn.disabled = true;
      }
      btn.textContent = ch || "全部";
      btn.title = ch ? `快速跳至首字母 / 拼音 ${ch}` : "显示全部";
      btn.onclick = () => {
        localAlphaFilter = localAlphaFilter === ch ? "" : ch;
        loadLibrary();
      };
      bar.appendChild(btn);
    });
  }

  // --- Feature 5: Smart Dynamic Playlists ---
  async function loadSmartPlaylists(force = false) {
    const account = personalAccount();
    if (smartPlaylistsAccount !== account) {
      smartPlaylistsAccount = account;
      smartPlaylistsCache = [];
    }
    if (!force && smartPlaylistsCache.length) return smartPlaylistsCache;
    try {
      const res = await call("library", { action: "smart-playlists" });
      if (account !== personalAccount()) return [];
      if (Array.isArray(res.playlists)) smartPlaylistsCache = res.playlists;
    } catch {}
    return smartPlaylistsCache;
  }

  async function renderSmartPlaylistsIntoContainer(container, rev) {
    const list = await loadSmartPlaylists(true);
    if (typeof libraryRevision !== "undefined" && rev !== libraryRevision) return;
    if (!list.length || !container) return;

    const existing = container.querySelector(".smart-playlists-banner");
    if (existing) existing.remove();

    const wrap = document.createElement("div");
    wrap.className = "smart-playlists-banner";
    wrap.style.gridColumn = "1 / -1";
    wrap.innerHTML = `
      <div class="smart-pl-head">
        <span class="smart-pl-title">✦ 智能动态歌单</span>
        <span class="smart-pl-sub">随曲库与听音记录自动更新，无需手动整理</span>
      </div>
      <div class="smart-pl-grid"></div>
    `;
    const grid = wrap.querySelector(".smart-pl-grid");
    const icons = { new: "✦", unplayed: "◎", top: "♫", hires: "◈", dr: "〰", fav: "♥" };
    list.forEach(sp => {
      const card = document.createElement("button");
      card.type = "button";
      card.className = `smart-pl-card kind-${sp.kind || "new"}`;
      card.innerHTML = `
        <div class="smart-pl-cover">
          ${sp.cover ? `<img alt="" loading="lazy">` : `<span class="smart-pl-glyph">${icons[sp.kind] || "✦"}</span>`}
        </div>
        <div class="smart-pl-meta">
          <div class="smart-pl-name">${escapeHtml(sp.title)}</div>
          <div class="smart-pl-desc">${escapeHtml(sp.subtitle || "")}</div>
          <div class="smart-pl-cnt">${Number(sp.count || 0)} 首曲目</div>
        </div>
      `;
      if (sp.cover) {
        applyArtwork(card.querySelector(".smart-pl-cover"), card.querySelector("img"), sp.cover, sp.title);
      }
      card.onclick = () => openSmartPlaylistDetail(sp);
      grid.appendChild(card);
    });
    container.prepend(wrap);
  }

  async function openSmartPlaylistDetail(sp) {
    if (!sp || !sp.id) return;
    if (activeView !== "library") showView("library", false, true);
    const rev = ++libraryRevision;
    detailStack.push({ type: "smart-playlist", data: sp });
    currentDetail = { type: "smart-playlist", data: sp };

    document.querySelector(".library-header").hidden = true;
    document.querySelector(".library-subnav-bar").hidden = true;
    if ($("localFacetBar")) $("localFacetBar").hidden = true;
    if ($("localAlphaBar")) $("localAlphaBar").hidden = true;
    if ($("libraryHistoryView")) $("libraryHistoryView").hidden = true;
    $("cloudAlbumPlaylist")?.remove();
    $("libraryDetailView").hidden = false;
    $("libraryCardsView").hidden = true;
    $("libraryTrackList").hidden = true;
    $("btnLibMore").hidden = true;
    $("artistAlbumsSection").hidden = true;
    if ($("albumAiCuratorCard")) $("albumAiCuratorCard").hidden = true;
    if (typeof clearAlbumRoonExtras === "function") clearAlbumRoonExtras();
    $("detailTracksTitle").hidden = true;
    $("detailTrackList").replaceChildren();
    $("btnDetailDownload").hidden = true;
    if ($("btnDetailDeleteAlbum")) $("btnDetailDeleteAlbum").hidden = true;

    const heroArt = $("albumHeroArtwork");
    heroArt.classList.remove("artist");
    applyArtwork(heroArt, heroArt.querySelector("img"), sp.cover || "", sp.title);
    $("albumHeroTag").textContent = "✦ 智能动态歌单";
    $("albumHeroTitle").textContent = sp.title || "智能歌单";
    $("albumHeroSubtitle").textContent = sp.subtitle || "";
    $("albumHeroMeta").textContent = "正在实时计算曲目列表…";

    try {
      const res = await call("library", { action: "smart-playlist-tracks", id: sp.id });
      if (rev !== libraryRevision) return;
      const tracks = Array.isArray(res.tracks) ? res.tracks : [];
      currentDetailTracks = tracks;
      let totalDur = 0;
      for (const t of tracks) if (t.duration) totalDur += t.duration;
      $("albumHeroMeta").textContent = `${tracks.length} 首歌曲${totalDur ? ` · ${formatTotalDuration(totalDur)}` : ""}`;
      if (tracks.length && !sp.cover) {
        applyArtwork(heroArt, heroArt.querySelector("img"), getArtworkUrl(tracks[0], 640), sp.title);
      }
      renderTrackRows(tracks, $("detailTrackList"), false);
    } catch (err) {
      $("albumHeroMeta").textContent = `加载失败：${err.message}`;
      toast(err.message || "加载智能歌单失败", "i-trash");
    }
  }

  // --- Feature 1 + 2 + 3: Global Ctrl+K / ⌘K / "/" Spotlight Quick-Jump ---
  function openQuickSearchModal() {
    const modal = $("quickSearchModal");
    const inp = $("quickSearchInput");
    if (!modal || !inp) return;
    modal.hidden = false;
    inp.value = "";
    quickSearchActiveIdx = 0;
    setTimeout(() => inp.focus(), 15);
    runQuickSearch("");
  }

  function closeQuickSearchModal() {
    const modal = $("quickSearchModal");
    if (modal) modal.hidden = true;
  }

  function updateQuickSearchSelection() {
    const rows = document.querySelectorAll("#quickSearchResults .qs-row");
    rows.forEach((el, idx) => {
      el.classList.toggle("is-active", idx === quickSearchActiveIdx);
      if (idx === quickSearchActiveIdx) {
        el.scrollIntoView({ block: "nearest" });
      }
    });
  }

  function highlightSnippet(text, query) {
    const safe = escapeHtml(text || "");
    const q = String(query || "").trim();
    if (!q) return safe;
    const escapedQ = q.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
    try {
      return safe.replace(new RegExp(`(${escapedQ})`, "ig"), "<mark>$1</mark>");
    } catch {
      return safe;
    }
  }

  async function runQuickSearch(query, keepPosition = false) {
    const body = $("quickSearchResults");
    if (!body) return;
    const seq = ++quickSearchSeq;
    const q = String(query || "").trim();
    try {
      const [res, smartList] = await Promise.all([
        call("library", { action: "quick-search", query: q }),
        loadSmartPlaylists(false)
      ]);
      if (seq !== quickSearchSeq) return;

      const previousScroll = body.scrollTop;
      quickSearchItems = [];
      body.replaceChildren();
      const frag = document.createDocumentFragment();

      const addGroup = (title, items, renderRow) => {
        if (!Array.isArray(items) || !items.length) return;
        const sec = document.createElement("div");
        sec.className = "qs-group";
        const hd = document.createElement("div");
        hd.className = "qs-group-title";
        hd.textContent = title;
        sec.appendChild(hd);
        items.forEach(item => {
          const idx = quickSearchItems.length;
          const built = renderRow(item);
          if (!built) return;
          quickSearchItems.push(built.action);
          const row = built.el;
          row.classList.add("qs-row");
          row.dataset.qsIdx = String(idx);
          row.addEventListener("mouseenter", () => {
            quickSearchActiveIdx = idx;
            updateQuickSearchSelection();
          });
          row.addEventListener("click", () => {
            closeQuickSearchModal();
            built.action();
          });
          if (built.versionTrack && typeof trackVersionInfo === "function" && trackVersionInfo(built.versionTrack).count > 1) {
            const pair = document.createElement("div");
            pair.className = "qs-version-result";
            pair.append(row);
            appendVersionButton(pair, built.versionTrack);
            sec.appendChild(pair);
          } else sec.appendChild(row);
        });
        frag.appendChild(sec);
      };

      const makeRow = (cover, glyph, titleHtml, subHtml, badgeText, action) => {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.innerHTML = `
          <div class="qs-thumb">${cover ? `<img alt="" loading="lazy">` : `<span>${glyph}</span>`}</div>
          <div class="qs-main">
            <div class="qs-title">${titleHtml}</div>
            ${subHtml ? `<div class="qs-sub">${subHtml}</div>` : ""}
          </div>
          ${badgeText ? `<span class="badge">${escapeHtml(badgeText)}</span>` : ""}
        `;
        if (cover) {
          applyArtwork(btn.querySelector(".qs-thumb"), btn.querySelector("img"), cover, "");
        }
        return { el: btn, action };
      };

      // Artists
      addGroup("艺人", res.artists || [], a =>
        makeRow(a.cover, "♪", escapeHtml(a.title), `${a.count || 0} 首本地曲目`, "艺人", () => {
          if (unifiedPage && central) setLibraryScope("cloud");
          if (activeView !== "library") showView("library", false, true);
          openArtistDetail({
            id: a.id,
            title: a.title,
            artworkId: a.artworkId,
            cover: a.cover,
            isLocal: true,
            source: "local",
            ...(a.includeClassical ? { includeClassical: true } : {})
          });
        })
      );

      // Albums
      addGroup("专辑", res.albums || [], al =>
        makeRow(al.cover, "◉", escapeHtml(al.title), escapeHtml([al.artist, al.year, al.count ? `${al.count} 首` : ""].filter(Boolean).join(" · ")), al.audioBadge || "专辑", () => {
          if (unifiedPage && central) setLibraryScope("cloud");
          if (activeView !== "library") showView("library", false, true);
          openAlbumDetail({
            id: al.id,
            title: al.title,
            artist: al.artist,
            year: al.year,
            artworkId: al.artworkId,
            cover: al.cover,
            isLocal: true,
            source: "local",
            ...(al.includeClassical ? { includeClassical: true } : {})
          });
        })
      );

      // Tracks (or Recent plays when query empty)
      addGroup(q ? "歌曲（回车直接播放）" : "最近播放", res.tracks || [], t => {
        const row = makeRow(t.cover || getArtworkUrl(t, 120), "▶", escapeHtml(t.title || "未知曲目"), escapeHtml([t.artist, t.album].filter(Boolean).join(" · ")), t.audioBadge || "", () => {
          playTracks([t], false, 0, "", q ? "search" : "");
          toast(`正在播放：${t.title}`, "i-play");
        });
        row.versionTrack = t;
        return row;
      });

      // Full-text Lyrics Hits
      addGroup("歌词全文命中", res.lyrics || [], t =>
        makeRow(
          t.cover || getArtworkUrl(t, 120),
          "词",
          `${escapeHtml(t.title || "")} <span class="qs-inline-artist">· ${escapeHtml(t.artist || "")}</span>`,
          `<span class="qs-lyric-snippet">「${highlightSnippet(t.snippet, q)}」</span>`,
          "歌词",
          () => {
            playTracks([t], false, 0, "", "search");
            toast(`歌词命中 · 正在播放：${t.title}`, "i-lyrics");
          }
        )
      );

      // Smart Playlists
      const matchedSmart = (smartList || []).filter(sp => {
        if (!q) return true;
        return `${sp.title} ${sp.subtitle}`.toLowerCase().includes(q.toLowerCase());
      }).slice(0, q ? 4 : 6);
      addGroup("✦ 智能动态歌单", matchedSmart, sp =>
        makeRow(sp.cover, "✦", escapeHtml(sp.title), escapeHtml(sp.subtitle || ""), `${sp.count || 0} 首`, () => {
          openSmartPlaylistDetail(sp);
        })
      );

      // Tags
      addGroup("自定义标签", res.tags || [], tg =>
        makeRow("", "#", `# ${escapeHtml(tg.tag)}`, `按标签筛选曲库`, `${tg.count || 0} 项`, () => {
          if (typeof applyLocalTagFilter === "function") applyLocalTagFilter(tg.tag);
        })
      );

      // Bookmarks
      addGroup("Focus 书签", res.bookmarks || [], bm =>
        makeRow("", "★", escapeHtml(bm.name || "书签"), "一键恢复筛选条件", "书签", () => {
          localFilters = {
            ...createEmptyLocalFilters(),
            genre: bm.genre || "",
            country: bm.country || "",
            artist: bm.artist || "",
            decade: bm.decade || "",
            hiRes: Boolean(bm.hiRes),
            excludeGenre: bm.excludeGenre || "",
            excludeCountry: bm.excludeCountry || "",
            excludeArtist: bm.excludeArtist || "",
            excludeDecade: bm.excludeDecade || "",
            excludeHiRes: Boolean(bm.excludeHiRes),
            playedFilter: bm.playedFilter || "",
            tag: bm.tag || "",
            excludeTag: bm.excludeTag || ""
          };
          if (activeView !== "library") showView("library", false, true);
          libraryTab = "local";
          localSubCat = bm.sub === "songs" ? "songs" : "albums";
          localSubnavButtons.forEach(b => b.setAttribute("aria-current", String(b.dataset.localCat === localSubCat)));
          syncLocalFacetBar();
          loadLibrary();
        })
      );

      if (!quickSearchItems.length) {
        body.innerHTML = `<div class="qs-empty">没有找到与「${escapeHtml(q)}」匹配的本地曲目、专辑、拼音或歌词</div>`;
      } else {
        body.appendChild(frag);
        quickSearchActiveIdx = keepPosition ? Math.min(quickSearchActiveIdx, quickSearchItems.length - 1) : 0;
        updateQuickSearchSelection();
        if (keepPosition) body.scrollTop = previousScroll;
      }
    } catch (err) {
      if (seq !== quickSearchSeq || keepPosition) return;
      body.innerHTML = `<div class="qs-empty">检索失败：${escapeHtml(err.message || "")}</div>`;
    }
  }

  // Wire Spotlight Modal Events & Global Shortcuts (Ctrl+K / ⌘K / "/")
  if ($("btnQuickJump")) {
    $("btnQuickJump").addEventListener("click", openQuickSearchModal);
  }
  if ($("btnMobileQuickJump")) {
    $("btnMobileQuickJump").addEventListener("click", openQuickSearchModal);
  }
  if ($("btnCloseQuickSearch")) {
    $("btnCloseQuickSearch").addEventListener("click", closeQuickSearchModal);
  }
  if ($("quickSearchModal")) {
    $("quickSearchModal").addEventListener("click", e => {
      if (e.target === $("quickSearchModal")) closeQuickSearchModal();
    });
  }
  if ($("quickSearchInput")) {
    $("quickSearchInput").addEventListener("input", e => {
      clearTimeout(quickSearchTimer);
      const val = e.target.value;
      quickSearchTimer = setTimeout(() => runQuickSearch(val), 110);
    });
    $("quickSearchInput").addEventListener("keydown", e => {
      if (e.key === "Escape") {
        e.preventDefault();
        closeQuickSearchModal();
      } else if (e.key === "ArrowDown") {
        e.preventDefault();
        if (quickSearchItems.length) {
          quickSearchActiveIdx = (quickSearchActiveIdx + 1) % quickSearchItems.length;
          updateQuickSearchSelection();
        }
      } else if (e.key === "ArrowUp") {
        e.preventDefault();
        if (quickSearchItems.length) {
          quickSearchActiveIdx = (quickSearchActiveIdx - 1 + quickSearchItems.length) % quickSearchItems.length;
          updateQuickSearchSelection();
        }
      } else if (e.key === "Enter") {
        e.preventDefault();
        const fn = quickSearchItems[quickSearchActiveIdx];
        if (typeof fn === "function") {
          closeQuickSearchModal();
          fn();
        }
      }
    });
  }

  document.addEventListener("keydown", e => {
    const modal = $("quickSearchModal");
    if (!modal) return;
    if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") {
      e.preventDefault();
      if (modal.hidden) openQuickSearchModal();
      else closeQuickSearchModal();
      return;
    }
    if (e.key === "/" && !e.metaKey && !e.ctrlKey && !e.altKey && modal.hidden) {
      if (typeof vsOpen !== "undefined" && vsOpen) return;
      if ($("customModalOverlay")?.classList.contains("active")) return;
      const tag = (document.activeElement?.tagName || "").toLowerCase();
      if (tag === "input" || tag === "textarea" || tag === "select" || document.activeElement?.isContentEditable) return;
      e.preventDefault();
      openQuickSearchModal();
    }
  });
