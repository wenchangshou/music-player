  // --- Downloads (the device's download tasks) ---
  const DL_ACTIVE = new Set(["queued", "preparing", "transferring", "waiting"]);
  const DL_RUNNING = new Set(["transferring", "preparing"]);
  const DL_LABELS = { queued: "排队中", preparing: "准备中", transferring: "下载中", waiting: "等待网络",
    complete: "已完成", failed: "失败", cancelled: "已取消" };

  function dlJobRank(job) {
    if (job.state === "transferring") return 0;
    if (job.state === "preparing") return 1;
    if (job.state === "queued" || job.state === "waiting") return 2;
    if (job.state === "failed" || job.state === "cancelled") return 3;
    return 4;
  }

  function dlJobPriority(job) {
    return job.state === "queued" ? (Number(job.priority) || 0) : 0;
  }

  function dlGroupRank(members) {
    let best = 4;
    for (const job of members) {
      const rank = dlJobRank(job);
      if (rank < best) best = rank;
      if (best === 0) break;
    }
    return best;
  }

  function dlGroupPriority(members) {
    let best = 0;
    for (const job of members) {
      const pri = dlJobPriority(job);
      if (pri > best) best = pri;
    }
    return best;
  }
  // Why a download failed, as the phone classifies it ("failure"), and the fix each suggests.
  const DL_FAILURES = { quality: "音质不满足", member: "需会员或权限", unavailable: "无版权或不可用", other: "其他原因" };
  let dlFilter = "all";
  let dlLimit = webPlayerMode ? 2000 : 300;
  let dlFlatRenderCap = 250;
  let dlData = null;
  let dlBusy = false;
  let dlPendingReload = false;
  let dlTimer = null;
  const dlSelected = new Set();

  function dlMatches(job) {
    if (dlFilter === "active") return DL_ACTIVE.has(job.state);
    if (dlFilter === "failed") return job.state === "failed" || job.state === "cancelled";
    if (dlFilter === "complete") return job.state === "complete";
    return true;
  }

  function mb(bytes) {
    return (bytes / 1048576).toFixed(1);
  }

  function dlStatus(job) {
    const label = DL_LABELS[job.state] || job.state;
    if (job.state === "failed") {
      const kind = job.diagnosis || DL_FAILURES[job.failure];
      return `${label}${kind ? `（${kind}）` : ""}：${job.error || "未知错误"}`;
    }
    if (job.state === "complete") return [label, job.resolution, job.total > 0 ? `${mb(job.total)} MB` : ""].filter(Boolean).join(" · ");
    return job.error && job.state === "waiting" ? `${label}：${job.error}` : label;
  }

  let dlAutoRefresh = true;
  try { dlAutoRefresh = localStorage.getItem("dl-auto-refresh") !== "0"; } catch (_) {}

  function syncDlAutoRefreshBtn() {
    const btn = $("btnDlAutoRefresh");
    if (!btn) return;
    btn.setAttribute("aria-pressed", String(dlAutoRefresh));
    const txt = $("dlAutoRefreshText");
    if (txt) txt.textContent = dlAutoRefresh ? "自动刷新: 开" : "自动刷新: 关";
  }

  function scheduleDownloads() {
    clearTimeout(dlTimer);
    dlTimer = null;
    if (!dlAutoRefresh) return;
    const busy = Boolean(lastState?.downloadsActive) || Boolean(dlData?.expanding?.active) || Boolean(dlData && dlData.jobs.some(job => DL_ACTIVE.has(job.state)));
    if (document.hidden && !busy) return;
    // 进行中任务：在下载管理页 1.2s 高频刷新实时速率与进度条，后台 3.5s 刷新角标；
    // 空闲时若停留在 Web 端下载管理页，每 3.5s 轻量轮询以便实时感知 MCP / 跨端新增任务。
    const watchIdleView = isStreamingServerMode() && activeView === "downloads" && !document.hidden;
    if (!busy && !watchIdleView) return;
    const delay = busy
      ? (activeView === "downloads" ? (isStreamingServerMode() ? 1200 : 2000) : 3500)
      : 3500;
    dlTimer = setTimeout(() => loadDownloads(), delay);
  }

  async function downloadsCall(action, fields = {}) {
    if (Array.isArray(fields.ids) && fields.ids.length > 80) {
      const allIds = fields.ids;
      let lastReply = null;
      let totalSkipped = 0;
      let totalQueued = 0;
      let totalRepaired = 0;
      for (let i = 0; i < allIds.length; i += 80) {
        const chunk = allIds.slice(i, i + 80);
        lastReply = await call("downloads", { action, limit: dlLimit, ...fields, ids: chunk });
        if (lastReply) {
          totalSkipped += lastReply.skipped || 0;
          totalQueued += lastReply.queued || 0;
          totalRepaired += lastReply.repaired || 0;
        }
      }
      return lastReply ? { ...lastReply, skipped: totalSkipped, queued: totalQueued, repaired: totalRepaired } : {};
    }
    return call("downloads", { action, limit: dlLimit, ...fields });
  }

  async function loadDownloads(reply) {
    if (auditAccount !== key || auditTarget !== device) {
      auditAccount = key; auditTarget = device;
      auditAlbums = [];
      $("dlAudit").open = false;
      $("auditRows").replaceChildren();
      $("auditCount").textContent = "";
      $("auditSearch").value = "";
      $("auditExport").onclick = null;
      $("auditExport").disabled = true;
    }
    if (!reply && dlBusy) {
      dlPendingReload = true;
      return;
    }
    try {
      if (!reply) {
        dlBusy = true;
        reply = await downloadsCall("list");
      }
      dlData = { ...reply, jobs: reply.jobs || [] };
      if (reply.settings && typeof syncWebDownloadSettingsUI === "function") {
        syncWebDownloadSettingsUI(reply.settings);
      }
      trackSpeeds(dlData.jobs);
      renderDownloads();
    } catch (err) {
      if (activeView === "downloads") {
        $("dlSummary").textContent = `读取下载任务失败：${err.message}`;
      }
    } finally {
      dlBusy = false;
      if (dlPendingReload) {
        dlPendingReload = false;
        setTimeout(() => loadDownloads(), 150);
      } else {
        scheduleDownloads();
      }
    }
  }

  // Rate estimates are valid only within one byte-transfer phase.
  const dlSpeeds = new Map();
  const dlInfo = new Map();
  const dlExpanded = new Set();
  const dlGroupOpen = new Map();
  let dlGrouped = true;
  try { dlGrouped = localStorage.getItem("dl-grouped") !== "0"; } catch (_) {}

  function dlTransferKind(job) {
    if (job.state !== "transferring" || (job.total > 0 && job.bytes >= job.total)) return null;
    if (job.stage === "uploading") return "write";
    return !job.stage || job.stage === "downloading" ? "download" : null;
  }

  function trackSpeeds(jobs) {
    const now = performance.now();
    const seen = new Set();
    for (const job of jobs) {
      const kind = dlTransferKind(job);
      if (!kind) continue;
      seen.add(job.id);
      const prev = dlSpeeds.get(job.id);
      const bytes = Number(job.bytes || 0);
      let rate = null;
      if (prev && prev.kind === kind && bytes >= prev.bytes) {
        if (now - prev.at <= 300) continue;
        const instant = (bytes - prev.bytes) / ((now - prev.at) / 1000);
        rate = prev.rate == null ? instant : prev.rate * 0.5 + instant * 0.5;
      }
      dlSpeeds.set(job.id, { kind, bytes, at: now, rate });
    }
    for (const id of [...dlSpeeds.keys()]) if (!seen.has(id)) dlSpeeds.delete(id);
  }

  function speedText(rate) {
    if (rate == null) return "";
    return rate >= 1048576 ? `${(rate / 1048576).toFixed(1)} MB/s` : `${Math.round(rate / 1024)} KB/s`;
  }

  function sizeText(bytes) {
    if (!(bytes > 0)) return "";
    return bytes >= 1073741824 ? `${(bytes / 1073741824).toFixed(2)} GB` : `${mb(bytes)} MB`;
  }

  function durationText(seconds) {
    if (!(seconds > 0)) return "";
    const s = Math.round(seconds);
    return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, "0")}`;
  }

  function dlStageLabel(job) {
    if (job.state === "preparing") return "准备解析中";
    if (job.state === "transferring") {
      switch (job.stage || "downloading") {
        case "resolving": return "准备解析中";
        case "uploading": return dlTransferKind(job) ? "写入音频" : "正在保存文件";
        case "sidecars": return "处理封面和歌词";
        case "database": return "写入曲库";
        case "indexing": return "更新索引";
        case "tagging": return "写入标签中";
        case "remuxing": return "封装无损中";
        case "downloading": return dlTransferKind(job) ? "下载中" : "下载收尾中";
        default: return "处理中";
      }
    }
    return DL_LABELS[job.state] || job.state;
  }

  function dlJobSpeed(job) {
    const kind = dlTransferKind(job);
    if (!kind) return null;
    if (Number(job.speedBps) > 0) return Number(job.speedBps);
    const local = dlSpeeds.get(job.id);
    return local?.kind === kind && local.rate > 0 ? local.rate : null;
  }

  function dlRateSummary(jobs, queue) {
    // Old queues had a single mixed speedBps, so derive both rates from their jobs.
    let download = 0, write = 0;
    if (queue?.downloadBps == null || queue.writeBps == null) {
      for (const job of jobs) {
        const kind = dlTransferKind(job);
        if (kind === "write") write += dlJobSpeed(job) || 0;
        if (kind === "download") download += dlJobSpeed(job) || 0;
      }
    }
    download = queue?.downloadBps ?? download;
    write = queue?.writeBps ?? write;
    return [download > 0 ? `下载 ${speedText(download)}` : "", write > 0 ? `写入 ${speedText(write)}` : ""]
      .filter(Boolean).join(" · ");
  }

  function dlProgressText(job) {
    const kind = dlTransferKind(job);
    if (!kind) return "";
    const bytes = Number(job.bytes || 0);
    const rate = dlJobSpeed(job);
    const parts = [];
    if (job.total > 0) {
      parts.push(`${Math.max(0, Math.floor(bytes * 100 / job.total))}%`, `${mb(bytes)} / ${mb(job.total)} MB`);
    } else if (bytes > 0) parts.push(`${kind === "write" ? "已写入" : "已下载"} ${mb(bytes)} MB`);
    if (rate != null) parts.push(speedText(rate));
    if (rate > 0 && job.total - bytes >= rate) parts.push(`剩余 ${durationText((job.total - bytes) / rate)}`);
    return parts.join(" · ");
  }

  function dlStatusText(job) {
    if (job.state === "transferring") {
      const progress = dlProgressText(job);
      const lbl = dlStageLabel(job);
      return progress ? `${lbl} · ${progress}` : lbl;
    }
    if (job.state === "queued" && Number(job.priority) > 0) return "排队中 · 已置顶";
    return dlStatus(job);
  }

  function dlDetails(job) {
    const info = dlInfo.get(job.id);
    const box = document.createElement("dl");
    box.className = "dl-details";
    const add = (label, value) => {
      if (value === undefined || value === null || value === "") return;
      const dt = document.createElement("dt");
      dt.textContent = label;
      const dd = document.createElement("dd");
      dd.textContent = String(value);
      box.append(dt, dd);
    };
    if (!info) {
      add("详情", "正在读取…");
      return box;
    }
    if (info.error && !info.id) {
      add("详情", info.error);
      return box;
    }
    const ext = (info.name || "").includes(".") ? info.name.split(".").pop().toUpperCase() : "";
    const sample = info.sampleRate ? `${info.bitDepth ? info.bitDepth + " bit / " : ""}${(info.sampleRate / 1000).toFixed(1)} kHz` : "";
    add("版本", info.version);
    add("文件名", info.exists === false ? "文件已不存在" : info.name);
    add("位置", info.path);
    add("保存目录", info.folder);
    add("格式", [ext, info.mime].filter(Boolean).join(" · "));
    add("码率", info.bitrate ? `${Math.round(info.bitrate / 1000)} kbps` : "");
    add("采样", sample);
    add("时长", durationText(info.duration));
    add("大小", sizeText(info.size || (info.total > 0 ? info.total : 0)));
    add("下载音质", [info.resolution, info.verifiedLossless ? "已校验无损" : "", info.adopted ? "使用手机上已有的文件" : ""].filter(Boolean).join(" · "));
    add("专辑", [info.album, info.albumArtist].filter(Boolean).join(" · "));
    add("曲目", info.number ? `${info.volumes > 1 ? `第 ${info.disc} 碟 ` : ""}第 ${info.number} 首` : "");
    add("发行", info.date);
    add("来源", `${info.source} · 曲目 ${info.track}`);
    if (info.nativeId) add("平台曲目 ID", info.nativeId);
    if (info.diagnosis) add("诊断", info.diagnosis);
    if (info.error) add("错误", info.error);
    if (info.attempts > 1) add("尝试次数", info.attempts);
    return box;
  }

  async function loadDownloadInfo(id) {
    try {
      const reply = await downloadsCall("info", { ids: [id] });
      dlInfo.set(id, reply.info);
    } catch (err) {
      dlInfo.set(id, { error: err.message });
    }
    renderDownloads();
  }

  const dlTrackDOM = new Map();
  const dlGroupDOM = new Map();

  function createDlTrackRow(job) {
    const li = document.createElement("li");
    li.className = "dl-track-row";
    li.dataset.id = job.id;

    const box = document.createElement("input");
    box.type = "checkbox";
    box.setAttribute("aria-label", "选择曲目");
    box.addEventListener("change", () => {
      if (box.checked) dlSelected.add(job.id); else dlSelected.delete(job.id);
      renderBatchBar();
    });
    li.appendChild(box);

    const thumb = document.createElement("div");
    thumb.className = "dl-track-thumb";
    const img = document.createElement("img");
    img.alt = "";
    img.hidden = true;
    thumb.appendChild(img);
    li.appendChild(thumb);

    const main = document.createElement("div");
    main.className = "dl-track-main";
    main.title = "查看文件技术信息";

    const header = document.createElement("div");
    header.className = "dl-track-header";
    const title = document.createElement("span");
    title.className = "dl-track-title";
    header.appendChild(title);
    const version = document.createElement("span");
    version.className = "dl-version";
    version.hidden = true;
    header.appendChild(version);
    main.appendChild(header);

    const sub = document.createElement("div");
    sub.className = "dl-track-sub";
    const sourcePill = document.createElement("span");
    sourcePill.className = "dl-pill";
    sub.appendChild(sourcePill);
    const qualityPill = document.createElement("span");
    qualityPill.className = "dl-pill";
    qualityPill.hidden = true;
    sub.appendChild(qualityPill);
    const meta = document.createElement("span");
    sub.appendChild(meta);
    main.appendChild(sub);

    const status = document.createElement("div");
    status.className = "dl-status-line";
    main.appendChild(status);

    const streamBar = document.createElement("div");
    streamBar.className = "dl-stream-bar";
    streamBar.hidden = true;
    const streamFill = document.createElement("div");
    streamFill.className = "dl-stream-fill";
    streamBar.appendChild(streamFill);
    main.appendChild(streamBar);

    main.addEventListener("click", () => {
      if (dlExpanded.has(job.id)) dlExpanded.delete(job.id);
      else {
        dlExpanded.add(job.id);
        loadDownloadInfo(job.id);
      }
      renderDownloads();
    });
    li.appendChild(main);

    const actions = document.createElement("div");
    actions.className = "dl-track-actions";
    li.appendChild(actions);

    return { root: li, box, thumb, img, title, version, sourcePill, qualityPill, meta, status, streamBar, streamFill, actions, detailsBox: null, lastState: null };
  }

  function updateDlTrackRow(record, job, isGrouped) {
    if (record.box.checked !== dlSelected.has(job.id)) {
      record.box.checked = dlSelected.has(job.id);
    }
    const displayTitle = job.title || `曲目 ${job.track}`;
    if (record.title.textContent !== displayTitle) record.title.textContent = displayTitle;

    if (job.version && !displayTitle.includes(job.version)) {
      record.version.textContent = ` (${job.version})`;
      record.version.hidden = false;
    } else {
      record.version.hidden = true;
    }

    const coverUrl = job.cover ? getArtworkUrl(job.cover, 120) : (job.track && job.source === "本地音乐" ? `/api/artwork/${job.track}` : "");
    applyArtwork(record.thumb, record.img, coverUrl, job.title || job.artist);

    const srcName = job.source || "TIDAL";
    if (record.sourcePill.textContent !== srcName) {
      record.sourcePill.textContent = srcName;
      record.sourcePill.className = "dl-pill " + (srcName === "网易云" ? "dl-pill-source-netease" : "dl-pill-source-tidal");
    }

    const qual = (job.resolution && job.state !== "complete" ? job.resolution : job.quality) || "";
    if (record.qualityPill.textContent !== qual) {
      record.qualityPill.textContent = qual;
      record.qualityPill.hidden = !qual;
      if (qual.includes("Hi-Res") || qual.includes("HI_RES") || qual.includes("192") || qual.includes("96")) {
        record.qualityPill.className = "dl-pill dl-pill-quality-hires";
      } else if (qual.includes("无损") || qual.includes("LOSSLESS") || qual.includes("FLAC")) {
        record.qualityPill.className = "dl-pill dl-pill-quality-lossless";
      } else {
        record.qualityPill.className = "dl-pill dl-pill-quality-standard";
      }
    }

    const parts = [job.artist, isGrouped ? "" : job.album].filter(Boolean);
    const metaText = parts.join(" · ");
    if (record.meta.textContent !== metaText) record.meta.textContent = metaText;

    const st = dlStatusText(job);
    if (record.status.textContent !== st) record.status.textContent = st;
    const statusCls = "dl-status-line " + (job.state || "");
    if (record.status.className !== statusCls) record.status.className = statusCls;

    if (dlTransferKind(job) && job.total > 0) {
      record.streamBar.hidden = false;
      const pct = Math.max(0, (job.bytes || 0) * 100 / job.total);
      record.streamFill.style.width = pct + "%";
    } else {
      record.streamBar.hidden = true;
    }

    if (record.lastState !== job.state) {
      record.actions.replaceChildren();
      const historyButton = document.createElement("button");
      historyButton.type = "button";
      historyButton.className = "ghost";
      historyButton.textContent = "下载日志";
      historyButton.onclick = e => { e.stopPropagation(); showDownloadHistory(job); };
      record.actions.append(historyButton);
      if (job.state === "failed") {
        const diag = document.createElement("button");
        diag.type = "button"; diag.className = "ghost"; diag.textContent = "诊断";
        diag.onclick = e => {
          e.stopPropagation();
          $("customModalLead").style.whiteSpace = "pre-line";
          openConfirmModal("曲目诊断", [job.title, (job.source || "") + " · ID " + (job.nativeId || job.track),
            job.diagnosis || "原因待核实", job.error, "尝试次数 " + (job.attempts || 0)].filter(Boolean).join("\n"), null);
        };
        record.actions.append(diag);
        if (job.batch) {
          const compare = document.createElement("button");
          compare.type = "button";
          compare.className = "ghost";
          compare.textContent = "逐曲对比";
          compare.onclick = e => { e.stopPropagation(); compareAlbumNow(job); };
          record.actions.append(compare);
        }
      }
      const btn = (label, action, cls = "ghost") => {
        const b = document.createElement("button");
        b.type = "button";
        b.className = cls;
        b.textContent = label;
        b.addEventListener("click", e => {
          e.stopPropagation();
          downloadAction(action, [job.id]);
        });
        record.actions.appendChild(b);
      };
      if (DL_ACTIVE.has(job.state)) {
        if (job.state === "queued") {
          const pin = document.createElement("button");
          pin.type = "button";
          pin.className = "ghost";
          pin.textContent = "置顶";
          pin.title = "优先下载此曲目";
          pin.addEventListener("click", e => {
            e.stopPropagation();
            prioritizeDownload(job.id, "");
          });
          record.actions.appendChild(pin);
        }
        btn("取消", "cancel");
      } else {
        if (job.state !== "complete") btn("重试", "retry");
        if (job.state !== "complete" && job.canLower) btn("降低音质", "lower");
        if (job.state !== "complete") btn(job.source === "网易云" ? "改用 TIDAL" : "改用网易云", "fallback");
        btn("移除", "remove", "ghost danger-text");
      }
      record.lastState = job.state;
    }

    if (dlExpanded.has(job.id)) {
      const infoRef = dlInfo.get(job.id);
      const sig = infoRef === undefined ? "loading" : infoRef ? `${infoRef.size || 0}:${infoRef.path || ""}:${infoRef.resolution || ""}:${infoRef.error || ""}` : "empty";
      if (!record.detailsBox || record.detailsSig !== sig) {
        if (record.detailsBox) record.detailsBox.remove();
        record.detailsBox = dlDetails(job);
        record.detailsSig = sig;
        record.root.appendChild(record.detailsBox);
      }
    } else if (record.detailsBox) {
      record.detailsBox.remove();
      record.detailsBox = null;
      record.detailsSig = null;
    }
  }

  function createDlGroupRow(groupKey) {
    const li = document.createElement("li");
    li.className = "dl-group-card";
    li.dataset.group = groupKey;

    const header = document.createElement("div");
    header.className = "dl-group-header";

    const box = document.createElement("input");
    box.type = "checkbox";
    box.setAttribute("aria-label", "选择整张专辑");
    box.addEventListener("click", e => e.stopPropagation());
    header.appendChild(box);

    const thumb = document.createElement("div");
    thumb.className = "dl-group-thumb";
    const img = document.createElement("img");
    img.alt = "";
    img.hidden = true;
    thumb.appendChild(img);
    header.appendChild(thumb);

    const info = document.createElement("div");
    info.className = "dl-group-info";
    const title = document.createElement("div");
    title.className = "dl-group-title";
    info.appendChild(title);
    const sub = document.createElement("div");
    sub.className = "dl-group-sub";
    info.appendChild(sub);

    const metaBar = document.createElement("div");
    metaBar.className = "dl-group-meta-bar";
    const progressBar = document.createElement("div");
    progressBar.className = "dl-group-progress-bar";
    const progressFill = document.createElement("div");
    progressFill.className = "dl-group-progress-fill";
    progressBar.appendChild(progressFill);
    metaBar.appendChild(progressBar);
    const count = document.createElement("span");
    count.className = "dl-group-count";
    metaBar.appendChild(count);
    info.appendChild(metaBar);
    header.appendChild(info);

    const actions = document.createElement("div");
    actions.className = "dl-group-actions";
    header.appendChild(actions);

    const chevron = document.createElement("div");
    chevron.className = "dl-chevron-btn";
    chevron.innerHTML = `<svg class="icon"><use href="#i-chevron-down"/></svg>`;
    header.appendChild(chevron);

    li.appendChild(header);

    const memberList = document.createElement("ul");
    memberList.className = "dl-group-members";
    li.appendChild(memberList);

    header.addEventListener("click", e => {
      if (e.target.tagName === "INPUT" || e.target.tagName === "BUTTON" || e.target.closest("button")) return;
      const curOpen = !li.classList.contains("closed");
      dlGroupOpen.set(groupKey, !curOpen);
      renderDownloads();
    });

    return { root: li, header, box, thumb, img, title, sub, progressFill, count, actions, chevron, memberList, lastActionSig: "" };
  }

  function updateDlGroupRow(record, groupKey, members, album = members) {
    // Progress counts the whole album, also while a filter shows only some of its songs.
    const done = album.filter(j => j.state === "complete").length;
    const running = album.filter(j => DL_ACTIVE.has(j.state));
    const failed = album.filter(j => j.state === "failed" || j.state === "cancelled");
    const batch = (album[0] && album[0].batch) || "";
    const rates = dlRateSummary(running);
    const open = dlGroupOpen.has(groupKey) ? dlGroupOpen.get(groupKey) : (running.length > 0 || failed.length > 0);

    record.root.classList.toggle("closed", !open);

    const groupTitle = (album[0] && album[0].album) || "单曲集";
    if (record.title.textContent !== groupTitle) record.title.textContent = groupTitle;

    const first = members[0] || {};
    const kinds = {};
    for (const job of failed) if (job.failure) { const k = job.diagnosis || job.failure; kinds[k] = (kinds[k] || 0) + 1; }
    const reasons = Object.entries(kinds).map(([kind, n]) => `${n} 首${DL_FAILURES[kind] || kind}`).join("、");
    const stateKey = `${groupKey}#${done}#${failed.length}`;
    if (batch && !running.length) autoCheckAlbum(batch, stateKey, done === album.length && failed.length === 0);
    const checked = batch && !running.length ? albumCheckText(dlAlbumChecks.get(stateKey)) : "";
    const subText = [first.artist || "", `${album.length} 首曲目`, reasons ? `未完成：${reasons}` : "", checked].filter(Boolean).join(" · ");
    if (record.sub.textContent !== subText) record.sub.textContent = subText;

    const coverJob = members.find(j => j.cover);
    const coverUrl = coverJob ? getArtworkUrl(coverJob.cover, 160) : "";
    applyArtwork(record.thumb, record.img, coverUrl, groupTitle || first.artist);

    const pct = album.length ? Math.floor(done * 100 / album.length) : 0;
    record.progressFill.style.width = pct + "%";

    const metaParts = [`${done} / ${album.length} 完成`, running.length ? `进行中 ${running.length}` : "", failed.length ? `失败 ${failed.length}` : "", rates].filter(Boolean);
    const countText = metaParts.join(" · ");
    if (record.count.textContent !== countText) record.count.textContent = countText;

    const allChecked = members.length > 0 && members.every(j => dlSelected.has(j.id));
    if (record.box.checked !== allChecked) record.box.checked = allChecked;
    record.box.onchange = () => {
      members.forEach(j => record.box.checked ? dlSelected.add(j.id) : dlSelected.delete(j.id));
      renderBatchBar();
      renderDownloads();
    };

    const queued = album.filter(j => j.state === "queued");
    const lowerable = failed.filter(j => j.failure === "quality" && j.canLower);
    const elsewhere = failed.filter(j => j.failure === "member" || j.failure === "unavailable");
    const sig = `${failed.length}:${running.length}:${queued.length}:${batch}:${done === album.length}:${lowerable.length}:${elsewhere.length}`;
    if (record.lastActionSig !== sig) {
      record.actions.replaceChildren();
      const btn = (label, action, ids, cls = "ghost") => {
        const b = document.createElement("button");
        b.type = "button";
        b.className = cls;
        b.textContent = label;
        b.addEventListener("click", e => {
          e.stopPropagation();
          downloadAction(action, ids);
        });
        record.actions.appendChild(b);
      };
      if (batch && queued.length) {
        const pin = document.createElement("button");
        pin.type = "button";
        pin.className = "ghost";
        pin.textContent = "专辑置顶";
        pin.title = "优先下载此专辑";
        pin.addEventListener("click", e => {
          e.stopPropagation();
          prioritizeDownload("", batch);
        });
        record.actions.appendChild(pin);
      }
      if (failed.length) btn("重试失败", "retry", failed.map(j => j.id));
      if (lowerable.length) btn(`降低音质 ${lowerable.length} 首`, "lower", lowerable.map(j => j.id));
      if (elsewhere.length) btn(`改用其他音源 ${elsewhere.length} 首`, "fallback", elsewhere.map(j => j.id));
      if (running.length) btn("全部取消", "cancel", running.map(j => j.id));
      if (batch && !running.length) {
        const check = document.createElement("button");
        check.type = "button";
        check.className = "ghost";
        check.textContent = "检查与对比";
        check.title = "核对专辑清单与收录情况";
        check.addEventListener("click", e => {
          e.stopPropagation();
          checkAlbumNow(batch, groupTitle);
        });
        record.actions.appendChild(check);
      }
      if (!running.length) btn("移除", "remove", album.map(j => j.id), "ghost danger-text");
      record.lastActionSig = sig;
    }

    if (open) {
      members.sort((a, b) => (a.order ?? 0) - (b.order ?? 0));
      for (let i = 0; i < members.length; i++) {
        const job = members[i];
        let itemRec = dlTrackDOM.get(job.id);
        if (!itemRec) {
          itemRec = createDlTrackRow(job);
          dlTrackDOM.set(job.id, itemRec);
        }
        updateDlTrackRow(itemRec, job, true);
        if (record.memberList.children[i] !== itemRec.root) {
          record.memberList.insertBefore(itemRec.root, record.memberList.children[i] || null);
        }
      }
      while (record.memberList.children.length > members.length) {
        record.memberList.lastElementChild.remove();
      }
    }
  }

  function renderDownloads() {
    if (!dlData) return;
    const jobs = dlData.jobs;
    const cts = dlData.counts || null;
    const active = cts ? cts.active : jobs.filter(job => DL_ACTIVE.has(job.state)).length;
    const failed = cts ? cts.failed : jobs.filter(job => job.state === "failed" || job.state === "cancelled").length;
    const done = cts ? cts.complete : jobs.filter(job => job.state === "complete").length;
    const total = cts ? cts.all : (dlData.total ?? jobs.length);

    $("dlNavBadge").hidden = active === 0;
    $("dlNavBadge").textContent = String(active);
    if ($("dlMobBadge")) {
      $("dlMobBadge").hidden = active === 0;
      $("dlMobBadge").textContent = String(active);
    }
    if (activeView !== "downloads") return;

    const known = new Set(jobs.map(job => job.id));
    for (const id of [...dlSelected]) if (!known.has(id)) dlSelected.delete(id);
    for (const id of [...dlExpanded]) if (!known.has(id)) dlExpanded.delete(id);

    const parallel = $("dlParallel");
    const max = dlData.maxParallel || 5;
    if (parallel.options.length !== max) {
      parallel.innerHTML = Array.from({ length: max }, (_, i) => `<option value="${i + 1}">${i + 1} 首</option>`).join("");
    }
    if (document.activeElement !== parallel) parallel.value = String(dlData.parallel || 1);
    $("btnDlGroup").setAttribute("aria-pressed", String(dlGrouped));
    if ($("dlGroupBtnText")) $("dlGroupBtnText").textContent = dlGrouped ? "专辑分组" : "单曲平铺";

    if ($("dlBadgeAll")) $("dlBadgeAll").textContent = String(total);
    if ($("dlBadgeActive")) $("dlBadgeActive").textContent = String(active);
    if ($("dlBadgeFailed")) $("dlBadgeFailed").textContent = String(failed);
    if ($("dlBadgeComplete")) $("dlBadgeComplete").textContent = String(done);

    if ($("dlOverallCount")) $("dlOverallCount").textContent = `${done} / ${total} 完成`;
    const pct = total > 0 ? Math.floor(done * 100 / total) : 0;
    if ($("dlOverallPercent")) $("dlOverallPercent").textContent = `${pct}%`;
    if ($("dlOverallFill")) $("dlOverallFill").style.width = `${pct}%`;

    if ($("btnDlRetryAllFailed")) $("btnDlRetryAllFailed").hidden = failed === 0;

    const current = jobs.find(job => DL_RUNNING.has(job.state));
    const rates = dlRateSummary(jobs, dlData);
    const expanding = dlData.expanding && dlData.expanding.active ? dlData.expanding : null;
    const speedBadge = $("dlSpeedBadge");
    const speedTextEl = $("dlSpeedText");
    if (speedBadge && speedTextEl) {
      if (expanding) {
        speedBadge.classList.add("active");
        const expText = `展开专辑 ${expanding.done || 0}/${expanding.total || 0}` + (rates ? ` · ${rates}` : "");
        speedTextEl.textContent = expText;
      } else if (rates || current) {
        speedBadge.classList.add("active");
        speedTextEl.textContent = rates || dlStageLabel(current);
      } else if (active > 0) {
        speedBadge.classList.add("active");
        speedTextEl.textContent = "排队准备中";
      } else {
        speedBadge.classList.remove("active");
        speedTextEl.textContent = "空闲";
      }
    }

    const list = $("dlList");
    const shown = jobs.filter(dlMatches);
    $("btnDlMore").hidden = !((total > jobs.length && dlLimit < 5000) || (!dlGrouped && shown.length > dlFlatRenderCap));

    if (!shown.length) {
      list.replaceChildren();
      const li = document.createElement("li");
      li.style.cssText = "text-align:center; padding:40px; color:var(--muted); list-style:none;";
      li.textContent = jobs.length ? "没有符合条件的任务" : "暂无下载任务";
      list.appendChild(li);
      renderBatchBar();
      return;
    }

    // If placeholder is present, clear it
    if (list.firstElementChild && !list.firstElementChild.dataset.id && !list.firstElementChild.dataset.group) {
      list.replaceChildren();
    }

    // Preserve scroll anchor during periodic refreshes so reordering/collapsing above the viewport doesn't jump.
    let anchorEl = null;
    let anchorTop = 0;
    const prevScrollY = typeof window !== "undefined" ? (window.scrollY || document.documentElement.scrollTop || 0) : 0;
    if (prevScrollY > 120 && list.children.length > 0 && typeof list.firstElementChild.getBoundingClientRect === "function") {
      for (let i = 0; i < list.children.length; i++) {
        const child = list.children[i];
        const rect = child.getBoundingClientRect();
        if (rect.bottom > 64) {
          anchorEl = child;
          anchorTop = rect.top;
          break;
        }
      }
    }

    if (dlGrouped) {
      // Group by album
      // A downloaded album is one group (its "batch"); other songs group by album title.
      const groupKey = job => job.batch ? `b:${job.batch}` : `a:${job.album || ""}`;
      const everyone = new Map();
      for (const job of jobs) {
        const key = groupKey(job);
        if (!everyone.has(key)) everyone.set(key, []);
        everyone.get(key).push(job);
      }
      const groups = new Map();
      for (const job of shown) {
        const key = groupKey(job);
        if (!groups.has(key)) groups.set(key, []);
        groups.get(key).push(job);
      }
      const groupEntries = [...groups.entries()].map(([key, members], order) => ({
        key,
        members: members.map((job, idx) => ({ job, idx }))
          .sort((a, b) => (dlJobRank(a.job) - dlJobRank(b.job))
            || (dlJobPriority(b.job) - dlJobPriority(a.job))
            || (a.idx - b.idx))
          .map(x => x.job),
        rank: dlGroupRank(members),
        priority: dlGroupPriority(members),
        order,
      }));
      groupEntries.sort((a, b) => (a.rank - b.rank) || (b.priority - a.priority) || (a.order - b.order));
      for (let i = 0; i < groupEntries.length; i++) {
        const { key, members } = groupEntries[i];
        let groupRec = dlGroupDOM.get(key);
        if (!groupRec) {
          groupRec = createDlGroupRow(key);
          dlGroupDOM.set(key, groupRec);
        }
        updateDlGroupRow(groupRec, key, members, everyone.get(key) || members);
        if (list.children[i] !== groupRec.root) {
          list.insertBefore(groupRec.root, list.children[i] || null);
        }
      }
      while (list.children.length > groupEntries.length) {
        list.lastElementChild.remove();
      }
    } else {
      const ordered = shown.map((job, idx) => ({ job, idx }))
        .sort((a, b) => (dlJobRank(a.job) - dlJobRank(b.job))
          || (dlJobPriority(b.job) - dlJobPriority(a.job))
          || (a.idx - b.idx))
        .map(x => x.job)
        .slice(0, dlFlatRenderCap);
      for (let i = 0; i < ordered.length; i++) {
        const job = ordered[i];
        let itemRec = dlTrackDOM.get(job.id);
        if (!itemRec) {
          itemRec = createDlTrackRow(job);
          dlTrackDOM.set(job.id, itemRec);
        }
        updateDlTrackRow(itemRec, job, false);
        if (list.children[i] !== itemRec.root) {
          list.insertBefore(itemRec.root, list.children[i] || null);
        }
      }
      while (list.children.length > ordered.length) {
        list.lastElementChild.remove();
      }
    }

    if (anchorEl && anchorEl.parentNode === list && typeof anchorEl.getBoundingClientRect === "function" && typeof window.scrollBy === "function") {
      const delta = anchorEl.getBoundingClientRect().top - anchorTop;
      if (Math.abs(delta) > 1 && Math.abs(delta) < 1200) {
        window.scrollBy(0, delta);
      }
    }

    renderBatchBar();
    restoreScrollForView("downloads");
  }

  function renderBatchBar() {
    $("dlBatchBar").hidden = dlSelected.size === 0;
    $("dlSelCount").textContent = `已选 ${dlSelected.size} 项`;
  }

  async function prioritizeDownload(id, batch) {
    try {
      const fields = batch ? { batch } : { ids: [id] };
      const reply = await downloadsCall("prioritize", fields);
      const moved = reply.prioritized || 0;
      toast(moved > 0 ? `已置顶 ${moved} 首，将优先下载` : "没有排队中的下载", "i-download");
      loadDownloads(reply);
    } catch (err) {
      const old = /无效的下载操作/.test(err.message) ? "：手机上的听音室版本较旧，请先更新" : `：${err.message}`;
      toast(`置顶失败${old}`, "i-trash");
    }
  }

  async function downloadAction(action, ids) {
    const names = { cancel: "取消", retry: "重试", remove: "移除", lower: "降低音质重试", fallback: "改用其他音源" };
    const capped = ids.slice(0, action === "fallback" ? 100 : 2000);
    if (action === "fallback") toast(`正在另一音源查找 ${capped.length} 首…`, "i-download");
    try {
      const reply = await downloadsCall(action, { ids: capped });
      if (reply.fallback) {
        toast(reply.fallback.summary, "i-download");
      } else {
        const skipped = reply.skipped ? `，${reply.skipped} 项未处理${action === "lower" ? "（已是最低音质或未连接音源）" : "（正在下载的任务需先取消）"}` : "";
        toast(`已${names[action]} ${capped.length - (reply.skipped || 0)} 项${skipped}`, "i-download");
      }
      if (action === "remove") capped.forEach(id => dlSelected.delete(id));
      loadDownloads(reply);
    } catch (err) {
      const old = /无效的下载操作/.test(err.message) ? "：手机上的听音室版本较旧，请先更新" : `：${err.message}`;
      toast(`${names[action]}失败${old}`, "i-trash");
    }
  }

  // --- Multi-spec album edition helpers & unlimited artist downloads ---
  function editionRankScore(ed) {
    if (!ed) return 0;
    const label = String(ed.qualityLabel || "").toLowerCase();
    const tier = String(ed.qualityTier || "").toUpperCase();
    const mode = String(ed.audioMode || "").toUpperCase();
    if (mode === "DOLBY_ATMOS" || tier === "DOLBY_ATMOS" || label.includes("atmos")) return 15;
    if (mode === "SONY_360RA" || tier === "SONY_360RA" || label.includes("360")) return 10;
    if (tier === "HI_RES_LOSSLESS" || tier === "27" || label === "max" || label.startsWith("hi-res")) {
      return Number(ed.sampleRate || 0) > 96000 ? 55 : 50;
    }
    if (tier === "7") return 50;
    if (tier === "LOSSLESS" || tier === "6" || label === "high" || label.startsWith("cd") || label === "sq") return 40;
    if (tier === "HIGH" || tier === "LOW" || tier === "5" || label === "low" || label.includes("mp3")) return 20;
    return 25;
  }

  function editionQualityToken(ed) {
    if (!ed) return "BEST";
    if (ed.qualityTier) return String(ed.qualityTier);
    const r = editionRankScore(ed);
    if (r >= 50) return "HI_RES_LOSSLESS";
    if (r === 40) return "LOSSLESS";
    if (r === 20) return "HIGH";
    return "BEST";
  }

  function formatEditionDisplay(ed) {
    if (!ed) return "默认规格";
    const label = String(ed.qualityLabel || "").trim();
    const mode = String(ed.audioMode || "").toUpperCase();
    let main = label || "默认规格";
    if (mode === "DOLBY_ATMOS" || label.toLowerCase().includes("atmos")) main = "Dolby Atmos（空间音频）";
    else if (mode === "SONY_360RA" || label.includes("360")) main = "360 Reality Audio";
    else if (label === "Max") main = "Max（Hi-Res 无损 FLAC）";
    else if (label === "High") main = "High（CD 16-bit 无损 FLAC）";
    else if (label === "Low") main = "Low（高品 AAC）";
    const parts = [main];
    if (Number(ed.trackCount) > 0) parts.push(`${ed.trackCount} 首`);
    if (Array.isArray(ed.regions) && ed.regions.length) parts.push(ed.regions.join("/"));
    return parts.join(" · ");
  }

  function pickEditionForStrategy(album, strategy) {
    const eds = Array.isArray(album?.editions) && album.editions.length
      ? album.editions
      : [{ id: String(album?.id || album?.uuid || ""), qualityLabel: album?.qualityLabel || "", qualityTier: album?.qualityTier || "", audioMode: album?.audioMode || "STEREO" }];
    if (eds.length === 1 || !strategy || strategy === "max") return eds[0];
    if (strategy === "high") {
      return eds.find(e => editionRankScore(e) === 40)
        || eds.find(e => editionRankScore(e) >= 40)
        || eds[0];
    }
    if (strategy === "low") {
      return eds.find(e => editionRankScore(e) === 20)
        || [...eds].reverse().find(e => String(e.audioMode || "STEREO").toUpperCase() === "STEREO")
        || eds[eds.length - 1];
    }
    return eds[0];
  }

  function buildArtistDownloadItems(albums, strategy) {
    const seen = new Set();
    const out = [];
    for (const album of albums || []) {
      const ed = pickEditionForStrategy(album, strategy);
      const id = String(ed?.id || album?.id || album?.uuid || "").trim();
      if (!id || seen.has(id)) continue;
      seen.add(id);
      out.push({ id, quality: editionQualityToken(ed) });
    }
    return out;
  }

  function openRadioChoiceModal(title, leadText, options, onChoose) {
    $("dlEditionPicker")?.remove();
    const box = document.createElement("div");
    box.id = "dlEditionPicker";
    box.style.cssText = "display:flex; flex-direction:column; gap:8px; margin-top:12px; max-height:280px; overflow:auto;";
    let chosenValue = options[0]?.value;
    options.forEach((opt, idx) => {
      const row = document.createElement("label");
      row.style.cssText = "display:flex; align-items:center; gap:10px; padding:10px 12px; border-radius:10px; border:1px solid var(--border); background:var(--surface-2, rgba(255,255,255,0.03)); cursor:pointer;";
      const input = document.createElement("input");
      input.type = "radio";
      input.name = "dl-edition-choice";
      input.value = String(opt.value);
      input.checked = idx === 0;
      input.addEventListener("change", () => { chosenValue = opt.value; });
      const txt = document.createElement("span");
      txt.style.cssText = "font-size:13.5px; line-height:1.4;";
      txt.textContent = opt.label;
      row.append(input, txt);
      box.appendChild(row);
    });
    openConfirmModal(title, leadText, () => {
      box.remove();
      onChoose(chosenValue);
    });
    $("customModalLead").after(box);
  }

  function downloadAlbumWithEditionPicker(album, sourceExtra = {}) {
    const name = album?.title || album?.name || "未知专辑";
    const eds = Array.isArray(album?.editions) ? album.editions : [];
    if (eds.length > 1) {
      const options = eds.map((ed, idx) => ({ value: idx, label: formatEditionDisplay(ed) }));
      openRadioChoiceModal(
        `选择下载规格 · ${name}`,
        `该专辑共有 ${eds.length} 种不同音质规格，请选择要下载的版本：`,
        options,
        idx => {
          const ed = eds[Number(idx)] || eds[0];
          const q = editionQualityToken(ed);
          previewAndDownload(`专辑「${name}」（${ed.qualityLabel || q}）`, {
            album: String(ed.id),
            quality: q,
            ...sourceExtra,
          });
        }
      );
      return;
    }
    const ed = eds[0] || null;
    const q = ed ? editionQualityToken(ed) : "BEST";
    previewAndDownload(`专辑「${name}」`, {
      album: String((ed && ed.id) || album.id || album.uuid),
      quality: q,
      ...sourceExtra,
    });
  }

  function chooseArtistDownloads(artistName, albums, source) {
    const seen = new Set();
    const list = (albums || []).filter(album => {
      const id = String(album?.id || album?.uuid || "").trim();
      if (!id || seen.has(id)) return false;
      seen.add(id);
      return true;
    });
    if (!list.length) return toast("还没有读到该艺人的专辑，请稍后再试");
    const account = key, target = device;
    const box = document.createElement("div");
    box.id = "dlEditionPicker";
    box.className = "dl-album-select";
    const tools = document.createElement("div");
    tools.className = "dl-album-tools";
    const count = document.createElement("span");
    count.setAttribute("aria-live", "polite");
    tools.append(count);
    const rows = document.createElement("div");
    rows.className = "dl-album-list";
    const confirm = $("btnCustomModalConfirm");
    const selected = new Set();
    const sync = () => {
      count.textContent = `已选 ${selected.size} / ${list.length} 张`;
      confirm.disabled = selected.size === 0;
    };
    const checks = list.map(album => {
      const row = document.createElement("label");
      const check = document.createElement("input");
      check.type = "checkbox";
      check.addEventListener("change", () => {
        if (check.checked) selected.add(album);
        else selected.delete(album);
        sync();
      });
      const text = document.createElement("span");
      text.textContent = album.title || album.name || String(album.id || album.uuid);
      const meta = document.createElement("small");
      meta.textContent = [album.year || album.releaseDate?.slice?.(0, 4),
        album.trackCount && `${album.trackCount} 首`, album.qualityLabel].filter(Boolean).join(" · ");
      if (meta.textContent) text.append(meta);
      row.append(check, text);
      rows.append(row);
      return check;
    });
    for (const [label, checked] of [["全选", true], ["清空", false]]) {
      const button = document.createElement("button");
      button.type = "button";
      button.className = "subtle";
      button.textContent = label;
      button.addEventListener("click", () => {
        checks.forEach((check, i) => {
          check.checked = checked;
          if (checked) selected.add(list[i]);
        });
        if (!checked) selected.clear();
        sync();
      });
      tools.append(button);
    }
    box.append(tools, rows);
    const strategy = document.createElement("select");
    strategy.setAttribute("aria-label", "多版本专辑的音质偏好");
    if (list.some(album => album.editions?.length > 1)) {
      for (const [value, label] of [["max", "优先最高规格"], ["high", "优先 CD 无损"], ["low", "优先标准音质"]]) {
        const option = document.createElement("option");
        option.value = value;
        option.textContent = label;
        strategy.append(option);
      }
      box.append(strategy);
    }
    openConfirmModal(`选择专辑 · ${artistName}`, "勾选要下载的专辑，下一步选择保存位置。", () => {
      if (account !== key || target !== device) return toast("账号或设备已切换，请重新选择");
      const albums = buildArtistDownloadItems(list.filter(a => selected.has(a)), strategy.value || "max");
      if (!albums.length) return;
      const title = `${artistName} · ${albums.length} 张专辑`;
      previewAndDownload(`「${title}」`, {
        source: source || "tidal", title, albums,
        quality: strategy.value === "low" ? "HIGH" : strategy.value === "high" ? "LOSSLESS" : "BEST"
      });
    });
    $("customModalLead").after(box);
    sync();
  }

  function localDownloadHint() {
    return window.listeningRoomDesktop?.isDesktop
      ? "交给这台电脑保存，可能逐个弹出保存窗口。"
      : "交给当前浏览器保存。批量下载可能需要允许此网站下载多个文件。";
  }

  // Reuse the authorized single-file action. Do not submit local files to a remote queue.
  async function saveDownloadSelection(fields, track, server, current) {
    if (track) return downloadLocalTrackFile(track, fields.quality, current);
    const collections = fields.albums || [{ id: fields.album || fields.playlist }];
    const kind = fields.playlist ? "PLAYLIST" : "ALBUM";
    const dialog = document.createElement("dialog");
    dialog.className = "modal-card dl-local-files";
    dialog.setAttribute("aria-label", "保存到本机");
    const heading = document.createElement("h3");
    heading.textContent = "保存到本机";
    const note = document.createElement("p");
    note.className = "modal-lead";
    note.textContent = localDownloadHint() + "如下载被拦截，可点列表中的单曲重新保存。";
    const progress = document.createElement("p");
    progress.setAttribute("aria-live", "polite");
    const rows = document.createElement("div");
    rows.className = "dl-album-list";
    const close = document.createElement("button");
    close.className = "subtle";
    close.textContent = "停止后续提交并关闭";
    close.addEventListener("click", () => dialog.close());
    dialog.addEventListener("close", () => dialog.remove(), { once: true });
    dialog.append(heading, note, progress, rows, close);
    document.body.append(dialog);
    dialog.showModal();
    const active = () => dialog.open && current();
    const seen = new Set();
    let count = 0, failed = 0, missing = 0;
    for (const item of collections) {
      if (!active()) break;
      progress.textContent = `正在读取${kind === "ALBUM" ? "专辑" : "歌单"} · 已发起 ${count} 首`;
      let tracks;
      try {
        const result = await server("library", {
          action: `${fields.source || "tidal"}-collection`, kind, collection: String(item.id)
        });
        tracks = result.tracks;
        if (!Array.isArray(tracks) || !tracks.length) throw new Error("没有可用曲目");
      } catch (err) {
        missing++;
        const error = document.createElement("p");
        error.textContent = `${item.id} 读取失败：${err.message}`;
        rows.append(error);
        continue;
      }
      for (const song of tracks) {
        if (!active()) break;
        const id = Number(song.id);
        if (!Number.isSafeInteger(id) || id <= 0) { failed++; continue; }
        if (seen.has(id)) continue;
        seen.add(id);
        const quality = item.quality || fields.quality;
        const retry = document.createElement("button");
        retry.type = "button";
        retry.className = "ghost";
        retry.addEventListener("click", () => downloadLocalTrackFile(song, quality, active));
        const sent = await downloadLocalTrackFile(song, quality, active, true);
        if (!active()) break;
        if (sent) count++;
        else failed++;
        retry.textContent = `${sent ? "再次保存" : "重试"} · ${song.title || id}`;
        rows.append(retry);
        progress.textContent = `已发起 ${count} 首 · 未提交 ${failed} 首`;
      }
    }
    progress.textContent = current()
      ? `已发起 ${count} 首 · 未提交 ${failed} 首${missing ? ` · ${missing} 项读取失败` : ""}。请在本机确认结果。`
      : "账号或设备已切换，已停止后续提交。";
    close.textContent = "关闭";
  }

  // Catalogue tiers use the playback API's tokens. The server takes display names instead,
  // e.g. High means CD lossless there. Keep device and local requests unchanged.
  function serverDownloadRequest(request) {
    const quality = tier => tier === "HIGH" ? "LOW" : tier === "LOW" ? "LOW96" : tier;
    const fields = { ...request, quality: quality(request.quality) };
    if (Array.isArray(fields.albums)) {
      fields.albums = fields.albums.map(album => album?.quality
        ? { ...album, quality: quality(album.quality) } : album);
    }
    return fields;
  }

  // Server directories, this client and the controlled player have distinct permission
  // and queue boundaries. Never fall back to another destination after a failed request.
  async function previewAndDownload(what, fields, track = null) {
    const account = key, target = device;
    const current = () => key === account && device === target;
    const relay = !webPlayerMode && !target.startsWith("web-");
    const server = relay ? callCloud : call;
    const remoteName = central ? cloudDeviceName || target : "当前连接的设备";
    const request = { source: "tidal", quality: "BEST", ...fields };
    const cloudRequest = serverDownloadRequest(request);
    const stale = () => toast("账号或设备已切换，请重新选择下载位置");
    const submit = async (onDevice, sourceId, skipUnavailable = false) => {
      if (!current()) return stale();
      const label = onDevice ? remoteName : "云端";
      toast(`正在加入${label}下载队列…`);
      try {
        const send = onDevice ? call : server;
        const res = await send("download", { ...(onDevice ? request : cloudRequest), ...(!onDevice ? { targetSourceId: sourceId } : {}),
          ...(skipUnavailable ? { skipUnavailable: true } : {}) });
        if (!current()) return;
        if (res?.error || res?.ok === false) throw new Error(res.error || "未确认下载任务");
        const skipped = res.skipped ? `，跳过 ${res.skipped} 首` : "";
        toast(res.expanding ? `${label}正在后台展开 ${res.queuedAlbums || ""} 张专辑…`
          : `已加入${label}下载队列：${res.queued ?? 0} 首${skipped}`, "i-download");
        if (onDevice || !relay) {
          if (res.jobs) loadDownloads(res);
          if (res.expanding) scheduleDownloads();
        }
      } catch (err) {
        toast(`下载失败：${err.message}`, "i-trash");
      }
    };
    const previewDevice = async () => {
      if (!current()) return stale();
      let preview;
      try {
        preview = (await call("downloads", { action: "preview", ...request })).preview;
      } catch (err) {
        // Older device clients accept downloads but do not support a preview.
        if (!/无效的下载操作/.test(err.message)) return toast(`下载失败：${err.message}`, "i-trash");
      }
      if (!current()) return stale();
      const failing = preview?.unavailable?.length || 0;
      let skip;
      openConfirmModal(`下载到${remoteName}`, preview?.summary || what, () => submit(true, null, !!skip?.checked));
      if (failing && preview.queue > failing) {
        const label = document.createElement("label");
        label.id = "dlPreviewSkip";
        skip = document.createElement("input");
        skip.type = "checkbox";
        label.append(skip, document.createTextNode(`跳过可能失败的 ${failing} 首`));
        $("customModalLead").after(label);
      }
    };
    if (relay && !unifiedPage) return previewDevice();
    toast("正在读取下载选项…");
    let profile;
    try {
      profile = webPlayerMode ? { isAdmin: webAuthIsAdmin, permissions: webAuthPerms } : await fetchJson("/account/me");
    } catch (err) {
      if (!relay) return toast(err.message, "i-trash");
    }
    if (!current()) return stale();
    const permission = { tidal: "allowTidal", qobuz: "allowQobuz", netease: "allowNetease" }[request.source];
    if (!profile?.isAdmin && !(profile?.permissions?.allowDownload && profile.permissions[permission])) {
      if (relay) return previewDevice();
      return toast("当前账号未获该音源的下载授权", "i-trash");
    }
    // Settings are admin-only. Other authorized accounts can still use automatic routing.
    const [preview, settings] = await Promise.all([
      server("downloads", { action: "preview", ...cloudRequest }).then(r => r.preview).catch(() => null),
      profile.isAdmin ? server("downloads", { action: "settings" }).then(r => r.settings).catch(() => null) : null
    ]);
    if (!current()) return stale();
    const sources = Array.isArray(settings?.sources) ? settings.sources : [];
    const choices = [{ value: "", label: "请选择保存位置" }];
    if (relay) choices.push({ value: "device", label: `遥控设备 · ${remoteName}` });
    if (!settings || sources.length) choices.push({ value: "auto", label: "云端 · 自动分流到服务器曲库" });
    for (const source of sources) {
      const kind = source.kind === "local" ? "服务器文件夹" : String(source.kind || "").toUpperCase();
      choices.push({ value: `source:${source.id}`, label: `云端 · 全部保存到 ${source.name} [${kind}]` });
    }
    choices.push({ value: "local", label: window.listeningRoomDesktop?.isDesktop ? "本机 · 这台电脑" : "本机 · 当前浏览器" });
    const box = document.createElement("div");
    box.id = "dlTargetPicker";
    const select = document.createElement("select");
    select.setAttribute("aria-label", "本次保存位置");
    for (const { value, label } of choices) {
      const opt = document.createElement("option");
      opt.value = value;
      opt.textContent = label;
      select.appendChild(opt);
    }
    const lead = $("customModalLead");
    const confirm = $("btnCustomModalConfirm");
    const hint = document.createElement("span");
    const sync = () => {
      const choice = select.value;
      confirm.disabled = !choice || !choices.some(c => c.value === choice);
      hint.textContent = choice === "local" ? localDownloadHint() + "保存单独的音频文件，不进入云端队列。"
        : choice === "device" ? `由${remoteName}下载，保存位置以该设备的设置为准。`
        : choice === "auto" ? (preview?.summary || "由服务器按默认规则分配保存目录。")
        : choice ? "使用所选服务器目录，覆盖本次自动分流建议。"
        : settings && !sources.length ? "云端还没有可用的保存目录。" : "";
    };
    select.addEventListener("change", sync);
    box.append(select, hint);
    openConfirmModal(`下载${what}`, "请选择本次下载的保存位置。", () => {
      if (!current()) return stale();
      const value = select.value;
      if (!value || !choices.some(c => c.value === value)) return;
      if (value === "local") return saveDownloadSelection(request, track, server, current);
      if (value === "device") return previewDevice();
      submit(false, value === "auto" ? "" : value.slice(7));
    });
    lead.after(box);
    sync();
  }

  // Completeness of finished albums, checked once per state on the phone. Keyed like the groups.
  const dlAlbumChecks = new Map();
  const dlAlbumChecking = new Set();
  const dlAlbumCheckQueue = [];
  let dlAlbumCheckInflight = 0;
  const DL_ALBUM_CHECK_CONCURRENCY = 2;

  function albumCheckText(check) {
    if (!check) return "";
    return check.ok ? "✓ 已核对" : `需要处理：${(check.summary || "").replace(/\n/g, " · ")}`;
  }

  function drainAlbumCheckQueue() {
    if (activeView !== "downloads") return;
    while (dlAlbumCheckInflight < DL_ALBUM_CHECK_CONCURRENCY && dlAlbumCheckQueue.length > 0) {
      const next = dlAlbumCheckQueue.shift();
      if (!next) break;
      const { batch, stateKey } = next;
      if (dlAlbumChecks.has(stateKey)) {
        dlAlbumChecking.delete(stateKey);
        continue;
      }
      dlAlbumCheckInflight++;
      call("downloads", { action: "album-check", batch })
        .then(res => {
          dlAlbumChecks.set(stateKey, res.check || null);
          if (activeView === "downloads") renderDownloads();
        })
        .catch(() => dlAlbumChecks.set(stateKey, null))
        .finally(() => {
          dlAlbumChecking.delete(stateKey);
          dlAlbumCheckInflight = Math.max(0, dlAlbumCheckInflight - 1);
          drainAlbumCheckQueue();
        });
    }
  }

  function autoCheckAlbum(batch, stateKey, allComplete = false) {
    if (!batch || dlAlbumChecks.has(stateKey) || dlAlbumChecking.has(stateKey)) return;
    if (webPlayerMode) return;
    if (dlAlbumCheckQueue.length >= 60) return;
    dlAlbumChecking.add(stateKey);
    dlAlbumCheckQueue.push({ batch, stateKey });
    drainAlbumCheckQueue();
  }

  function historyLines(attempt) {
    return (attempt.events || []).map(e => {
      const time = new Date(e.at).toLocaleTimeString("zh-CN", {hour12:false});
      const size = Number(e.bytes || 0).toLocaleString() + (e.total > 0 ? " / " + Number(e.total).toLocaleString() : "") + " B";
      return [time, e.stage, e.event + (e.count > 1 ? " ×" + e.count : ""), size];
    });
  }

  async function showDownloadHistory(job) {
    const account = key, target = device;
    const dialog = document.createElement("dialog");
    dialog.className = "albumCompare downloadHistory";
    const add = (parent, tag, text) => {
      const n = document.createElement(tag);
      n.textContent = text;
      parent.append(n);
      return n;
    };
    const header = add(dialog,"header","");
    add(header,"strong","下载日志 · " + job.title);
    const button = (label, callback) => {
      const el = add(header,"button",label);
      el.className = "subtle"; el.type = "button"; el.onclick = callback;
      return el;
    };
    const content = add(dialog,"section","");
    const reload = button("刷新",load);
    button("关闭",()=>dialog.close());
    dialog.addEventListener("close",()=>dialog.remove(),{once:true});
    document.body.append(dialog);
    dialog.showModal();
    async function load() {
      if (account !== key || target !== device) return dialog.close();
      reload.disabled = true;
      content.textContent = "正在读取任务日志…";
      try {
        const {info} = await downloadsCall("info",{ids:[job.id]});
        if (!dialog.open || account !== key || target !== device) return dialog.close();
        if (!info?.id) throw new Error("任务不存在或已移除");
        content.replaceChildren();
        const list = Array.isArray(info.history) ? info.history.slice().reverse() : [];
        add(content,"p","曲目 ID " + (info.nativeId || info.track) + " · 累计尝试 " + (info.historySerial || info.attempts || 0) + " 次 · 留存 " + list.length + " 条尝试记录");
        if (!list.length) {
          add(content,"p","暂无逐次日志。旧任务只保留累计次数和最近结果，升级后新发生的尝试才会记录。");
          if (info.diagnosis) add(content,"p",info.diagnosis);
        }
        for (const attempt of list) {
          const lines = historyLines(attempt);
          const item = add(content,"details","");
          item.open = attempt === list[0];
          const title = "第 " + attempt.number + " 次 · " + new Date(attempt.started).toLocaleString() + " · " + (lines.at(-1)?.[2] || "无记录");
          add(item,"summary",title);
          if (attempt.truncated) add(item,"small","部分早期事件已省略");
          const table = add(item,"table","");
          const head = table.createTHead().insertRow();
          for (const label of ["时间","阶段","事件","阶段进度（字节）"]) add(head,"th",label);
          const body = table.createTBody();
          for (const line of lines) {
            const row = body.insertRow();
            row.classList.toggle("issue",/失败|中断|HTTP [45]/.test(line[2]));
            for (const value of line) add(row,"td",value);
          }
        }
        add(content,"small","时间按本设备时区显示。每个任务最多保存 64 次尝试，每次最多 64 个事件。");
      } catch (e) { content.textContent = "读取失败 · " + e.message; }
      finally { reload.disabled = false; }
    }
    await load();
  }

  function showAlbumComparison(title, check) {
    const c = check.comparison;
    const dialog = document.createElement("dialog");
    dialog.className = "albumCompare";
    const add = (parent, tag, text) => {
      const node = document.createElement(tag);
      node.textContent = text;
      parent.append(node);
      return node;
    };
    const header = add(dialog, "header", "");
    add(header, "strong", "逐曲对比 · " + title);
    const close = add(header, "button", "关闭");
    close.className = "subtle";
    close.onclick = () => dialog.close();
    add(dialog, "p", check.line || "");
    add(dialog, "p", c.overview || c.text);
    if (c.tracks?.length) {
      const table = add(dialog, "table", "");
      const labels = table.createTHead().insertRow();
      for (const label of ["碟 / 轨", "曲目", "结果", "目录与响应记录"]) add(labels, "th", label);
      const body = table.createTBody();
      for (const t of c.tracks) {
        const row = body.insertRow();
        row.classList.toggle("issue", t.status === "失败");
        for (const field of ["position", "title", "status", "meta"]) add(row,"td",t[field]);
      }
    }
    add(dialog, "small", "仅依据已有任务和目录记录，不代表当前授权。");
    dialog.addEventListener("close", () => dialog.remove(), {once:true});
    document.body.append(dialog);
    dialog.showModal();
  }

  async function compareAlbumNow(album) {
    if (album.comparison) return showAlbumComparison(album.album,album);
    try {
      const {check} = await readAlbumAudit({batch:album.batch});
      if (!check?.comparison) return toast("目标设备未提供逐曲记录，请更新后重试");
      showAlbumComparison(album.album,check);
    } catch(err) { toast("对比失败 · " + err.message); }
  }

  async function readAlbumAudit(fields) {
    const account = key, target = device;
    for (let n = 0; ; n++) {
      if (account !== key || target !== device) throw new Error("账号或设备已切换");
      try {
        const result = await call("downloads", { action: "album-check", ...fields });
        if (account !== key || target !== device) throw new Error("账号或设备已切换");
        return result;
      }
      catch (err) {
        if (n >= 2 || !/timeout|timed out|network|failed to fetch|超时|索引读取失败|50[234]/i.test(err.message)) throw err;
        await new Promise(resolve => setTimeout(resolve, 750 * (n + 1)));
      }
    }
  }

  let auditAlbums = [], auditLimit = 40, auditAccount, auditTarget;
  function renderAudit() {
    const query = $("auditSearch").value.trim().toLowerCase();
    const mode = $("auditMode").value;
    const rows = auditAlbums.filter(a => {
      if (mode === "missing" && !a.missing.length) return false;
      if (mode === "unknown" && !a.unknown) return false;
      if (mode === "complete" && !a.ok) return false;
      return !query || [a.album, a.artist, a.batch, a.summary].join(" ").toLowerCase().includes(query);
    });
    const list = $("auditRows");
    list.replaceChildren();
    $("auditCount").textContent = auditAlbums.length + " 张专辑 · 缺失 " +
      auditAlbums.reduce((n,a) => n + a.missing.length, 0) + " 首 · 待核实 " + auditAlbums.filter(a => a.unknown).length + " 张";
    for (const album of rows.slice(0, auditLimit)) {
      const item = document.createElement("details");
      const head = document.createElement("summary");
      head.textContent = [album.album || album.batch, album.artist].filter(Boolean).join(" · ");
      const line = document.createElement("small");
      line.textContent = album.line;
      head.append(line);
      const text = document.createElement("p");
      text.textContent = album.batch + "\n" + album.summary;
      const compare = document.createElement("button");
      compare.type = "button";
      compare.className = "subtle";
      compare.textContent = "逐曲对比";
      compare.onclick = () => compareAlbumNow(album);
      item.append(head, text, compare);
      list.append(item);
    }
    $("auditMore").hidden = rows.length <= auditLimit;
    if (!rows.length) list.textContent = auditAlbums.length ? "当前筛选没有结果" : "暂无整张专辑的收录记录";
    $("auditExport").onclick = () => {
      const output = rows.map(a => [a.album, a.artist, a.batch, a.summary].join("\n")).join("\n\n");
      const url = URL.createObjectURL(new Blob([output], {type:"text/plain;charset=utf-8"}));
      const link = document.createElement("a");
      link.href = url; link.download = "专辑核对.txt"; link.click();
      setTimeout(() => URL.revokeObjectURL(url), 5000);
    };
    $("auditExport").disabled = !rows.length;
  }
  async function refreshAudit() {
    $("auditRefresh").disabled = true;
    $("auditExport").disabled = true;
    $("auditCount").textContent = "正在核对媒体库索引…";
    $("auditRows").replaceChildren();
    $("auditMore").hidden = true;
    try {
      const res = await readAlbumAudit({all:true});
      if (!Array.isArray(res.albums)) throw new Error("请更新目标服务器后再检查");
      auditAlbums = res.albums;
      auditLimit = 40;
      renderAudit();
    } catch (err) {
      auditAlbums = [];
      $("auditCount").textContent = "检查失败 · " + err.message;
    } finally { $("auditRefresh").disabled = false; }
  }
  $("btnAudit").onclick = () => {
    $("dlAudit").open = true;
    $("dlAudit").scrollIntoView({block:"nearest"});
  };
  $("dlAudit").ontoggle = () => { if ($("dlAudit").open) refreshAudit(); };
  $("auditSearch").oninput = $("auditMode").onchange = () => {auditLimit = 40; renderAudit();};
  $("auditRefresh").onclick = refreshAudit;
  $("auditMore").onclick = () => {auditLimit += 40; renderAudit();};

  async function checkAlbumNow(batch, title) {
    try {
      const { check } = await readAlbumAudit({batch});
      if (!check || (webPlayerMode && check.ok && !check.line)) return toast("请更新服务器后再核对专辑");
      $("customModalLead").style.whiteSpace = "pre-line";
      if (check.comparison && !check.repairable) return showAlbumComparison(title, check);
      if (!check.repairable) {
        openConfirmModal(`检查 · ${title}`, check.summary || "", null);
        return;
      }
      $("customModalLead").style.whiteSpace = "pre-line";
      openConfirmModal(`检查 · ${title}`, `${check.summary}\n\n点「确认」一键修复：重新下载缺失和失败的歌曲，补全标签、封面和歌词。`, async () => {
        try {
          const res = await call("downloads", { action: "album-repair", batch, limit: dlLimit });
          toast(`正在修复 ${res.repaired || 0} 首`, "i-download");
          loadDownloads(res);
        } catch (err) {
          toast(`修复失败：${err.message}`, "i-trash");
        }
      });
    } catch (err) {
      toast(/无效的下载操作/.test(err.message) ? "手机上的听音室版本较旧，请先更新" : `检查失败：${err.message}`, "i-trash");
    }
  }

  $("tabNavDownloads").addEventListener("click", () => showView("downloads"));
  $("btnDlRefresh").addEventListener("click", () => {
    invalidateRemoteCacheGroup("downloads");
    loadDownloads();
    toast("已刷新下载队列", "i-check");
  });
  syncDlAutoRefreshBtn();
  $("btnDlAutoRefresh")?.addEventListener("click", () => {
    dlAutoRefresh = !dlAutoRefresh;
    try { localStorage.setItem("dl-auto-refresh", dlAutoRefresh ? "1" : "0"); } catch (_) {}
    syncDlAutoRefreshBtn();
    if (dlAutoRefresh) {
      invalidateRemoteCacheGroup("downloads");
      loadDownloads();
      toast("已开启下载自动刷新", "i-check");
    } else {
      clearTimeout(dlTimer);
      dlTimer = null;
      toast("已暂停下载自动刷新");
    }
  });
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden && dlAutoRefresh && (activeView === "downloads" || lastState?.downloadsActive)) {
      invalidateRemoteCacheGroup("downloads");
      loadDownloads();
    }
  });
  $("btnDlGroup").addEventListener("click", () => {
    dlGrouped = !dlGrouped;
    try { localStorage.setItem("dl-grouped", dlGrouped ? "1" : "0"); } catch (_) {}
    syncRouteToHash();
    renderDownloads();
  });
  $("btnDlMore").addEventListener("click", () => {
    dlFlatRenderCap += 300;
    dlLimit = Math.min(5000, dlLimit + 500);
    loadDownloads();
  });
  document.querySelectorAll("[data-dl-filter]").forEach(btn => {
    btn.addEventListener("click", () => {
      document.querySelectorAll("[data-dl-filter]").forEach(b => b.setAttribute("aria-current", "false"));
      btn.setAttribute("aria-current", "true");
      dlFilter = btn.dataset.dlFilter;
      syncRouteToHash();
      renderDownloads();
    });
  });
  document.querySelectorAll("[data-dl-batch]").forEach(btn => {
    btn.addEventListener("click", () => {
      if (dlSelected.size) downloadAction(btn.dataset.dlBatch, [...dlSelected].slice(0, 2000));
    });
  });
  $("btnDlSelectAll").addEventListener("click", () => {
    (dlData ? dlData.jobs.filter(dlMatches) : []).forEach(job => dlSelected.add(job.id));
    renderDownloads();
  });
  $("btnDlSelNone").addEventListener("click", () => {
    dlSelected.clear();
    renderDownloads();
  });
  $("btnDlClear").addEventListener("click", () => {
    openConfirmModal("清除已结束任务", "从列表中清除所有已完成、失败和已取消的任务？已下载的文件会保留在手机中。", async () => {
      try {
        loadDownloads(await downloadsCall("clear"));
        toast("已清除结束的任务", "i-trash");
      } catch (err) {
        toast(`清除失败：${err.message}`, "i-trash");
      }
    });
  });
  if ($("btnDlRetryAllFailed")) {
    $("btnDlRetryAllFailed").addEventListener("click", () => {
      if (!dlData) return;
      const failedJobs = dlData.jobs.filter(j => j.state === "failed" || j.state === "cancelled");
      if (failedJobs.length) {
        downloadAction("retry", failedJobs.map(j => j.id).slice(0, 2000));
      }
    });
  }
  $("dlParallel").addEventListener("change", async e => {
    try {
      loadDownloads(await downloadsCall("parallel", { count: Number(e.target.value) }));
      toast(`同时下载 ${e.target.value} 首`, "i-download");
    } catch (err) {
      toast(`设置失败：${err.message}`, "i-trash");
    }
  });

