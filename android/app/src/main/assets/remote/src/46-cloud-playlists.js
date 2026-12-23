  function cloudPlaylistScope() {
    return webPlayerMode || cloudScopeActive();
  }

  function cloudPlaylistItemFromTrack(t) {
    if (!t) return null;
    const id = Number(t.id);
    if (!Number.isSafeInteger(id) || id === 0) return null;
    if (id < 0) return { id, kind: "local" };
    return {
      id,
      kind: String(t.kind || "").toLowerCase() || (String(t.source || "").includes("网易") ? "netease" : String(t.source || "").toLowerCase().includes("qobuz") ? "qobuz" : "tidal"),
      source: t.source || (t.kind === "netease" ? "网易云" : t.kind === "qobuz" ? "Qobuz" : "TIDAL"),
      title: t.title || "",
      artist: t.artist || "",
      album: t.album || "",
      duration: Number(t.duration || 0),
      cover: t.cover || "",
      audioBadge: t.audioBadge || "",
      isLocal: false,
    };
  }

  function cloudPlaylistItems(tracks) {
    const out = [];
    const seen = new Set();
    for (const t of tracks || []) {
      const item = cloudPlaylistItemFromTrack(t);
      if (item && !seen.has(item.id)) {
        seen.add(item.id);
        out.push(item);
      }
    }
    if (!out.length) throw new Error("没有可加入歌单的有效曲目");
    return out;
  }

  async function cloudPlaylistSummaries() {
    try {
      const res = await callCloud("library", { action: "playlist-summaries" });
      if (res?.ok && Array.isArray(res.playlists)) return res.playlists;
    } catch (_) {}
    const names = await cloudPlaylistNames();
    return names.map(name => ({ name, description: "", coverUrl: "", count: 0, localCount: 0, onlineCount: 0 }));
  }

  async function cloudPlaylistNames() {
    try {
      const res = await callCloud("library", { action: "playlist-summaries" });
      if (res?.ok && Array.isArray(res.playlists)) {
        return res.playlists.map(p => p.name).filter(name => name && name !== "我喜欢的" && name !== "♥ 我喜欢的音乐");
      }
    } catch (_) {}
    const res = await callCloud("profile-sync");
    if (!res?.playlists) throw new Error("无法读取云端歌单");
    return Object.keys(res.playlists).filter(name => name !== "我喜欢的" && name !== "♥ 我喜欢的音乐");
  }

  async function writeCloudPlaylist(action, name, idsOrItems = [], extra = {}) {
    if (!name || name.length > 64 || ["我喜欢的", "♥ 我喜欢的音乐"].includes(name))
      throw new Error("请输入有效的歌单名称（1–64 个字符）");
    const payload = { action, name, playlist: name, confirmed: true, ...extra };
    if (Array.isArray(idsOrItems) && idsOrItems.length && typeof idsOrItems[0] === "object") {
      payload.items = idsOrItems;
      payload.ids = idsOrItems.map(it => Number(it.id)).filter(n => Number.isSafeInteger(n) && n !== 0);
    } else {
      payload.ids = idsOrItems;
    }
    const result = await callCloud("library", payload);
    if (!result?.ok) throw new Error(result?.error || "歌单更新失败");
    invalidateCacheAfterMutation("library", { action });
    return result;
  }

  async function batchArchiveOnlineTracks(tracks, label = "歌单") {
    const online = (tracks || []).filter(t => Number(t?.id) > 0);
    if (!online.length) {
      toast("当前列表里所有曲目都已在本地曲库中", "i-info");
      return { queued: 0, skipped: 0 };
    }
    const netease = [];
    const qobuz = [];
    const tidalIds = [];
    for (const t of online) {
      const id = Number(t.id);
      const k = String(t.kind || "").toLowerCase();
      const s = String(t.source || "").toLowerCase();
      const obj = {
        id,
        title: t.title || "",
        artist: t.artist || "",
        album: t.album || "",
        duration: Number(t.duration || 0),
        cover: t.cover || "",
      };
      if (k === "netease" || s.includes("网易") || s === "netease") {
        netease.push({ ...obj, kind: "netease", source: "网易云" });
      } else if (k === "qobuz" || s.includes("qobuz")) {
        qobuz.push({ ...obj, kind: "qobuz", source: "Qobuz" });
      } else {
        tidalIds.push(id);
      }
    }
    try {
      const res = await call("download", {
        netease,
        qobuz,
        ids: tidalIds,
      });
      const queued = Number(res?.queued || 0);
      const skipped = Number(res?.skipped || 0);
      toast(`已提交「${label}」${queued} 首在线无损归档任务${skipped ? `（跳过 ${skipped} 首已存在/进行中）` : ""}，完成后自动替换为本地源`, "i-download");
      return { queued, skipped };
    } catch (err) {
      toast(`批量归档失败：${err.message}`, "i-trash");
      return { queued: 0, skipped: 0 };
    }
  }

  async function chooseCloudPlaylist(tracks) {
    try {
      const items = cloudPlaylistItems(tracks);
      const onlineN = items.filter(it => it.id > 0).length;
      const names = await cloudPlaylistNames();
      const hint = `${items.length} 首曲目${onlineN ? `（含 ${onlineN} 首在线曲目）` : ""} · 按当前顺序加入`;
      openCustomModal("加入云端歌单", hint, "", async value => {
        const name = (select.value || value || "").trim();
        if (!name) return;
        try {
          await writeCloudPlaylist("playlist-add", name, items);
          toast("已加入「" + name + "」");
          if (cloudPlaylistScope() && activeView === "library" && libraryTab === "local" && currentPlaylist === name) loadLibrary();
        } catch (err) { toast(err.message); }
      });
      const input = $("customModalInput");
      const select = document.createElement("select");
      select.id = "cloudPlaylistPicker";
      select.style.width = "100%";
      select.setAttribute("aria-label", "选择云端歌单");
      for (const name of names) select.add(new Option(name, name));
      select.add(new Option("＋ 新建云端歌单", ""));
      select.onchange = () => {
        input.style.display = select.value ? "none" : "";
        if (!select.value) input.focus();
      };
      input.before(select);
      select.onchange();
      if (select.value) select.focus();
    } catch (err) { toast(err.message); }
  }

  async function readCloudPlaylist(req, rev) {
    try {
      const detail = await callCloud("library", { action: "playlist-detail", playlist: req.playlist });
      if (rev !== libraryRevision) return {};
      if (detail?.ok && Array.isArray(detail.tracks)) {
        const q = (req.query || "").trim().toLowerCase();
        const tracks = q
          ? detail.tracks.filter(t => `${t.title || ""} ${t.artist || ""} ${t.album || ""}`.toLowerCase().includes(q))
          : detail.tracks;
        return { ...detail, tracks, total: tracks.length, next: -1 };
      }
    } catch (_) {}
    const tracks = [];
    let offset = 0;
    while (true) {
      const page = await callCloud("library", { ...req, sort: "added", includeClassical: true, offset, limit: 500 });
      if (rev !== libraryRevision) return {};
      tracks.push(...(page.tracks || []));
      if (!(page.next > offset)) return { ...page, tracks, next: -1 };
      offset = page.next;
    }
  }

  function renderHybridPlaylistBanner(detail, listEl) {
    const existing = document.getElementById("hybridPlaylistBanner");
    if (existing) existing.remove();
    if (!detail || !detail.name || detail.name === "♥ 我喜欢的音乐") return;
    const banner = document.createElement("div");
    banner.id = "hybridPlaylistBanner";
    banner.className = "hybrid-pl-banner";
    const coverSrc = detail.coverUrl
      || (detail.tracks?.[0] ? (typeof getArtworkUrl === "function" ? getArtworkUrl(detail.tracks[0], 240) : detail.tracks[0].cover) : "");
    const localN = Number(detail.localCount ?? detail.tracks?.filter(t => Number(t.id) < 0).length ?? 0);
    const onlineN = Number(detail.onlineCount ?? detail.tracks?.filter(t => Number(t.id) > 0).length ?? 0);
    const missingN = Number(detail.missingCount || 0);

    const covBox = document.createElement("div");
    covBox.className = "hybrid-pl-cover";
    if (coverSrc) {
      const img = document.createElement("img");
      img.src = coverSrc;
      img.alt = detail.name;
      covBox.appendChild(img);
    } else {
      covBox.textContent = "♪";
    }

    const meta = document.createElement("div");
    meta.className = "hybrid-pl-meta";
    const h4 = document.createElement("h4");
    h4.textContent = detail.name;
    const statTag = document.createElement("span");
    statTag.className = "badge";
    const countText = onlineN > 0 ? `本地 ${localN} · 在线 ${onlineN}` : `${localN} 首本地无损`;
    statTag.textContent = missingN > 0 ? `${countText} · ${missingN} 首待恢复` : countText;
    h4.appendChild(statTag);
    const desc = document.createElement("p");
    desc.textContent = detail.description || "支持本地无损与网易云 / TIDAL / Qobuz 在线曲目混合收藏，拖拽列表行可调整顺序。";
    meta.append(h4, desc);

    const actions = document.createElement("div");
    actions.className = "hybrid-pl-actions";

    const btnPlay = document.createElement("button");
    btnPlay.type = "button";
    btnPlay.className = "primary";
    btnPlay.innerHTML = '<svg class="icon"><use href="#i-play"/></svg> 播放全部';
    btnPlay.onclick = () => {
      if (detail.tracks?.length) playTracks(detail.tracks, false, 0);
    };
    actions.appendChild(btnPlay);

    if (onlineN > 0) {
      const btnArch = document.createElement("button");
      btnArch.type = "button";
      btnArch.className = "subtle";
      btnArch.innerHTML = `<svg class="icon"><use href="#i-download"/></svg> 一键归档 ${onlineN} 首在线无损`;
      btnArch.onclick = async () => {
        btnArch.disabled = true;
        await batchArchiveOnlineTracks(detail.tracks, detail.name);
        btnArch.disabled = false;
      };
      actions.appendChild(btnArch);
    }

    const btnEdit = document.createElement("button");
    btnEdit.type = "button";
    btnEdit.className = "ghost";
    btnEdit.textContent = "编辑简介 / 封面";
    btnEdit.onclick = () => {
      openCustomModal("编辑歌单简介", `为「${detail.name}」设置简介（封面 URL 可在下方自定义）：`, detail.description || "", async val => {
        const covVal = covInput.value.trim();
        try {
          await callCloud("library", {
            action: "playlist-update-meta",
            playlist: detail.name,
            description: val || "",
            coverUrl: covVal,
          });
          toast("歌单信息已更新");
          loadLibrary();
        } catch (err) { toast(err.message); }
      });
      const input = $("customModalInput");
      $("cloudPlaylistCoverInput")?.remove();
      const covInput = document.createElement("input");
      covInput.id = "cloudPlaylistCoverInput";
      covInput.type = "url";
      covInput.placeholder = "自定义封面图片 URL（留空自动使用首曲封面）";
      covInput.value = detail.coverUrl || "";
      covInput.style.width = "100%";
      covInput.style.marginTop = "8px";
      input.after(covInput);
    };
    actions.appendChild(btnEdit);

    banner.append(covBox, meta, actions);
    listEl.before(banner);
  }

  function enablePlaylistDragReorder(listEl, playlistName, tracks) {
    if (!listEl || !playlistName || playlistName === "♥ 我喜欢的音乐" || !Array.isArray(tracks) || tracks.length < 2) return;
    const rows = [...listEl.querySelectorAll("li.track-row")];
    if (rows.length !== tracks.length) return;
    let dragFromIdx = -1;
    rows.forEach((li, idx) => {
      li.draggable = true;
      li.classList.add("pl-draggable");
      li.dataset.plTrackId = String(tracks[idx].id);
      li.addEventListener("dragstart", e => {
        dragFromIdx = [...listEl.querySelectorAll("li.track-row")].indexOf(li);
        li.classList.add("pl-dragging");
        if (e.dataTransfer) {
          e.dataTransfer.effectAllowed = "move";
          e.dataTransfer.setData("text/plain", String(tracks[idx].id));
        }
      });
      li.addEventListener("dragend", () => {
        li.classList.remove("pl-dragging");
        listEl.querySelectorAll("li.track-row.pl-drag-over").forEach(el => el.classList.remove("pl-drag-over"));
      });
      li.addEventListener("dragover", e => {
        e.preventDefault();
        if (e.dataTransfer) e.dataTransfer.dropEffect = "move";
        li.classList.add("pl-drag-over");
      });
      li.addEventListener("dragleave", () => li.classList.remove("pl-drag-over"));
      li.addEventListener("drop", async e => {
        e.preventDefault();
        li.classList.remove("pl-drag-over");
        const curRows = [...listEl.querySelectorAll("li.track-row")];
        const targetIdx = curRows.indexOf(li);
        if (dragFromIdx < 0 || targetIdx < 0 || dragFromIdx === targetIdx) return;
        const moving = curRows[dragFromIdx];
        if (!moving) return;
        if (dragFromIdx < targetIdx) li.after(moving);
        else li.before(moving);
        const newIds = [...listEl.querySelectorAll("li.track-row")]
          .map(el => Number(el.dataset.plTrackId))
          .filter(n => Number.isSafeInteger(n) && n !== 0);
        try {
          await callCloud("library", { action: "playlist-reorder", playlist: playlistName, ids: newIds });
          toast("已更新歌单排序");
        } catch (err) {
          toast(`保存排序失败：${err.message}`, "i-trash");
        }
      });
    });
  }

  function attachCloudAlbum(tracks) {
    if (!cloudPlaylistScope() || !tracks.length) return;
    const button = document.createElement("button");
    button.id = "cloudAlbumPlaylist";
    button.className = "subtle";
    button.textContent = "整张加入云端歌单";
    button.onclick = () => chooseCloudPlaylist(tracks);
    $("btnDetailShuffle").after(button);
  }

  if (unifiedPage || webPlayerMode) {
    $("tabNavPlaylists").hidden = false;
    $("tabNavPlaylists").onclick = () => homeLibrary("playlists");
  }
