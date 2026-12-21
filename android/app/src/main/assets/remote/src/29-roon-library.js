  // =========================================================================
  // 29-roon-library.js — Roon-inspired Album Versions, Credits Hyperlinks,
  // User Tags & Listening History / Insights
  // =========================================================================

  const TAG_PRESETS = ["试音碟", "深夜", "声场参考", "人声", "弦乐", "爵士氛围", "待洗版"];
  let localUserTagsCache = [];
  let historyInsightsDays = 30;

  function clearAlbumRoonExtras() {
    for (const id of ["albumTagsBar", "albumCreditsBar", "albumVersionsBar"]) {
      const el = $(id);
      if (el) {
        el.hidden = true;
        el.replaceChildren();
      }
    }
  }

  function formatAudioSpecShort(item) {
    if (!item) return "";
    const fmt = String(item.format || item.audioFormat || "").toUpperCase();
    const bd = Number(item.bitDepth || 0);
    const sr = Number(item.sampleRate || 0);
    if (fmt.includes("DSD") || fmt === "DSF" || fmt === "DFF" || sr >= 2822400) {
      const rate = sr >= 11289600 ? "DSD256" : sr >= 5644800 ? "DSD128" : "DSD64";
      return rate;
    }
    const srStr = sr >= 1000 ? `${(sr / 1000).toFixed(sr % 1000 === 0 ? 0 : 1)}kHz` : "";
    const spec = [bd > 0 ? `${bd}bit` : "", srStr].filter(Boolean).join("/");
    if (fmt && spec) return `${fmt} ${spec}`;
    return item.audioBadge || fmt || spec || "无损";
  }

  function formatHistoryTime(tsSec) {
    const ts = Number(tsSec || 0);
    if (!ts) return "";
    const d = new Date(ts * 1000);
    const now = new Date();
    const pad = n => String(n).padStart(2, "0");
    const hm = `${pad(d.getHours())}:${pad(d.getMinutes())}`;
    const sameDay = d.getFullYear() === now.getFullYear() && d.getMonth() === now.getMonth() && d.getDate() === now.getDate();
    if (sameDay) return `今天 ${hm}`;
    const yest = new Date(now.getTime() - 86400000);
    const isYest = d.getFullYear() === yest.getFullYear() && d.getMonth() === yest.getMonth() && d.getDate() === yest.getDate();
    if (isYest) return `昨天 ${hm}`;
    return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${hm}`;
  }

  function formatDurationHuman(totalSec) {
    const s = Math.max(0, Math.round(Number(totalSec || 0)));
    if (s < 60) return `${s} 秒`;
    const mins = Math.round(s / 60);
    if (mins < 60) return `${mins} 分钟`;
    const hrs = (s / 3600);
    return `${hrs >= 10 ? hrs.toFixed(0) : hrs.toFixed(1)} 小时`;
  }

  // --- 1. Album User Tags Bar ---
  function renderAlbumTagsBar(album, tags) {
    const bar = $("albumTagsBar");
    if (!bar) return;
    const entityKey = `album:${album.id}`;
    const list = Array.isArray(tags) ? tags : [];
    bar.hidden = false;
    bar.replaceChildren();

    const label = document.createElement("span");
    label.className = "roon-strip-label";
    label.textContent = "标签";
    bar.appendChild(label);

    const pillsWrap = document.createElement("div");
    pillsWrap.className = "roon-tags-pills";

    list.forEach(tag => {
      const chip = document.createElement("span");
      chip.className = "roon-tag-chip";
      const txt = document.createElement("button");
      txt.type = "button";
      txt.className = "roon-tag-name";
      txt.textContent = `# ${tag}`;
      txt.title = `按标签「${tag}」筛选本地曲库`;
      txt.onclick = () => {
        if (typeof applyLocalTagFilter === "function") {
          applyLocalTagFilter(tag);
        }
      };
      const rm = document.createElement("button");
      rm.type = "button";
      rm.className = "roon-tag-del";
      rm.textContent = "×";
      rm.title = `移除标签「${tag}」`;
      rm.onclick = async e => {
        e.stopPropagation();
        try {
          const r = await call("library", { action: "local-tags", subOp: "remove", entityKey, tag });
          if (Array.isArray(r.userTags)) localUserTagsCache = r.userTags;
          renderAlbumTagsBar(album, r.tags || []);
        } catch (err) {
          toast(err.message || "移除标签失败", "i-trash");
        }
      };
      chip.append(txt, rm);
      pillsWrap.appendChild(chip);
    });

    const addBtn = document.createElement("button");
    addBtn.type = "button";
    addBtn.className = "roon-tag-add-btn";
    addBtn.textContent = "+ 添加标签";
    pillsWrap.appendChild(addBtn);
    bar.appendChild(pillsWrap);

    const editor = document.createElement("div");
    editor.className = "roon-tag-editor";
    editor.hidden = true;

    const form = document.createElement("form");
    form.className = "roon-tag-form";
    const inp = document.createElement("input");
    inp.type = "text";
    inp.maxLength = 32;
    inp.placeholder = "输入自定义标签（如：试音碟、深夜）…";
    inp.autocomplete = "off";
    const submitBtn = document.createElement("button");
    submitBtn.type = "submit";
    submitBtn.className = "primary";
    submitBtn.textContent = "添加";
    form.append(inp, submitBtn);

    const doAdd = async rawTag => {
      const clean = String(rawTag || "").trim();
      if (!clean) return;
      try {
        const r = await call("library", { action: "local-tags", subOp: "add", entityKey, tag: clean });
        if (Array.isArray(r.userTags)) localUserTagsCache = r.userTags;
        renderAlbumTagsBar(album, r.tags || []);
        toast(`已添加标签 #${clean}`, "i-star");
      } catch (err) {
        toast(err.message || "添加标签失败", "i-trash");
      }
    };

    form.addEventListener("submit", e => {
      e.preventDefault();
      doAdd(inp.value);
    });

    const presetsRow = document.createElement("div");
    presetsRow.className = "roon-tag-presets";
    const existingSet = new Set(list.map(t => t.toLowerCase()));
    const mergedPresets = [
      ...localUserTagsCache.map(x => x.tag).filter(Boolean),
      ...TAG_PRESETS
    ].filter((v, idx, arr) => v && arr.indexOf(v) === idx && !existingSet.has(v.toLowerCase())).slice(0, 10);

    mergedPresets.forEach(p => {
      const b = document.createElement("button");
      b.type = "button";
      b.className = "roon-tag-preset-btn";
      b.textContent = `+ ${p}`;
      b.onclick = () => doAdd(p);
      presetsRow.appendChild(b);
    });

    editor.append(form);
    if (mergedPresets.length) editor.appendChild(presetsRow);
    bar.appendChild(editor);

    addBtn.onclick = () => {
      editor.hidden = !editor.hidden;
      if (!editor.hidden) setTimeout(() => inp.focus(), 20);
    };
  }

  // --- 2. Album Credits Strip & Cross-Library Works Modal ---
  async function loadAndRenderAlbumCredits(album, tracks, isStillActive) {
    const bar = $("albumCreditsBar");
    if (!bar) return;
    const ids = (tracks || []).map(t => Number(t.id || 0)).filter(id => id < 0).slice(0, 80);
    if (!ids.length) {
      bar.hidden = true;
      return;
    }
    try {
      const res = await call("library", { action: "album-credits", trackIds: ids });
      if (typeof isStillActive === "function" && !isStillActive()) return;
      const allCredits = Array.isArray(res.credits) ? res.credits : [];
      // Exclude genre/country/year already shown in heroMeta unless no other credits exist
      const richCredits = allCredits.filter(c => !["genre", "country", "year"].includes(c.field));
      const shown = richCredits.length ? richCredits : allCredits;
      if (!shown.length) {
        bar.hidden = true;
        return;
      }
      bar.hidden = false;
      bar.replaceChildren();

      const lbl = document.createElement("span");
      lbl.className = "roon-strip-label";
      lbl.textContent = "演职员";
      bar.appendChild(lbl);

      const list = document.createElement("div");
      list.className = "roon-credits-pills";
      shown.slice(0, 18).forEach(c => {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "roon-credit-pill";
        btn.title = `查看曲库中与「${c.role}：${c.value}」相关的全部唱片与曲目`;
        btn.innerHTML = `<span class="roon-credit-role">${escapeHtml(c.role)}</span><span class="roon-credit-val">${escapeHtml(c.value)}</span>`;
        btn.onclick = () => openCreditWorksModal(c.field, c.role, c.value);
        list.appendChild(btn);
      });
      bar.appendChild(list);
    } catch {
      bar.hidden = true;
    }
  }

  async function openCreditWorksModal(field, role, value) {
    const modal = $("creditWorksModal");
    const titleEl = $("creditWorksTitle");
    const subEl = $("creditWorksSub");
    const body = $("creditWorksBody");
    if (!modal || !body) return;
    if (titleEl) titleEl.textContent = value;
    if (subEl) subEl.textContent = `${role || field} · 曲库关联作品`;
    body.innerHTML = `<div style="padding:36px 0;text-align:center;color:var(--muted);font-size:13px;">正在检索关联唱片与曲目…</div>`;
    modal.hidden = false;
    try {
      const res = await call("library", { action: "credit-works", field, value });
      const albums = Array.isArray(res.albums) ? res.albums : [];
      const tracks = Array.isArray(res.tracks) ? res.tracks : [];
      if (subEl) subEl.textContent = `${role || field} · 关联 ${albums.length} 张专辑 · ${tracks.length} 首曲目`;
      body.replaceChildren();

      if (!albums.length && !tracks.length) {
        body.innerHTML = `<div style="padding:36px 0;text-align:center;color:var(--muted);">曲库中暂无其他关联作品</div>`;
        return;
      }

      if (albums.length) {
        const sec = document.createElement("div");
        sec.className = "credit-works-sec";
        sec.innerHTML = `<div class="insights-section-title">关联专辑（${albums.length}）</div>`;
        const grid = document.createElement("div");
        grid.className = "credit-albums-grid";
        albums.slice(0, 24).forEach(al => {
          const card = document.createElement("button");
          card.type = "button";
          card.className = "credit-album-card";
          card.innerHTML = `
            <div class="credit-album-art"><img alt="" loading="lazy"></div>
            <div class="credit-album-info">
              <div class="credit-album-title">${escapeHtml(al.title || "未知专辑")}</div>
              <div class="credit-album-meta">${escapeHtml([al.artist, al.year, al.count ? `${al.count} 首` : ""].filter(Boolean).join(" · "))}</div>
            </div>
          `;
          applyArtwork(card.querySelector(".credit-album-art"), card.querySelector("img"), al.cover || getArtworkUrl(al, 180), al.title);
          card.onclick = () => {
            modal.hidden = true;
            // Jump to album via local search or direct group if matched
            const albTracks = tracks.filter(t => String(t.album || "") === String(al.title || ""));
            if (albTracks.length) {
              playTracks(albTracks, false, 0);
              toast(`开始播放：${al.title}`, "i-play");
            }
          };
          grid.appendChild(card);
        });
        sec.appendChild(grid);
        body.appendChild(sec);
      }

      if (tracks.length) {
        const sec = document.createElement("div");
        sec.className = "credit-works-sec";
        const head = document.createElement("div");
        head.style.cssText = "display:flex;align-items:center;justify-content:space-between;gap:8px;margin-bottom:8px;";
        head.innerHTML = `<div class="insights-section-title" style="margin:0;">关联曲目（${tracks.length}）</div>`;
        const playAll = document.createElement("button");
        playAll.type = "button";
        playAll.className = "primary";
        playAll.style.cssText = "padding:4px 12px;font-size:12px;";
        playAll.innerHTML = `<svg class="icon" style="width:13px;height:13px;"><use href="#i-play"/></svg> 播放全部`;
        playAll.onclick = () => {
          modal.hidden = true;
          playTracks(tracks, false, 0);
        };
        head.appendChild(playAll);
        sec.appendChild(head);

        const list = document.createElement("div");
        list.className = "credit-tracks-list";
        tracks.slice(0, 60).forEach((t, idx) => {
          const row = document.createElement("button");
          row.type = "button";
          row.className = "credit-track-row";
          const spec = formatAudioSpecShort(t);
          row.innerHTML = `
            <span class="credit-track-idx">${idx + 1}</span>
            <span class="credit-track-main">
              <span class="credit-track-title">${escapeHtml(t.title || "未知曲目")}</span>
              <span class="credit-track-sub">${escapeHtml([t.artist, t.album].filter(Boolean).join(" · "))}</span>
            </span>
            ${spec ? `<span class="badge">${escapeHtml(spec)}</span>` : ""}
          `;
          row.onclick = () => {
            modal.hidden = true;
            playTracks(tracks, false, idx);
          };
          list.appendChild(row);
        });
        sec.appendChild(list);
        body.appendChild(sec);
      }
    } catch (err) {
      body.innerHTML = `<div style="padding:36px 0;text-align:center;color:var(--muted);">加载失败：${escapeHtml(err.message)}</div>`;
    }
  }

  // --- 3. Album Versions Comparison Strip ---
  async function loadAndRenderAlbumVersions(album, isStillActive) {
    const bar = $("albumVersionsBar");
    if (!bar || !album || !album.title) return;
    try {
      const res = await call("library", {
        action: "album-versions",
        album: album.title,
        artist: album.artist || album.detail || "",
        group: String(album.id || "")
      });
      if (typeof isStillActive === "function" && !isStillActive()) return;
      const versions = Array.isArray(res.versions) ? res.versions : [];
      if (versions.length <= 1) {
        bar.hidden = true;
        return;
      }
      const normKey = res.normKey || "";
      bar.hidden = false;
      bar.replaceChildren();

      const head = document.createElement("div");
      head.className = "roon-versions-head";
      head.innerHTML = `
        <span class="roon-versions-title">版本对比 · 共 ${versions.length} 个发行版本</span>
        <span class="roon-versions-hint">点击切换不同母带 / 压盘版本，支持指定首选主版本</span>
      `;
      bar.appendChild(head);

      const strip = document.createElement("div");
      strip.className = "roon-versions-grid";
      versions.forEach(v => {
        const card = document.createElement("div");
        card.className = "roon-version-card" + (v.isCurrent ? " is-current" : "");
        const spec = formatAudioSpecShort(v);
        const drVal = v.dr && typeof v.dr === "object" ? (v.dr.dr || v.dr.value) : v.dr;
        const drBadge = drVal ? `<span class="badge">DR${escapeHtml(String(drVal))}</span>` : "";
        const lcVerdict = v.losslessCheck && v.losslessCheck.verdict ? String(v.losslessCheck.verdict) : "";
        const lcBadge = lcVerdict === "genuine"
          ? `<span class="badge ok">真无损</span>`
          : (lcVerdict === "upscaled" || lcVerdict === "suspect" ? `<span class="badge warn">疑似升频</span>` : "");

        card.innerHTML = `
          <div class="roon-version-top">
            <div class="roon-version-art"><img alt="" loading="lazy"></div>
            <div class="roon-version-info">
              <div class="roon-version-name">${escapeHtml(v.title || album.title)}</div>
              <div class="roon-version-meta">${escapeHtml([v.year, v.trackCount ? `${v.trackCount} 首` : "", v.label, v.sourceName].filter(Boolean).join(" · "))}</div>
              <div class="roon-version-badges">
                <span class="badge gold">${escapeHtml(spec)}</span>
                ${drBadge}
                ${lcBadge}
                ${v.isPrimary ? `<span class="badge gold">★ 主版本</span>` : ""}
                ${v.isCurrent ? `<span class="badge">当前</span>` : ""}
              </div>
            </div>
          </div>
          <div class="roon-version-actions"></div>
        `;
        applyArtwork(card.querySelector(".roon-version-art"), card.querySelector("img"), v.cover || getArtworkUrl(v, 160), v.title);

        const acts = card.querySelector(".roon-version-actions");
        if (!v.isCurrent) {
          const openBtn = document.createElement("button");
          openBtn.type = "button";
          openBtn.className = "subtle";
          openBtn.textContent = "切换到此版本";
          openBtn.onclick = () => {
            if (unifiedPage && central) setLibraryScope("cloud");
            openAlbumDetail({
              id: v.groupId,
              title: v.title,
              artist: v.artist,
              year: v.year,
              artworkId: v.artworkId,
              cover: v.cover,
              isLocal: true,
              source: "local",
              ...(v.includeClassical ? { includeClassical: true } : {})
            });
          };
          acts.appendChild(openBtn);
        }
        if (normKey && !v.isPrimary) {
          const prefBtn = document.createElement("button");
          prefBtn.type = "button";
          prefBtn.className = "ghost";
          prefBtn.textContent = "设为主版本";
          prefBtn.onclick = async e => {
            e.stopPropagation();
            try {
              await call("library", { action: "album-versions", subOp: "set-primary", normKey, groupId: v.groupId });
              toast(`已将「${v.title}」设为首选主版本`, "i-star");
              loadAndRenderAlbumVersions(album, isStillActive);
            } catch (err) {
              toast(err.message || "设置失败", "i-trash");
            }
          };
          acts.appendChild(prefBtn);
        }
        strip.appendChild(card);
      });
      bar.appendChild(strip);
    } catch {
      bar.hidden = true;
    }
  }

  function renderAlbumRoonExtras(album, tracks, initialTags, isStillActive) {
    if (!album) {
      clearAlbumRoonExtras();
      return;
    }
    renderAlbumTagsBar(album, initialTags || []);
    loadAndRenderAlbumCredits(album, tracks, isStillActive);
    loadAndRenderAlbumVersions(album, isStillActive);
  }

  // --- 4. Listening History & Insights View ---
  async function renderListeningHistoryView(rev, days = historyInsightsDays) {
    historyInsightsDays = days;
    const host = $("libraryHistoryView");
    if (!host) return;
    host.hidden = false;
    host.innerHTML = `<div style="padding:48px 0;text-align:center;color:var(--muted);font-size:13px;">正在汇总聆听历史与画像…</div>`;
    try {
      const res = await call("library", { action: "history-insights", days, limit: 80, offset: 0 });
      if (rev !== libraryRevision) return;
      const stats = res.stats || {};
      const items = Array.isArray(res.history?.items) ? res.history.items : [];
      if ($("libraryCountText")) {
        $("libraryCountText").textContent = `最近 ${items.length} 条记录 · 累计 ${stats.totalPlays || 0} 次聆听`;
      }
      host.replaceChildren();

      // Header range switcher & quick replay
      const toolbar = document.createElement("div");
      toolbar.className = "history-toolbar";
      const ranges = document.createElement("div");
      ranges.className = "history-range-pills";
      [[7, "近 7 天"], [30, "近 30 天"], [0, "全部历史"]].forEach(([d, lbl]) => {
        const b = document.createElement("button");
        b.type = "button";
        b.className = "ed-link-pill" + (days === d ? " active" : "");
        b.textContent = lbl;
        b.onclick = () => renderListeningHistoryView(rev, d);
        ranges.appendChild(b);
      });
      toolbar.appendChild(ranges);

      if (items.length) {
        const playRecent = document.createElement("button");
        playRecent.type = "button";
        playRecent.className = "primary";
        playRecent.style.cssText = "padding:6px 14px;font-size:12.5px;";
        playRecent.innerHTML = `<svg class="icon" style="width:14px;height:14px;"><use href="#i-play"/></svg> 重温最近 ${Math.min(20, items.length)} 首`;
        playRecent.onclick = () => {
          const seen = new Set();
          const uniq = [];
          for (const it of items) {
            if (it.id && !seen.has(it.id)) {
              seen.add(it.id);
              uniq.push(it);
              if (uniq.length >= 20) break;
            }
          }
          if (uniq.length) playTracks(uniq, false, 0);
        };
        toolbar.appendChild(playRecent);
      }
      host.appendChild(toolbar);

      // KPI Strip
      const kpis = document.createElement("div");
      kpis.className = "history-kpis";
      const kpiDefs = [
        [String(stats.totalPlays || 0), "聆听次数", days > 0 ? `近 ${days} 天` : "全部累计"],
        [formatDurationHuman(stats.totalSeconds || 0), "累计聆听时长", `${stats.uniqueTracks || 0} 首不同曲目`],
        [`${Number(stats.hiresRatio || 0).toFixed(0)}%`, "Hi-Res / DSD 占比", `无损覆盖 ${Number(stats.losslessRatio || 0).toFixed(0)}%`],
        [String(stats.uniqueArtists || 0), "聆听艺人", (stats.topArtists && stats.topArtists[0]) ? `最爱：${stats.topArtists[0].name}` : "等待探索"],
      ];
      kpiDefs.forEach(([val, lbl, sub]) => {
        const box = document.createElement("div");
        box.className = "history-kpi-card";
        box.innerHTML = `
          <div class="history-kpi-val">${escapeHtml(val)}</div>
          <div class="history-kpi-lbl">${escapeHtml(lbl)}</div>
          <div class="history-kpi-sub">${escapeHtml(sub)}</div>
        `;
        kpis.appendChild(box);
      });
      host.appendChild(kpis);

      // Insights 2-column grid (Daily trend + Format breakdown | Top Artists & Top Albums)
      const grid = document.createElement("div");
      grid.className = "history-insights-grid";

      const leftCol = document.createElement("div");
      leftCol.className = "history-panel";
      const trend = Array.isArray(stats.dailyTrend) ? stats.dailyTrend : [];
      const maxMin = Math.max(1, ...trend.map(d => Number(d.minutes || 0) || Number(d.plays || 0)));
      leftCol.innerHTML = `<div class="history-panel-title">每日聆听节奏</div>`;
      if (trend.length) {
        const chart = document.createElement("div");
        chart.className = "history-sparkline";
        trend.forEach(d => {
          const val = Number(d.minutes || 0) || Number(d.plays || 0);
          const pct = val > 0 ? Math.max(10, Math.round((val / maxMin) * 100)) : 4;
          const barWrap = document.createElement("div");
          barWrap.className = "history-spark-col";
          barWrap.title = `${d.date}：${d.plays || 0} 次 · ${d.minutes || 0} 分钟`;
          barWrap.innerHTML = `<span class="history-spark-bar${val > 0 ? " has-val" : ""}" style="height:${pct}%"></span>`;
          chart.appendChild(barWrap);
        });
        leftCol.appendChild(chart);
        const axis = document.createElement("div");
        axis.className = "history-spark-axis";
        axis.innerHTML = `<span>${escapeHtml(trend[0]?.date || "")}</span><span>${escapeHtml(trend[trend.length - 1]?.date || "")}</span>`;
        leftCol.appendChild(axis);
      }
      const fmts = Array.isArray(stats.formatBreakdown) ? stats.formatBreakdown : [];
      if (fmts.length) {
        const fTitle = document.createElement("div");
        fTitle.className = "history-panel-title";
        fTitle.style.marginTop = "14px";
        fTitle.textContent = "音频格式分布";
        leftCol.appendChild(fTitle);
        fmts.forEach(f => {
          const r = document.createElement("div");
          r.className = "history-fmt-row";
          r.innerHTML = `
            <span class="history-fmt-lbl">${escapeHtml(f.label)}</span>
            <div class="history-fmt-track"><div class="history-fmt-fill" style="width:${Math.max(4, Number(f.pct || 0))}%"></div></div>
            <span class="history-fmt-val">${escapeHtml(String(f.pct || 0))}%</span>
          `;
          leftCol.appendChild(r);
        });
      }
      grid.appendChild(leftCol);

      const rightCol = document.createElement("div");
      rightCol.className = "history-panel";
      const topArtists = Array.isArray(stats.topArtists) ? stats.topArtists : [];
      const topAlbums = Array.isArray(stats.topAlbums) ? stats.topAlbums : [];
      rightCol.innerHTML = `<div class="history-panel-title">常听艺人（点击直达筛选）</div>`;
      if (topArtists.length) {
        const pills = document.createElement("div");
        pills.className = "history-top-pills";
        topArtists.forEach(a => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "ed-link-pill";
          btn.innerHTML = `<span>${escapeHtml(a.name)}</span><span class="pill-sub">${a.plays}次</span>`;
          btn.onclick = () => applyLocalQuickFilter("artist", a.name, "albums");
          pills.appendChild(btn);
        });
        rightCol.appendChild(pills);
      } else {
        const empty = document.createElement("p");
        empty.style.cssText = "font-size:12.5px;color:var(--muted);margin:0;";
        empty.textContent = "开始播放音乐后，这里会生成你的常听艺人画像。";
        rightCol.appendChild(empty);
      }
      if (topAlbums.length) {
        const aTitle = document.createElement("div");
        aTitle.className = "history-panel-title";
        aTitle.style.marginTop = "14px";
        aTitle.textContent = "常听专辑";
        rightCol.appendChild(aTitle);
        const pills = document.createElement("div");
        pills.className = "history-top-pills";
        topAlbums.forEach(al => {
          const btn = document.createElement("button");
          btn.type = "button";
          btn.className = "ed-link-pill";
          btn.innerHTML = `<span>${escapeHtml(al.album)}</span><span class="pill-sub">${al.plays}次</span>`;
          btn.onclick = () => {
            if ($("librarySearchInput")) $("librarySearchInput").value = al.album;
            localSubCat = "albums";
            localSubnavButtons.forEach(b => b.setAttribute("aria-current", String(b.dataset.localCat === "albums")));
            syncLocalFacetBar();
            loadLibrary();
          };
          pills.appendChild(btn);
        });
        rightCol.appendChild(pills);
      }
      grid.appendChild(rightCol);
      host.appendChild(grid);

      // Chronological Timeline
      const timelineWrap = document.createElement("div");
      timelineWrap.className = "history-timeline-wrap";
      timelineWrap.innerHTML = `<div class="history-panel-title">听音时间线</div>`;
      if (!items.length) {
        timelineWrap.innerHTML += `<div style="padding:36px 0;text-align:center;color:var(--muted);font-size:13px;">暂无播放历史记录</div>`;
      } else {
        const ul = document.createElement("ul");
        ul.className = "track-list history-timeline-list";
        items.forEach(it => {
          const li = document.createElement("li");
          li.className = "track-row history-row";
          const spec = formatAudioSpecShort(it);
          const timeStr = formatHistoryTime(it.playedAt);
          li.innerHTML = `
            <div class="history-time-col">${escapeHtml(timeStr)}</div>
            <div class="track-thumb"><img alt="" loading="lazy"></div>
            <div class="track-info">
              <div class="track-title">${escapeHtml(it.title || "未知曲目")}</div>
              <div class="track-subtitle">${escapeHtml([it.artist, it.album].filter(Boolean).join(" · "))}</div>
            </div>
            <div class="history-meta-badges">
              ${spec ? `<span class="badge">${escapeHtml(spec)}</span>` : ""}
              ${it.device ? `<span class="badge subtle-badge">${escapeHtml(it.device)}</span>` : ""}
            </div>
          `;
          applyArtwork(li.querySelector(".track-thumb"), li.querySelector("img"), it.cover || getArtworkUrl(it, 120), it.title);
          li.onclick = () => {
            playTracks([it], false, 0);
            toast(`重温：${it.title}`, "i-play");
          };
          ul.appendChild(li);
        });
        timelineWrap.appendChild(ul);
      }
      host.appendChild(timelineWrap);
    } catch (err) {
      host.innerHTML = `<div style="padding:40px 0;text-align:center;color:var(--muted);">加载听音历史失败：${escapeHtml(err.message)}</div>`;
    }
  }

  // Wire Credit Works modal close handlers
  if ($("btnCloseCreditWorks")) {
    $("btnCloseCreditWorks").addEventListener("click", () => {
      if ($("creditWorksModal")) $("creditWorksModal").hidden = true;
    });
  }
  if ($("creditWorksModal")) {
    $("creditWorksModal").addEventListener("click", e => {
      if (e.target === $("creditWorksModal")) $("creditWorksModal").hidden = true;
    });
  }
