  // Compact catalogue rows refer to a particular recording, including when
  // the label, performer or resolution filter overrides a saved preference.
  function classicalRecordingTracks(work, detail) {
    const versions = detail?.performances || [];
    if (work.recordingKey) {
      return versions.find(p => p.recordingKey === work.recordingKey)?.tracks || [];
    }
    const match = work.primaryAlbumKey
      ? versions.find(p => p.albumKey === work.primaryAlbumKey)
      : versions[0];
    return match?.tracks || [];
  }

  function orderedClassicalWorks(works, sort) {
    const rows = [...works];
    switch (sort) {
      case "title":
        return rows.sort((a, b) => a.title.localeCompare(b.title, "zh-CN", { numeric: true }));
      case "preferred":
        return rows.sort((a, b) => Number(!!b.preferredAlbumKey) - Number(!!a.preferredAlbumKey));
      case "duration":
        return rows.sort((a, b) => (a.duration || Infinity) - (b.duration || Infinity));
      case "versions":
        return rows.sort((a, b) => b.versionCount - a.versionCount);
      default:
        return rows;
    }
  }

  async function playClassicalWork(button, resolveWork, validate) {
    if (button.disabled) return;
    button.disabled = true;
    button.setAttribute("aria-busy", "true");
    try {
      const work = await resolveWork();
      if (!work?.key) throw new Error("没有可播放的作品");
      const detail = await call("library", { action: "classical", workKey: work.key });
      const tracks = classicalRecordingTracks(work, detail);
      if (!tracks.length) throw new Error("录音已不可用，请刷新曲库");
      if (validate && !validate(detail, tracks)) throw new Error("推荐录音的曲目或署名有变，请在下方选择录音");
      await playTracks(tracks, false, 0);
    } catch (e) {
      toast(e.message || "作品载入失败", "i-info");
    } finally {
      button.disabled = false;
      button.removeAttribute("aria-busy");
    }
  }

  function classicalDuration(seconds) {
    if (!(seconds > 0)) return "";
    seconds = Math.round(seconds);
    const hours = Math.floor(seconds / 3600);
    return hours ? hours + ":" + (clock(seconds % 3600) || "00:00").padStart(5, "0") : clock(seconds);
  }

  function classicalWorkToolbar(works) {
    const bar = document.createElement("div");
    bar.className = "work-toolbar";
    const count = document.createElement("span");
    count.textContent = works.length + " 部作品";
    const sort = document.createElement("select");
    sort.setAttribute("aria-label", "作品排序");
    const options = [["", "默认排序"], ["title", "作品名称"], ["versions", "录音版本最多"]];
    if (works.some(w => w.duration)) options.push(["duration", "时长从短到长"]);
    if (classicalWebState.sort === "preferred" || works.some(w => w.preferredAlbumKey)) options.push(["preferred", "首选录音在前"]);
    for (const [value, label] of options) sort.add(new Option(label, value, false, classicalWebState.sort === value));
    sort.onchange = () => {
      classicalWebState.sort = sort.value;
      loadLibrary();
    };
    bar.append(count, sort);
    return bar;
  }

  function showClassicalWork(work, recordingStart = "") {
    classicalWebState.workKey = work.key;
    classicalWebState.recordingStart = String(recordingStart || "");
    loadLibrary();
  }

  // Manual browsing only. Remember the selected work when returning from details.
  let spotlightKey = "";
  function classicalSpotlight(works, openComposer) {
    const section = document.createElement("section");
    section.className = "classical-spotlight";
    section.setAttribute("aria-label", "馆藏选听");
    section.innerHTML = `
      <div class="spotlight-copy" aria-live="polite">
        <div class="spotlight-caption"></div>
        <h3><button type="button"></button></h3>
        <div class="spotlight-meta"></div>
      </div>
      <div class="spotlight-actions">
        <button type="button" class="primary"><svg class="icon"><use href="#i-play"/></svg>播放录音</button>
        <button type="button" class="spotlight-detail"></button>
      </div>
      <button type="button" class="spotlight-art"></button>
      <div class="spotlight-pager">
        <button type="button" class="icon-btn" aria-label="上一部"><svg class="icon"><use href="#i-back"/></svg></button>
        <span></span>
        <button type="button" class="icon-btn" aria-label="下一部"><svg class="icon"><use href="#i-back"/></svg></button>
      </div>`;
    const find = selector => section.querySelector(selector);
    const art = find(".spotlight-art");
    const play = find("button.primary");
    const pager = find(".spotlight-pager");
    pager.hidden = works.length < 2;
    const render = index => {
      const w = works[index];
      spotlightKey = w.key;
      const composer = document.createElement("button");
      composer.type = "button";
      composer.textContent = splitBilingualName(w.composer).primary;
      composer.onclick = () => openComposer({ key: w.composerKey });
      composer.disabled = !w.composerKey;
      find(".spotlight-caption").replaceChildren("馆藏选听", composer);
      const title = find("h3 button");
      title.textContent = guideDisplayTitle(w);
      title.title = w.title;
      const meta = find(".spotlight-meta");
      meta.textContent = meta.title = [w.rehearsal && "排练", w.movementCount && w.movementCount + " 轨", classicalDuration(w.duration), w.performerLine].filter(Boolean).join(" · ");
      const detail = find(".spotlight-detail");
      detail.textContent = w.versionCount > 1 ? "对比 " + w.versionCount + " 个版本" : "查看乐章";
      detail.onclick = title.onclick = art.onclick = () => showClassicalWork(w);
      play.onclick = () => playClassicalWork(play, () => w);
      art.setAttribute("aria-label", "查看作品 " + w.title);
      art.replaceChildren(shelfCover(w.cover, w.title, false));
      if (w.otherCover) art.appendChild(shelfCover(w.otherCover, w.title, false));
      pager.querySelector("span").textContent = (index + 1) + " / " + works.length;
      pager.firstElementChild.onclick = () => render((index + works.length - 1) % works.length);
      pager.lastElementChild.onclick = () => render((index + 1) % works.length);
    };
    render(Math.max(0, works.findIndex(w => w.key === spotlightKey)));
    return section;
  }

  function renderClassicalStage(track, fallbackTitle) {
    const composer = $("stageComposer");
    const movement = $("stageMovement");
    const versions = $("stageVersions");
    const work = track?.workKey && track.workTitle;
    $("trackTitle").textContent = work || fallbackTitle;
    composer.hidden = !work || !track.composer;
    movement.hidden = !work || !track.movementLabel || track.movementLabel === work;
    versions.hidden = !work;
    if (!work) return;
    function browse(params) {
      restoreClassicalRoute(new URLSearchParams({ sub: "works", ...params }));
      libraryTab = "classical";
      showView("library");
    }
    composer.textContent = track.composer || "";
    composer.disabled = !track.composerKey;
    composer.onclick = () => browse({ composerKey: track.composerKey });
    const expected = guideEntryForRecording({ key: track.workKey, title: track.workTitle })?.work.movements;
    const part = expected && describeClassicalMovement(track);
    const ordinal = part && part.number <= expected && track.movementCount <= expected && part.number;
    const position = track.movementCount > 1 && track.movementIndex
      ? (expected ? "音轨 " : "") + track.movementIndex + " / " + track.movementCount + " · " : "";
    movement.textContent = ordinal
      ? ordinal + " / " + expected + " · " + (part.label || track.movementLabel || "")
      : position + (track.movementLabel || "");
    versions.textContent = track.versionCount > 1 ? "对比 " + track.versionCount + " 个录音版本" : "查看作品与乐章";
    versions.onclick = () => browse({ workKey: track.workKey });
  }
