  // --- Lyrics Parser & Engine ---
  const LYRIC_OFFSET_STORAGE_KEY = "lr_lyrics_offset_v1";
  let lyricUserOffsets = (() => {
    try {
      const raw = localStorage.getItem(LYRIC_OFFSET_STORAGE_KEY);
      const parsed = raw ? JSON.parse(raw) : {};
      return parsed && typeof parsed === "object" && !Array.isArray(parsed) ? parsed : {};
    } catch (_) {
      return {};
    }
  })();
  let currentLyricUserOffsetSec = 0;

  function lyricOffsetKey(track) {
    if (!track) return "";
    if (track.id != null && track.id !== 0 && track.id !== "") return String(track.id);
    return `${track.title || ""}|${track.artist || ""}`;
  }

  function getLyricOffsetSecForTrack(track) {
    const k = lyricOffsetKey(track);
    if (!k) return 0;
    const v = Number(lyricUserOffsets[k]);
    return Number.isFinite(v) ? Math.max(-30, Math.min(30, Math.round(v * 10) / 10)) : 0;
  }

  function setLyricOffsetSecForTrack(track, nextSec) {
    const k = lyricOffsetKey(track);
    const clamped = Math.max(-30, Math.min(30, Math.round((Number(nextSec) || 0) * 10) / 10));
    currentLyricUserOffsetSec = clamped;
    if (k) {
      if (Math.abs(clamped) < 0.05) {
        delete lyricUserOffsets[k];
      } else {
        lyricUserOffsets[k] = clamped;
        const keys = Object.keys(lyricUserOffsets);
        if (keys.length > 200) {
          for (const oldKey of keys.slice(0, keys.length - 200)) delete lyricUserOffsets[oldKey];
        }
      }
      try { localStorage.setItem(LYRIC_OFFSET_STORAGE_KEY, JSON.stringify(lyricUserOffsets)); } catch (_) {}
    }
    updateGuideControls();
    activeLyricIndex = -1;
    const curSec = typeof livePlaybackSeconds === "function"
      ? livePlaybackSeconds()
      : (Number(lastState?.position || 0) / 1000);
    syncLyricsPosition(curSec);
  }

  function getCurrentLyricOffsetSec() {
    return currentLyricUserOffsetSec;
  }

  function getActiveLyricEntry(currentTime, tolerance = 0.25) {
    if (!Array.isArray(currentLyrics) || !currentLyrics.length) return null;
    const offset = currentLyricUserOffsetSec || 0;
    let idx = -1;
    for (let i = 0; i < currentLyrics.length; i++) {
      if (currentLyrics[i].time + offset <= currentTime + tolerance) idx = i;
      else break;
    }
    return idx >= 0 ? { index: idx, ...currentLyrics[idx] } : null;
  }

  function parseLrc(text) {
    if (!text) return [];
    const lines = String(text).split(/\r?\n/);
    // Parse standard LRC [offset:ms] header (+ms shifts lyrics earlier, -ms delays lyrics)
    let offsetMs = 0;
    const offsetRegex = /\[offset\s*:\s*([+-]?\d+(?:\.\d+)?)\s*\]/i;
    for (const raw of lines) {
      const m = raw.match(offsetRegex);
      if (m) {
        const parsed = parseFloat(m[1]);
        if (Number.isFinite(parsed)) offsetMs = Math.max(-60000, Math.min(60000, parsed));
      }
    }
    const offsetSec = offsetMs / 1000;
    const result = [];
    const timeRegex = /\[(\d{1,4}):(\d{2})(?:[.:](\d{1,3}))?\]/g;
    for (const raw of lines) {
      let match;
      const times = [];
      let lastIndex = 0;
      timeRegex.lastIndex = 0;
      while ((match = timeRegex.exec(raw)) !== null) {
        const min = parseInt(match[1], 10);
        const sec = parseInt(match[2], 10);
        const ms = match[3] ? parseFloat("0." + match[3]) : 0;
        times.push(Math.max(0, min * 60 + sec + ms - offsetSec));
        lastIndex = timeRegex.lastIndex;
      }
      const content = raw.slice(lastIndex).trim();
      if (content && times.length > 0) {
        for (const t of times) result.push({ time: t, text: content });
      }
    }
    result.sort((a, b) => a.time - b.time);
    const folded = [];
    for (const line of result) {
      const prev = folded[folded.length - 1];
      if (prev && Math.abs(prev.time - line.time) < 0.001 && !prev.translation && prev.text !== line.text) {
        prev.translation = line.text;
      } else folded.push(line);
    }
    return folded;
  }

  function buildLyricsFragment(lyrics) {
    const frag = document.createDocumentFragment();
    lyrics.forEach((item, idx) => {
      const div = document.createElement("div");
      div.className = "lyric-line";
      div.dataset.index = idx;
      const orig = document.createElement("span");
      orig.className = "lyric-orig";
      orig.textContent = item.text;
      div.appendChild(orig);
      if (item.translation) {
        const translation = document.createElement("span");
        translation.className = "lyric-tr";
        translation.textContent = item.translation;
        div.appendChild(translation);
      }
      div.addEventListener("click", () => {
        const ms = Math.max(0, Math.round((item.time + (currentLyricUserOffsetSec || 0)) * 1000));
        runPlaybackControl("seek", { ms });
      });
      frag.appendChild(div);
    });
    return frag;
  }

  let guideMode = false;
  let lyricsRequest = 0;
  let guideBusy = false;
  let guideAvailable = false;
  let aiTranslateBusy = false;
  let currentRawLyricsText = "";
  let currentLyricsHasTr = false;
  let currentLyricsTrSource = "";
  let showLyricTranslation = true;
  try {
    const savedTr = localStorage.getItem("lr_show_lyric_tr");
    if (savedTr === "0") showLyricTranslation = false;
  } catch (_) {}

  function applyLyricTranslationVisibility() {
    document.body.classList.toggle("hide-lyric-tr", !showLyricTranslation);
    document.querySelectorAll("[data-lyrics-tr-toggle]").forEach(btn => {
      btn.textContent = showLyricTranslation ? "译文: 开" : "译文: 关";
      btn.setAttribute("aria-pressed", String(showLyricTranslation));
      btn.style.opacity = showLyricTranslation ? "1" : "0.62";
    });
  }
  applyLyricTranslationVisibility();

  function updateGuideControls() {
    document.querySelectorAll("[data-guide-toggle]").forEach(button => {
      button.textContent = guideMode ? "返回歌词" : "聆听指南";
      button.setAttribute("aria-pressed", String(guideMode));
    });
    document.querySelectorAll("[data-guide-generate]").forEach(button => {
      button.hidden = !guideMode || !guideAvailable;
      button.disabled = guideBusy;
      button.textContent = guideBusy ? "正在生成…" : currentLyrics.length ? "重新生成" : "生成指南";
    });
    const hasLyrics = !guideMode && currentLyrics.length > 0;
    const canReplace = !guideMode && !!lyricsTrack && (lyricsTrack.kind === "local" || Number(lyricsTrack.id) < 0);
    document.querySelectorAll("[data-lyrics-tr-toggle]").forEach(button => {
      button.hidden = !hasLyrics || !currentLyricsHasTr;
    });
    document.querySelectorAll("[data-lyrics-ai-translate]").forEach(button => {
      button.hidden = !hasLyrics;
      button.disabled = aiTranslateBusy;
      button.textContent = aiTranslateBusy
        ? "AI 翻译中…"
        : currentLyricsTrSource === "ai"
          ? "✨ 重译"
          : "✨ AI 翻译";
    });
    document.querySelectorAll("[data-lyrics-replace]").forEach(button => {
      button.hidden = !canReplace;
      button.textContent = currentLyrics.length ? "更换歌词" : "匹配歌词";
    });
    const offVal = currentLyricUserOffsetSec || 0;
    const offLabel = Math.abs(offVal) < 0.05 ? "同步" : `${offVal > 0 ? "+" : ""}${offVal.toFixed(1)}s`;
    document.querySelectorAll("[data-lyrics-offset-group]").forEach(group => {
      group.hidden = !hasLyrics;
    });
    document.querySelectorAll("[data-lyrics-offset-reset]").forEach(btn => {
      btn.textContent = offLabel;
      btn.classList.toggle("active", Math.abs(offVal) >= 0.05);
      btn.title = Math.abs(offVal) >= 0.05 ? `当前偏移 ${offLabel}（点击重置为 0）` : "歌词同步偏移（0.0s）";
    });
    applyLyricTranslationVisibility();
  }

  function renderCurrentLyricsToAllPanes() {
    const emptyHidden = currentLyrics.length > 0;
    $("fsLyricsEmpty").hidden = emptyHidden;
    $("stageLyricsEmpty").hidden = emptyHidden;
    if ($("sideLyricsEmpty")) $("sideLyricsEmpty").hidden = emptyHidden;
    $("fsLyricsList").replaceChildren();
    $("stageLyricsList").replaceChildren();
    if ($("sideLyricsList")) $("sideLyricsList").replaceChildren();
    if (!currentLyrics.length) return;
    $("fsLyricsList").appendChild(buildLyricsFragment(currentLyrics));
    $("stageLyricsList").appendChild(buildLyricsFragment(currentLyrics));
    if ($("sideLyricsList")) $("sideLyricsList").appendChild(buildLyricsFragment(currentLyrics));
    activeLyricIndex = -1;
    if (lastState) {
      syncLyricsPosition((lastState.position || 0) / 1000);
    }
  }

  document.querySelectorAll("[data-lyrics-tr-toggle]").forEach(button => {
    button.addEventListener("click", () => {
      showLyricTranslation = !showLyricTranslation;
      try { localStorage.setItem("lr_show_lyric_tr", showLyricTranslation ? "1" : "0"); } catch (_) {}
      applyLyricTranslationVisibility();
      toast(showLyricTranslation ? "已开启双语译文显示" : "已隐藏歌词译文（仅显示原文）", "i-lyrics");
    });
  });

  document.querySelectorAll("[data-lyrics-replace]").forEach(button => {
    button.addEventListener("click", () => {
      if (lyricsTrack) openLyricsPicker(lyricsTrack);
    });
  });

  document.querySelectorAll("[data-lyrics-offset-minus]").forEach(button => {
    button.addEventListener("click", () => {
      if (!lyricsTrack) return;
      const next = (currentLyricUserOffsetSec || 0) - 0.5;
      setLyricOffsetSecForTrack(lyricsTrack, next);
      toast(`歌词提前：${next > 0 ? "+" : ""}${next.toFixed(1)}s`, "i-lyrics");
    });
  });
  document.querySelectorAll("[data-lyrics-offset-plus]").forEach(button => {
    button.addEventListener("click", () => {
      if (!lyricsTrack) return;
      const next = (currentLyricUserOffsetSec || 0) + 0.5;
      setLyricOffsetSecForTrack(lyricsTrack, next);
      toast(`歌词延后：${next > 0 ? "+" : ""}${next.toFixed(1)}s`, "i-lyrics");
    });
  });
  document.querySelectorAll("[data-lyrics-offset-reset]").forEach(button => {
    button.addEventListener("click", () => {
      if (!lyricsTrack) return;
      setLyricOffsetSecForTrack(lyricsTrack, 0);
      toast("歌词时间偏移已重置", "i-lyrics");
    });
  });

  document.querySelectorAll("[data-lyrics-ai-translate]").forEach(button => {
    button.addEventListener("click", async () => {
      if (guideMode || aiTranslateBusy || !lyricsTrack || !currentRawLyricsText) return;
      const track = lyricsTrack;
      const revision = lyricsRequest;
      const force = currentLyricsTrSource === "ai";
      aiTranslateBusy = true;
      updateGuideControls();
      toast(force ? "正在使用 AI 重新翻译歌词…" : "正在使用 AI 逐行翻译歌词，请稍候…", "i-sparkles");
      try {
        // Players have no translation of their own; the server translates (and caches) any lyrics.
        const res = await (central ? callCloud : call)("library", {
          action: "lyrics-translate",
          id: track.id,
          lyrics: currentRawLyricsText,
          force,
        });
        if (revision !== lyricsRequest) return;
        const merged = res.subtitles || res.lyrics || "";
        if (!merged) throw new Error("未返回译文");
        currentRawLyricsText = merged;
        currentLyrics = parseLrc(merged);
        currentLyricsHasTr = currentLyrics.some(l => Boolean(l.translation));
        currentLyricsTrSource = res.translationSource || "ai";
        if (!showLyricTranslation) {
          showLyricTranslation = true;
          try { localStorage.setItem("lr_show_lyric_tr", "1"); } catch (_) {}
        }
        renderCurrentLyricsToAllPanes();
        toast(
          res.cached
            ? "已加载缓存的 AI 双语译文"
            : `AI 歌词翻译完成（共 ${res.translatedCount || currentLyrics.filter(l => l.translation).length} 行，已云端缓存）`,
          "i-sparkles"
        );
      } catch (err) {
        if (revision === lyricsRequest) toast(`AI 翻译失败：${err.message}`, "i-trash");
      } finally {
        if (revision === lyricsRequest) {
          aiTranslateBusy = false;
          updateGuideControls();
        }
      }
    });
  });

  function renderGuideMessage(message) {
    for (const prefix of ["fs", "stage", "side"]) {
      $(`${prefix}LyricsEmpty`).textContent = message;
      $(`${prefix}LyricsEmpty`).hidden = false;
    }
  }

  document.querySelectorAll("[data-guide-toggle]").forEach(button => {
    button.addEventListener("click", () => {
      guideMode = !guideMode;
      guideAvailable = false;
      guideBusy = false;
      currentLyricsTrackId = null;
      updateGuideControls();
      const track = lastState?.queue?.[lastState.index];
      if (track) fetchAndRenderLyrics(track);
    });
  });

  document.querySelectorAll("[data-guide-generate]").forEach(button => {
    button.addEventListener("click", async () => {
      if (!guideMode || !guideAvailable || guideBusy || !lyricsTrack) return;
      const track = lyricsTrack;
      const revision = lyricsRequest;
      guideBusy = true;
      updateGuideControls();
      try {
        const reply = await trackCall(track, "library", { action: "listening-guide", id: track.id, generate: true });
        if (!reply.job) throw new Error("播放器未返回生成任务");
        const deadline = Date.now() + 120000;
        while (revision === lyricsRequest && Date.now() < deadline) {
          await new Promise(resolve => setTimeout(resolve, 1500));
          if (revision !== lyricsRequest) return;
          const result = await trackCall(track, "library", { action: "listening-guide", id: track.id, job: reply.job });
          if (result.pending) continue;
          if (revision !== lyricsRequest) return;
          if (!result.lyrics) throw new Error("未返回聆听指南");
          currentLyricsTrackId = null;
          await fetchAndRenderLyrics(track);
          return;
        }
        if (revision === lyricsRequest) throw new Error("等待生成超时");
      } catch (error) {
        if (revision === lyricsRequest) toast(`聆听指南生成失败：${error.message}`, "i-trash");
      } finally {
        if (revision === lyricsRequest) { guideBusy = false; updateGuideControls(); }
      }
    });
  });

  async function fetchAndRenderLyrics(track, forceFetch = false) {
    if (!track) {
      if (currentLyricsTrackId !== null || currentLyrics.length) {
        currentLyricsTrackId = null;
        lyricsTrack = null;
        currentLyrics = [];
        currentLyricUserOffsetSec = 0;
        currentRawLyricsText = "";
        currentLyricsHasTr = false;
        currentLyricsTrSource = "";
        activeLyricIndex = -1;
        updateGuideControls();
        $("fsLyricsList").replaceChildren();
        $("stageLyricsList").replaceChildren();
        if ($("sideLyricsList")) $("sideLyricsList").replaceChildren();
        renderGuideMessage("暂无播放曲目");
        $("btnFsLyricsDownload").hidden = true;
        $("btnStageLyricsDownload").hidden = true;
        if ($("btnSideLyricsDownload")) $("btnSideLyricsDownload").hidden = true;
      }
      return;
    }
    if (!forceFetch && currentLyricsTrackId === track.id) {
      if (currentLyrics.length && !$("stageLyricsList").hasChildNodes()) {
        $("stageLyricsList").appendChild(buildLyricsFragment(currentLyrics));
        $("stageLyricsEmpty").hidden = true;
      }
      if (currentLyrics.length && $("sideLyricsList") && !$("sideLyricsList").hasChildNodes()) {
        $("sideLyricsList").appendChild(buildLyricsFragment(currentLyrics));
        $("sideLyricsEmpty").hidden = true;
      }
      if (currentLyrics.length && !$("fsLyricsList").hasChildNodes()) {
        $("fsLyricsList").appendChild(buildLyricsFragment(currentLyrics));
        $("fsLyricsEmpty").hidden = true;
      }
      return;
    }
    currentLyricsTrackId = track.id;
    lyricsTrack = track;
    currentLyricUserOffsetSec = getLyricOffsetSecForTrack(track);
    activeLyricIndex = -1;

    const revision = ++lyricsRequest;
    currentLyrics = [];
    currentRawLyricsText = "";
    currentLyricsHasTr = false;
    currentLyricsTrSource = "";
    aiTranslateBusy = false;
    guideAvailable = false;
    guideBusy = false;
    updateGuideControls();
    const loadingText = guideMode ? "正在读取已保存的聆听指南…" : "正在读取动态歌词…";
    $("btnFsLyricsDownload").hidden = true;
    $("btnStageLyricsDownload").hidden = true;
    if ($("btnSideLyricsDownload")) $("btnSideLyricsDownload").hidden = true;
    $("fsLyricsEmpty").textContent = loadingText;
    $("stageLyricsEmpty").textContent = loadingText;
    if ($("sideLyricsEmpty")) $("sideLyricsEmpty").textContent = loadingText;
    $("fsLyricsEmpty").hidden = false;
    $("stageLyricsEmpty").hidden = false;
    if ($("sideLyricsEmpty")) $("sideLyricsEmpty").hidden = false;
    $("fsLyricsList").replaceChildren();
    $("stageLyricsList").replaceChildren();
    if ($("sideLyricsList")) $("sideLyricsList").replaceChildren();

    // Local tracks already report lyrics status ("none" / "missing" / "saved") in /api/state:
    // skip the round-trip when there is definitely no local lyrics file yet (unless forceFetch after save).
    if (!forceFetch && !guideMode && track.kind === "local" && (track.lyrics === "none" || track.lyrics === "missing")) {
      const noFileText = "这首歌还没有歌词文件";
      $("fsLyricsEmpty").textContent = noFileText;
      $("stageLyricsEmpty").textContent = noFileText;
      if ($("sideLyricsEmpty")) $("sideLyricsEmpty").textContent = noFileText;
      $("fsLyricsEmpty").hidden = false;
      $("stageLyricsEmpty").hidden = false;
      if ($("sideLyricsEmpty")) $("sideLyricsEmpty").hidden = false;
      $("btnFsLyricsDownload").hidden = false;
      $("btnStageLyricsDownload").hidden = false;
      if ($("btnSideLyricsDownload")) $("btnSideLyricsDownload").hidden = false;
      return;
    }

    try {
      // A cloud library song playing on a device: its lyrics are on this server already.
      const res = await trackCall(track, "library", { action: guideMode ? "listening-guide" : "lyrics", id: track.id });
      if (revision !== lyricsRequest) return;
      guideAvailable = guideMode && res.canGenerate === true;
      const lrcText = res.subtitles || res.lyrics || "";
      if (lrcText && !guideMode) track.lyrics = "synced";
      currentRawLyricsText = lrcText;
      currentLyrics = parseLrc(lrcText);
      currentLyricsHasTr = !guideMode && (Boolean(res.hasTranslation) || currentLyrics.some(l => Boolean(l.translation)));
      currentLyricsTrSource = !guideMode ? (res.translationSource || (currentLyricsHasTr ? "lrc" : "")) : "";
      updateGuideControls();
      if (!currentLyrics.length) {
        if (guideMode) { renderGuideMessage(lrcText || "这首歌暂无已保存的聆听指南"); return; }
        const emptyText = lrcText ? lrcText : "暂无动态歌词，轻触屏幕欣赏音乐";
        $("fsLyricsEmpty").textContent = emptyText;
        $("stageLyricsEmpty").textContent = emptyText;
        if ($("sideLyricsEmpty")) $("sideLyricsEmpty").textContent = emptyText;
        $("fsLyricsEmpty").hidden = false;
        $("stageLyricsEmpty").hidden = false;
        if ($("sideLyricsEmpty")) $("sideLyricsEmpty").hidden = false;
        const canDownload = track.kind === "local";
        $("btnFsLyricsDownload").hidden = !canDownload;
        $("btnStageLyricsDownload").hidden = !canDownload;
        if ($("btnSideLyricsDownload")) $("btnSideLyricsDownload").hidden = !canDownload;
        return;
      }
      $("fsLyricsEmpty").hidden = true;
      $("stageLyricsEmpty").hidden = true;
      if ($("sideLyricsEmpty")) $("sideLyricsEmpty").hidden = true;
      $("fsLyricsList").appendChild(buildLyricsFragment(currentLyrics));
      $("stageLyricsList").appendChild(buildLyricsFragment(currentLyrics));
      if ($("sideLyricsList")) $("sideLyricsList").appendChild(buildLyricsFragment(currentLyrics));

      if (lastState) {
        let pos = (lastState.position || 0) / 1000;
        syncLyricsPosition(pos);
      }
    } catch (error) {
      if (revision !== lyricsRequest) return;
      if (guideMode) { renderGuideMessage(`未能读取聆听指南：${error.message}`); return; }
      // Keep currentLyricsTrackId set to track.id so the 1.8s state poll does not loop forever
      // re-fetching lyrics for a song that has none.
      const errText = track.kind === "local" ? "这首歌还没有歌词文件" : "未能获取歌词";
      $("fsLyricsEmpty").textContent = errText;
      $("stageLyricsEmpty").textContent = errText;
      if ($("sideLyricsEmpty")) $("sideLyricsEmpty").textContent = errText;
      $("fsLyricsEmpty").hidden = false;
      $("stageLyricsEmpty").hidden = false;
      if ($("sideLyricsEmpty")) $("sideLyricsEmpty").hidden = false;
      const canDownload = track.kind === "local";
      $("btnFsLyricsDownload").hidden = !canDownload;
      $("btnStageLyricsDownload").hidden = !canDownload;
      if ($("btnSideLyricsDownload")) $("btnSideLyricsDownload").hidden = !canDownload;
    }
  }

  let lyricsTrack = null;
  $("btnFsLyricsDownload").addEventListener("click", () => {
    if (lyricsTrack) openLyricsPicker(lyricsTrack);
  });

  function isStageLyricsVisible() {
    return activeView === "player" && (isLyricsViewStage || window.innerWidth >= 960);
  }

  function syncLyricsPosition(currentTime) {
    if (!currentLyrics.length) return;
    const isSideVisible = document.body.classList.contains("right-drawer-open") && $("sideLyricsContent") && !$("sideLyricsContent").hidden;
    const stageVisible = isStageLyricsVisible();
    if (!stageVisible && !isLyricsViewFs && !isSideVisible) return;
    const offset = currentLyricUserOffsetSec || 0;
    let newIndex = -1;
    for (let i = 0; i < currentLyrics.length; i++) {
      if (currentLyrics[i].time + offset <= currentTime + 0.25) newIndex = i;
      else break;
    }
    // Asymmetric hysteresis: prevent jittering back to previous line due to small network jitter or polling latency.
    // Only allow stepping backward if currentTime rewound significantly (> 0.45s before active line's start).
    if (activeLyricIndex >= 0 && newIndex < activeLyricIndex) {
      const activeLineTime = (currentLyrics[activeLyricIndex]?.time ?? 0) + offset;
      if (currentTime + 0.25 >= activeLineTime - 0.45) {
        return;
      }
    }
    if (newIndex === activeLyricIndex) return;
    activeLyricIndex = newIndex;

    function highlightContainer(container, scroller) {
      if (!container || !scroller || !scroller.getClientRects().length) return;
      const lines = container.children;
      for (let i = 0; i < lines.length; i++) {
        const isActive = i === activeLyricIndex;
        lines[i].classList.toggle("active", isActive);
        if (isActive) {
          const line = lines[i].getBoundingClientRect();
          const pane = scroller.getBoundingClientRect();
          scroller.scrollTo({
            top: scroller.scrollTop + line.top - pane.top - (scroller.clientHeight - line.height) / 2,
            behavior: window.matchMedia("(prefers-reduced-motion: reduce)").matches ? "auto" : "smooth"
          });
        }
      }
    }

    if (stageVisible) highlightContainer($("stageLyricsList"), $("stageLyricsWrap"));
    if (isSideVisible) highlightContainer($("sideLyricsList"), $("sideLyricsContent"));
    if (isLyricsViewFs) highlightContainer($("fsLyricsList"), $("fsLyricsScroll"));
  }

