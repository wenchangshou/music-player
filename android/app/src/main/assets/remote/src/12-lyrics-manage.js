  // --- Lyrics: fill in .lrc files for local songs, or pick one by hand ---
  let lyricsMissingOnly = false;
  let lyricsSong = null;
  let lyricsChoice = null;
  let lyricsTimer = null;
  let lyricsSearchSeq = 0;

  function lyricsTime(seconds) {
    return seconds > 0 ? `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, "0")}` : "";
  }

  function closeLyrics() {
    $("lyricsModal").classList.remove("active");
    lyricsSong = null;
    lyricsChoice = null;
  }

  async function runLyricsCandidatesSearch(track, titleQuery, artistQuery, isAuto = false) {
    const seq = ++lyricsSearchSeq;
    const t = String(titleQuery || "").trim();
    const a = String(artistQuery || "").trim();
    if (!isAuto && !t && !a) {
      $("lyricsModalLead").textContent = "请输入歌名或艺人关键词再搜索。";
      $("lyricsSearchTitle")?.focus();
      return;
    }
    const displayQ = a ? `${t} - ${a}` : t;
    $("lyricsModalLead").textContent = isAuto
      ? `正在使用原文信息在网易云、LRCLIB 和 TIDAL 中搜索歌词…`
      : `正在网易云、LRCLIB 和 TIDAL 中搜索「${displayQ}」…`;
    $("lyricsCandidates").hidden = false;
    $("lyricsCandidates").replaceChildren();
    $("lyricsPreview").hidden = true;
    $("btnLyricsBack").hidden = true;
    $("btnLyricsSave").hidden = true;
    if ($("lyricsSearchForm")) $("lyricsSearchForm").hidden = false;
    try {
      const payload = isAuto
        ? { action: "lyrics-candidates", id: track.id, auto: true }
        : {
            action: "lyrics-candidates",
            id: track.id,
            title: t,
            artist: a,
            query: [t, a].filter(Boolean).join(" ")
          };
      const res = await trackCall(track, "library", payload);
      if (lyricsSong !== track || seq !== lyricsSearchSeq) return;
      if (isAuto) {
        if (res.searchTitle && $("lyricsSearchTitle")) $("lyricsSearchTitle").value = res.searchTitle;
        if (res.searchArtist !== undefined && $("lyricsSearchArtist")) $("lyricsSearchArtist").value = res.searchArtist;
      }
      const effectiveQ = [res.searchTitle || t, res.searchArtist ?? a].filter(Boolean).join(" - ") || displayQ;
      const items = res.candidates || [];
      const length = lyricsTime(track.duration);
      $("lyricsModalLead").textContent = items.length
        ? `按「${effectiveQ}」检索 · 当前曲目${length ? " " + length : ""}。✓ 表示歌名、艺人和时长匹配，也可以修改上方歌名重搜。`
        : `未找到「${effectiveQ}」的歌词，可修改上方歌名（如去掉 Live / 括号）或留空艺人后重新搜索。`;
      if (!items.length) {
        $("lyricsSearchTitle")?.focus();
        return;
      }
      for (const item of items) {
        const li = document.createElement("li");
        li.className = "track-row";
        li.innerHTML = `<div class="track-info"><div class="track-title"></div><div class="track-subtitle"></div></div>`;
        const title = li.querySelector(".track-title");
        if (item.match) {
          const mark = document.createElement("span");
          mark.className = "lyrics-match";
          mark.textContent = "✓ ";
          title.appendChild(mark);
        }
        title.appendChild(document.createTextNode(item.title || ""));
        li.querySelector(".track-subtitle").textContent =
          [item.artist, item.album, lyricsTime(item.duration), item.source].filter(Boolean).join(" · ");
        li.addEventListener("click", () => previewLyrics(item));
        $("lyricsCandidates").appendChild(li);
      }
    } catch (err) {
      if (lyricsSong === track && seq === lyricsSearchSeq) {
        $("lyricsModalLead").textContent = `搜索失败：${err.message}`;
      }
    }
  }

  async function openLyricsPicker(track) {
    lyricsSong = track;
    lyricsChoice = null;
    const initTitle = String(track.title || "").trim();
    const initArtist = String(track.artist || "").trim();
    $("lyricsModalTitle").textContent = `歌词 · ${initTitle || "未知曲目"}`;
    if ($("lyricsSearchTitle")) $("lyricsSearchTitle").value = initTitle;
    if ($("lyricsSearchArtist")) $("lyricsSearchArtist").value = initArtist;
    if ($("lyricsSearchForm")) $("lyricsSearchForm").hidden = false;
    $("lyricsModal").classList.add("active");
    await runLyricsCandidatesSearch(track, initTitle, initArtist, true);
  }

  $("lyricsSearchForm")?.addEventListener("submit", e => {
    e.preventDefault();
    if (!lyricsSong) return;
    const t = $("lyricsSearchTitle") ? $("lyricsSearchTitle").value : "";
    const a = $("lyricsSearchArtist") ? $("lyricsSearchArtist").value : "";
    runLyricsCandidatesSearch(lyricsSong, t, a);
  });

  async function previewLyrics(item) {
    const song = lyricsSong;
    $("lyricsModalLead").textContent = `正在读取「${item.title}」（${item.source}）的歌词…`;
    try {
      const words = await trackCall(song, "library", { action: "lyrics-preview", source: item.source, track: item.id });
      if (lyricsSong !== song) return;
      const synced = String(words.synced || words.subtitles || "").trim();
      const plain = String(words.plain || words.lyrics || "").trim();
      const text = synced || plain;
      if (!text) {
        $("lyricsModalLead").textContent = `「${item.title}」（${item.source}）没有歌词，请换一个或修改歌名重搜。`;
        return;
      }
      lyricsChoice = { item, plain: !synced, text };
      $("lyricsModalLead").textContent = synced
        ? `${item.title} · ${item.artist} · ${item.source} · 带时间轴`
        : `${item.title} · ${item.source} · 只有纯文本歌词（没有时间轴，播放时不会滚动）`;
      $("lyricsPreview").textContent = text;
      $("lyricsPreview").hidden = false;
      $("lyricsCandidates").hidden = true;
      if ($("lyricsSearchForm")) $("lyricsSearchForm").hidden = true;
      $("btnLyricsBack").hidden = false;
      $("btnLyricsSave").hidden = false;
      $("btnLyricsSave").textContent = synced ? "保存" : "仍然保存";
    } catch (err) {
      if (lyricsSong === song) $("lyricsModalLead").textContent = `读取歌词失败：${err.message}`;
    }
  }

  $("btnLyricsClose").addEventListener("click", closeLyrics);
  $("lyricsModal").addEventListener("click", e => { if (e.target === $("lyricsModal")) closeLyrics(); });
  $("btnLyricsBack").addEventListener("click", () => {
    $("lyricsPreview").hidden = true;
    $("lyricsCandidates").hidden = false;
    if ($("lyricsSearchForm")) $("lyricsSearchForm").hidden = false;
    $("btnLyricsBack").hidden = true;
    $("btnLyricsSave").hidden = true;
    $("lyricsModalLead").textContent = "选择另一个版本，或修改上方歌名重新搜索。";
  });
  $("btnLyricsSave").addEventListener("click", async () => {
    if (!lyricsSong || !lyricsChoice) return;
    const song = lyricsSong;
    try {
      await trackCall(song, "library", {
        action: "lyrics-save",
        id: song.id,
        source: lyricsChoice.item.source,
        track: lyricsChoice.item.id,
        plain: lyricsChoice.plain,
        lyrics: lyricsChoice.text
      });
      song.lyrics = "synced";
      if (lastState && Array.isArray(lastState.queue)) {
        for (const qt of lastState.queue) {
          if (qt && qt.id === song.id) qt.lyrics = "synced";
        }
      }
      if (typeof invalidateRemoteCacheGroup === "function") invalidateRemoteCacheGroup("files");
      toast(`已保存歌词：${song.title}`, "i-lyrics");
      closeLyrics();
      const playing = lastState && lastState.queue && lastState.index >= 0 ? lastState.queue[lastState.index] : null;
      if (currentLyricsTrackId === song.id || (playing && playing.id === song.id)) {
        currentLyricsTrackId = null;
        currentLyrics = [];
        guideMode = false;
        fetchAndRenderLyrics(playing && playing.id === song.id ? playing : song, true);
      }
      if (activeView === "library") loadLibrary();
    } catch (err) {
      toast(`保存歌词失败：${err.message}`, "i-trash");
    }
  });

  function showFillStatus(status) {
    const line = $("lyricsFillStatus");
    clearTimeout(lyricsTimer);
    if (status.running) {
      line.hidden = false;
      line.textContent = `正在补全歌词：${status.done} / ${status.total} · 已保存 ${status.saved} · 未找到 ${status.missing}`
        + (status.current ? ` · ${status.current}` : "");
      $("btnLyricsFill").textContent = "停止补全";
      lyricsTimer = setTimeout(pollFill, 1500);
    } else {
      $("btnLyricsFill").innerHTML = `<svg class="icon"><use href="#i-lyrics"/></svg> 补全歌词`;
      if (status.total > 0) {
        line.hidden = false;
        line.textContent = `补全完成：已保存 ${status.saved} 首，未找到 ${status.missing} 首。仍有 ${status.without} 首没有歌词，可点歌曲的歌词按钮手动挑选。`;
      }
    }
  }

  async function pollFill() {
    try {
      const status = await call("library", { action: "lyrics-status" });
      const wasRunning = $("btnLyricsFill").textContent === "停止补全";
      showFillStatus(status);
      if (wasRunning && !status.running && activeView === "library") loadLibrary();
    } catch (_) {
      lyricsTimer = setTimeout(pollFill, 4000);
    }
  }

  $("btnLyricsFill").addEventListener("click", async () => {
    if ($("btnLyricsFill").textContent === "停止补全") {
      showFillStatus(await call("library", { action: "lyrics-stop" }));
      return;
    }
    try {
      const status = await call("library", { action: "lyrics-status" });
      if (!status.without) {
        toast("所有歌曲都已有歌词", "i-lyrics");
        return;
      }
      openConfirmModal(
        "补全缺失歌词",
        `${status.without} 首歌曲没有歌词文件。将在 TIDAL、LRCLIB 和网易云中按歌名、艺人和时长查找，保存为同名 .lrc。\n\n点「确定」将重试此前未找到的歌曲；点「仅找新曲」则跳过此前未找到的歌曲。`,
        async () => {
          try {
            showFillStatus(await call("library", { action: "lyrics-fill", retry: true }));
          } catch (err) {
            toast(err.message, "i-trash");
          }
        }
      );
      const cancelBtn = $("btnCustomModalCancel");
      const actionsRow = cancelBtn?.parentElement;
      if (actionsRow && !actionsRow.querySelector("#btnLyricsFillNewOnly")) {
        const onlyNewBtn = document.createElement("button");
        onlyNewBtn.id = "btnLyricsFillNewOnly";
        onlyNewBtn.type = "button";
        onlyNewBtn.className = "subtle";
        onlyNewBtn.textContent = "仅找新曲";
        onlyNewBtn.addEventListener("click", async () => {
          closeCustomModal();
          try {
            showFillStatus(await call("library", { action: "lyrics-fill", retry: false }));
          } catch (err) {
            toast(err.message, "i-trash");
          }
        });
        actionsRow.insertBefore(onlyNewBtn, cancelBtn);
      }
    } catch (err) {
      toast(err.message, "i-trash");
    }
  });

  $("btnLyricsMissing").addEventListener("click", () => {
    lyricsMissingOnly = !lyricsMissingOnly;
    $("btnLyricsMissing").setAttribute("aria-pressed", String(lyricsMissingOnly));
    if ($("btnLibTools")) {
      $("btnLibTools").style.borderColor = lyricsMissingOnly ? "var(--accent)" : "";
      $("btnLibTools").style.color = lyricsMissingOnly ? "var(--accent)" : "";
    }
    if ($("libToolsMenu")) $("libToolsMenu").hidden = true;
    loadLibrary();
  });

