  // =========================================================================
  // 37. MOOD & SCENE PLAYLIST STUDIO (FREE-TEXT PROMPT -> PLAYABLE PLAYLIST)
  // =========================================================================
  const MOOD_PLAYLIST_HISTORY_KEY = "lr_mood_playlists_v1";
  const MOOD_PLAYLIST_HISTORY_MAX = 8;

  const moodStudioState = {
    generating: false,
    current: null, // { playlistName, atmosphere, prompt, scope, aiPowered, tracks, savedAt }
  };

  function loadMoodPlaylistHistory() {
    try {
      const raw = localStorage.getItem(MOOD_PLAYLIST_HISTORY_KEY);
      const arr = raw ? JSON.parse(raw) : [];
      return Array.isArray(arr) ? arr : [];
    } catch {
      return [];
    }
  }

  function saveMoodPlaylistHistory(entry) {
    if (!entry || !Array.isArray(entry.tracks) || !entry.tracks.length) return;
    try {
      const list = loadMoodPlaylistHistory().filter(
        it => it && !(it.playlistName === entry.playlistName && it.prompt === entry.prompt)
      );
      list.unshift({
        playlistName: entry.playlistName,
        atmosphere: entry.atmosphere || "",
        prompt: entry.prompt || "",
        scope: entry.scope || "hybrid",
        aiPowered: Boolean(entry.aiPowered),
        tracks: entry.tracks.slice(0, 40),
        savedAt: Date.now(),
      });
      localStorage.setItem(MOOD_PLAYLIST_HISTORY_KEY, JSON.stringify(list.slice(0, MOOD_PLAYLIST_HISTORY_MAX)));
    } catch {}
    renderMoodPlaylistHistory();
  }

  function renderMoodPlaylistHistory() {
    const sec = $("moodHistorySection");
    const listEl = $("moodHistoryList");
    if (!sec || !listEl) return;
    const history = loadMoodPlaylistHistory();
    listEl.replaceChildren();
    sec.hidden = history.length === 0;
    if (!history.length) return;

    const frag = document.createDocumentFragment();
    history.forEach(item => {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "mood-history-pill";
      btn.title = item.prompt || item.playlistName;
      const nameSpan = document.createElement("span");
      nameSpan.textContent = item.playlistName || "心境歌单";
      const cntSpan = document.createElement("span");
      cntSpan.style.cssText = "font-size:11px; color:var(--dim);";
      cntSpan.textContent = `${(item.tracks || []).length}首`;
      btn.appendChild(nameSpan);
      btn.appendChild(cntSpan);
      btn.addEventListener("click", () => {
        moodStudioState.current = {
          ...item,
          tracks: (item.tracks || []).slice(),
        };
        if ($("moodPromptInput") && item.prompt) $("moodPromptInput").value = item.prompt;
        renderMoodPlaylistResult();
      });
      frag.appendChild(btn);
    });
    listEl.appendChild(frag);
  }

  function moodOriginLabel(track) {
    if (!track) return "曲库";
    if (track.origin === "local" || track.kind === "local" || Number(track.id) < 0) return "本地";
    if (track.kind === "netease" || track.source === "网易云") return "网易云";
    if (track.kind === "qobuz" || track.source === "Qobuz") return "Qobuz";
    if (track.kind === "tidal" || track.source === "TIDAL") return "TIDAL";
    return track.source || "在线";
  }

  function renderMoodPlaylistResult() {
    const card = $("moodResultCard");
    const listEl = $("moodResultTrackList");
    const presetsEl = $("moodPresetsDetails");
    if (!card || !listEl) return;

    const cur = moodStudioState.current;
    if (!cur || !Array.isArray(cur.tracks) || !cur.tracks.length) {
      card.hidden = true;
      if (presetsEl) presetsEl.open = true;
      return;
    }

    card.hidden = false;
    if (presetsEl) presetsEl.open = false;

    const nameInput = $("moodResultNameInput");
    if (nameInput) nameInput.value = cur.playlistName || "专属场景歌单";
    const archBtn = $("btnMoodArchiveOnline");
    if (archBtn) {
      const onlineN = (cur.tracks || []).filter(t => Number(t.id) > 0).length;
      archBtn.hidden = onlineN === 0;
      const sp = archBtn.querySelector("span");
      if (sp) sp.textContent = `归档 ${onlineN} 首在线无损`;
    }
    const badge = $("moodResultEngineBadge");
    if (badge) badge.textContent = cur.aiPowered ? "✦ AI 定制" : "⚡ 智能匹配";

    let totalDur = 0;
    let localCnt = 0;
    cur.tracks.forEach(t => {
      if (t.duration > 0) totalDur += Number(t.duration);
      if (Number(t.id) < 0 || t.origin === "local" || t.kind === "local") localCnt++;
    });
    const onlineCnt = cur.tracks.length - localCnt;
    const metaParts = [`${cur.tracks.length} 首`];
    if (localCnt > 0 && onlineCnt > 0) metaParts.push(`本地 ${localCnt} + 在线 ${onlineCnt}`);
    else if (localCnt > 0) metaParts.push("本地无损");
    else if (onlineCnt > 0) metaParts.push("在线发现");
    if (totalDur > 0 && typeof formatTotalDuration === "function") metaParts.push(formatTotalDuration(totalDur));
    if ($("moodResultMeta")) $("moodResultMeta").textContent = metaParts.join(" · ");
    if ($("moodResultAtm")) $("moodResultAtm").textContent = cur.atmosphere || "";

    const saveBtn = $("btnMoodSavePlaylist");
    if (saveBtn) {
      saveBtn.title = localCnt > 0
        ? `将其中 ${localCnt} 首本地曲目保存为曲库歌单，并保留完整历史记录`
        : "将此歌单保存到「最近生成的场景歌单」历史中";
    }

    listEl.replaceChildren();
    const frag = document.createDocumentFragment();
    cur.tracks.forEach((tr, idx) => {
      const li = document.createElement("li");
      li.className = "mood-track-item";

      const num = document.createElement("span");
      num.className = "mood-track-num";
      num.textContent = String(idx + 1);
      li.appendChild(num);

      const thumb = document.createElement("div");
      thumb.className = "mood-track-thumb";
      const img = document.createElement("img");
      img.alt = "";
      thumb.appendChild(img);
      const coverUrl = typeof getArtworkUrl === "function" ? getArtworkUrl(tr, 160) : (tr.cover || "");
      if (coverUrl && typeof applyArtwork === "function") {
        applyArtwork(thumb, img, coverUrl, tr.title || "");
      }
      li.appendChild(thumb);

      const info = document.createElement("div");
      info.className = "mood-track-info";

      const tRow = document.createElement("div");
      tRow.className = "mood-track-title-row";
      const tSpan = document.createElement("span");
      tSpan.className = "mood-track-title";
      tSpan.textContent = tr.title || "未知曲目";
      tRow.appendChild(tSpan);

      const srcBadge = document.createElement("span");
      srcBadge.className = "badge-tag";
      srcBadge.textContent = moodOriginLabel(tr);
      tRow.appendChild(srcBadge);

      if (tr.audioBadge) {
        const qBadge = document.createElement("span");
        qBadge.className = "badge-tag";
        qBadge.textContent = tr.audioBadge;
        tRow.appendChild(qBadge);
      }
      info.appendChild(tRow);

      const sub = document.createElement("div");
      sub.className = "mood-track-sub";
      sub.textContent = [tr.artist || "未知艺人", tr.album].filter(Boolean).join(" · ");
      info.appendChild(sub);

      if (tr.aiReason) {
        const rsn = document.createElement("div");
        rsn.className = "mood-track-reason";
        rsn.textContent = tr.aiReason;
        rsn.title = tr.aiReason;
        info.appendChild(rsn);
      }
      li.appendChild(info);

      const dur = document.createElement("span");
      dur.className = "mood-track-dur";
      dur.textContent = tr.duration > 0 && typeof formatTime === "function" ? formatTime(tr.duration) : "";
      li.appendChild(dur);

      const btnRm = document.createElement("button");
      btnRm.type = "button";
      btnRm.className = "icon-btn";
      btnRm.title = "从本次歌单中移除";
      btnRm.innerHTML = `<svg class="icon" style="width:14px;height:14px;"><use href="#i-close"/></svg>`;
      btnRm.addEventListener("click", e => {
        e.stopPropagation();
        cur.tracks.splice(idx, 1);
        renderMoodPlaylistResult();
      });
      li.appendChild(btnRm);

      li.addEventListener("click", () => {
        if (typeof playTracks === "function") {
          playTracks(cur.tracks, false, idx);
          $("moodRadioModal")?.classList.remove("active");
          toast(`开始播放「${cur.playlistName}」：${tr.title}`, "i-play");
        }
      });
      frag.appendChild(li);
    });
    listEl.appendChild(frag);
  }

  async function generateMoodPlaylistFromInput(opts = {}) {
    if (moodStudioState.generating) return;
    const inp = $("moodPromptInput");
    const prompt = (opts.prompt != null ? String(opts.prompt) : (inp?.value || "")).trim();
    if (!prompt) {
      toast("请先输入你想听的心情或场景描述");
      inp?.focus();
      return;
    }
    if (inp && opts.prompt != null) inp.value = prompt;

    const count = Number($("moodCountSelect")?.value || 18);
    const scope = $("moodScopeSelect")?.value || "hybrid";
    const excludeIds = Array.isArray(opts.excludeIds) ? opts.excludeIds : [];

    moodStudioState.generating = true;
    const genBtn = $("btnGenerateMoodPlaylist");
    const regenBtn = $("btnMoodRegenerate");
    const statusEl = $("moodGenerateStatus");
    if (genBtn) {
      genBtn.disabled = true;
      genBtn.textContent = "生成中…";
    }
    if (regenBtn) regenBtn.disabled = true;
    if (statusEl) statusEl.textContent = "正在结合你的曲库与场景氛围挑选曲目…";

    try {
      const res = await call("library", {
        action: "mood-playlist",
        prompt,
        count,
        scope,
        excludeIds,
      });
      const tracks = Array.isArray(res?.tracks) ? res.tracks : [];
      if (!tracks.length) {
        throw new Error("未找到匹配的曲目，请尝试更换描述");
      }
      moodStudioState.current = {
        playlistName: res.playlistName || `${prompt.slice(0, 14)} · 专属歌单`,
        atmosphere: res.atmosphere || "",
        prompt,
        scope: res.scope || scope,
        aiPowered: Boolean(res.aiPowered),
        tracks,
      };
      saveMoodPlaylistHistory(moodStudioState.current);
      renderMoodPlaylistResult();
      if (statusEl) {
        statusEl.textContent = `已生成 ${tracks.length} 首（${res.aiPowered ? "AI 定制编排" : "智能语义匹配"}）`;
      }
      toast(`✨ 已生成歌单「${moodStudioState.current.playlistName}」（${tracks.length} 首）`, "i-sparkles");
    } catch (err) {
      if (statusEl) statusEl.textContent = err.message || "生成失败";
      toast(`生成歌单失败：${err.message}`, "i-trash");
    } finally {
      moodStudioState.generating = false;
      if (genBtn) {
        genBtn.disabled = false;
        genBtn.innerHTML = `<svg class="icon"><use href="#i-sparkles"/></svg> 生成歌单`;
      }
      if (regenBtn) regenBtn.disabled = false;
    }
  }

  function openMoodPlaylistStudio(prefillPrompt = "") {
    if (typeof renderAiMoodRadioChips === "function") renderAiMoodRadioChips("aiMoodRadioChipsLib");
    renderMoodPlaylistHistory();
    renderMoodPlaylistResult();
    $("moodRadioModal")?.classList.add("active");
    setTimeout(() => {
      const inp = $("moodPromptInput");
      if (!inp) return;
      if (prefillPrompt) {
        inp.value = prefillPrompt;
        generateMoodPlaylistFromInput({ prompt: prefillPrompt });
      } else {
        inp.focus();
      }
    }, 50);
  }

  // Wire all Mood & Scene Playlist Studio events
  $("moodPlaylistForm")?.addEventListener("submit", e => {
    e.preventDefault();
    generateMoodPlaylistFromInput();
  });

  document.querySelectorAll("#moodSceneQuickChips [data-mood-prompt]").forEach(btn => {
    btn.addEventListener("click", () => {
      const p = btn.dataset.moodPrompt || "";
      if (!p) return;
      generateMoodPlaylistFromInput({ prompt: p });
    });
  });

  $("moodResultNameInput")?.addEventListener("input", e => {
    if (moodStudioState.current) {
      moodStudioState.current.playlistName = e.target.value.trim() || "专属场景歌单";
    }
  });

  $("btnMoodPlayNow")?.addEventListener("click", async () => {
    const cur = moodStudioState.current;
    if (!cur || !cur.tracks?.length) return;
    await playTracks(cur.tracks, false, 0, "", "auto");
    $("moodRadioModal")?.classList.remove("active");
    toast(`开始播放「${cur.playlistName}」（${cur.tracks.length} 首）`, "i-play");
  });

  $("btnMoodShuffleNow")?.addEventListener("click", async () => {
    const cur = moodStudioState.current;
    if (!cur || !cur.tracks?.length) return;
    await playTracks(cur.tracks, true, 0, "", "auto");
    $("moodRadioModal")?.classList.remove("active");
    toast(`随机播放「${cur.playlistName}」（${cur.tracks.length} 首）`, "i-shuffle");
  });

  $("btnMoodQueueAll")?.addEventListener("click", async () => {
    const cur = moodStudioState.current;
    if (!cur || !cur.tracks?.length) return;
    try {
      const items = cur.tracks.map(t => ({
        id: t.id,
        kind: t.kind,
        source: t.source,
        title: t.title,
        artist: t.artist,
        album: t.album,
        cover: t.cover,
        duration: t.duration,
      }));
      const r = await call("add", { tracks: items, next: false });
      if (r && r.queue) renderPlayback(r);
      toast(`已将「${cur.playlistName}」${items.length} 首加入播放队列`, "i-queue");
    } catch (err) {
      toast(`加入队列失败：${err.message}`, "i-trash");
    }
  });

  $("btnMoodSavePlaylist")?.addEventListener("click", async () => {
    const cur = moodStudioState.current;
    if (!cur || !cur.tracks?.length) return;
    const name = ($("moodResultNameInput")?.value || cur.playlistName || "心境歌单").trim().slice(0, 64);
    cur.playlistName = name;
    saveMoodPlaylistHistory(cur);

    try {
      const items = typeof cloudPlaylistItems === "function"
        ? cloudPlaylistItems(cur.tracks)
        : cur.tracks.map(t => ({ id: Number(t.id) })).filter(x => Number.isFinite(x.id) && x.id !== 0);
      const localN = items.filter(it => it.id < 0).length;
      const onlineN = items.length - localN;
      if (cloudPlaylistScope()) {
        await writeCloudPlaylist("playlist-add", name, items, { description: cur.atmosphere || cur.prompt || "" });
      } else {
        await call("library", { action: "playlist-add", playlist: name, items, description: cur.atmosphere || cur.prompt || "" });
      }
      toast(`已保存混合歌单「${name}」（本地 ${localN} 首${onlineN ? ` + 在线 ${onlineN} 首` : ""}）`, "i-heart");
    } catch (err) {
      toast(`保存歌单失败：${err.message}`, "i-trash");
    }
  });

  $("btnMoodArchiveOnline")?.addEventListener("click", async () => {
    const cur = moodStudioState.current;
    if (!cur || !cur.tracks?.length) return;
    const btn = $("btnMoodArchiveOnline");
    if (btn) btn.disabled = true;
    try {
      await batchArchiveOnlineTracks(cur.tracks, cur.playlistName || "心境歌单");
    } finally {
      if (btn) btn.disabled = false;
    }
  });

  $("btnMoodRegenerate")?.addEventListener("click", () => {
    const cur = moodStudioState.current;
    const excludeIds = (cur?.tracks || []).map(t => Number(t.id)).filter(Number.isFinite);
    generateMoodPlaylistFromInput({ prompt: cur?.prompt || $("moodPromptInput")?.value || "", excludeIds });
  });

  $("btnClearMoodHistory")?.addEventListener("click", () => {
    try { localStorage.removeItem(MOOD_PLAYLIST_HISTORY_KEY); } catch {}
    renderMoodPlaylistHistory();
    toast("已清空历史场景歌单记录");
  });

  // Auto-focus & render history whenever modal opens via sidebar or mobile header button
  for (const triggerId of ["btnOpenMoodModal", "btnMobileMood"]) {
    $(triggerId)?.addEventListener("click", () => {
      renderMoodPlaylistHistory();
      renderMoodPlaylistResult();
      setTimeout(() => $("moodPromptInput")?.focus(), 80);
    });
  }

  document.addEventListener("keydown", e => {
    if (e.key === "Escape" && $("moodRadioModal")?.classList.contains("active")) {
      $("moodRadioModal").classList.remove("active");
    }
  });
