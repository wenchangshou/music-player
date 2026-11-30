  // --- Feature C: 多轮交互审美定向微调与重置事件绑定 ---
  document.querySelectorAll("#aiTuningChips .ai-tuning-chip").forEach(chip => {
    chip.addEventListener("click", () => {
      const tune = chip.dataset.tune;
      if (tune) executeAiRefinement(tune);
    });
  });

  if ($("aiTuningForm")) {
    $("aiTuningForm").addEventListener("submit", e => {
      e.preventDefault();
      const val = $("aiTuningInput")?.value?.trim();
      if (!val) {
        toast("请输入你想要的微调方向或偏好", "i-info");
        return;
      }
      executeAiRefinement(val);
    });
  }

  if ($("btnAiResetTuning")) {
    $("btnAiResetTuning").addEventListener("click", () => {
      resetAiToInitialSnapshot();
    });
  }

  if ($("aiSeedNowPlaying")) {
    $("aiSeedNowPlaying").addEventListener("click", () => {
      const cur = (lastState && lastState.queue && lastState.queue[lastState.index]) || null;
      if (!cur || !cur.title) return;
      const q = `以当前正在播放的《${cur.title}》（艺人：${cur.artist || "未知"}，所属唱片：《${cur.album || "未知"}》，流派标签：${cur.genre || "发烧音乐"}）为发烧基准，深入寻找在编曲器乐、录音动态、艺术造诣与声学美感上高度契合的同频唱片`;
      $("globalSearchInput").value = q;
      executeGlobalSearch();
    });
  }

  document.querySelectorAll("[data-ai-cat]").forEach(btn => {
    btn.addEventListener("click", () => {
      renderAiCategoryChips(btn.dataset.aiCat);
    });
  });

  // Initial chips & mood radio rendering
  renderAiMoodRadioChips("aiMoodRadioChipsLib");
  renderAiMoodRadioChips("aiMoodRadioChipsSearch");

  // --- Feature 3: 本地曲库流派智能归类 & 猜你喜欢 ---
  function getCachedAiGenres() {
    try {
      const raw = localStorage.getItem(AI_GENRES_KEY);
      if (raw) return JSON.parse(raw);
    } catch {}
    return {};
  }

  function saveCachedAiGenres(genres) {
    localStorage.setItem(AI_GENRES_KEY, JSON.stringify(genres));
  }

  function enrichGenreGroups(groups) {
    // 若曲库已有除未知流派外的真实流派分类，优先使用设备曲库的原生流派
    const validDeviceGroups = groups.filter(g => g.title && g.title !== "未知流派" && g.title !== "未知");
    if (validDeviceGroups.length > 0) return groups;

    const cached = getCachedAiGenres();
    const cachedKeys = Object.keys(cached);
    if (!cachedKeys.length) return groups;

    const genreMap = new Map();
    groups.forEach(g => {
      if (g.title && g.title !== "未知流派" && g.title !== "未知") {
        genreMap.set(g.title, { id: g.id || g.key, key: g.key || g.id, title: g.title, count: g.count, coverUrl: g.coverUrl });
      }
    });

    cachedKeys.forEach(albumTitle => {
      const info = cached[albumTitle];
      const primary = info.primary || "其他";
      const sub = info.sub || "";
      const displayTitle = sub ? `${primary} · ${sub}` : primary;
      if (!genreMap.has(displayTitle)) {
        genreMap.set(displayTitle, {
          key: `ai_genre_${primary}`,
          title: displayTitle,
          count: 1,
          isAi: true
        });
      } else {
        const item = genreMap.get(displayTitle);
        item.count += 1;
      }
    });

    return Array.from(genreMap.values());
  }

  async function fetchAllLocalAlbums(onPage) {
    const all = [];
    const seen = new Set();
    let offset = 0;
    let total = 0;
    for (let page = 0; page < 200; page++) {
      const res = await call("library", { action: "local", category: 1, offset });
      const groups = res.groups || [];
      if (typeof res.total === "number" && res.total > 0) total = res.total;
      if (!groups.length) break;
      for (const g of groups) {
        const k = g.key || g.title;
        if (!seen.has(k)) {
          seen.add(k);
          all.push(g);
        }
      }
      offset += groups.length;
      if (onPage) onPage(all.length, total || all.length);
      if (total && offset >= total) break;
      if (groups.length < 50 && !total) break;
    }
    return all;
  }

  async function openAiGenreModal() {
    $("aiGenreModal")?.classList.add("active");
    if (isClassifying) return;
    if ($("aiGenreProgressBox")) $("aiGenreProgressBox").hidden = true;
    if ($("aiGenreLogList")) $("aiGenreLogList").innerHTML = `<div style="color:var(--dim); text-align:center; padding:20px;">正在扫描本地曲库…</div>`;

    try {
      const albums = await fetchAllLocalAlbums((loaded, total) => {
        if ($("aiGenreStats")) $("aiGenreStats").textContent = `扫描中 ${loaded} / ${total} 张…`;
        if ($("aiGenreLogList")) {
          $("aiGenreLogList").innerHTML = `<div style="color:var(--dim); text-align:center; padding:20px;">正在扫描全部本地专辑…（已读取 ${loaded} / ${total} 张）</div>`;
        }
      });
      const cached = getCachedAiGenres();
      const unmapped = albums.filter(a => !cached[a.title]);
      const mappedCount = albums.length - unmapped.length;

      if ($("aiGenreStats")) $("aiGenreStats").textContent = `${albums.length} 张专辑`;
      if ($("aiGenreCachedCount")) $("aiGenreCachedCount").textContent = `${mappedCount} 个已归类`;

      if ($("aiGenreLogList")) {
        $("aiGenreLogList").innerHTML = `
          <div style="font-size:12.5px; color:var(--muted); line-height:1.6;">
            本地共发现 <strong>${albums.length}</strong> 张专辑。<br>
            已建档精准流派：<strong style="color:var(--accent);">${mappedCount}</strong> 张。<br>
            待整理流派：<strong style="color:var(--gold);">${unmapped.length}</strong> 张。<br><br>
            点击下方「开始智能归类」，AI 将结合音乐史与发烧音响体系自动规范分类。
          </div>`;
      }
    } catch (err) {
      if ($("aiGenreLogList")) $("aiGenreLogList").innerHTML = `<div style="color:var(--danger); padding:20px;">读取曲库失败: ${escapeHtml(err.message)}</div>`;
    }
  }

  let isClassifying = false;
  function aiGenreTime() {
    const d = new Date();
    const p = n => String(n).padStart(2, "0");
    return `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
  }

  function aiGenreLog(message, tone = "") {
    const logList = $("aiGenreLogList");
    if (!logList) return null;
    const row = document.createElement("div");
    row.style.cssText = "padding:3px 0; border-bottom:1px solid var(--border); line-height:1.45;"
      + (tone === "ok" ? " color:var(--accent);" : tone === "err" ? " color:var(--danger);" : tone === "muted" ? " color:var(--muted);" : " color:var(--ink);");
    row.textContent = `[${aiGenreTime()}] ${message}`;
    logList.prepend(row);
    return row;
  }

  function aiGenreProgress(message, percent) {
    if ($("aiGenreProgressBox")) $("aiGenreProgressBox").hidden = false;
    if ($("aiGenreProgressText")) $("aiGenreProgressText").textContent = message;
    if ($("aiGenreProgressPct")) $("aiGenreProgressPct").textContent = `${percent}%`;
    if ($("aiGenreProgressBar")) $("aiGenreProgressBar").style.width = `${percent}%`;
  }

  async function runAiGenreBatch() {
    if (isClassifying) return;
    isClassifying = true;

    const startBtn = $("btnAiGenreStart");
    if (startBtn) startBtn.disabled = true;
    const logList = $("aiGenreLogList");
    if (logList) logList.replaceChildren();
    aiGenreProgress("正在读取曲库并检查已有分类…", 0);
    aiGenreLog("开始读取本地专辑列表…", "muted");

    try {
      const albums = await fetchAllLocalAlbums((loaded, total) => {
        aiGenreProgress(`正在分页读取本地专辑（${loaded}/${total}）…`, 0);
      });
      const cached = getCachedAiGenres();
      const unmapped = albums.filter(a => !cached[a.title]);
      const alreadyCached = albums.length - unmapped.length;

      if ($("aiGenreStats")) $("aiGenreStats").textContent = `${albums.length} 张专辑`;
      if ($("aiGenreCachedCount")) $("aiGenreCachedCount").textContent = `${alreadyCached} 个已归类`;
      aiGenreLog(`读到 ${albums.length} 张专辑，已有缓存 ${alreadyCached} 张，待归类 ${unmapped.length} 张`);
      if (!unmapped.length) {
        aiGenreProgress(albums.length ? "所有专辑均已分类" : "曲库暂无专辑", 100);
        return;
      }

      const BATCH_SIZE = 12;
      const total = unmapped.length;
      let processed = 0;
      let classified = 0;
      const totalBatches = Math.ceil(total / BATCH_SIZE);

      for (let i = 0; i < unmapped.length; i += BATCH_SIZE) {
        const batch = unmapped.slice(i, i + BATCH_SIZE);
        const albumListStr = batch.map((a, idx) => `${idx + 1}. 《${a.title}》 艺人: ${a.detail || "未知"}`).join("\n");

        const prompt = `请对以下音乐专辑进行严谨、专业的音乐发烧流派精准归类：
${albumListStr}

分类标准请参考发烧与专业乐坛体系，一级大类尽量统一规范为（如：古典音乐、爵士乐、流行、摇滚、民谣、原声带、电子、民乐、R&B/灵魂等），二级子流派需具体（如：室内乐、后摇、慢调爵士、巴洛克、模拟人声）。
请以纯 JSON 格式输出，格式严格如下：
{
  "results": [
    {
      "album": "专辑原名",
      "primary": "一级大流派（简练）",
      "sub": "细分子流派或主导器乐"
    }
  ]
}`;

        const batchName = `第 ${i / BATCH_SIZE + 1}/${totalBatches} 批`;
        const startedAt = Date.now();
        const pctBefore = Math.round(processed / total * 100);
        const batchLog = aiGenreLog(`${batchName} · 正在发送 ${batch.length} 张专辑给 AI：${batch.map(album => album.title).join("、")}`, "muted");
        aiGenreProgress(`${batchName} · 等待 AI 返回（0s · 已处理 ${processed}/${total}）`, pctBefore);
        const tick = setInterval(() => {
          const sec = Math.max(1, Math.floor((Date.now() - startedAt) / 1000));
          aiGenreProgress(`${batchName} · 等待 AI 返回（${sec}s · 已处理 ${processed}/${total}）`, pctBefore);
        }, 1000);
        try {
          const aiReply = await callAiChat({
            messages: [{ role: "user", content: prompt }],
            temperature: 0.2,
            scene: "genre"
          });
          clearInterval(tick);
          const elapsed = ((Date.now() - startedAt) / 1000).toFixed(1);

          const parsed = extractJson(aiReply);
          if (!Array.isArray(parsed?.results)) throw new Error("AI 返回的分类格式无效");
          aiGenreProgress(`${batchName} · 正在保存分类结果…`, pctBefore);
          const results = new Map(parsed.results.filter(item => item && typeof item.primary === "string"
            && item.primary.trim()).map(item => [item.album, item]));
          const updates = [];
          for (const album of batch) {
            const item = results.get(album.title);
            if (item) updates.push([album.title, { primary: item.primary.trim(), sub: typeof item.sub === "string" ? item.sub.trim() : "" }]);
          }
          saveCachedAiGenres({ ...cached, ...Object.fromEntries(updates) });
          for (const [album, info] of updates) {
            cached[album] = info;
            aiGenreLog(`✓ ${album} → ${info.primary}${info.sub ? ` · ${info.sub}` : ""}`, "ok");
          }
          classified += updates.length;
          if ($("aiGenreCachedCount")) $("aiGenreCachedCount").textContent = `${alreadyCached + classified} 个已归类`;
          if (batchLog) batchLog.textContent = `[${aiGenreTime()}] ${batchName} 完成（${elapsed}s）：已归类 ${updates.length}/${batch.length} 张`;
        } catch (err) {
          clearInterval(tick);
          if (batchLog) {
            batchLog.style.color = "var(--danger)";
            batchLog.textContent = `[${aiGenreTime()}] ${batchName} 失败：${err.message}`;
          }
        }
        processed += batch.length;
        aiGenreProgress(`已处理 ${processed}/${total} 张（成功 ${classified} 张）`, Math.round(processed / total * 100));
      }

      const remaining = total - classified;
      const summary = `归类完成：成功 ${classified}/${total} 张${remaining ? `，${remaining} 张未匹配可重试` : ""}`;
      if ($("aiGenreCachedCount")) $("aiGenreCachedCount").textContent = `${albums.length - remaining} 个已归类`;
      aiGenreProgress(summary, 100);
      aiGenreLog(summary, classified ? "ok" : "err");
      toast(summary, classified ? "i-info" : "i-trash");
      if (activeView === "library") loadLibrary();

    } catch (err) {
      aiGenreProgress("归类失败", 0);
      aiGenreLog(`归类失败：${err.message}`, "err");
      toast(`归类失败: ${err.message}`, "i-trash");
    } finally {
      isClassifying = false;
      if (startBtn) startBtn.disabled = false;
    }
  }

  async function syncAiGenreToLibrary() {
    const cached = getCachedAiGenres();
    const genreUpdates = {};
    Object.entries(cached).forEach(([album, info]) => {
      const display = info.sub ? `${info.primary} · ${info.sub}` : (info.primary || "");
      if (display) genreUpdates[album] = display;
    });
    const totalAlbums = Object.keys(genreUpdates).length;
    if (!totalAlbums) {
      toast("暂无已归类的流派缓存");
      return;
    }
    const syncBtn = $("btnAiGenreSync");
    if (syncBtn) syncBtn.disabled = true;
    aiGenreProgress(`正在将 ${totalAlbums} 张专辑流派写入曲库…`, 40);
    aiGenreLog(`开始同步 ${totalAlbums} 张专辑流派到设备曲库…`, "muted");
    toast(`正在将 ${totalAlbums} 张专辑流派同步至曲库…`);
    try {
      const res = await call("library", { action: "genre-update", genres: genreUpdates });
      const msg = `成功同步 ${res.updated || 0} 首歌曲流派到曲库`;
      aiGenreProgress(msg, 100);
      aiGenreLog(`✓ ${msg}`, "ok");
      toast(msg);
      if (activeView === "library") loadLibrary();
    } catch (err) {
      aiGenreProgress("同步失败", 0);
      aiGenreLog(`同步失败：${err.message}`, "err");
      toast(`同步失败: ${err.message}`, "i-trash");
    } finally {
      if (syncBtn) syncBtn.disabled = false;
    }
  }

  const closeAiGenreModal = () => $("aiGenreModal")?.classList.remove("active");
  $("btnAiGenreTag")?.addEventListener("click", openAiGenreModal);
  $("btnOpenAiGenreModal")?.addEventListener("click", openAiGenreModal);
  $("btnAiGenreClose")?.addEventListener("click", closeAiGenreModal);
  $("btnAiGenreCancel")?.addEventListener("click", closeAiGenreModal);
  $("btnCloseAiGenreModal")?.addEventListener("click", closeAiGenreModal);
  $("btnAiGenreStart")?.addEventListener("click", runAiGenreBatch);
  $("btnStartAiGenre")?.addEventListener("click", runAiGenreBatch);
  $("btnAiGenreSync")?.addEventListener("click", syncAiGenreToLibrary);
  $("btnSyncAiGenreToLibrary")?.addEventListener("click", syncAiGenreToLibrary);
  $("btnAiGenreClear")?.addEventListener("click", () => {
    if (isClassifying) return;
    localStorage.removeItem(AI_GENRES_KEY);
    if ($("aiGenreCachedCount")) $("aiGenreCachedCount").textContent = "0 个已归类";
    if ($("aiGenreProgressBox")) $("aiGenreProgressBox").hidden = true;
    aiGenreLog("已清除本地 AI 流派映射缓存", "muted");
    toast("已清除流派映射缓存");
    openAiGenreModal();
    if (activeView === "library") loadLibrary();
  });

  // --- Feature 3 Part B: 猜你喜欢 (基于曲库的个性化推荐) ---
  async function executeAiCuratedLibrary(rev) {
    const container = $("libraryCardsView");
    if (!container) return;
    container.replaceChildren();
    container.innerHTML = `
      <div style="grid-column:1/-1; text-align:center; padding:60px 20px;">
        <div class="ai-thinking-indicator">
          <svg class="icon" style="width:26px; height:26px;"><use href="#i-sparkles"/></svg>
          <span>AI 音乐总监正在研判你的本地听音品味画像…</span>
        </div>
      </div>`;

    try {
      const res = await call("library", { action: "local", category: 1, offset: 0 });
      const albums = (res.groups || []).slice(0, 25);

      if (!albums.length) {
        container.innerHTML = `
          <div style="grid-column:1/-1; text-align:center; padding:60px; color:var(--muted);">
            本地曲库暂无足够的唱片来构建品味画像，请先下载或导入音乐。
          </div>`;
        return;
      }

      const sampleStr = albums.map(a => `《${a.title}》（艺人：${a.detail || "未知"}）`).join("、");
      const prompt = `用户本地高保真音乐库中收藏有以下代表性唱片：
${sampleStr}

请作为顶级音乐策展人，完成两项任务：
1. 撰写一份敏锐、精准的【听音品味画像】（约 100-150 字），概括用户的听觉审美风格与音响器材取向。
2. 精选推荐 8-12 张在 TIDAL 上具有 Hi-Res 无损母带的高契合度宝藏唱片（未在上述列表中）。

请以纯 JSON 格式输出，严格符合以下结构：
{
  "profile": "听音品味深度画像与审美分析...",
  "recommendations": [
    {
      "album": "专辑原名",
      "album_alt": "专辑英文名或原语种名（如无留空）",
      "artist": "艺人原名",
      "artist_alt": "艺人别名（如无留空）",
      "key_track": "最具代表性的高光单曲名（必填）",
      "genre": "细分发烧流派标签",
      "release_year": "发行年份",
      "acoustic_highlight": "发烧亮点标签（如：大提琴松香感、极低频下潜、模拟醇厚人声）",
      "recommendation_reason": "为何契合你的品味与该唱片的高保真鉴赏要点（约 60-120 字）"
    }
  ]
}`;

      const aiReply = await callAiChat({ messages: [{ role: "user", content: prompt }], temperature: 0.7, scene: "search" });
      if (rev !== libraryRevision) return;

      const parsed = extractJson(aiReply);
      const recs = parsed?.recommendations || [];
      if (!recs.length) {
        throw new Error("未能生成推荐唱片列表");
      }

      container.replaceChildren();

      // 1. 深度画像横幅
      const banner = document.createElement("div");
      banner.className = "ai-curator-banner";
      banner.style.gridColumn = "1 / -1";
      banner.innerHTML = `
        <svg class="icon" style="color:var(--gold); flex-shrink:0;"><use href="#i-sparkles"/></svg>
        <div>
          <div style="font-weight:750; color:var(--gold); font-size:15px; margin-bottom:4px;">🎧 你的听音品味深度画像</div>
          <div style="font-size:13.5px; color:var(--ink); line-height:1.65;">${escapeHtml(parsed.profile || "")}</div>
        </div>`;
      container.appendChild(banner);

      // 2. 跨源精准匹配并生成标准发烧卡片
      const matchedCards = await Promise.all(recs.map(resolveRecommendationItem));
      if (rev !== libraryRevision) return;

      lastAiRecommendations = matchedCards;
      const downloadableCards = matchedCards.filter(c => c.canDownload && c.rawAlbum);
      selectedAiCardIds = new Set(downloadableCards.map(c => c.id));
      updateAiSelectedCount();

      // 渲染卡片，保留顶部画像横幅 (clear = false)
      renderAiRecommendationCards(matchedCards, container, false);

    } catch (err) {
      if (rev !== libraryRevision) return;
      container.innerHTML = `
        <div style="grid-column:1/-1; text-align:center; padding:40px; color:var(--danger);">
          生成个性化推荐失败: ${escapeHtml(err.message)}
        </div>`;
    }
  }

  // --- 同频候选：按艺人/流派/年代给本地曲库打分，再让 AI 从候选中挑选 ---
  // 无尽续播本身已移到手机端（AutoDj.java），这里的工具留给网页上的推荐功能复用。
  const AUTO_DJ_BATCH = 6;
  const AUTO_DJ_POOL = 60;
  const AUTO_DJ_MAX_EXTERNAL = 2;
  const autoDjAdded = new Set();

  function autoDjNorm(value) {
    return String(value || "").trim().toLowerCase();
  }

  function autoDjGenre(track, aiGenres) {
    return track.genre || aiGenres[track.album]?.primary || "";
  }

  function buildAutoDjPool(seeds, queue, library) {
    const aiGenres = getCachedAiGenres();
    const exclude = new Set(queue.map(t => String(t.id)));
    autoDjAdded.forEach(id => exclude.add(id));
    const seedArtists = new Set(seeds.flatMap(t => [autoDjNorm(t.artist), autoDjNorm(t.albumArtist)]).filter(Boolean));
    const seedAlbums = new Set(seeds.map(t => autoDjNorm(t.album)).filter(Boolean));
    const seedGenres = new Set(seeds.map(t => autoDjNorm(autoDjGenre(t, aiGenres))).filter(Boolean));
    const seedYears = seeds.map(t => parseInt(t.year, 10)).filter(y => y > 1000);

    const scored = [];
    for (const t of library) {
      if (!t || !t.title || exclude.has(String(t.id))) continue;
      let score = Math.random() * 1.5;
      if (seedArtists.has(autoDjNorm(t.artist)) || seedArtists.has(autoDjNorm(t.albumArtist))) score += 4;
      if (seedAlbums.has(autoDjNorm(t.album))) score += 2;
      const genre = autoDjNorm(autoDjGenre(t, aiGenres));
      if (genre && seedGenres.has(genre)) score += 3;
      const year = parseInt(t.year, 10);
      if (year > 1000 && seedYears.some(y => Math.abs(y - year) <= 5)) score += 1;
      if (t.lossless) score += 0.5;
      scored.push({ score, track: t, genre: autoDjGenre(t, aiGenres) });
    }
    scored.sort((a, b) => b.score - a.score);

    // 高分段每张专辑最多 3 首，再随机补一些远一点的曲目，给 AI 留出"拓展"空间。
    const pool = [];
    const taken = new Set();
    const perAlbum = new Map();
    for (const item of scored) {
      if (pool.length >= AUTO_DJ_POOL - 15) break;
      const albumKey = autoDjNorm(item.track.album) + "|" + autoDjNorm(item.track.albumArtist || item.track.artist);
      const count = perAlbum.get(albumKey) || 0;
      if (count >= 3) continue;
      perAlbum.set(albumKey, count + 1);
      pool.push(item);
      taken.add(item);
    }
    const rest = scored.filter(item => !taken.has(item));
    while (pool.length < AUTO_DJ_POOL && rest.length) {
      pool.push(rest.splice(Math.floor(Math.random() * rest.length), 1)[0]);
    }
    return pool;
  }

  function autoDjHeuristicPicks(pool, count) {
    const perArtist = new Map();
    const picks = [];
    for (const item of [...pool].sort((a, b) => b.score - a.score)) {
      if (picks.length >= count) break;
      const artist = autoDjNorm(item.track.artist);
      if ((perArtist.get(artist) || 0) >= 2) continue;
      perArtist.set(artist, (perArtist.get(artist) || 0) + 1);
      picks.push(item.track);
    }
    return picks;
  }

  function autoDjLine(track, genre) {
    const cut = v => String(v || "").replace(/[|\n]/g, " ").slice(0, 40);
    return [cut(track.title), cut(track.artist), cut(track.album), cut(genre), cut(track.year)].join("|");
  }

  async function autoDjAiPicks(seeds, pool, count, { scene = "autodj", allowExternal = true } = {}) {
    const aiGenres = getCachedAiGenres();
    const seedText = seeds.map((t, i) => `${i + 1}. 《${t.title}》— ${t.artist || "未知"}（${[t.album, autoDjGenre(t, aiGenres), t.year].filter(Boolean).join("，")}）`).join("\n");
    const candidates = pool.map((item, i) => `c${i + 1}|${autoDjLine(item.track, item.genre)}`).join("\n");
    const externalMax = allowExternal ? Math.min(AUTO_DJ_MAX_EXTERNAL + Math.max(0, count - pool.length), count) : 0;

    const prompt = `你是一位懂发烧录音的私人电台 DJ。听众正在连续聆听（最后一首是正在播放的）：
${seedText}

以下是听众本地曲库中的候选曲目（编号|曲名|艺人|专辑|流派|年份）：
${candidates || "（无）"}

请挑选 ${count} 首最适合接在后面播放的曲目：
- 与正在播放的曲风、情绪、能量自然衔接，按播放顺序排列，整体起伏平滑
- 同一艺人最多 2 首，不要连续两首出自同一张专辑
- picks 只能填写上面候选中的编号，不得编造
${externalMax ? `- 如果候选中合适的不足，可在 external 中补充最多 ${externalMax} 首曲库之外真实存在的曲目\n` : ""}
仅输出 JSON：{"theme":"不超过12字的续播主题","picks":["c3","c17"],"external":[{"artist":"艺人","album":"专辑","key_track":"曲名"}]}`;

    const reply = await callAiChat({
      messages: [{ role: "user", content: prompt }],
      temperature: 0.6,
      scene,
      interactive: false,
      timeout: 30000,
      maxTokens: 800
    });
    const parsed = extractJson(reply);
    if (!parsed || !Array.isArray(parsed.picks)) throw new Error("续播结果格式无效");

    // 模型不一定守规矩：在代码里强制同艺人最多 2 首、相邻两首不同专辑。
    const seen = new Set();
    const perArtist = new Map();
    const local = [];
    let prevAlbum = autoDjNorm(seeds[seeds.length - 1]?.album);
    for (const code of parsed.picks) {
      const index = parseInt(String(code).replace(/^c/i, ""), 10) - 1;
      const item = pool[index];
      if (!item || seen.has(index) || local.length >= count) continue;
      const artist = autoDjNorm(item.track.artist);
      const album = autoDjNorm(item.track.album);
      if ((perArtist.get(artist) || 0) >= 2 || (album && album === prevAlbum)) continue;
      seen.add(index);
      perArtist.set(artist, (perArtist.get(artist) || 0) + 1);
      prevAlbum = album;
      local.push(item.track);
    }
    const external = (Array.isArray(parsed.external) ? parsed.external : [])
      .filter(e => e && e.artist && (e.key_track || e.album))
      .slice(0, Math.min(externalMax, count - local.length));
    return { theme: String(parsed.theme || "").slice(0, 16), local, external };
  }
