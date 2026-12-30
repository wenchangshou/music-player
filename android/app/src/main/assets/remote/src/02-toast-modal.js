  // --- Floating Toasts ---
  function toast(message, icon = "i-music") {
    const container = $("toastContainer");
    if (!container) return;
    const safeIcon = String(icon || "i-music").replace(/[^a-zA-Z0-9_-]/g, "") || "i-music";
    const t = document.createElement("div");
    t.className = "toast";
    t.innerHTML = `<svg class="icon" style="width:18px;height:18px;"><use href="#${safeIcon}"/></svg><span></span>`;
    // 消息里常带曲名、专辑名和 AI 生成的文字，只作为纯文本插入。
    t.querySelector("span").textContent = message;
    container.appendChild(t);
    setTimeout(() => {
      t.style.opacity = "0";
      t.style.transform = "translateY(-10px) scale(0.95)";
      t.style.transition = "all 0.25s ease";
      setTimeout(() => t.remove(), 250);
    }, 2400);
  }

  // --- Custom Modal Dialogs ---
  let modalCallback = null;
  function openCustomModal(title, lead, initialValue, onConfirm) {
    $("customModalTitle").textContent = title;
    $("customModalLead").textContent = lead;
    $("customModalInput").style.display = "";
    $("customModalInput").value = initialValue || "";
    $("customModalOverlay").classList.add("active");
    $("customModalInput").focus();
    modalCallback = onConfirm;
  }
  function openConfirmModal(title, lead, onConfirm) {
    $("customModalTitle").textContent = title;
    $("customModalLead").textContent = lead;
    $("customModalInput").style.display = "none";
    $("customModalOverlay").classList.add("active");
    modalCallback = () => {
      $("customModalInput").style.display = "";
      if (onConfirm) onConfirm();
    };
  }
  function closeCustomModal() {
    $("cloudPlaylistPicker")?.remove();
    $("dlEditionPicker")?.remove();
    $("dlPreviewSkip")?.remove();
    $("dlTargetPicker")?.remove();
    $("peqAutoeqTextarea")?.remove();
    $("btnLyricsFillNewOnly")?.remove();
    $("btnHandoffPushAlt")?.remove();
    $("btnCustomModalConfirm").disabled = false;
    $("cloudPlaylistCoverInput")?.remove();
    $("customModalOverlay").classList.remove("active");
    $("customModalInput").style.display = "";
    $("customModalInput").placeholder = "";
    modalCallback = null;
  }
  $("btnCustomModalCancel").addEventListener("click", closeCustomModal);
  $("btnCustomModalConfirm").addEventListener("click", () => {
    const val = $("customModalInput").value.trim();
    if (modalCallback) modalCallback(val);
    closeCustomModal();
  });
  $("customModalInput").addEventListener("keydown", e => {
    if (e.key === "Enter" && !e.isComposing && $("customModalOverlay").classList.contains("active")) {
      e.preventDefault();
      $("btnCustomModalConfirm").click();
    }
  });
  $("customModalOverlay").addEventListener("click", e => {
    if (e.target === $("customModalOverlay")) closeCustomModal();
  });
  document.addEventListener("keydown", e => {
    if (e.key === "Escape" && $("customModalOverlay")?.classList.contains("active")) {
      e.preventDefault();
      closeCustomModal();
    }
  });

  // --- Library Delete Confirmation Modal (with optional file deletion) ---
  let deleteConfirmHandler = null;
  let deleteConfirmBusy = false;

  function syncDeleteFilesOptionUi(isCueSingle) {
    const cb = $("deleteFilesCheckbox");
    const label = $("deleteFilesOptionLabel");
    const hint = $("deleteFilesOptionHint");
    const okBtn = $("btnDeleteConfirmOk");
    if (!cb || !label || !hint || !okBtn) return;
    if (isCueSingle) {
      cb.checked = false;
      cb.disabled = true;
      label.classList.remove("danger-active");
      label.classList.add("disabled-opt");
      hint.textContent = "该曲目属于整轨 CUE 分轨，删除单曲不会删除共享的整轨源文件；如需删除源文件请删除整张专辑。";
      okBtn.textContent = "仅从曲库移除";
      okBtn.className = "primary";
      return;
    }
    cb.disabled = false;
    label.classList.remove("disabled-opt");
    if (cb.checked) {
      label.classList.add("danger-active");
      hint.textContent = "将永久删除对应的音频源文件（以及无其他曲目引用的 .cue / .lrc 文件），操作不可撤销！";
      okBtn.textContent = "确认删除（含源文件）";
      okBtn.className = "danger-solid";
    } else {
      label.classList.remove("danger-active");
      hint.textContent = "不勾选时仅从曲库索引移除，保留原始音频文件（重新扫描可恢复）。";
      okBtn.textContent = "仅从曲库移除";
      okBtn.className = "primary";
    }
  }

  function closeDeleteConfirmModal() {
    if (deleteConfirmBusy) return;
    const modal = $("deleteConfirmModal");
    if (modal) modal.classList.remove("active");
    deleteConfirmHandler = null;
  }

  function openDeleteLibraryModal({ kind = "track", title = "", subtitle = "", count = 1, isCueSingle = false, onConfirm }) {
    const modal = $("deleteConfirmModal");
    if (!modal) return;
    $("deleteConfirmTitle").textContent = kind === "album" ? "删除专辑" : "删除歌曲";
    const targetEl = $("deleteConfirmTarget");
    targetEl.replaceChildren();
    const strong = document.createElement("strong");
    strong.textContent = title || (kind === "album" ? "未命名专辑" : "未命名曲目");
    targetEl.appendChild(strong);
    const meta = document.createElement("div");
    meta.className = "del-meta";
    const parts = [];
    if (subtitle) parts.push(subtitle);
    if (kind === "album" && count > 0) parts.push(`共 ${count} 首曲目`);
    meta.textContent = parts.join(" · ") || (kind === "album" ? "整张专辑" : "单首曲目");
    targetEl.appendChild(meta);

    const cb = $("deleteFilesCheckbox");
    cb.checked = false;
    cb.dataset.cueSingle = isCueSingle ? "1" : "0";
    syncDeleteFilesOptionUi(isCueSingle);

    deleteConfirmHandler = onConfirm;
    modal.classList.add("active");
  }

  function formatDeleteResultToast(label, res, deleteFiles) {
    const removed = Number(res?.removed || 0);
    const delFiles = Number(res?.deletedFiles || 0);
    const skippedCue = Number(res?.skippedSharedCueFiles || 0);
    const errs = Array.isArray(res?.fileErrors) ? res.fileErrors : [];
    const parts = [`已从曲库移除 ${removed} 首`];
    if (deleteFiles) {
      if (delFiles > 0) parts.push(`删除 ${delFiles} 个源文件`);
      if (skippedCue > 0) parts.push(`保留 ${skippedCue} 个共享 CUE 整轨文件`);
      if (errs.length > 0) parts.push(`${errs.length} 个文件删除失败`);
    }
    return `${label}：${parts.join("，")}`;
  }

  function openDeleteTrackModal(track, onDeleted) {
    if (!track || !(Number(track.id) < 0)) return;
    const isCueSingle = Boolean(track.isCue || track.cueSheet || track.cueTrack > 0);
    const title = track.title || track.name || "未命名曲目";
    const subtitle = [track.artist, track.album].filter(Boolean).join(" · ");
    openDeleteLibraryModal({
      kind: "track",
      title,
      subtitle,
      count: 1,
      isCueSingle,
      onConfirm: async deleteFiles => {
        const res = await call("library", {
          action: "delete-tracks",
          ids: [Number(track.id)],
          title,
          deleteFiles: Boolean(deleteFiles)
        });
        toast(formatDeleteResultToast(`删除歌曲「${title}」`, res, deleteFiles), "i-trash");
        if (typeof onDeleted === "function") onDeleted(res);
      }
    });
  }

  function openDeleteAlbumModal(album, tracks, onDeleted) {
    if (!album) return;
    const title = album.title || "未命名专辑";
    const subtitle = album.artist || album.detail || album.composer || "";
    const trackIds = Array.isArray(tracks)
      ? tracks.map(t => Number(t.id)).filter(id => Number.isFinite(id) && id < 0)
      : [];
    const count = trackIds.length || Number(album.count || 0);
    openDeleteLibraryModal({
      kind: "album",
      title,
      subtitle,
      count,
      isCueSingle: false,
      onConfirm: async deleteFiles => {
        const payload = {
          action: "delete-album",
          title,
          deleteFiles: Boolean(deleteFiles)
        };
        if (trackIds.length > 0) {
          payload.ids = trackIds;
        } else if (album.classicalKey) {
          const r = await call("library", { action: "classical", albumKey: album.classicalKey });
          const cids = (r.tracks || []).map(t => Number(t.id)).filter(id => Number.isFinite(id) && id < 0);
          if (!cids.length) throw new Error("未找到该古典专辑的曲目");
          payload.ids = cids;
        } else if (album.id) {
          payload.group = String(album.id);
        } else {
          throw new Error("缺少专辑标识");
        }
        const res = await call("library", payload);
        toast(formatDeleteResultToast(`删除专辑「${title}」`, res, deleteFiles), "i-trash");
        if (typeof onDeleted === "function") onDeleted(res);
      }
    });
  }

  if ($("deleteFilesCheckbox")) {
    $("deleteFilesCheckbox").addEventListener("change", () => {
      syncDeleteFilesOptionUi($("deleteFilesCheckbox").dataset.cueSingle === "1");
    });
  }
  if ($("btnDeleteConfirmCancel")) {
    $("btnDeleteConfirmCancel").addEventListener("click", closeDeleteConfirmModal);
  }
  if ($("btnDeleteConfirmOk")) {
    $("btnDeleteConfirmOk").addEventListener("click", async () => {
      if (deleteConfirmBusy || !deleteConfirmHandler) return;
      const deleteFiles = Boolean($("deleteFilesCheckbox")?.checked && !$("deleteFilesCheckbox")?.disabled);
      const okBtn = $("btnDeleteConfirmOk");
      const cancelBtn = $("btnDeleteConfirmCancel");
      const prevText = okBtn.textContent;
      deleteConfirmBusy = true;
      okBtn.disabled = true;
      if (cancelBtn) cancelBtn.disabled = true;
      okBtn.textContent = "删除中…";
      try {
        await deleteConfirmHandler(deleteFiles);
        deleteConfirmBusy = false;
        okBtn.disabled = false;
        if (cancelBtn) cancelBtn.disabled = false;
        closeDeleteConfirmModal();
      } catch (err) {
        deleteConfirmBusy = false;
        okBtn.disabled = false;
        if (cancelBtn) cancelBtn.disabled = false;
        okBtn.textContent = prevText;
        toast(`删除失败：${err.message}`, "i-trash");
      }
    });
  }
  if ($("deleteConfirmModal")) {
    $("deleteConfirmModal").addEventListener("click", e => {
      if (e.target === $("deleteConfirmModal")) closeDeleteConfirmModal();
    });
    document.addEventListener("keydown", e => {
      if (e.key === "Escape" && $("deleteConfirmModal").classList.contains("active")) {
        e.preventDefault();
        closeDeleteConfirmModal();
      }
    });
  }

  // --- Universal Full-Title Tooltip (desktop hover) & Full-Name Sheet (long-press / tap-expand) ---
  (() => {
    if (typeof document === "undefined" || !document.body) return;

    const TITLE_SELECTOR = [
      ".card-title", ".card-subtitle",
      ".track-title", ".track-subtitle",
      ".mini-title", ".mini-artist",
      ".fs-meta h2",
      ".home-album strong", ".home-album small",
      ".home-now-song strong", ".home-feature-title",
      ".qs-title", ".qs-sub",
      ".queue-work-group-title", ".queue-history-title",
      ".roon-version-name", ".sv-card-title",
      ".credit-album-title", ".credit-track-title",
      ".dl-group-title", ".dl-track-title",
      ".album-hero-title"
    ].join(", ");

    const PAIRED_SUBS = [
      [".card-item", ".card-title", ".card-subtitle"],
      [".track-row", ".track-title", ".track-subtitle"],
      [".mini-info", ".mini-title", ".mini-artist"],
      [".qs-main", ".qs-title", ".qs-sub"],
      [".home-album", "strong", "small"],
      [".roon-version-info", ".roon-version-name", ".roon-version-meta"],
      [".credit-album-info", ".credit-album-title", ".credit-album-meta"],
      [".credit-track-main", ".credit-track-title", ".credit-track-sub"],
      [".queue-history-meta", ".queue-history-title", ".queue-history-sub"]
    ];

    function isTextTruncated(el) {
      if (!el) return false;
      return (el.scrollWidth - el.clientWidth > 2) || (el.scrollHeight - el.clientHeight > 2);
    }

    function readText(el) {
      if (!el) return "";
      return String(el.dataset?.fullTitle || el.textContent || "").trim();
    }

    function extractPair(el) {
      for (const [hostSel, priSel, subSel] of PAIRED_SUBS) {
        const host = el.closest(hostSel);
        if (host) {
          const pri = readText(host.querySelector(priSel));
          const sub = readText(host.querySelector(subSel));
          if (pri) return { primary: pri, secondary: sub && sub !== pri ? sub : "" };
        }
      }
      return { primary: readText(el), secondary: "" };
    }

    // Floating desktop tooltip
    let tipEl = null;
    let tipTimer = null;
    let activeTarget = null;

    function ensureTooltip() {
      if (tipEl) return tipEl;
      tipEl = document.createElement("div");
      tipEl.id = "lrTitleTooltip";
      tipEl.className = "lr-title-tooltip";
      tipEl.setAttribute("role", "tooltip");
      document.body.appendChild(tipEl);
      return tipEl;
    }

    function hideTooltip() {
      if (tipTimer) { clearTimeout(tipTimer); tipTimer = null; }
      if (activeTarget && activeTarget.dataset && activeTarget.dataset._stashedTitle !== undefined) {
        activeTarget.setAttribute("title", activeTarget.dataset._stashedTitle);
        delete activeTarget.dataset._stashedTitle;
      }
      activeTarget = null;
      if (tipEl) tipEl.classList.remove("visible");
    }

    function showTooltip(el) {
      const text = readText(el);
      if (!text || !isTextTruncated(el)) return;
      const tip = ensureTooltip();
      tip.replaceChildren();
      const main = document.createElement("div");
      main.textContent = text;
      tip.appendChild(main);
      tip.classList.add("visible");
      const rect = el.getBoundingClientRect();
      const tipRect = tip.getBoundingClientRect();
      const gap = 8;
      let top = rect.top - tipRect.height - gap;
      if (top < 10) top = rect.bottom + gap;
      if (top + tipRect.height > window.innerHeight - 10) {
        top = Math.max(10, window.innerHeight - tipRect.height - 10);
      }
      let left = rect.left + (rect.width - tipRect.width) / 2;
      left = Math.max(12, Math.min(window.innerWidth - tipRect.width - 12, left));
      tip.style.top = `${Math.round(top)}px`;
      tip.style.left = `${Math.round(left)}px`;
    }

    document.addEventListener("pointerover", e => {
      if (e.pointerType === "touch") return;
      const el = e.target?.closest?.(TITLE_SELECTOR);
      if (!el || el === activeTarget) return;
      hideTooltip();
      if (!isTextTruncated(el)) return;
      activeTarget = el;
      // Avoid double browser-native tooltip while ours is active
      if (el.hasAttribute("title")) {
        el.dataset._stashedTitle = el.getAttribute("title") || "";
        el.removeAttribute("title");
      }
      tipTimer = setTimeout(() => {
        if (activeTarget === el) showTooltip(el);
      }, 180);
    }, true);

    document.addEventListener("pointerout", e => {
      if (!activeTarget) return;
      if (e.target === activeTarget || (activeTarget.contains(e.target) && !activeTarget.contains(e.relatedTarget))) {
        hideTooltip();
      }
    }, true);

    window.addEventListener("scroll", hideTooltip, true);

    // Full-name modal sheet (for touch long-press & copy)
    let sheetOverlay = null;
    function closeFullTextSheet() {
      if (sheetOverlay) sheetOverlay.hidden = true;
    }
    function openFullTextSheet(primary, secondary) {
      if (!primary) return;
      hideTooltip();
      if (!sheetOverlay) {
        sheetOverlay = document.createElement("div");
        sheetOverlay.id = "lrTextSheetOverlay";
        sheetOverlay.className = "lr-text-sheet-overlay";
        sheetOverlay.hidden = true;
        sheetOverlay.innerHTML = `
          <div class="lr-text-sheet" role="dialog" aria-modal="true" aria-label="完整名称">
            <div class="lr-text-sheet-label">完整名称</div>
            <div class="lr-text-sheet-primary"></div>
            <div class="lr-text-sheet-secondary" hidden></div>
            <div class="lr-text-sheet-actions">
              <button type="button" class="subtle lr-text-sheet-copy">复制名称</button>
              <button type="button" class="primary lr-text-sheet-close">关闭</button>
            </div>
          </div>
        `;
        sheetOverlay.addEventListener("click", e => {
          if (e.target === sheetOverlay) closeFullTextSheet();
        });
        sheetOverlay.querySelector(".lr-text-sheet-close").addEventListener("click", closeFullTextSheet);
        sheetOverlay.querySelector(".lr-text-sheet-copy").addEventListener("click", async () => {
          const val = sheetOverlay.dataset.copyText || "";
          if (!val) return;
          try {
            if (navigator.clipboard?.writeText) await navigator.clipboard.writeText(val);
            else {
              const ta = document.createElement("textarea");
              ta.value = val;
              ta.style.cssText = "position:fixed;opacity:0;";
              document.body.appendChild(ta);
              ta.select();
              document.execCommand("copy");
              ta.remove();
            }
            toast("已复制完整名称");
          } catch {
            toast("复制失败，可长按上方文字手动复制");
          }
          closeFullTextSheet();
        });
        document.addEventListener("keydown", e => {
          if (e.key === "Escape" && sheetOverlay && !sheetOverlay.hidden) {
            e.preventDefault();
            closeFullTextSheet();
          }
        });
        document.body.appendChild(sheetOverlay);
      }
      sheetOverlay.dataset.copyText = primary;
      sheetOverlay.querySelector(".lr-text-sheet-primary").textContent = primary;
      const secEl = sheetOverlay.querySelector(".lr-text-sheet-secondary");
      if (secondary) {
        secEl.textContent = secondary;
        secEl.hidden = false;
      } else {
        secEl.hidden = true;
      }
      sheetOverlay.hidden = false;
    }

    // Long-press on any truncated title (works seamlessly on mobile & touch)
    let lpTimer = null;
    let lpStartX = 0;
    let lpStartY = 0;
    let suppressClickUntil = 0;

    function cancelLongPress() {
      if (lpTimer) { clearTimeout(lpTimer); lpTimer = null; }
    }

    document.addEventListener("pointerdown", e => {
      hideTooltip();
      cancelLongPress();
      if (e.button && e.button !== 0) return;
      const el = e.target?.closest?.(TITLE_SELECTOR);
      if (!el) return;
      const pair = extractPair(el);
      if (!pair.primary) return;
      if (!isTextTruncated(el) && pair.primary.length < 18) return;
      lpStartX = e.clientX;
      lpStartY = e.clientY;
      lpTimer = setTimeout(() => {
        lpTimer = null;
        suppressClickUntil = Date.now() + 450;
        openFullTextSheet(pair.primary, pair.secondary);
      }, 450);
    }, true);

    document.addEventListener("pointermove", e => {
      if (!lpTimer) return;
      if (Math.hypot(e.clientX - lpStartX, e.clientY - lpStartY) > 10) cancelLongPress();
    }, true);
    document.addEventListener("pointerup", cancelLongPress, true);
    document.addEventListener("pointercancel", cancelLongPress, true);

    document.addEventListener("click", e => {
      if (Date.now() < suppressClickUntil) {
        e.preventDefault();
        e.stopPropagation();
        return;
      }
      const fsTitle = e.target?.closest?.("#fsTrackTitle");
      if (fsTitle && (isTextTruncated(fsTitle) || fsTitle.classList.contains("is-expanded"))) {
        fsTitle.classList.toggle("is-expanded");
        hideTooltip();
      }
    }, true);
  })();

