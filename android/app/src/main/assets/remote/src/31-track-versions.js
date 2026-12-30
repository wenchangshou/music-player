  // Local IDs are only comparable inside the same server account. In
  // particular, a paired device can have a different song with the same ID.
  function serverSongSearch() {
    return webPlayerMode || cloudScopeActive();
  }

  function groupLocalSongSearch(request) {
    if (request.action === "local" && request.query?.trim() && !Number(request.category)
        && !request.playlist && !request.group && !request.groupKey && serverSongSearch()) {
      request.groupVersions = true;
    }
  }

  function versionRowsChanged(previous, next) {
    return previous?.length !== next.length || next.some((track, i) => previous[i].id !== track.id
      || previous[i].versionCount !== track.versionCount);
  }

  // Replay just the loaded pages of a live song search. Changing the query,
  // filters, provider, account or navigating away invalidates these callbacks.
  function watchLibraryVersionResults(request, result, rev) {
    const state = personalAccount();
    const toggle = $("toggleTrackVersions");
    if (toggle && (state.versionIndex || result.tracks?.some(t => t.versionCount != null))) {
      const expanded = !request.groupVersions;
      toggle.hidden = false;
      toggle.textContent = expanded ? "合并同曲版本" : "显示所有版本";
      toggle.setAttribute("aria-pressed", String(expanded));
      toggle.onclick = () => {
        if (state !== personalAccount() || rev !== libraryRevision) return;
        state.expandedVersionQuery = expanded ? "" : request.query;
        loadLibrary();
      };
      const added = $("localSort").querySelector('option[value="added"]');
      if (added) added.textContent = "按相关度与偏好";
      // Restore the ordinary sort labels when the user leaves song search.
      delete $("localSort").dataset.sortSig;
    }
    const pages = request.offset && state.versionPages || [];
    pages.push({ request, tracks: result.tracks || [] });
    state.versionPages = pages;
    state.refreshLibraryVersions = async valid => {
      const current = () => valid() && rev === libraryRevision && activeView === "library"
        && libraryTab === "local" && localSubCat === "songs" && !currentPlaylist
        && !lyricsMissingOnly && !currentCollection && !detailStack.length && serverSongSearch()
        && $("librarySearchInput").value.trim() === request.query;
      if (!current()) return;
      const updated = [];
      for (const page of pages) {
        const response = await call("library", page.request);
        if (!current() || !Array.isArray(response.tracks)) return;
        updated.push(response);
      }
      if (!updated.some((response, i) => versionRowsChanged(pages[i].tracks, response.tracks))) return;
      updated.forEach((response, i) => {
        pages[i].tracks = response.tracks;
        renderTrackRows(response.tracks, $("libraryTrackList"), i > 0);
      });
      const last = updated.at(-1);
      libraryNext = last.next ?? -1;
      $("btnLibMore").hidden = libraryNext < 0;
      if (last.total != null) $("libraryCountText").textContent = (hasActiveLocalFilters() ? "筛选结果 " : "共 ") + last.total + " 首";
    };
  }

  function watchGlobalVersionResults(request, rev, update) {
    const state = personalAccount();
    state.refreshSearchVersions = async valid => {
      if (activeView !== "search") {
        state.deferredVersionSearch = () => state.refreshSearchVersions(valid).catch(() => {});
        return;
      }
      state.deferredVersionSearch = null;
      const current = () => valid() && rev === searchRevision && activeView === "search" && !searchDetail
        && serverSongSearch() && $("globalSearchInput").value.trim() === request.query;
      if (!current()) return;
      const response = await call("library", request);
      if (current() && Array.isArray(response.tracks)) update(response.tracks);
    };
  }

  function trackVersionInfo(track) {
    const id = personalTrackId(track);
    if (!id || (track.kind && !["local", "cloud"].includes(track.kind))) return { count: 0 };
    const group = personalAccount().versionIndex?.get(id);
    const preferredId = Number(group?.preferredId ?? track.preferredId ?? (track.isPreferredVersion ? id : 0));
    return { count: group?.ids.length ?? Number(track.versionCount || 0), preferredId, selected: preferredId === id };
  }

  const versionButtons = new WeakMap();
  function paintVersionButton(button, track) {
    const { count, selected } = trackVersionInfo(track);
    button.hidden = count < 2;
    button.replaceChildren(...(selected ? [homeText("span", "偏爱")] : []), count + " 版");
    button.classList.toggle("is-preferred", selected);
    button.title = "显示所有版本（" + count + "）" + (selected ? " · 当前为偏爱" : "");
    button.setAttribute("aria-label", [track.title, button.title].filter(Boolean).join(" · "));
  }

  function appendVersionButton(parent, track) {
    if (trackVersionInfo(track).count < 2) return;
    const state = personalAccount();
    const button = homeButton("", event => {
      event.stopPropagation();
      if (state === personalAccount()) openTrackVersions(track);
    }, "ghost track-version-button");
    button.setAttribute("aria-haspopup", "dialog");
    button.dataset.trackVersion = String(personalTrackId(track));
    versionButtons.set(button, { state, track });
    paintVersionButton(button, track);
    parent.append(button);
  }

  function syncTrackVersionIndex(state, result) {
    if (!Array.isArray(result.versionGroups)) return;
    const index = new Map();
    for (const group of result.versionGroups) {
      for (const id of group.ids) index.set(Number(id), group);
    }
    const changed = !state.versionIndex || state.versionRevision !== result.personalRevision;
    state.versionIndex = index;
    state.versionRevision = result.personalRevision;
    for (const button of document.querySelectorAll("[data-track-version]")) {
      const item = versionButtons.get(button);
      if (item?.state === state) paintVersionButton(button, item.track);
    }
    const picker = state.versionPicker;
    if (picker && !picker.saving && picker.preferredId !== index.get(picker.id)?.preferredId) picker.refresh();
    if (!changed) return;
    const token = state.versionRefresh = {};
    const valid = () => state === personalAccount() && token === state.versionRefresh;
    // A temporary search failure must not clear a working list.
    state.refreshLibraryVersions?.(valid).catch(() => {});
    state.refreshSearchVersions?.(valid).catch(() => {});
    if ($("quickSearchModal")?.hidden === false) runQuickSearch($("quickSearchInput").value, true);
  }

  async function savePreferredVersion(state, id, preferred) {
    if (state !== personalAccount() || !(id < 0) || state.pending.has(id)) return;
    state.pending.add(id);
    try {
      const result = await personalRequest(state, "preferred-version", { id, preferred });
      if (state !== personalAccount()) return;
      if (!result?.ok || !Array.isArray(result.tracks) || result.preferredId !== (preferred ? id : 0)) {
        throw new Error(result?.error || "服务器未确认偏爱版本");
      }
      state.version++;
      smartPlaylistsCache = [];
      return result;
    } finally {
      state.pending.delete(id);
    }
  }

  async function openTrackVersions(track) {
    const state = personalAccount();
    const id = personalTrackId(track);
    if (!id || trackVersionInfo(track).count < 2) return;
    state.dialog?.close();
    const dialog = state.dialog = document.createElement("dialog");
    const picker = state.versionPicker = { id, refresh };
    const current = () => state === personalAccount() && state.versionPicker === picker && dialog.open;
    const quick = $("quickSearchModal")?.hidden === false;
    const search = quick ? $("quickSearchInput").value.trim() : activeView === "search"
      || (activeView === "library" && $("librarySearchInput")?.value.trim());
    dialog.className = "personal-feedback track-versions-dialog";
    dialog.setAttribute("aria-label", "所有版本");
    const header = document.createElement("header");
    const title = document.createElement("span");
    title.append(homeText("strong", track.title || "未命名曲目"), homeText("small", track.artist || "所有版本"));
    const close = homeButton("", () => dialog.close(), "icon-btn", "close");
    close.setAttribute("aria-label", "关闭版本选择");
    header.append(title, close);
    const status = document.createElement("small");
    status.textContent = "正在查找所有版本…";
    status.setAttribute("role", "status");
    const list = document.createElement("div");
    list.className = "track-versions-list";
    dialog.append(header, status, list);
    dialog.onkeydown = event => event.stopPropagation();
    dialog.onclick = event => {
      if (event.target !== dialog) return;
      const box = dialog.getBoundingClientRect();
      if (event.clientX < box.left || event.clientX > box.right || event.clientY < box.top || event.clientY > box.bottom) dialog.close();
    };
    dialog.onclose = () => {
      if (state.dialog === dialog) state.dialog = null;
      if (state.versionPicker === picker) state.versionPicker = null;
      dialog.remove();
    };
    document.body.append(dialog);
    dialog.showModal();

    async function refresh() {
      const request = picker.request = {};
      try {
        const result = await personalRequest(state, "track-versions", { id });
        if (current() && request === picker.request) render(result);
      } catch (err) {
        if (current() && request === picker.request) status.textContent = err.message || "无法获取版本列表";
      }
    }

    async function save(versionId, preferred) {
      if (!current() || picker.saving) return;
      if (state.pending.has(versionId)) {
        status.textContent = "正在保存这首歌的偏好，请稍后再试";
        return;
      }
      picker.saving = true;
      picker.request = null;
      for (const button of list.querySelectorAll("button")) button.disabled = true;
      try {
        const result = await savePreferredVersion(state, versionId, preferred);
        if (!result) return;
        if (current()) render(result);
        const host = activeView === "home" && $("homeDiscoverBody")?.querySelector(".personal-home");
        try {
          if (host) await loadPersonalHome(host, true, true);
          else await readPersonalHome(state);
        } catch {
          if (current()) status.textContent = "已保存，请刷新列表以同步偏爱版本";
        }
      } catch (err) {
        if (current()) {
          await refresh();
          if (current()) status.textContent = err.message || "未能更新偏爱版本";
        }
      } finally {
        picker.saving = false;
        if (current()) for (const button of list.querySelectorAll("button")) button.disabled = false;
      }
    }

    function render(result) {
      const tracks = result.tracks?.filter(item => personalTrackId(item));
      if (!tracks?.length) throw new Error(result.error || "暂无可用版本");
      picker.preferredId = result.preferredId;
      status.textContent = tracks.length + " 个版本 · " + (result.preferredId ? "已设置偏爱" : "自动选择版本") + "，单独播放不会更改偏爱";
      const focusId = document.activeElement?.dataset?.preferId;
      const rows = tracks.map(item => {
        const versionId = personalTrackId(item);
        const chosen = versionId === result.preferredId;
        const row = document.createElement("div");
        row.className = "track-version-row";
        const play = homeButton("", () => {
          if (!current()) return;
          dialog.close();
          if (quick) closeQuickSearchModal();
          playTracks([item], false, 0, "", search ? "search" : "");
        }, "ghost version-play", "play");
        const text = document.createElement("span");
        const label = item.versionLabel || item.title || "未命名版本";
        const detail = [item.album, item.year, item.audioBadge || item.audioSummary,
          item.duration > 0 && formatTime(item.duration)].filter(part => part && !label.includes(String(part))).join(" · ");
        text.append(homeText("strong", label));
        if (detail) text.append(homeText("small", detail));
        play.append(text);
        play.setAttribute("aria-label", "播放 " + label + " " + detail);
        const prefer = homeButton(chosen ? "取消偏爱" : "设为偏爱", () => save(versionId, !chosen), "subtle version-prefer");
        prefer.dataset.preferId = String(versionId);
        prefer.setAttribute("aria-pressed", String(chosen));
        row.append(play);
        if (tracks.length > 1) row.append(prefer);
        return row;
      });
      list.replaceChildren(...rows);
      if (focusId) list.querySelector('[data-prefer-id="' + focusId + '"]')?.focus({ preventScroll: true });
    }
    await refresh();
  }
