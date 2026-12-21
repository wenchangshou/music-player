  // =========================================================================
  // 36. NETEASE CLOUD COMMENTS (UNIVERSAL MATCHER, HOT/LATEST, FLOOR REPLIES)
  // =========================================================================
  const NE_ID_BASE = 4503599627370496; // 2^52 (matches server::streaming::NETEASE_ID_BASE)
  const NE_COMMENT_MAP_KEY = "lr_ne_comment_map_v1";
  const NE_COMMENT_MAP_MAX = 400;
  const NE_EDITION_RE = /\s*([(\[（【][^)\]）】]*(remaster|deluxe|anniversary|edition|version|explicit|clean|bonus|mono|stereo|digital|母带|重制|纪念|豪华|版)[^)\]）】]*[)\]）】]|-\s*(remaster(ed)?(\s+\d{4})?|album version|single version|explicit)).*$/i;
  const NE_BACKING_RE = /(伴奏|纯音乐版|karaoke|カラオケ|\binstrumental\b|\bbacking track\b)/i;
  const NE_LIVE_RE = /(\blive\b|现场|演唱会|音乐会|\bconcert\b)/i;
  const NE_LEADING_TRACK_RE = /^\s*(?:\d{1,3}\s*[-._·、\s]\s*)+/;
  const NE_AUDIO_EXT_RE = /\.(flac|wav|ape|wv|dsf|dff|mp3|m4a|aac|ogg|opus|alac|aiff?)$/i;

  function neCleanTitle(raw) {
    let s = String(raw || "").trim().replace(NE_AUDIO_EXT_RE, "").trim();
    const stripped = s.replace(NE_LEADING_TRACK_RE, "").trim();
    return stripped.length >= 2 ? stripped : s;
  }

  const neCommentState = {
    pinnedTrack: null,      // non-null when user explicitly clicked comments on a specific list track
    targetKey: "",
    target: null,
    matched: null,          // { id, title, artist, album, duration }
    candidates: [],
    mode: "hot",            // "hot" | "latest"
    hotComments: [],
    latestComments: [],
    total: 0,
    more: false,
    offset: 0,
    before: 0,
    loading: false,
    loadingMore: false,
    error: "",
    rematchOpen: false,
    rematchQuery: "",
    rematchLoading: false,
    floors: new Map(),      // commentId -> { open, loading, comments, total, more, time, error }
    reqSeq: 0,
  };

  function neNorm(val) {
    return String(val || "")
      .normalize("NFKC")
      .toLowerCase()
      .replace(/[\s\p{P}·・—–‘’“”「」『』《》（）【】]+/gu, "");
  }

  function neStripEdition(val) {
    return String(val || "").trim().replace(NE_EDITION_RE, "").trim();
  }

  function neFirstArtist(artist) {
    return String(artist || "").split(/\s*(?:,|;|&|\/|、|，| feat\.? | ft\.? )\s*/i)[0].trim();
  }

  function neCountCjk(text) {
    const m = String(text || "").match(/[\u4e00-\u9fff]/g);
    return m ? m.length : 0;
  }

  function neBuildTarget(track) {
    if (!track) return null;
    const rawId = Number(track.id || 0);
    let directNeteaseId = 0;
    if (rawId >= NE_ID_BASE) {
      directNeteaseId = rawId - NE_ID_BASE;
    } else if ((track.kind === "netease" || track.source === "netease" || track.source === "网易云") && rawId > 0) {
      directNeteaseId = rawId;
    }
    const title = neCleanTitle(track.origTitle || track.title || track.name || "");
    const artist = String(track.origArtist || track.artist || "").trim();
    const album = String(track.origAlbum || track.album || "").trim();
    const composer = String(track.composer || "").trim();
    const durationSec = Math.max(0, Math.round(Number(track.duration || 0)));
    const key = directNeteaseId > 0
      ? `ne:${directNeteaseId}`
      : `${neNorm(title)}|${neNorm(neFirstArtist(artist))}|${neNorm(album)}|${durationSec}`;
    return { title, artist, album, composer, durationSec, directNeteaseId, key, rawTrack: track };
  }

  function neLoadMatchCache() {
    try {
      const raw = localStorage.getItem(NE_COMMENT_MAP_KEY);
      return raw ? JSON.parse(raw) : {};
    } catch {
      return {};
    }
  }

  function neSaveMatchCache(targetKey, picked) {
    if (!targetKey || !picked || !(picked.id > 0)) return;
    try {
      const map = neLoadMatchCache();
      const keys = Object.keys(map);
      if (keys.length >= NE_COMMENT_MAP_MAX) {
        keys.slice(0, Math.floor(keys.length / 2)).forEach(k => delete map[k]);
      }
      map[targetKey] = {
        id: Number(picked.id),
        title: String(picked.title || ""),
        artist: String(picked.artist || ""),
        album: String(picked.album || ""),
        duration: Number(picked.duration || 0),
      };
      localStorage.setItem(NE_COMMENT_MAP_KEY, JSON.stringify(map));
    } catch {}
  }

  async function neApiGet(endpoint, params = {}) {
    const qs = new URLSearchParams();
    Object.entries(params).forEach(([k, v]) => {
      if (v !== undefined && v !== null && v !== "") qs.set(k, String(v));
    });
    const url = `/netease/${endpoint}${qs.toString() ? "?" + qs.toString() : ""}`;
    const res = await fetch(url, { credentials: "same-origin" });
    const data = await res.json().catch(() => ({}));
    if (!res.ok) {
      throw new Error(data.error || `网易云接口错误 (${res.status})`);
    }
    return data;
  }

  function neParseSearchSong(s) {
    if (!s || !(Number(s.id) > 0)) return null;
    const artists = Array.isArray(s.ar) ? s.ar.map(a => a?.name).filter(Boolean).join(" / ")
      : (Array.isArray(s.artists) ? s.artists.map(a => a?.name).filter(Boolean).join(" / ") : "");
    const album = s.al?.name || s.album?.name || "";
    const durMs = Number(s.dt || s.duration || 0);
    return {
      id: Number(s.id),
      title: String(s.name || ""),
      artist: artists,
      album: String(album),
      duration: durMs > 1000 ? Math.round(durMs / 1000) : Math.max(0, Math.round(durMs)),
    };
  }

  function neScoreCandidate(target, cand, searchRank) {
    const tTitleNorm = neNorm(target.title);
    const cTitleNorm = neNorm(cand.title);
    const tTitleBase = neNorm(neStripEdition(target.title));
    const cTitleBase = neNorm(neStripEdition(cand.title));

    let titleScore = 0;
    if (tTitleNorm && tTitleNorm === cTitleNorm) {
      titleScore = 100;
    } else if (tTitleBase && tTitleBase === cTitleBase) {
      titleScore = 88;
    } else if (tTitleBase && cTitleBase && Math.min(tTitleBase.length, cTitleBase.length) >= 2
      && (cTitleBase.includes(tTitleBase) || tTitleBase.includes(cTitleBase))) {
      titleScore = 58;
    }

    let artistScore = 0;
    const tFirst = neNorm(neFirstArtist(target.artist));
    const cFirst = neNorm(neFirstArtist(cand.artist));
    const cAll = neNorm(cand.artist);
    const tComp = neNorm(neFirstArtist(target.composer));
    if (tFirst && tFirst === cFirst) {
      artistScore = 60;
    } else if (tFirst && cAll && (cAll.includes(tFirst) || tFirst.includes(cFirst))) {
      artistScore = 42;
    } else if (tComp && cAll && cAll.includes(tComp)) {
      artistScore = 36;
    }

    let albumScore = 0;
    const tAlb = neNorm(neStripEdition(target.album));
    const cAlb = neNorm(neStripEdition(cand.album));
    if (tAlb && cAlb && (tAlb === cAlb || cAlb.includes(tAlb) || tAlb.includes(cAlb))) {
      albumScore = 28;
    }

    let durationScore = 0;
    const durDiff = (target.durationSec > 0 && cand.duration > 0) ? Math.abs(target.durationSec - cand.duration) : -1;
    if (durDiff >= 0) {
      if (durDiff <= 3) durationScore = 26;
      else if (durDiff <= 8) durationScore = 12;
      else if (durDiff > 30) durationScore = -28;
    }

    let versionAdjust = 0;
    if (!NE_BACKING_RE.test(target.title) && NE_BACKING_RE.test(cand.title)) versionAdjust -= 120;
    if (!NE_LIVE_RE.test(`${target.title} ${target.album}`) && NE_LIVE_RE.test(`${cand.title} ${cand.album}`)) versionAdjust -= 16;

    const rankBonus = Math.max(0, 6 - searchRank);
    const score = titleScore + artistScore + albumScore + durationScore + versionAdjust + rankBonus;
    const distinctiveTitle = neCountCjk(tTitleBase) >= 4 || tTitleBase.length >= 10;
    const corroborated = artistScore > 0 || albumScore > 0 || (durDiff >= 0 && durDiff <= 4) || distinctiveTitle;
    const confident = titleScore >= 58 && corroborated && score >= 82;
    return { ...cand, score, confident };
  }

  async function neSearchAndRank(target, overrideQuery) {
    const who = target.artist ? neFirstArtist(target.artist) : target.composer;
    const primaryQuery = (overrideQuery && overrideQuery.trim()) || `${target.title} ${who}`.trim();
    if (!primaryQuery) return { matched: null, candidates: [] };

    const res1 = await neApiGet("cloudsearch", { keywords: primaryQuery.slice(0, 140), type: 1, limit: 15 });
    const raw = (res1?.result?.songs || []).map(neParseSearchSong).filter(Boolean);
    let ranked = raw.map((c, idx) => neScoreCandidate(target, c, idx)).sort((a, b) => b.score - a.score);

    if (!overrideQuery && (!ranked.length || !ranked[0].confident) && target.title) {
      const fallback = (target.composer && !primaryQuery.includes(target.composer))
        ? `${target.title} ${neFirstArtist(target.composer)}`.trim()
        : target.title;
      if (fallback.toLowerCase() !== primaryQuery.toLowerCase()) {
        try {
          const res2 = await neApiGet("cloudsearch", { keywords: fallback.slice(0, 140), type: 1, limit: 15 });
          const seen = new Set(raw.map(x => x.id));
          (res2?.result?.songs || []).map(neParseSearchSong).filter(Boolean).forEach(c => {
            if (!seen.has(c.id)) {
              seen.add(c.id);
              raw.push(c);
            }
          });
          ranked = raw.map((c, idx) => neScoreCandidate(target, c, idx)).sort((a, b) => b.score - a.score);
        } catch {}
      }
    }

    const matched = (ranked.length && ranked[0].confident) ? ranked[0] : null;
    return { matched, candidates: ranked };
  }

  function neFormatCount(n) {
    const v = Number(n || 0);
    if (v >= 100000000) return `${(v / 100000000).toFixed(1)}亿`;
    if (v >= 10000) return `${(v / 10000).toFixed(1)}万`;
    return String(v);
  }

  function neFormatTime(ms) {
    const t = Number(ms || 0);
    if (!t) return "";
    const diff = Date.now() - t;
    if (diff >= 0 && diff < 60_000) return "刚刚";
    if (diff >= 0 && diff < 3600_000) return `${Math.floor(diff / 60_000)}分钟前`;
    if (diff >= 0 && diff < 86400_000) return `${Math.floor(diff / 3600_000)}小时前`;
    const d = new Date(t);
    const y = d.getFullYear();
    const m = String(d.getMonth() + 1).padStart(2, "0");
    const day = String(d.getDate()).padStart(2, "0");
    if (y === new Date().getFullYear()) return `${m}-${day}`;
    return `${y}-${m}-${day}`;
  }

  function neFormatBadgeCount(n) {
    const v = Number(n || 0);
    if (v <= 0) return "";
    if (v >= 10000) return `${(v / 10000).toFixed(v >= 100000 ? 0 : 1)}w`;
    if (v >= 1000) return "999+";
    return String(v);
  }

  function syncCommentsCountBadges() {
    const showCount = !neCommentState.pinnedTrack && neCommentState.matched && neCommentState.total > 0;
    const text = showCount ? neFormatBadgeCount(neCommentState.total) : "";
    for (const id of ["sideCommentsBadge", "fsCommentsCountBadge"]) {
      const el = $(id);
      if (!el) continue;
      el.hidden = !text;
      el.textContent = text;
    }
    const stageEl = $("stageCommentsBadge");
    if (stageEl) {
      stageEl.hidden = !text;
      stageEl.textContent = text ? `(${text})` : "";
    }
  }

  function getActiveCommentsTrack() {
    if (neCommentState.pinnedTrack) return neCommentState.pinnedTrack;
    return lastState?.nowPlaying || lastState?.queue?.[lastState?.index] || null;
  }

  function isCommentsPanelVisible() {
    const sideOpen = document.body.classList.contains("right-drawer-open")
      && $("sideCommentsContent") && !$("sideCommentsContent").hidden;
    const fsOpen = $("fullscreenPlayer")?.classList.contains("active")
      && $("fsCommentsSection") && !$("fsCommentsSection").hidden;
    return Boolean(sideOpen || fsOpen);
  }

  async function loadNeteaseCommentsForSong(song, seq) {
    neCommentState.matched = song;
    neCommentState.hotComments = [];
    neCommentState.latestComments = [];
    neCommentState.total = 0;
    neCommentState.more = false;
    neCommentState.offset = 0;
    neCommentState.before = 0;
    neCommentState.floors.clear();
    neCommentState.error = "";
    neCommentState.loading = true;
    renderAllNeteaseComments();

    try {
      const data = await neApiGet("comment/music", { id: song.id, limit: 20, offset: 0 });
      if (seq !== neCommentState.reqSeq) return;
      neCommentState.hotComments = Array.isArray(data.hotComments) ? data.hotComments : [];
      neCommentState.latestComments = Array.isArray(data.comments) ? data.comments : [];
      neCommentState.total = Number(data.total || 0);
      neCommentState.more = Boolean(data.more);
      neCommentState.offset = neCommentState.latestComments.length;
      const last = neCommentState.latestComments[neCommentState.latestComments.length - 1];
      neCommentState.before = last?.time ? Number(last.time) : 0;
      neCommentState.mode = neCommentState.hotComments.length > 0 ? "hot" : "latest";
      neCommentState.loading = false;
      renderAllNeteaseComments();
    } catch (err) {
      if (seq !== neCommentState.reqSeq) return;
      neCommentState.loading = false;
      neCommentState.error = err.message || "加载网易云评论失败";
      renderAllNeteaseComments();
    }
  }

  async function loadMoreLatestComments() {
    if (neCommentState.loadingMore || !neCommentState.more || !neCommentState.matched) return;
    const seq = neCommentState.reqSeq;
    neCommentState.loadingMore = true;
    renderAllNeteaseComments();
    try {
      const params = { id: neCommentState.matched.id, limit: 20, offset: neCommentState.offset };
      if (neCommentState.total > 5000 && neCommentState.before > 0) {
        params.before = neCommentState.before;
      }
      const data = await neApiGet("comment/music", params);
      if (seq !== neCommentState.reqSeq) return;
      const incoming = Array.isArray(data.comments) ? data.comments : [];
      const seen = new Set(neCommentState.latestComments.map(c => c.commentId));
      incoming.forEach(c => {
        if (!seen.has(c.commentId)) neCommentState.latestComments.push(c);
      });
      neCommentState.more = Boolean(data.more) && incoming.length > 0;
      neCommentState.offset += incoming.length;
      const last = incoming[incoming.length - 1];
      if (last?.time) neCommentState.before = Number(last.time);
      neCommentState.loadingMore = false;
      renderAllNeteaseComments();
    } catch (err) {
      if (seq !== neCommentState.reqSeq) return;
      neCommentState.loadingMore = false;
      toast(`加载更多评论失败：${err.message}`, "i-trash");
      renderAllNeteaseComments();
    }
  }

  async function toggleFloorReplies(commentId) {
    if (!neCommentState.matched || !commentId) return;
    const existing = neCommentState.floors.get(commentId);
    if (existing && existing.open && !existing.loading) {
      existing.open = false;
      renderAllNeteaseComments();
      return;
    }
    if (existing && !existing.open && existing.comments.length > 0) {
      existing.open = true;
      renderAllNeteaseComments();
      return;
    }
    const seq = neCommentState.reqSeq;
    const entry = { open: true, loading: true, comments: [], total: 0, more: false, time: 0, error: "" };
    neCommentState.floors.set(commentId, entry);
    renderAllNeteaseComments();
    try {
      const data = await neApiGet("comment/floor", {
        id: neCommentState.matched.id,
        parentCommentId: commentId,
        limit: 15,
      });
      if (seq !== neCommentState.reqSeq) return;
      entry.comments = Array.isArray(data.comments) ? data.comments : [];
      entry.total = Number(data.total || entry.comments.length);
      entry.more = Boolean(data.more);
      entry.time = Number(data.time || 0);
      entry.loading = false;
      renderAllNeteaseComments();
    } catch (err) {
      if (seq !== neCommentState.reqSeq) return;
      entry.loading = false;
      entry.error = err.message || "读取楼层回复失败";
      renderAllNeteaseComments();
    }
  }

  async function loadMoreFloorReplies(commentId) {
    const entry = neCommentState.floors.get(commentId);
    if (!entry || entry.loadingMore || !entry.more || !neCommentState.matched) return;
    const seq = neCommentState.reqSeq;
    entry.loadingMore = true;
    renderAllNeteaseComments();
    try {
      const params = {
        id: neCommentState.matched.id,
        parentCommentId: commentId,
        limit: 15,
      };
      if (entry.time > 0) params.time = entry.time;
      const data = await neApiGet("comment/floor", params);
      if (seq !== neCommentState.reqSeq) return;
      const incoming = Array.isArray(data.comments) ? data.comments : [];
      const seen = new Set(entry.comments.map(c => c.commentId));
      incoming.forEach(c => {
        if (!seen.has(c.commentId)) entry.comments.push(c);
      });
      entry.more = Boolean(data.more) && incoming.length > 0;
      if (data.time) entry.time = Number(data.time);
      entry.loadingMore = false;
      renderAllNeteaseComments();
    } catch (err) {
      if (seq !== neCommentState.reqSeq) return;
      entry.loadingMore = false;
      toast(`加载更多回复失败：${err.message}`, "i-trash");
      renderAllNeteaseComments();
    }
  }

  async function ensureNeteaseComments(forceReload = false) {
    const track = getActiveCommentsTrack();
    if (!track) {
      neCommentState.targetKey = "";
      neCommentState.target = null;
      neCommentState.matched = null;
      neCommentState.loading = false;
      neCommentState.error = "";
      renderAllNeteaseComments();
      return;
    }
    const target = neBuildTarget(track);
    if (!forceReload && neCommentState.targetKey === target.key && (neCommentState.loading || neCommentState.matched || neCommentState.candidates.length)) {
      renderAllNeteaseComments();
      return;
    }
    const seq = ++neCommentState.reqSeq;
    neCommentState.targetKey = target.key;
    neCommentState.target = target;
    neCommentState.matched = null;
    neCommentState.candidates = [];
    neCommentState.hotComments = [];
    neCommentState.latestComments = [];
    neCommentState.total = 0;
    neCommentState.more = false;
    neCommentState.rematchOpen = false;
    neCommentState.rematchQuery = `${target.title} ${neFirstArtist(target.artist)}`.trim();
    neCommentState.error = "";
    neCommentState.loading = true;
    neCommentState.floors.clear();
    renderAllNeteaseComments();

    if (target.directNeteaseId > 0) {
      await loadNeteaseCommentsForSong({
        id: target.directNeteaseId,
        title: target.title,
        artist: target.artist,
        album: target.album,
        duration: target.durationSec,
      }, seq);
      return;
    }

    if (!forceReload) {
      const cached = neLoadMatchCache()[target.key];
      if (cached && cached.id > 0) {
        await loadNeteaseCommentsForSong(cached, seq);
        return;
      }
    }

    try {
      const { matched, candidates } = await neSearchAndRank(target, "");
      if (seq !== neCommentState.reqSeq) return;
      neCommentState.candidates = candidates;
      if (matched) {
        neSaveMatchCache(target.key, matched);
        await loadNeteaseCommentsForSong(matched, seq);
      } else {
        neCommentState.loading = false;
        neCommentState.rematchOpen = true;
        renderAllNeteaseComments();
      }
    } catch (err) {
      if (seq !== neCommentState.reqSeq) return;
      neCommentState.loading = false;
      neCommentState.error = err.message || "搜索网易云匹配歌曲失败";
      renderAllNeteaseComments();
    }
  }

  async function runNeteaseRematchSearch(query) {
    if (!neCommentState.target) return;
    const q = String(query || "").trim();
    if (!q) return;
    const seq = neCommentState.reqSeq;
    neCommentState.rematchQuery = q;
    neCommentState.rematchLoading = true;
    renderAllNeteaseComments();
    try {
      const { candidates } = await neSearchAndRank(neCommentState.target, q);
      if (seq !== neCommentState.reqSeq) return;
      neCommentState.candidates = candidates;
      neCommentState.rematchLoading = false;
      renderAllNeteaseComments();
    } catch (err) {
      if (seq !== neCommentState.reqSeq) return;
      neCommentState.rematchLoading = false;
      toast(`搜索失败：${err.message}`, "i-trash");
      renderAllNeteaseComments();
    }
  }

  function openTrackNeteaseComments(track) {
    if (!track) return;
    neCommentState.pinnedTrack = track;
    if (typeof openRightDrawer === "function") {
      openRightDrawer("comments");
    } else if (typeof switchSideTab === "function") {
      switchSideTab("comments");
    }
    ensureNeteaseComments(false);
  }

  function renderNeteaseCommentsInto(container) {
    if (!container) return;
    container.replaceChildren();

    const track = getActiveCommentsTrack();
    if (!track || !neCommentState.target) {
      const empty = document.createElement("div");
      empty.className = "ne-comments-empty";
      empty.textContent = "开始播放歌曲，或点击任意曲目右侧的评论图标，即可查看网易云热评与最新评论。";
      container.appendChild(empty);
      return;
    }

    const wrap = document.createElement("div");
    wrap.className = "ne-comments-wrap";

    // Header card
    const header = document.createElement("div");
    header.className = "ne-comments-header";

    const songRow = document.createElement("div");
    songRow.className = "ne-comments-song-row";

    const songInfo = document.createElement("div");
    songInfo.className = "ne-comments-song-info";

    const songTitle = document.createElement("div");
    songTitle.className = "ne-comments-song-title";
    songTitle.textContent = neCommentState.matched
      ? `网易云 · ${neCommentState.matched.title}`
      : (neCommentState.target.title || "当前曲目");
    songInfo.appendChild(songTitle);

    const songSub = document.createElement("div");
    songSub.className = "ne-comments-song-sub";
    if (neCommentState.matched) {
      songSub.textContent = [neCommentState.matched.artist, neCommentState.matched.album].filter(Boolean).join(" · ") || "已自动匹配";
    } else {
      songSub.textContent = [neCommentState.target.artist, neCommentState.target.album].filter(Boolean).join(" · ");
    }
    songInfo.appendChild(songSub);
    songRow.appendChild(songInfo);

    const btns = document.createElement("div");
    btns.className = "ne-comments-header-btns";

    if (neCommentState.pinnedTrack) {
      const btnNow = document.createElement("button");
      btnNow.type = "button";
      btnNow.className = "ghost";
      btnNow.textContent = "当前播放";
      btnNow.title = "切回正在播放曲目的评论";
      btnNow.addEventListener("click", () => {
        neCommentState.pinnedTrack = null;
        ensureNeteaseComments(false);
      });
      btns.appendChild(btnNow);
    }

    const btnRematch = document.createElement("button");
    btnRematch.type = "button";
    btnRematch.className = "subtle";
    btnRematch.textContent = neCommentState.rematchOpen ? "收起匹配" : "换一首";
    btnRematch.title = "手动搜索或选择对应的网易云歌曲版本";
    btnRematch.addEventListener("click", async () => {
      neCommentState.rematchOpen = !neCommentState.rematchOpen;
      renderAllNeteaseComments();
      if (neCommentState.rematchOpen && !neCommentState.candidates.length && neCommentState.rematchQuery) {
        await runNeteaseRematchSearch(neCommentState.rematchQuery);
      }
    });
    btns.appendChild(btnRematch);

    const btnRefresh = document.createElement("button");
    btnRefresh.type = "button";
    btnRefresh.className = "ghost";
    btnRefresh.textContent = "刷新";
    btnRefresh.addEventListener("click", () => {
      if (neCommentState.matched) {
        const seq = ++neCommentState.reqSeq;
        loadNeteaseCommentsForSong(neCommentState.matched, seq);
      } else {
        ensureNeteaseComments(true);
      }
    });
    btns.appendChild(btnRefresh);

    songRow.appendChild(btns);
    header.appendChild(songRow);

    if (neCommentState.matched) {
      const tabsRow = document.createElement("div");
      tabsRow.className = "ne-comments-tabs";

      const pills = document.createElement("div");
      pills.className = "ne-comments-pills";

      const btnHot = document.createElement("button");
      btnHot.type = "button";
      btnHot.className = neCommentState.mode === "hot" ? "active" : "";
      btnHot.textContent = `热评${neCommentState.hotComments.length ? ` (${neCommentState.hotComments.length})` : ""}`;
      btnHot.addEventListener("click", () => {
        neCommentState.mode = "hot";
        renderAllNeteaseComments();
      });

      const btnLatest = document.createElement("button");
      btnLatest.type = "button";
      btnLatest.className = neCommentState.mode === "latest" ? "active" : "";
      btnLatest.textContent = "最新";
      btnLatest.addEventListener("click", () => {
        neCommentState.mode = "latest";
        renderAllNeteaseComments();
      });

      pills.appendChild(btnHot);
      pills.appendChild(btnLatest);
      tabsRow.appendChild(pills);

      const totalEl = document.createElement("span");
      totalEl.className = "ne-comments-total";
      totalEl.textContent = neCommentState.total > 0 ? `共 ${neFormatCount(neCommentState.total)} 条评论` : "";
      tabsRow.appendChild(totalEl);
      header.appendChild(tabsRow);
    }

    wrap.appendChild(header);

    // Inline Rematch Picker
    if (neCommentState.rematchOpen) {
      const rm = document.createElement("div");
      rm.className = "ne-rematch-panel";

      const form = document.createElement("form");
      form.className = "ne-rematch-form";
      const inp = document.createElement("input");
      inp.type = "search";
      inp.placeholder = "输入歌名或歌手搜索网易云版本…";
      inp.value = neCommentState.rematchQuery;
      inp.addEventListener("input", () => {
        neCommentState.rematchQuery = inp.value;
      });
      inp.addEventListener("keydown", e => {
        if (e.key === "Escape") {
          e.stopPropagation();
          neCommentState.rematchOpen = false;
          renderAllNeteaseComments();
        }
      });
      const submitBtn = document.createElement("button");
      submitBtn.type = "submit";
      submitBtn.className = "primary";
      submitBtn.style.cssText = "padding:6px 11px; font-size:12px;";
      submitBtn.textContent = "搜索";
      form.appendChild(inp);
      form.appendChild(submitBtn);
      form.addEventListener("submit", e => {
        e.preventDefault();
        runNeteaseRematchSearch(inp.value);
      });
      rm.appendChild(form);

      if (neCommentState.rematchLoading) {
        const msg = document.createElement("div");
        msg.className = "ne-comments-empty";
        msg.style.padding = "14px";
        msg.textContent = "正在网易云曲库中检索匹配版本…";
        rm.appendChild(msg);
      } else if (!neCommentState.candidates.length) {
        const msg = document.createElement("div");
        msg.className = "ne-comments-empty";
        msg.style.padding = "14px";
        msg.textContent = "未找到候选歌曲，可精简关键词（如去掉括号、版本号）重试。";
        rm.appendChild(msg);
      } else {
        const list = document.createElement("div");
        list.className = "ne-rematch-list";
        neCommentState.candidates.slice(0, 10).forEach(cand => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "ne-cand-btn" + (neCommentState.matched?.id === cand.id ? " selected" : "");
          const info = document.createElement("div");
          info.className = "ne-cand-info";
          const t = document.createElement("div");
          t.className = "ne-cand-title";
          t.textContent = cand.title;
          const s = document.createElement("div");
          s.className = "ne-cand-sub";
          s.textContent = [cand.artist, cand.album].filter(Boolean).join(" · ");
          info.appendChild(t);
          info.appendChild(s);
          btn.appendChild(info);

          const dur = document.createElement("span");
          dur.className = "ne-cand-dur";
          dur.textContent = cand.duration > 0 && typeof formatTime === "function" ? formatTime(cand.duration) : "";
          btn.appendChild(dur);

          btn.addEventListener("click", () => {
            neSaveMatchCache(neCommentState.target.key, cand);
            neCommentState.rematchOpen = false;
            const seq = ++neCommentState.reqSeq;
            loadNeteaseCommentsForSong(cand, seq);
          });
          list.appendChild(btn);
        });
        rm.appendChild(list);
      }
      wrap.appendChild(rm);
    }

    // Loading / Error / Empty states
    if (neCommentState.loading) {
      const loadingEl = document.createElement("div");
      loadingEl.className = "ne-comments-empty";
      loadingEl.textContent = neCommentState.matched ? "正在加载网易云评论…" : "正在自动匹配网易云歌曲并读取热评…";
      wrap.appendChild(loadingEl);
      container.appendChild(wrap);
      return;
    }

    if (neCommentState.error) {
      const errEl = document.createElement("div");
      errEl.className = "ne-comments-empty";
      const p = document.createElement("div");
      p.textContent = neCommentState.error;
      p.style.marginBottom = "10px";
      const retry = document.createElement("button");
      retry.type = "button";
      retry.className = "subtle";
      retry.textContent = "重新加载";
      retry.addEventListener("click", () => {
        if (neCommentState.matched) {
          const seq = ++neCommentState.reqSeq;
          loadNeteaseCommentsForSong(neCommentState.matched, seq);
        } else {
          ensureNeteaseComments(true);
        }
      });
      errEl.appendChild(p);
      errEl.appendChild(retry);
      wrap.appendChild(errEl);
      container.appendChild(wrap);
      return;
    }

    if (!neCommentState.matched) {
      const noMatch = document.createElement("div");
      noMatch.className = "ne-comments-empty";
      noMatch.textContent = "未能自动精准匹配到网易云曲目，请在上方候选列表中手动选择对应版本。";
      wrap.appendChild(noMatch);
      container.appendChild(wrap);
      return;
    }

    const items = neCommentState.mode === "hot" ? neCommentState.hotComments : neCommentState.latestComments;
    if (!items.length) {
      const emptyEl = document.createElement("div");
      emptyEl.className = "ne-comments-empty";
      emptyEl.textContent = neCommentState.mode === "hot"
        ? "这首歌暂无精彩热评，可切换「最新」看看听友留言。"
        : "这首歌暂无评论。";
      wrap.appendChild(emptyEl);
      container.appendChild(wrap);
      return;
    }

    const listEl = document.createElement("div");
    listEl.className = "ne-comments-list";
    items.forEach(c => {
      const card = document.createElement("article");
      card.className = "ne-comment-card";

      const head = document.createElement("div");
      head.className = "ne-comment-head";

      const nick = String(c.user?.nickname || "网易云听友");
      const avatar = document.createElement("div");
      avatar.className = "ne-comment-avatar";
      avatar.textContent = nick.slice(0, 1).toUpperCase() || "♪";
      head.appendChild(avatar);

      const uInfo = document.createElement("div");
      uInfo.className = "ne-comment-user";
      const uNick = document.createElement("div");
      uNick.className = "ne-comment-nick";
      uNick.textContent = nick;
      const uTime = document.createElement("div");
      uTime.className = "ne-comment-time";
      uTime.textContent = neFormatTime(c.time);
      uInfo.appendChild(uNick);
      uInfo.appendChild(uTime);
      head.appendChild(uInfo);

      const likes = Number(c.likedCount || 0);
      const likeBadge = document.createElement("span");
      likeBadge.className = "ne-comment-likes" + (likes >= 1000 ? " hot" : "");
      likeBadge.textContent = `👍 ${neFormatCount(likes)}`;
      head.appendChild(likeBadge);
      card.appendChild(head);

      const body = document.createElement("div");
      body.className = "ne-comment-body";
      body.textContent = String(c.content || "");
      card.appendChild(body);

      const replied = Array.isArray(c.beReplied) ? c.beReplied.filter(r => r && r.content) : [];
      if (replied.length > 0) {
        const q = document.createElement("div");
        q.className = "ne-comment-quote";
        const r0 = replied[0];
        const st = document.createElement("strong");
        st.textContent = `@${r0.user?.nickname || "听友"}：`;
        q.appendChild(st);
        q.appendChild(document.createTextNode(String(r0.content || "")));
        card.appendChild(q);
      }

      if (c.commentId) {
        const floorState = neCommentState.floors.get(c.commentId);
        const foot = document.createElement("div");
        foot.className = "ne-comment-foot";
        const floorBtn = document.createElement("button");
        floorBtn.type = "button";
        floorBtn.className = "ne-floor-btn";
        if (floorState?.open) {
          floorBtn.textContent = floorState.loading ? "读取回复中…" : "收起回复";
        } else {
          floorBtn.textContent = floorState?.total ? `查看 ${floorState.total} 条回复` : "查看楼层回复";
        }
        floorBtn.addEventListener("click", () => toggleFloorReplies(c.commentId));
        foot.appendChild(floorBtn);
        card.appendChild(foot);

        if (floorState?.open && !floorState.loading) {
          const fl = document.createElement("div");
          fl.className = "ne-floor-list";
          if (floorState.error) {
            const fe = document.createElement("div");
            fe.className = "ne-comment-time";
            fe.textContent = floorState.error;
            fl.appendChild(fe);
          } else if (!floorState.comments.length) {
            const fe = document.createElement("div");
            fe.className = "ne-comment-time";
            fe.textContent = "暂无更多楼层回复";
            fl.appendChild(fe);
          } else {
            floorState.comments.forEach(rc => {
              const item = document.createElement("div");
              item.className = "ne-floor-item";
              const meta = document.createElement("div");
              meta.className = "ne-floor-meta";
              const rn = document.createElement("span");
              rn.textContent = String(rc.user?.nickname || "听友");
              const rt = document.createElement("span");
              rt.textContent = `${neFormatTime(rc.time)}${rc.likedCount ? ` · 👍 ${neFormatCount(rc.likedCount)}` : ""}`;
              meta.appendChild(rn);
              meta.appendChild(rt);
              const rb = document.createElement("div");
              rb.textContent = String(rc.content || "");
              item.appendChild(meta);
              item.appendChild(rb);
              fl.appendChild(item);
            });
            if (floorState.more) {
              const moreFloorBtn = document.createElement("button");
              moreFloorBtn.type = "button";
              moreFloorBtn.className = "subtle ne-floor-more-btn";
              moreFloorBtn.disabled = Boolean(floorState.loadingMore);
              moreFloorBtn.textContent = floorState.loadingMore ? "加载中…" : "加载更多回复";
              moreFloorBtn.addEventListener("click", () => loadMoreFloorReplies(c.commentId));
              fl.appendChild(moreFloorBtn);
            }
          }
          card.appendChild(fl);
        }
      }

      listEl.appendChild(card);
    });
    wrap.appendChild(listEl);

    if (neCommentState.mode === "latest" && neCommentState.more) {
      const moreBtn = document.createElement("button");
      moreBtn.type = "button";
      moreBtn.className = "subtle ne-comments-load-more";
      moreBtn.disabled = neCommentState.loadingMore;
      moreBtn.textContent = neCommentState.loadingMore ? "加载中…" : "加载更多最新评论";
      moreBtn.addEventListener("click", loadMoreLatestComments);
      wrap.appendChild(moreBtn);
    }

    container.appendChild(wrap);
  }

  function renderAllNeteaseComments() {
    renderNeteaseCommentsInto($("sideCommentsContainer"));
    renderNeteaseCommentsInto($("fsCommentsContainer"));
    syncCommentsCountBadges();
  }

  function onPlaybackTrackChangedForComments(track) {
    if (!track || neCommentState.pinnedTrack) return;
    const nextTarget = neBuildTarget(track);
    if (nextTarget && nextTarget.key !== neCommentState.targetKey) {
      neCommentState.total = 0;
      syncCommentsCountBadges();
    }
    if (!isCommentsPanelVisible()) return;
    ensureNeteaseComments(false);
  }
