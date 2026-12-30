  // --- Folder-based Files Explorer System ---
  let fileRoots = [];
  let fileCurrentRoot = null;
  let fileCurrentPath = "";
  let fileCurrentDirectoryData = { directories: [], files: [] };
  let fileCurrentTracks = [];
  let fileDirRevision = 0;

  function syncFolderPlayingHighlight() {
    const list = $("filesItemList");
    if (!list) return;
    const playingId = Number(lastState?.nowPlaying?.id ?? lastState?.queue?.[lastState?.index]?.id ?? 0);
    list.querySelectorAll("li[data-track-id]").forEach(li => {
      li.classList.toggle("active", playingId !== 0 && Number(li.dataset.trackId) === playingId);
    });
  }

  function applyFolderLocalFilter() {
    const q = ($("fileFilterInput")?.value || "").trim().toLowerCase();
    let visDirs = 0;
    let visTracks = 0;
    $("subfoldersGrid")?.querySelectorAll(".folder-card").forEach(card => {
      const text = (card.title || card.textContent || "").toLowerCase();
      const match = !q || text.includes(q);
      card.hidden = !match;
      if (match) visDirs++;
    });
    $("filesItemList")?.querySelectorAll("li.track-row").forEach(li => {
      const text = (li.textContent || "").toLowerCase();
      const match = !q || text.includes(q);
      li.hidden = !match;
      if (match) visTracks++;
    });
    if ($("subfoldersCount")) $("subfoldersCount").textContent = String(visDirs);
    if ($("folderTracksCount")) $("folderTracksCount").textContent = String(visTracks);
    if ($("subfoldersSection")) $("subfoldersSection").hidden = visDirs === 0;
    if ($("folderTracksSection")) $("folderTracksSection").hidden = visTracks === 0;
    const attVisible = $("folderAttachmentsSection") && !$("folderAttachmentsSection").hidden;
    if ($("folderEmptyMessage")) {
      $("folderEmptyMessage").hidden = visDirs > 0 || visTracks > 0 || (!q && attVisible);
      $("folderEmptyMessage").textContent = q ? `当前目录中没有匹配「${$("fileFilterInput").value.trim()}」的项目` : "此文件夹为空";
    }
  }

  const triedEmptyRoots = new Set();

  async function loadFiles() {
    try {
      triedEmptyRoots.clear();
      if (!fileRoots.length || (fileCurrentRoot && !fileRoots.some(r => r.id === fileCurrentRoot))) {
        const res = await call("files", { rootsOnly: true });
        fileRoots = res.folders || [];
      }
      if ((!fileCurrentRoot || !fileRoots.some(r => r.id === fileCurrentRoot)) && fileRoots.length > 0) {
        const pref = fileRoots.find(r => (r.name || "").toLowerCase().includes("external") || (r.id || "").toLowerCase().includes("external"));
        fileCurrentRoot = pref ? pref.id : fileRoots[0].id;
        fileCurrentPath = "";
      }
      renderStorageRoots();
      if (fileCurrentRoot) {
        await loadCurrentDirectory();
      }
    } catch (err) {
      toast(`读取存储根目录失败：${err.message}`, "i-trash");
    }
  }

  function renderStorageRoots() {
    const list = $("storageRootsList");
    list.replaceChildren();
    if (!fileRoots.length) {
      const empty = document.createElement("div");
      empty.className = "folder-empty";
      empty.textContent = "未找到授权存储根目录";
      list.appendChild(empty);
      return;
    }
    fileRoots.forEach(root => {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "root-btn" + (root.id === fileCurrentRoot ? " active" : "");

      const iconSvg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
      iconSvg.setAttribute("class", "icon");
      const use = document.createElementNS("http://www.w3.org/2000/svg", "use");
      use.setAttribute("href", "#i-folder");
      iconSvg.appendChild(use);
      btn.appendChild(iconSvg);

      const span = document.createElement("span");
      let displayName = root.rawName || root.name || "";
      if (displayName.includes("external_sd1")) {
        displayName = "外置 SD 卡 (" + displayName.split(":").pop() + ")";
      } else if (displayName.includes("primary")) {
        displayName = "内置存储 (" + displayName.split(":").pop() + ")";
      }
      span.textContent = displayName;
      btn.title = root.name || displayName;
      btn.appendChild(span);

      if (typeof root.trackCount === "number" && root.trackCount > 0) {
        const cnt = document.createElement("span");
        cnt.className = "root-count";
        cnt.textContent = String(root.trackCount);
        btn.appendChild(cnt);
      }

      btn.addEventListener("click", () => {
        if (fileCurrentRoot === root.id && fileCurrentPath === "") return;
        fileCurrentRoot = root.id;
        fileCurrentPath = "";
        syncRouteToHash();
        renderStorageRoots();
        loadCurrentDirectory();
      });
      list.appendChild(btn);
    });
  }

  function addFilePreview(parent, label, title, fields) {
    const button = document.createElement("button");
    button.type = "button";
    button.className = "ghost";
    button.textContent = label;
    const location = { root: fileCurrentRoot, path: fileCurrentPath };
    button.addEventListener("click", event => {
      event.stopPropagation();
      showFilePreview(`${label} · ${title}`, { ...location, ...fields });
    });
    parent.appendChild(button);
  }

  async function showFilePreview(title, fields) {
    const dialog = $("filePreviewDialog");
    const content = $("filePreviewContent");
    $("filePreviewTitle").textContent = title;
    content.textContent = "正在读取文件…";
    if (!dialog.open) dialog.showModal();
    const request = Symbol();
    dialog.previewRequest = request;
    try {
      const result = await call("file-directory", fields);
      if (!dialog.open || dialog.previewRequest !== request) return;
      if (typeof result.image === "string" && /^[A-Za-z0-9+/]+={0,2}$/.test(result.image)) {
        const image = document.createElement("img");
        image.src = "data:image/jpeg;base64," + result.image;
        image.alt = title;
        image.style.cssText = "display:block;max-width:100%;max-height:60vh;margin:auto";
        content.replaceChildren(image);
      } else if (typeof result.text === "string") {
        content.textContent = result.text;
      } else {
        content.textContent = "播放器未返回预览内容，请确认手机已升级。";
      }
    } catch (error) {
      if (dialog.open && dialog.previewRequest === request) content.textContent = `读取失败：${error.message}`;
    }
  }

  async function loadCurrentDirectory() {
    if (!fileCurrentRoot) return;
    const rev = ++fileDirRevision;
    $("fileSummaryText").textContent = "正在读取文件夹内容…";
    $("folderEmptyMessage").hidden = true;
    $("subfoldersGrid").replaceChildren();
    $("filesItemList").replaceChildren();
    $("folderAttachmentsList").replaceChildren();
    $("folderAttachmentsSection").hidden = true;
    $("btnPlayFolder").hidden = true;
    if ($("btnShuffleFolder")) $("btnShuffleFolder").hidden = true;
    $("btnAddFolderToQueue").hidden = true;
    if ($("folderAlbumBanner")) $("folderAlbumBanner").hidden = true;
    if ($("fileFilterInput")) $("fileFilterInput").value = "";

    try {
      const res = await call("file-directory", { root: fileCurrentRoot, path: fileCurrentPath });
      if (rev !== fileDirRevision) return;
      fileCurrentDirectoryData = res;
      renderBreadcrumbs();
      $("subfoldersGrid").replaceChildren();
      $("subfoldersGrid").scrollTop = 0;
      $("filesItemList").replaceChildren();
      $("folderAttachmentsList").replaceChildren();

      const dirs = (res.directories || []).sort((a, b) => a.name.localeCompare(b.name, "zh-CN", { numeric: true }));
      const allFiles = res.files || [];
      const attachmentFiles = [];
      const unindexedAudioFiles = [];
      const fallbackMusicFiles = [];

      allFiles.forEach(f => {
        if (f.attachment) {
          attachmentFiles.push(f);
        } else if (f.indexed === false) {
          unindexedAudioFiles.push(f);
        } else {
          fallbackMusicFiles.push(f);
        }
      });

      const hasServerTracks = Array.isArray(res.tracks);
      const playableTracks = hasServerTracks
        ? res.tracks.slice()
        : fallbackMusicFiles.slice().sort((a, b) => (a.name || "").localeCompare(b.name || "", "zh-CN", { numeric: true }));
      if (hasServerTracks) {
        playableTracks.sort((a, b) => {
          const fnCmp = (a.fileName || a.name || "").localeCompare(b.fileName || b.name || "", "zh-CN", { numeric: true });
          if (fnCmp !== 0 && a.fileName !== b.fileName) return fnCmp;
          const dCmp = (a.discNumber || 1) - (b.discNumber || 1);
          if (dCmp !== 0) return dCmp;
          const tCmp = (a.trackNumber || 0) - (b.trackNumber || 0);
          if (tCmp !== 0) return tCmp;
          return (a.title || a.name || "").localeCompare(b.title || b.name || "", "zh-CN", { numeric: true });
        });
      }
      unindexedAudioFiles.sort((a, b) => (a.name || "").localeCompare(b.name || "", "zh-CN", { numeric: true }));
      attachmentFiles.sort((a, b) => (a.name || "").localeCompare(b.name || "", "zh-CN", { numeric: true }));

      // 若默认根目录为空且存在其他非空根目录，自动切换至有内容的根目录（每个根目录最多尝试一次，避免多空根死循环）
      if (fileCurrentPath === "" && dirs.length === 0 && playableTracks.length === 0 && unindexedAudioFiles.length === 0 && allFiles.length === 0 && fileRoots.length > 1) {
        triedEmptyRoots.add(fileCurrentRoot);
        const candidates = fileRoots.filter(r => !triedEmptyRoots.has(r.id));
        const other = candidates.find(r => r.trackCount == null || r.trackCount > 0) || candidates[0];
        if (other) {
          fileCurrentRoot = other.id;
          renderStorageRoots();
          return loadCurrentDirectory();
        }
      }

      fileCurrentTracks = playableTracks;

      // 渲染子文件夹
      $("subfoldersCount").textContent = String(dirs.length);
      $("subfoldersSection").hidden = dirs.length === 0;
      if (dirs.length > 0) {
        const fragDirs = document.createDocumentFragment();
        dirs.forEach(dir => {
          const card = document.createElement("div");
          card.className = "folder-card";
          card.title = dir.name;

          const iconDiv = document.createElement("div");
          iconDiv.className = "folder-icon";
          const iconSvg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
          iconSvg.setAttribute("class", "icon");
          const use = document.createElementNS("http://www.w3.org/2000/svg", "use");
          use.setAttribute("href", "#i-folder");
          iconSvg.appendChild(use);
          iconDiv.appendChild(iconSvg);
          card.appendChild(iconDiv);

          const nameSpan = document.createElement("span");
          nameSpan.className = "folder-name";
          nameSpan.textContent = dir.name;
          card.appendChild(nameSpan);

          card.addEventListener("click", () => {
            fileCurrentPath = fileCurrentPath ? `${fileCurrentPath}/${dir.name}` : dir.name;
            syncRouteToHash();
            loadCurrentDirectory();
          });
          fragDirs.appendChild(card);
        });
        $("subfoldersGrid").appendChild(fragDirs);
      }

      // 渲染音乐曲目（支持整轨 CUE 分轨展开、封面、音频规格、点击从当前曲起播整目录）
      const totalMusicCount = playableTracks.length + unindexedAudioFiles.length;
      $("folderTracksCount").textContent = String(totalMusicCount);
      $("folderTracksSection").hidden = totalMusicCount === 0;
      if (playableTracks.length > 0) {
        $("btnPlayFolder").hidden = false;
        if ($("btnShuffleFolder")) $("btnShuffleFolder").hidden = false;
        $("btnAddFolderToQueue").hidden = false;
      }
      if (totalMusicCount > 0) {
        const fragFiles = document.createDocumentFragment();
        const playFromFolderIndex = idx => {
          if (playableTracks.length > 1 && typeof playTracks === "function") {
            playTracks(playableTracks, false, idx);
            toast(`开始播放目录：${playableTracks[idx].title || playableTracks[idx].name}`, "i-play");
          } else {
            const tr = playableTracks[idx];
            call("library", { action: "song", id: tr.id, mode: "play" }).then(r => {
              if (r && r.queue) renderPlayback(r);
            }).catch(err => toast(`播放失败：${err.message}`, "i-trash"));
            toast(`正在播放：${tr.title || tr.name}`, "i-play");
          }
        };

        playableTracks.forEach((file, index) => {
          const li = document.createElement("li");
          li.className = "track-row";
          li.dataset.trackId = String(file.id);

          const numSpan = document.createElement("span");
          numSpan.className = "track-num";
          numSpan.textContent = String(file.trackNumber > 0 ? file.trackNumber : index + 1);
          li.appendChild(numSpan);

          const thumbDiv = document.createElement("div");
          thumbDiv.className = "track-thumb";
          const img = document.createElement("img");
          img.alt = "";
          thumbDiv.appendChild(img);
          const coverUrl = typeof getArtworkUrl === "function" ? getArtworkUrl(file, 160) : "";
          if (coverUrl && typeof applyArtwork === "function") {
            applyArtwork(thumbDiv, img, coverUrl, file.title || file.name);
          } else {
            thumbDiv.classList.add("art-loaded");
            thumbDiv.style.background = "rgba(var(--accent-rgb, 10, 207, 131), 0.15)";
            thumbDiv.style.color = "var(--accent)";
            thumbDiv.style.display = "grid";
            thumbDiv.style.placeItems = "center";
            thumbDiv.innerHTML = `<svg class="icon"><use href="#i-music"/></svg>`;
          }
          li.appendChild(thumbDiv);

          const infoDiv = document.createElement("div");
          infoDiv.className = "track-info";
          const titleWrap = document.createElement("div");
          titleWrap.className = "track-title-wrap";
          const titleDiv = document.createElement("span");
          titleDiv.className = "track-title";
          titleDiv.textContent = file.title || file.name;
          titleWrap.appendChild(titleDiv);

          if (file.isCue) {
            const cueBadge = document.createElement("span");
            cueBadge.className = "badge-tag";
            cueBadge.textContent = file.cueTrack > 0 ? `CUE ${String(file.cueTrack).padStart(2, "0")}` : "CUE";
            titleWrap.appendChild(cueBadge);
          }
          if (file.audioBadge) {
            const badge = document.createElement("span");
            badge.className = "badge-tag";
            badge.textContent = file.audioBadge;
            if (file.audioSummary) badge.title = file.audioSummary;
            titleWrap.appendChild(badge);
          }
          infoDiv.appendChild(titleWrap);

          const subDiv = document.createElement("div");
          subDiv.className = "track-subtitle";
          const subParts = [];
          if (file.artist) subParts.push(file.artist);
          if (file.album) subParts.push(file.album);
          if (!subParts.length) {
            subParts.push(((file.fileName || file.name || "").split(".").pop() || "").toUpperCase() + " 音频文件");
          } else if (file.fileName && file.fileName !== file.title && !file.isCue) {
            subParts.push(file.fileName);
          }
          subDiv.textContent = subParts.join(" · ");
          infoDiv.appendChild(subDiv);
          li.appendChild(infoDiv);

          const durDiv = document.createElement("div");
          durDiv.className = "track-duration";
          if (file.duration && file.duration > 0 && typeof formatTime === "function") {
            durDiv.textContent = formatTime(file.duration);
          }
          li.appendChild(durDiv);

          const actionsDiv = document.createElement("div");
          actionsDiv.className = "track-actions";

          const btnPlay = document.createElement("button");
          btnPlay.type = "button";
          btnPlay.className = "icon-btn";
          btnPlay.title = "从此处播放当前目录";
          btnPlay.innerHTML = `<svg class="icon"><use href="#i-play"/></svg>`;
          btnPlay.addEventListener("click", e => {
            e.stopPropagation();
            playFromFolderIndex(index);
          });
          actionsDiv.appendChild(btnPlay);

          const btnAdd = document.createElement("button");
          btnAdd.type = "button";
          btnAdd.className = "icon-btn hover-only";
          btnAdd.title = "加入下一首播放";
          btnAdd.innerHTML = `<svg class="icon"><use href="#i-next"/></svg>`;
          btnAdd.addEventListener("click", e => {
            e.stopPropagation();
            call("library", { action: "song", id: file.id, mode: "next" }).then(r => {
              if (r && r.queue) renderPlayback(r);
            });
            toast(`已加入下一首播放：${file.title || file.name}`);
          });
          actionsDiv.appendChild(btnAdd);

          const btnComm = document.createElement("button");
          btnComm.type = "button";
          btnComm.className = "icon-btn hover-only";
          btnComm.title = "网易云评论";
          btnComm.innerHTML = `<svg class="icon"><use href="#i-comment"/></svg>`;
          btnComm.addEventListener("click", e => {
            e.stopPropagation();
            if (typeof openTrackNeteaseComments === "function") openTrackNeteaseComments(file);
          });
          actionsDiv.appendChild(btnComm);

          addFilePreview(actionsDiv, "封面", file.title || file.name, { preview: "cover", id: file.id });
          addFilePreview(actionsDiv, "歌词", file.title || file.name, { preview: "lyrics", id: file.id });
          if (file.notes) addFilePreview(actionsDiv, "唱片手札", file.title || file.name, { preview: "notes", id: file.id });
          if (file.guide) addFilePreview(actionsDiv, "聆听导览", file.title || file.name, { preview: "guide", id: file.id });

          if (Number(file.id) < 0) {
            const btnDel = document.createElement("button");
            btnDel.type = "button";
            btnDel.className = "icon-btn hover-only btn-delete-file-track lr-delete-only";
            btnDel.title = "删除歌曲";
            btnDel.innerHTML = `<svg class="icon"><use href="#i-trash"/></svg>`;
            btnDel.addEventListener("click", e => {
              e.stopPropagation();
              if (typeof openDeleteTrackModal === "function") {
                openDeleteTrackModal(file, () => loadCurrentDirectory());
              }
            });
            actionsDiv.appendChild(btnDel);
          }
          li.appendChild(actionsDiv);

          li.addEventListener("click", () => {
            playFromFolderIndex(index);
          });

          fragFiles.appendChild(li);
        });

        unindexedAudioFiles.forEach((file, idx) => {
          const li = document.createElement("li");
          li.className = "track-row folder-unindexed-row";

          const numSpan = document.createElement("span");
          numSpan.className = "track-num";
          numSpan.textContent = String(playableTracks.length + idx + 1);
          li.appendChild(numSpan);

          const thumbDiv = document.createElement("div");
          thumbDiv.className = "track-thumb art-loaded";
          thumbDiv.style.background = "rgba(255,255,255,0.06)";
          thumbDiv.style.color = "var(--muted)";
          thumbDiv.style.display = "grid";
          thumbDiv.style.placeItems = "center";
          thumbDiv.innerHTML = `<svg class="icon"><use href="#i-music"/></svg>`;
          li.appendChild(thumbDiv);

          const infoDiv = document.createElement("div");
          infoDiv.className = "track-info";
          const titleWrap = document.createElement("div");
          titleWrap.className = "track-title-wrap";
          const titleDiv = document.createElement("span");
          titleDiv.className = "track-title";
          titleDiv.textContent = file.name;
          titleWrap.appendChild(titleDiv);
          const unBadge = document.createElement("span");
          unBadge.className = "badge-tag";
          unBadge.textContent = "未入库";
          titleWrap.appendChild(unBadge);
          infoDiv.appendChild(titleWrap);

          const subDiv = document.createElement("div");
          subDiv.className = "track-subtitle";
          subDiv.textContent = `${(file.name.split(".").pop() || "").toUpperCase()} · 请在后台扫描存储源后播放`;
          infoDiv.appendChild(subDiv);
          li.appendChild(infoDiv);

          li.addEventListener("click", () => {
            toast("该音频文件尚未扫描入库，请在管理后台扫描存储源后即可播放");
          });
          fragFiles.appendChild(li);
        });

        $("filesItemList").appendChild(fragFiles);
        syncFolderPlayingHighlight();
      }

      // 渲染当前目录专辑横幅（当目录内有可播放曲目时展示封面、艺人、总时长与音频规格）
      const bannerEl = $("folderAlbumBanner");
      if (bannerEl) {
        if (playableTracks.length > 0) {
          const first = playableTracks[0];
          const folderName = fileCurrentPath ? fileCurrentPath.split("/").filter(Boolean).pop() : "";
          const bannerTitle = first.album || folderName || "当前目录";
          const artists = [...new Set(playableTracks.map(t => t.artist).filter(Boolean))];
          const artistLabel = artists.length === 1 ? artists[0] : (artists.length > 1 ? `${artists[0]} 等 ${artists.length} 位艺人` : "");
          let totalSec = 0;
          playableTracks.forEach(t => { if (t.duration > 0) totalSec += Number(t.duration); });
          const durLabel = totalSec > 0 && typeof formatTotalDuration === "function" ? formatTotalDuration(totalSec) : "";
          const badgeLabel = first.audioBadge || "";

          $("folderAlbumTitle").textContent = bannerTitle;
          const metaEl = $("folderAlbumMeta");
          metaEl.replaceChildren();
          const mParts = [];
          if (artistLabel) mParts.push(artistLabel);
          mParts.push(`${playableTracks.length} 首曲目`);
          if (durLabel) mParts.push(durLabel);
          metaEl.appendChild(document.createTextNode(mParts.join(" · ")));
          if (badgeLabel) {
            const b = document.createElement("span");
            b.className = "badge-tag";
            b.textContent = badgeLabel;
            metaEl.appendChild(b);
          }
          const coverWrap = $("folderAlbumCover");
          const coverImg = $("folderAlbumCoverImg");
          const coverUrl = typeof getArtworkUrl === "function" ? getArtworkUrl(first, 320) : "";
          if (coverUrl && typeof applyArtwork === "function") {
            applyArtwork(coverWrap, coverImg, coverUrl, bannerTitle);
            coverWrap.onclick = () => {
              if (typeof zoomCover === "function") {
                zoomCover(typeof largeCover === "function" ? largeCover(coverUrl) : coverUrl, bannerTitle);
              }
            };
          }
          bannerEl.hidden = false;
        } else {
          bannerEl.hidden = true;
        }
      }

      // 渲染附件（LRC、JPG、CUE 等）
      if (attachmentFiles.length > 0) {
        $("folderAttachmentsCount").textContent = String(attachmentFiles.length);
        $("folderAttachmentsSection").hidden = false;
        const fragAtt = document.createDocumentFragment();
        attachmentFiles.forEach(att => {
          const li = document.createElement("li");
          li.className = "track-row";
          li.style.opacity = "0.75";

          const ext = (att.name.split(".").pop() || "").toLowerCase();
          const isLrc = ext === "lrc";
          const isImg = ["jpg", "jpeg", "png", "webp"].includes(ext);
          const isCue = ext === "cue";

          const thumbDiv = document.createElement("div");
          thumbDiv.className = "track-thumb art-loaded";
          thumbDiv.style.background = isLrc ? "rgba(10, 132, 255, 0.15)" : "rgba(255, 255, 255, 0.08)";
          thumbDiv.style.color = isLrc ? "var(--accent)" : "var(--muted)";
          thumbDiv.style.display = "grid";
          thumbDiv.style.placeItems = "center";
          const attIcon = document.createElementNS("http://www.w3.org/2000/svg", "svg");
          attIcon.setAttribute("class", "icon");
          const attUse = document.createElementNS("http://www.w3.org/2000/svg", "use");
          attUse.setAttribute("href", isLrc ? "#i-lyrics" : isImg ? "#i-music" : "#i-folder");
          attIcon.appendChild(attUse);
          thumbDiv.appendChild(attIcon);
          li.appendChild(thumbDiv);

          const infoDiv = document.createElement("div");
          infoDiv.className = "track-info";
          const titleDiv = document.createElement("div");
          titleDiv.className = "track-title";
          titleDiv.textContent = att.name;
          infoDiv.appendChild(titleDiv);
          const subDiv = document.createElement("div");
          subDiv.className = "track-subtitle";
          subDiv.textContent = isLrc ? "歌词文件 (LRC)" : isImg ? "专辑封面图片" : isCue ? "CUE 分轨索引表" : "附件文件";
          infoDiv.appendChild(subDiv);
          li.appendChild(infoDiv);

          const actions = document.createElement("div");
          actions.className = "track-actions";
          addFilePreview(actions, isImg ? "查看封面" : isCue ? "查看 CUE" : isLrc ? "查看歌词" : "查看", att.name, { preview: "attachment", name: att.name });
          li.appendChild(actions);
          fragAtt.appendChild(li);
        });
        $("folderAttachmentsList").appendChild(fragAtt);
      }

      if (dirs.length === 0 && totalMusicCount === 0 && attachmentFiles.length === 0) {
        $("folderEmptyMessage").hidden = false;
      }

      let totalFolderDur = 0;
      playableTracks.forEach(t => { if (t.duration > 0) totalFolderDur += Number(t.duration); });
      const sumParts = [];
      if (dirs.length) sumParts.push(`${dirs.length} 个文件夹`);
      if (playableTracks.length) sumParts.push(`${playableTracks.length} 首曲目`);
      if (totalFolderDur > 0 && typeof formatTotalDuration === "function") sumParts.push(formatTotalDuration(totalFolderDur));
      if (unindexedAudioFiles.length) sumParts.push(`${unindexedAudioFiles.length} 个未入库音频`);
      if (attachmentFiles.length) sumParts.push(`${attachmentFiles.length} 个附件`);
      $("fileSummaryText").textContent = sumParts.length ? sumParts.join(" · ") : "此文件夹为空";
      restoreScrollForView("files");
    } catch (err) {
      if (rev !== fileDirRevision) return;
      toast(`读取目录失败：${err.message}`, "i-trash");
      $("fileSummaryText").textContent = err.message;
    }
  }

  function renderBreadcrumbs() {
    const bar = $("fileBreadcrumbs");
    bar.replaceChildren();

    const rootObj = fileRoots.find(r => r.id === fileCurrentRoot);
    let rootName = "根目录";
    if (rootObj) {
      if ((rootObj.name || "").includes("external")) rootName = "外置SD卡";
      else if ((rootObj.name || "").includes("primary")) rootName = "内置存储";
      else rootName = rootObj.rawName || (rootObj.name || "").split(":").pop();
    }

    const pathSegments = fileCurrentPath ? fileCurrentPath.split("/").filter(Boolean) : [];
    $("btnParentFolder").hidden = pathSegments.length === 0;

    const rootItem = document.createElement("span");
    rootItem.className = "breadcrumb-item" + (pathSegments.length === 0 ? " current" : "");
    rootItem.textContent = rootName;
    rootItem.addEventListener("click", () => {
      if (fileCurrentPath === "") return;
      fileCurrentPath = "";
      syncRouteToHash();
      loadCurrentDirectory();
    });
    bar.appendChild(rootItem);

    let accumulatedPath = "";
    pathSegments.forEach((segment, idx) => {
      const sep = document.createElement("span");
      sep.className = "breadcrumb-sep";
      sep.textContent = "/";
      bar.appendChild(sep);

      accumulatedPath = accumulatedPath ? `${accumulatedPath}/${segment}` : segment;
      const thisPath = accumulatedPath;
      const isLast = idx === pathSegments.length - 1;

      const item = document.createElement("span");
      item.className = "breadcrumb-item" + (isLast ? " current" : "");
      item.textContent = segment;
      if (!isLast) {
        item.addEventListener("click", () => {
          fileCurrentPath = thisPath;
          syncRouteToHash();
          loadCurrentDirectory();
        });
      }
      bar.appendChild(item);
    });
  }

  $("btnParentFolder").addEventListener("click", () => {
    if (!fileCurrentPath) return;
    const parts = fileCurrentPath.split("/").filter(Boolean);
    parts.pop();
    fileCurrentPath = parts.join("/");
    syncRouteToHash();
    loadCurrentDirectory();
  });

  $("btnPlayFolder").addEventListener("click", async () => {
    if (!fileCurrentTracks.length) return;
    try {
      if (typeof playTracks === "function") {
        await playTracks(fileCurrentTracks, false, 0);
      } else {
        const trackIds = fileCurrentTracks.map(t => ({ id: t.id }));
        const r = await call("library", { action: "play-list", tracks: trackIds });
        if (r && r.queue) renderPlayback(r);
      }
      toast(`开始播放文件夹：${fileCurrentTracks.length} 首音乐`, "i-play");
    } catch (err) {
      toast(`播放失败：${err.message}`, "i-trash");
    }
  });

  if ($("btnShuffleFolder")) {
    $("btnShuffleFolder").addEventListener("click", async () => {
      if (!fileCurrentTracks.length) return;
      try {
        if (typeof playTracks === "function") {
          await playTracks(fileCurrentTracks, true, 0);
        } else {
          const trackIds = fileCurrentTracks.map(t => ({ id: t.id }));
          const r = await call("library", { action: "play-list", tracks: trackIds, shuffle: true });
          if (r && r.queue) renderPlayback(r);
        }
        toast(`随机播放文件夹：${fileCurrentTracks.length} 首音乐`, "i-shuffle");
      } catch (err) {
        toast(`播放失败：${err.message}`, "i-trash");
      }
    });
  }

  $("btnAddFolderToQueue").addEventListener("click", async () => {
    if (!fileCurrentTracks.length) return;
    try {
      const r = await call("add", { ids: fileCurrentTracks.map(t => t.id), next: false });
      if (r && r.queue) renderPlayback(r);
      toast(`已将 ${fileCurrentTracks.length} 首音乐加入队列`, "i-queue");
    } catch (err) {
      toast(`加入队列失败：${err.message}`, "i-trash");
    }
  });

  // --- Multi-Directory Upload Management System ---
  const AUDIO_EXTS = new Set([
    "flac", "mp3", "wav", "m4a", "aac", "ogg", "aif", "aiff", "dsf", "dff", "ape", "alac", "opus", "wma"
  ]);
  const ATTACHMENT_EXTS = new Set([
    "jpg", "jpeg", "png", "webp", "gif", "lrc"
  ]);

  function getFileExt(filename) {
    const dot = filename.lastIndexOf(".");
    return dot > 0 ? filename.slice(dot + 1).toLowerCase() : "";
  }

  function isAllowedUploadFile(file) {
    if (!file || !file.name || file.name.startsWith(".")) return false;
    const ext = getFileExt(file.name);
    return AUDIO_EXTS.has(ext) || ATTACHMENT_EXTS.has(ext);
  }

  function formatFileSize(bytes) {
    if (!bytes || bytes <= 0) return "0 B";
    const units = ["B", "KB", "MB", "GB"];
    const i = Math.floor(Math.log(bytes) / Math.log(1024));
    return (bytes / Math.pow(1024, i)).toFixed(i === 0 ? 0 : 1) + " " + units[i];
  }

  // 待上传文件夹分组数据
  let uploadFolderGroups = [];
  let uploadAbortController = null;
  let isUploading = false;
  let uploadAnySuccess = false;

  function openUploadFolderModal() {
    $("uploadFolderModal").classList.add("active");
    $("uploadConfigSection").hidden = false;
    $("uploadProgressSection").hidden = true;
    $("uploadSummaryResult").hidden = true;
    $("uploadSummaryResult").replaceChildren();
    $("btnUploadAbort").hidden = false;
    $("btnUploadFinish").hidden = true;

    // 显示目标目录
    let rootName = "当前存储根目录";
    const rootObj = fileRoots.find(r => r.id === fileCurrentRoot);
    if (rootObj) {
      if (rootObj.name.includes("external")) rootName = "外置SD卡 (" + rootObj.name.split(":").pop() + ")";
      else if (rootObj.name.includes("primary")) rootName = "内置存储 (" + rootObj.name.split(":").pop() + ")";
      else rootName = rootObj.name;
    }
    const fullTargetDisplay = fileCurrentPath ? `${rootName} / ${fileCurrentPath}` : rootName;
    $("uploadTargetDirName").textContent = fullTargetDisplay;
    renderUploadFolderGroups();
  }

  function closeUploadFolderModal() {
    const finishClose = () => {
      $("uploadFolderModal").classList.remove("active");
      if (uploadAnySuccess) {
        uploadAnySuccess = false;
        loadCurrentDirectory();
      }
    };
    if (isUploading) {
      openConfirmModal("终止上传", "上传仍在进行中，确定要终止并关闭吗？", () => {
        if (uploadAbortController) {
          uploadAbortController.abort = true;
          if (uploadAbortController.xhr) {
            try { uploadAbortController.xhr.abort(); } catch (_) {}
          }
        }
        finishClose();
      });
      return;
    }
    finishClose();
  }

  // 解析选择的文件集合，智能归纳上级目录与子目录
  function parseAndAppendFiles(fileList) {
    const rawFiles = Array.from(fileList);
    const validFiles = rawFiles.filter(isAllowedUploadFile);

    if (validFiles.length === 0) {
      toast("未找到支持的音频、歌词或封面文件", "i-trash");
      return;
    }

    const map = new Map();
    // 现有 groups 加入 map 索引以支持追加去重
    uploadFolderGroups.forEach(g => map.set(g.key, g));

    validFiles.forEach(file => {
      const relPath = file.webkitRelativePath || file.name;
      const parts = relPath.split("/").filter(Boolean);

      let parentName = "";
      let folderName = "";
      let relSubDir = "";
      let isRootGroup = false;

      if (parts.length <= 1) {
        // 单独文件（无层级）
        parentName = "";
        folderName = "散装文件";
        relSubDir = "";
        isRootGroup = true;
      } else if (parts.length === 2) {
        // 例如：范特西/01.flac
        parentName = parts[0];
        folderName = parts[0];
        relSubDir = "";
        isRootGroup = false;
      } else {
        // parts.length >= 3，例如：周杰伦/范特西/01.flac 或 周杰伦/范特西/CD1/01.flac
        parentName = parts[0];
        folderName = parts[1];
        // 内部相对子目录（例如 CD1）
        relSubDir = parts.slice(2, parts.length - 1).join("/");
        isRootGroup = false;
      }

      const key = `${parentName}:::${folderName}:::${isRootGroup}`;
      let group = map.get(key);
      if (!group) {
        group = {
          key,
          parentName,
          folderName,
          isRootGroup,
          files: [],
          musicCount: 0,
          attachCount: 0,
          totalBytes: 0,
          checked: true
        };
        map.set(key, group);
      }

      // 避免同一文件重复加入
      if (!group.files.some(item => item.file.name === file.name && item.file.size === file.size && item.file.lastModified === file.lastModified)) {
        const ext = getFileExt(file.name);
        const isMusic = AUDIO_EXTS.has(ext);
        group.files.push({
          file,
          parentName,
          folderName,
          relSubDir,
          isRootGroup
        });
        if (isMusic) group.musicCount++;
        else group.attachCount++;
        group.totalBytes += file.size;
      }
    });

    uploadFolderGroups = Array.from(map.values()).sort((a, b) => {
      if (a.parentName !== b.parentName) {
        return a.parentName.localeCompare(b.parentName, "zh-CN", { numeric: true });
      }
      return a.folderName.localeCompare(b.folderName, "zh-CN", { numeric: true });
    });

    openUploadFolderModal();
  }
  window.tidalParseAndAppendFiles = parseAndAppendFiles;

  // 渲染待上传子目录列表
  function renderUploadFolderGroups() {
    const list = $("uploadSubfoldersList");
    list.replaceChildren();

    if (uploadFolderGroups.length === 0) {
      const empty = document.createElement("div");
      empty.className = "folder-empty";
      empty.textContent = "未选择任何文件夹";
      list.appendChild(empty);
      updateUploadSummary();
      return;
    }

    const frag = document.createDocumentFragment();
    uploadFolderGroups.forEach(group => {
      const item = document.createElement("div");
      item.className = "upload-folder-item" + (group.checked ? " selected" : "");

      // 左侧信息
      const info = document.createElement("div");
      info.className = "upload-folder-info";

      const chk = document.createElement("input");
      chk.type = "checkbox";
      chk.checked = group.checked;
      chk.style.marginRight = "6px";
      chk.addEventListener("click", e => e.stopPropagation());
      chk.addEventListener("change", () => {
        group.checked = chk.checked;
        item.classList.toggle("selected", group.checked);
        updateUploadSummary();
      });
      info.appendChild(chk);

      const iconSvg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
      iconSvg.setAttribute("class", "icon");
      iconSvg.style.color = "var(--accent)";
      const use = document.createElementNS("http://www.w3.org/2000/svg", "use");
      use.setAttribute("href", group.isRootGroup ? "#i-music" : "#i-folder");
      iconSvg.appendChild(use);
      info.appendChild(iconSvg);

      const meta = document.createElement("div");
      meta.className = "upload-folder-meta";

      const nameEl = document.createElement("div");
      nameEl.className = "upload-folder-name";
      nameEl.textContent = group.folderName;
      meta.appendChild(nameEl);

      if (group.parentName && group.parentName !== group.folderName) {
        const parentEl = document.createElement("div");
        parentEl.className = "upload-folder-parent";
        parentEl.textContent = `所属上级: ${group.parentName}`;
        meta.appendChild(parentEl);
      }
      info.appendChild(meta);
      item.appendChild(info);

      // 右侧统计
      const stats = document.createElement("div");
      stats.className = "upload-folder-stats";
      const parts = [];
      if (group.musicCount > 0) parts.push(`${group.musicCount} 首音乐`);
      if (group.attachCount > 0) parts.push(`${group.attachCount} 附件`);
      parts.push(formatFileSize(group.totalBytes));
      stats.textContent = parts.join(" · ");
      item.appendChild(stats);

      // 卡片点击反转
      item.addEventListener("click", () => {
        group.checked = !group.checked;
        chk.checked = group.checked;
        item.classList.toggle("selected", group.checked);
        updateUploadSummary();
      });

      frag.appendChild(item);
    });

    list.appendChild(frag);
    updateUploadSummary();
  }

  function updateUploadSummary() {
    const selectedGroups = uploadFolderGroups.filter(g => g.checked);
    $("uploadSelectedFolderCount").textContent = String(selectedGroups.length);
    $("uploadTotalFolderCount").textContent = String(uploadFolderGroups.length);

    let totalFiles = 0;
    let totalBytes = 0;
    selectedGroups.forEach(g => {
      totalFiles += g.files.length;
      totalBytes += g.totalBytes;
    });

    $("uploadSummaryBadge").textContent = `${totalFiles} 个文件 · ${formatFileSize(totalBytes)}`;
    $("btnUploadFolderStart").disabled = totalFiles === 0;
  }

  // 执行批量上传
  async function startBatchUpload() {
    if (cloudUploadBlocked()) return;
    const selectedGroups = uploadFolderGroups.filter(g => g.checked);
    if (selectedGroups.length === 0) {
      toast("请至少勾选一个要上传的子目录", "i-trash");
      return;
    }

    if (!fileCurrentRoot) {
      toast("请先选择授权存储根目录", "i-trash");
      return;
    }

    const keepParent = $("chkKeepParentFolder").checked;
    const policy = document.querySelector('input[name="uploadConflictPolicy"]:checked')?.value || "skip";

    // 收集所有待上传文件条目
    const queue = [];
    selectedGroups.forEach(group => {
      group.files.forEach(item => {
        let dirParts = [];
        // 如果当前在某个子目录内，以当前子目录为前缀
        if (fileCurrentPath) {
          dirParts.push(fileCurrentPath);
        }

        if (keepParent && item.parentName) {
          dirParts.push(item.parentName);
        }

        // 如果不是根目录散装，且 (未保留上级目录 或 folderName 与 parentName 不同)
        if (!item.isRootGroup) {
          if (!keepParent || item.folderName !== item.parentName) {
            dirParts.push(item.folderName);
          }
        }

        if (item.relSubDir) {
          dirParts.push(item.relSubDir);
        }

        const targetDirectory = dirParts.filter(Boolean).join("/");
        queue.push({
          file: item.file,
          targetDirectory,
          displayName: item.file.name,
          size: item.file.size
        });
      });
    });

    if (queue.length === 0) {
      toast("待上传文件列表为空", "i-trash");
      return;
    }

    // 切换至进度视图
    isUploading = true;
    uploadAnySuccess = false;
    $("uploadConfigSection").hidden = true;
    $("uploadProgressSection").hidden = false;
    $("uploadSummaryResult").hidden = true;
    $("btnUploadAbort").hidden = false;
    $("btnUploadFinish").hidden = true;

    uploadAbortController = { abort: false, xhr: null };

    const totalFilesCount = queue.length;
    let totalBytesAll = queue.reduce((sum, item) => sum + item.size, 0);
    let bytesUploadedTotal = 0;
    let successCount = 0;
    let skippedCount = 0;
    let failedCount = 0;
    const logs = [];

    $("uploadProgressStatusText").textContent = `正在上传 (1/${totalFilesCount})…`;
    $("uploadProgressRatioText").textContent = `1 / ${totalFilesCount}`;
    $("uploadProgressFill").style.width = "0%";

    for (let i = 0; i < queue.length; i++) {
      if (uploadAbortController.abort) {
        logs.push(`⚠️ 上传已由用户终止`);
        break;
      }

      const item = queue[i];
      $("uploadProgressStatusText").textContent = `正在上传 (${i + 1}/${totalFilesCount})…`;
      $("uploadProgressRatioText").textContent = `${i + 1} / ${totalFilesCount}`;
      $("uploadCurrentFileName").textContent = item.targetDirectory ? `${item.targetDirectory}/${item.displayName}` : item.displayName;
      $("uploadCurrentFileProgress").textContent = `0 B / ${formatFileSize(item.size)}`;

      let currentFileLoaded = 0;

      try {
        const res = await new Promise((resolve, reject) => {
          const xhr = new XMLHttpRequest();
          uploadAbortController.xhr = xhr;

          xhr.upload.onprogress = (e) => {
            if (e.lengthComputable) {
              currentFileLoaded = e.loaded;
              const overallLoaded = bytesUploadedTotal + currentFileLoaded;
              const percent = Math.min(100, Math.round((overallLoaded / (totalBytesAll || 1)) * 100));
              $("uploadProgressFill").style.width = `${percent}%`;
              $("uploadCurrentFileProgress").textContent = `${formatFileSize(e.loaded)} / ${formatFileSize(e.total)}`;
              $("uploadTotalSizeProgress").textContent = `${formatFileSize(overallLoaded)} / ${formatFileSize(totalBytesAll)} · ${percent}%`;
            }
          };

          xhr.onload = () => {
            if (xhr.status >= 200 && xhr.status < 300) {
              try {
                resolve(JSON.parse(xhr.responseText || "{}"));
              } catch (_) {
                resolve({ status: "ok" });
              }
            } else {
              try {
                const errObj = JSON.parse(xhr.responseText || "{}");
                reject(new Error(errObj.error || `HTTP ${xhr.status}`));
              } catch (_) {
                reject(new Error(`HTTP ${xhr.status}`));
              }
            }
          };

          xhr.onerror = () => reject(new Error("网络传输失败"));
          xhr.ontimeout = () => reject(new Error("上传超时"));
          xhr.onabort = () => reject(new Error("上传已取消"));

          xhr.open("POST", "/api/upload");
          if (key) {
            xhr.setRequestHeader("Authorization", "Bearer " + key);
          }
          xhr.setRequestHeader("Content-Type", "application/octet-stream");
          xhr.setRequestHeader("X-File-Name", encodeURIComponent(item.file.name));
          xhr.setRequestHeader("X-Upload-Folder", encodeURIComponent(fileCurrentRoot));
          xhr.setRequestHeader("X-Upload-Directory", encodeURIComponent(item.targetDirectory));
          xhr.setRequestHeader("X-Upload-Conflict", policy);
          xhr.timeout = 300000;
          xhr.send(item.file);
        });

        bytesUploadedTotal += item.size;
        if (res.status === "skipped") {
          skippedCount++;
          logs.push(`⚪ 已跳过: ${item.displayName} (已存在)`);
        } else {
          successCount++;
          uploadAnySuccess = true;
          logs.push(`✅ 成功: ${item.displayName}`);
        }
      } catch (err) {
        if (uploadAbortController.abort) break;
        failedCount++;
        bytesUploadedTotal += item.size;
        logs.push(`❌ 失败: ${item.displayName} (${err.message})`);
      }
    }

    isUploading = false;
    if (uploadAnySuccess) invalidateRemoteCacheGroup("files");
    $("btnUploadAbort").hidden = true;
    $("btnUploadFinish").hidden = false;
    $("uploadProgressFill").style.width = "100%";

    if (uploadAbortController.abort) {
      $("uploadProgressStatusText").textContent = "上传已中断";
      $("uploadProgressStatusText").style.color = "var(--danger)";
    } else {
      $("uploadProgressStatusText").textContent = "全部上传完成！";
      $("uploadProgressStatusText").style.color = "var(--accent)";
    }

    const summaryResultEl = $("uploadSummaryResult");
    summaryResultEl.hidden = false;
    summaryResultEl.replaceChildren();

    const summaryTitle = document.createElement("div");
    summaryTitle.style.fontWeight = "bold";
    summaryTitle.style.marginBottom = "8px";
    summaryTitle.textContent = `上传统计：成功 ${successCount} 个，跳过 ${skippedCount} 个，失败 ${failedCount} 个`;
    summaryResultEl.appendChild(summaryTitle);

    const logList = document.createElement("div");
    logList.style.display = "flex";
    logList.style.flexDirection = "column";
    logList.style.gap = "4px";
    logs.slice(-20).forEach(msg => {
      const line = document.createElement("div");
      line.style.fontSize = "12px";
      line.style.color = msg.startsWith("❌") ? "var(--danger)" : msg.startsWith("⚪") ? "var(--muted)" : "var(--ink)";
      line.textContent = msg;
      logList.appendChild(line);
    });
    if (logs.length > 20) {
      const more = document.createElement("div");
      more.style.fontSize = "11.5px";
      more.style.color = "var(--muted)";
      more.textContent = `… 以及其他 ${logs.length - 20} 个文件`;
      logList.appendChild(more);
    }
    summaryResultEl.appendChild(logList);

    if (uploadAnySuccess) {
      toast(`成功上传 ${successCount} 个文件`, "i-upload");
    }
  }

  // 绑定文件夹选择与上传相关事件
  // 上传要把文件直接传到手机，只能在局域网里用；云端中转只转发指令。
  function cloudUploadBlocked() {
    if (!central) return false;
    toast("云端只能浏览文件，上传请在和手机同一局域网时打开手机上显示的遥控地址", "i-trash");
    return true;
  }

  $("btnUploadFolder").addEventListener("click", () => {
    if (cloudUploadBlocked()) return;
    uploadFolderGroups = [];
    $("uploadFolderInput").value = "";
    $("uploadFolderInput").click();
  });

  $("uploadFolderInput").addEventListener("change", e => {
    if (e.target.files && e.target.files.length > 0) {
      parseAndAppendFiles(e.target.files);
    }
  });

  $("btnUploadAddMoreFolders").addEventListener("click", () => {
    $("uploadMoreFolderInput").value = "";
    $("uploadMoreFolderInput").click();
  });

  $("uploadMoreFolderInput").addEventListener("change", e => {
    if (e.target.files && e.target.files.length > 0) {
      parseAndAppendFiles(e.target.files);
    }
  });

  $("btnUploadFiles").addEventListener("click", () => {
    if (cloudUploadBlocked()) return;
    $("uploadFileInput").value = "";
    $("uploadFileInput").click();
  });

  $("uploadFileInput").addEventListener("change", e => {
    if (e.target.files && e.target.files.length > 0) {
      parseAndAppendFiles(e.target.files);
    }
  });

  $("btnUploadSelectAll").addEventListener("click", () => {
    uploadFolderGroups.forEach(g => g.checked = true);
    renderUploadFolderGroups();
  });

  $("btnUploadDeselectAll").addEventListener("click", () => {
    uploadFolderGroups.forEach(g => g.checked = false);
    renderUploadFolderGroups();
  });

  $("btnUploadFolderStart").addEventListener("click", startBatchUpload);

  $("btnUploadAbort").addEventListener("click", () => {
    openConfirmModal("终止上传任务", "确定要终止正在进行的上传任务吗？", () => {
      if (uploadAbortController) {
        uploadAbortController.abort = true;
        if (uploadAbortController.xhr) {
          try { uploadAbortController.xhr.abort(); } catch (_) {}
        }
      }
    });
  });

  $("btnUploadFinish").addEventListener("click", closeUploadFolderModal);
  $("btnUploadFolderModalClose").addEventListener("click", closeUploadFolderModal);
  $("btnUploadFolderCancel").addEventListener("click", closeUploadFolderModal);

  // 支持拖拽上传至文件页面
  const viewFilesEl = $("viewFiles");
  if (viewFilesEl) {
    viewFilesEl.addEventListener("dragover", e => {
      e.preventDefault();
      e.stopPropagation();
    });
    viewFilesEl.addEventListener("drop", e => {
      e.preventDefault();
      e.stopPropagation();
      if (typeof webPlayerMode !== "undefined" && webPlayerMode) return;
      if (e.dataTransfer && e.dataTransfer.files && e.dataTransfer.files.length > 0) {
        parseAndAppendFiles(e.dataTransfer.files);
      }
    });
  }

  $("fileFilterInput")?.addEventListener("input", applyFolderLocalFilter);
  $("btnRefreshFiles").addEventListener("click", () => {
    if (typeof invalidateRemoteCacheGroup === "function") invalidateRemoteCacheGroup("files");
    fileRoots = [];
    loadFiles();
  });

