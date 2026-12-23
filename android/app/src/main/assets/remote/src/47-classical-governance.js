  // These edits apply only to the library index, never to the source audio.
  const classicalGovernanceIssues = {
    missingComposer: "缺作曲家", genericComposer: "作曲家待核对",
    missingWork: "缺作品名", missingAlbum: "缺专辑名"
  };
  const classicalDirectoryIssues = {
    mixedAlbums: "多个专辑标签", mixedComposers: "多个作曲家标签",
    missingComposer: "缺作曲家标签", genericComposer: "作曲家标签待核对",
    cue: "含 CUE 标记", root: "源根目录"
  };
  const classicalGovernanceScope = "范围为启用的古典来源原始索引；古典馆会按发行和曲目聚类，展示数量可能不同。";
  const classicalTrackExplanation = classicalGovernanceScope + "仅检查字段缺失或泛化；问题不一定代表标签错误。编辑仅更新索引，不修改音频文件。不同录音不会自动合并或删除。";
  const classicalDirectoryExplanation = classicalGovernanceScope + "目录复核只读取索引：文件数是索引中独立音频路径数，并非目录中的完整文件数。未标记 CUE 不代表没有 CUE。混合专辑或作曲家仅供复核，不会自动移动或删除。";

  function classicalGovernancePatch(row, values) {
    const patch = { id: row.id };
    const expected = {};
    for (const field of ["composer", "work", "part", "album", "albumArtist", "conductor", "ensemble"]) {
      const value = String(values[field] ?? "").trim();
      const original = String(row[field] ?? "");
      if (value !== original) {
        patch[field] = value;
        expected[field] = original;
      }
    }
    if (Object.keys(expected).length === 0) return null;
    patch.expected = expected;
    return patch;
  }

  function openClassicalGovernance() {
    if (!webPlayerMode || !webAuthIsAdmin) return;
    if (document.getElementById("classicalGovernanceOverlay")) return;
    const el = (tag, text, cls) => {
      const node = document.createElement(tag);
      if (cls) node.className = cls;
      if (text != null) node.textContent = text;
      return node;
    };
    const button = (label, click, cls = "subtle") => {
      const b = el("button", label, cls);
      b.type = "button";
      b.onclick = click;
      return b;
    };
    const overlay = el("div", null, "cg-overlay");
    overlay.id = "classicalGovernanceOverlay";
    const sheet = el("section", null, "cg-sheet");
    sheet.setAttribute("role", "dialog");
    sheet.setAttribute("aria-modal", "true");
    sheet.setAttribute("aria-label", "古典库管理");
    const header = el("div", null, "cg-head");
    const title = el("strong", "古典库管理", "cg-title");
    let closed = false;
    let request = 0;
    const previousFocus = document.activeElement;
    const close = () => {
      closed = true;
      request++;
      document.removeEventListener("keydown", onKey);
      overlay.remove();
      previousFocus?.focus?.();
    };
    const onKey = e => { if (e.key === "Escape") close(); };
    const closeButton = button("关闭", close);
    header.append(title, closeButton);
    const modebar = el("div", null, "cg-tabs");
    let mode = "tracks";
    const tracksView = button("曲目索引", () => switchMode("tracks"), "subtle cg-tab");
    const directoriesView = button("目录复核", () => switchMode("directories"), "subtle cg-tab");
    const physicalView = button("实际文件清单", () => switchMode("physical"), "subtle cg-tab");
    modebar.append(tracksView, directoriesView, physicalView);
    const body = el("div", null, "cg-body");
    const explanation = el("p", classicalTrackExplanation, "cg-note");
    const summary = el("p", "正在加载…", "cg-summary");
    summary.setAttribute("aria-live", "polite");
    const filters = el("div", null, "cg-filters");
    const search = el("input", null, "cg-search");
    search.type = "search";
    search.placeholder = "搜索曲目、作曲家、作品或专辑";
    search.setAttribute("aria-label", "搜索古典曲库问题");
    const select = el("select", null, "cg-select");
    select.setAttribute("aria-label", "筛选索引问题");
    function setOptions() {
      const options = mode === "tracks"
        ? [["all", "全部问题"], ["allTracks", "全部古典曲目"], ...Object.entries(classicalGovernanceIssues)]
        : [["all", "全部目录"], ...Object.entries(classicalDirectoryIssues)];
      select.replaceChildren(...options.map(([value, label]) => {
        const opt = el("option", label);
        opt.value = value;
        return opt;
      }));
      select.value = "all";
    }
    setOptions();
    let offset = 0;
    const limit = 30;
    let total = 0;
    const toolbar = el("div", null, "cg-toolbar");
    const status = el("p", "", "cg-status");
    status.setAttribute("role", "status");
    const results = el("div", null, "cg-results");
    const page = el("span", "", "cg-page-info");
    let selectedRows = [];
    const batchStatus = el("span", "", "cg-batch-status");
    batchStatus.setAttribute("role", "status");
    const batchSave = button("保存所选索引", async () => {
      const items = [];
      for (const entry of selectedRows.filter(entry => entry.checkbox.checked)) {
        const patch = classicalGovernancePatch(entry.row, Object.fromEntries(Object.entries(entry.inputs).map(([key, input]) => [key, input.value])));
        if (!patch) continue;
        if (!entry.row.sourceId) { batchStatus.textContent = "所选曲目缺少来源标识，未保存。"; return; }
        const { id, expected, ...fields } = patch;
        items.push({ id, sourceId: entry.row.sourceId, fields, expected });
      }
      if (!items.length) { batchStatus.textContent = "请选择并修改要保存的曲目。"; return; }
      batchSave.disabled = true;
      batchStatus.textContent = "正在保存所选索引…";
      try {
        await callArtistMergeApi("classical-batch-edit-index", { items });
        if (!closed) { await load(); batchStatus.textContent = `已提交 ${items.length} 条索引；请另行核对古典馆展示。`; }
      } catch (err) {
        batchStatus.textContent = err.status === 409 ? "存在并发修改或扫描，批次未保存；请保留输入并稍后重新查询。" : (err.message || "批次保存失败");
      } finally { batchSave.disabled = false; }
    }, "primary");
    const prev = button("上一页", () => { offset = Math.max(0, offset - limit); void load(); });
    const next = button("下一页", () => { if (offset + limit < total) { offset += limit; void load(); } });
    const pagebar = el("div", null, "cg-pager");
    pagebar.append(prev, page, next);
    const submit = button("查询", () => { offset = 0; void load(); }, "primary");
    search.addEventListener("keydown", e => { if (e.key === "Enter") { e.preventDefault(); offset = 0; void load(); } });
    select.onchange = () => { offset = 0; void load(); };
    filters.append(search, select, submit);
    const physicalPanel = el("div", null, "cg-physical");
    physicalPanel.hidden = true;
    const physicalHelp = el("p", "只读盘点指定的三个本地古典音源，检查实际路径和 CUE 引用；不会移动文件或修改标签。取消需要等待当前文件操作返回。清单不等于备份，也不能据此自动删除重复项。", "cg-note");
    const physicalControls = el("div", null, "cg-physical-controls");
    const physicalSource = el("select", null, "cg-physical-source");
    physicalSource.setAttribute("aria-label", "选择盘点音源");
    const physicalStatus = el("p", "请选择音源后开始盘点。", "cg-summary");
    physicalStatus.setAttribute("role", "status");
    const physicalResults = el("div", null, "cg-physical-list");
    const physicalPage = el("span", "", "cg-page-info");
    const physicalCollectionRow = el("div", null, "cg-physical-controls");
    const physicalCollection = el("select", null, "cg-select");
    physicalCollection.setAttribute("aria-label", "清单内容");
    for (const [value, label] of [["errors", "问题"], ["files", "文件"], ["directories", "目录"]]) {
      const option = el("option", label); option.value = value; physicalCollection.appendChild(option);
    }
    let physicalOffset = 0, physicalNext = null, physicalHistory = [];
    const physicalPrev = button("清单上一页", () => { if (physicalHistory.length) { physicalOffset = physicalHistory.pop(); void physicalRefresh(); } });
    const physicalNextButton = button("清单下一页", () => { if (physicalNext != null) { physicalHistory.push(physicalOffset); physicalOffset = physicalNext; void physicalRefresh(); } });
    const physicalStart = button("开始只读盘点", async () => {
      if (!physicalSource.value) return;
      physicalStart.disabled = true;
      try {
        const data = await callArtistMergeApi("classical-physical-manifest-start", { sourceId: physicalSource.value });
        physicalStatus.textContent = data.status === "running" ? "正在盘点。点击刷新进度查看结果。" : String(data.status || "已提交");
        physicalResults.replaceChildren(); physicalPage.textContent = ""; physicalOffset = 0; physicalNext = null; physicalHistory = [];
      } catch (err) { physicalStatus.textContent = err.message || "无法启动盘点"; }
      finally { physicalStart.disabled = false; }
    }, "primary");
    const physicalStop = button("取消盘点", async () => {
      if (!physicalSource.value) return;
      try {
        const data = await callArtistMergeApi("classical-physical-manifest-cancel", { sourceId: physicalSource.value });
        physicalStatus.textContent = data.status === "cancelling" ? "正在取消，等待当前文件操作返回。" : `盘点状态：${data.status}`;
      } catch (err) { physicalStatus.textContent = err.message || "无法取消盘点"; }
    });
    const physicalRefreshButton = button("刷新进度", () => void physicalRefresh());
    physicalSource.onchange = () => { physicalOffset = 0; physicalNext = null; physicalHistory = []; physicalResults.replaceChildren(); physicalPage.textContent = ""; physicalStatus.textContent = "请选择开始盘点或刷新已有任务。"; };
    physicalCollection.onchange = () => { physicalOffset = 0; physicalHistory = []; void physicalRefresh(); };
    async function physicalRefresh() {
      const sid = physicalSource.value;
      if (!sid) return;
      physicalRefreshButton.disabled = true;
      try {
        const data = await callArtistMergeApi("classical-physical-manifest-status", { sourceId: sid, collection: physicalCollection.value, offset: physicalOffset, limit: 50 });
        if (closed || mode !== "physical" || physicalSource.value !== sid) return;
        if (data.status === "running" || data.status === "cancelling") {
          physicalStatus.textContent = data.status === "running" ? "正在盘点。点击刷新进度查看结果。" : "正在取消，等待当前文件操作返回。";
          return;
        }
        if (data.status === "failed") { physicalStatus.textContent = data.error || "盘点失败"; return; }
        const info = data.summary || {};
        physicalStatus.textContent = `${data.status === "cancelled" ? "已取消" : "盘点结束"} · ${info.complete ? "未报告盘点错误" : "清单不完整"} · 文件 ${info.fileCount || 0} · 目录 ${info.directoryCount || 0} · 问题 ${info.errorCount || 0}。未计算文件校验值。`;
        physicalResults.replaceChildren(...(data.items || []).map(item => el("p", typeof item === "string" ? item : [item.path, item.kind, item.error].filter(Boolean).join(" · "), "cg-physical-item")));
        physicalNext = data.nextOffset == null ? null : Number(data.nextOffset);
        physicalPrev.disabled = physicalHistory.length === 0; physicalNextButton.disabled = physicalNext == null;
        physicalPage.textContent = `${(data.items || []).length ? physicalOffset + 1 : 0}–${physicalOffset + (data.items || []).length} / ${Number(data.total) || 0}`;
      } catch (err) { if (!closed && mode === "physical") physicalStatus.textContent = err.message || "无法读取盘点结果"; }
      finally { physicalRefreshButton.disabled = false; }
    }
    async function physicalLoadSources() {
      physicalStatus.textContent = "正在读取允许盘点的音源…";
      try {
        const data = await callArtistMergeApi("classical-physical-manifest-sources", {});
        if (closed || mode !== "physical") return;
        physicalSource.replaceChildren(...(data.sources || []).map(source => { const opt = el("option", `${source.name} · ${source.path}`); opt.value = source.id; return opt; }));
        physicalStatus.textContent = physicalSource.value ? "请选择音源后开始盘点。" : "没有符合范围的启用音源。";
      } catch (err) { if (!closed && mode === "physical") physicalStatus.textContent = err.message || "无法读取音源"; }
    }
    const physicalPager = el("div", null, "cg-pager");
    physicalPager.append(physicalPrev, physicalPage, physicalNextButton);
    physicalControls.append(physicalSource, physicalStart, physicalStop, physicalRefreshButton);
    physicalCollectionRow.append(physicalCollection);
    physicalPanel.append(physicalHelp, physicalControls, physicalStatus, physicalCollectionRow, physicalResults, physicalPager);
    const batchBar = el("div", null, "cg-batch-bar");
    batchBar.append(batchSave, batchStatus);
    toolbar.append(status, batchBar);
    body.append(explanation, summary, filters, toolbar, results, pagebar, physicalPanel);
    sheet.append(header, modebar, body);
    overlay.appendChild(sheet);
    overlay.addEventListener("click", e => { if (e.target === overlay) close(); });
    document.addEventListener("keydown", onKey);
    document.body.appendChild(overlay);
    closeButton.focus();

    function switchMode(nextMode) {
      mode = nextMode;
      request++;
      const physical = mode === "physical";
      physicalPanel.hidden = !physical;
      for (const node of [explanation, summary, filters, toolbar, results, pagebar]) node.hidden = physical;
      batchBar.hidden = mode !== "tracks";
      tracksView.setAttribute("aria-pressed", String(mode === "tracks"));
      directoriesView.setAttribute("aria-pressed", String(mode === "directories"));
      physicalView.setAttribute("aria-pressed", String(physical));
      if (physical) { void physicalLoadSources(); return; }
      offset = 0;
      search.value = "";
      setOptions();
      search.placeholder = mode === "directories" ? "搜索目录、音源、专辑或作曲家" : "搜索曲目、作曲家、作品或专辑";
      search.setAttribute("aria-label", mode === "directories" ? "搜索古典目录" : "搜索古典曲库问题");
      select.setAttribute("aria-label", mode === "directories" ? "筛选目录复核类型" : "筛选索引问题");
      explanation.textContent = mode === "directories" ? classicalDirectoryExplanation : classicalTrackExplanation;
      tracksView.setAttribute("aria-pressed", String(mode === "tracks"));
      directoriesView.setAttribute("aria-pressed", String(mode === "directories"));
      results.replaceChildren();
      void load();
    }
    tracksView.setAttribute("aria-pressed", "true");
    directoriesView.setAttribute("aria-pressed", "false");
    physicalView.setAttribute("aria-pressed", "false");

    function renderDirectory(row) {
      const card = el("article", null, "cg-card");
      const head = el("div", null, "cg-card-head");
      const name = el("strong", row.relDir || "源根目录", "cg-card-title");
      const flagList = (row.flags || []).map(k => classicalDirectoryIssues[k] || k);
      const labels = el("p", flagList.join(" · ") || "暂无索引标记", flagList.length ? "cg-flags" : "cg-flags cg-flags-ok");
      head.append(name, labels);
      const source = el("p", row.sourceName || row.sourceId || "未知音源", "cg-card-meta");
      const counts = el("p", `索引曲目 ${row.trackCount || 0} · 独立音频路径 ${row.fileCount || 0}`, "cg-card-meta");
      const tagsBox = el("div", null, "cg-dir-tags");
      const albums = el("p", "专辑标签：" + ((row.albums || []).join("、") || "未填写"));
      const composers = el("p", "作曲家标签：" + ((row.composers || []).join("、") || "未填写"));
      tagsBox.append(albums, composers);
      card.append(head, source, counts, tagsBox);
      return card;
    }

    function renderRow(row) {
      const card = el("article", null, "cg-card");
      const head = el("div", null, "cg-card-head");
      const titleRow = el("div", null, "cg-card-title-row");
      const selectLabel = el("label", "选择此曲目 ", "cg-check");
      const checkbox = el("input"); checkbox.type = "checkbox";
      checkbox.setAttribute("aria-label", "批量选择：" + (row.title || "未命名曲目"));
      selectLabel.appendChild(checkbox);
      const name = el("strong", row.title || "未命名曲目", "cg-card-title");
      titleRow.append(selectLabel, name);
      const issueLabels = (row.issues || []).map(k => classicalGovernanceIssues[k] || k);
      const flags = el("p", issueLabels.join(" · ") || "字段已填写", issueLabels.length ? "cg-flags" : "cg-flags cg-flags-ok");
      head.append(titleRow, flags);
      const context = el("p", [row.artist, row.album, row.sourceName].filter(Boolean).join(" · "), "cg-card-meta");
      card.append(head, context);
      const form = el("div", null, "cg-fields");
      const inputs = {};
      for (const [key, label] of [["composer", "作曲家"], ["work", "作品名"], ["part", "乐章"], ["album", "专辑名"], ["albumArtist", "专辑艺人"], ["conductor", "指挥"], ["ensemble", "乐团／演奏团"]]) {
        const wrapper = el("label", label + " ", "cg-field");
        const input = el("input");
        input.type = "text";
        input.value = row[key] || "";
        input.setAttribute("aria-label", label + "：" + (row.title || "未命名曲目"));
        inputs[key] = input;
        wrapper.appendChild(input);
        form.appendChild(wrapper);
      }
      selectedRows.push({ row, checkbox, inputs });
      const foot = el("div", null, "cg-card-foot");
      const result = el("span", "", "cg-row-status");
      result.setAttribute("role", "status");
      const save = button("保存索引", async () => {
        if (!webPlayerMode || !webAuthIsAdmin) { result.textContent = "需要管理员权限"; return; }
        const patch = classicalGovernancePatch(row, Object.fromEntries(Object.entries(inputs).map(([k, v]) => [k, v.value])));
        if (!patch) { result.textContent = "没有需要保存的更改"; return; }
        save.disabled = true;
        result.textContent = "正在保存索引…";
        try {
          await callArtistMergeApi("library-edit-track", patch);
          if (!closed) await load();
        } catch (err) {
          result.textContent = err.status === 409
            ? "索引已被其他操作修改，本次未保存。请先保留输入内容，再重新查询后重试。"
            : (err.message || "保存失败");
        } finally { save.disabled = false; }
      }, "subtle");
      foot.append(result, save);
      card.append(form, foot);
      return card;
    }

    async function load() {
      const serial = ++request;
      status.textContent = "正在查询索引…";
      prev.disabled = next.disabled = true;
      try {
        const data = await callArtistMergeApi(mode === "tracks" ? "classical-governance-audit" : "classical-directory-preview", { query: search.value.trim(), issue: select.value, offset, limit });
        if (closed || serial !== request) return;
        total = Number(data.total) || 0;
        const s = data.summary || {};
        if (mode === "directories") {
          summary.textContent = `启用的古典来源原始索引：目录 ${s.directories || 0} 个 · 曲目 ${s.tracks || 0} 首 · 独立音频路径 ${s.files || 0} 个；多专辑 ${s.mixedAlbums || 0} · 多作曲家 ${s.mixedComposers || 0} · 缺作曲家 ${s.missingComposer || 0} · 作曲家待核 ${s.genericComposer || 0} · CUE 标记 ${s.cue || 0} · 源根目录 ${s.root || 0}。`;
          results.replaceChildren(...(data.directories || []).map(renderDirectory));
          status.textContent = total ? `共 ${total} 个索引目录` : "当前筛选没有匹配的索引目录";
        } else {
          summary.textContent = `启用的古典来源原始索引：${s.tracks || 0} 首 · ${s.albums || 0} 个专辑标签组合 · ${s.composers || 0} 个作曲家标签；缺作曲家 ${s.missingComposer || 0} · 作曲家待核 ${s.genericComposer || 0} · 缺作品 ${s.missingWork || 0} · 缺专辑 ${s.missingAlbum || 0}。`;
          selectedRows = [];
          results.replaceChildren(...(data.issues || []).map(renderRow));
          status.textContent = select.value === "allTracks"
          ? (total ? `共 ${total} 首索引曲目` : "没有符合条件的索引曲目")
          : (total ? `共 ${total} 首待核对` : "当前筛选没有待核对的曲目");
        }
        page.textContent = total ? `${offset + 1}–${Math.min(offset + limit, total)} / ${total}` : "0 / 0";
        prev.disabled = offset <= 0;
        next.disabled = offset + limit >= total;
      } catch (err) {
        if (!closed && serial === request) status.textContent = err.message || "查询失败";
      }
    }
    void load();
  }
