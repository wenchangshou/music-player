  // Editorial entries live in the shared Android asset. Library IDs stay untouched:
  // one catalogue number may lead to several groups of recordings (RV and Op., for example).
  function guideFold(value) {
    return String(value || "").normalize("NFKD").toLowerCase().replace(/[\u0300-\u036f]/g, "")
      .replace(/[^a-z0-9\u3400-\u9fff]+/g, "").replace(/kv(?=\d)/g, "k").replace(/opus(?=\d)/g, "op");
  }

  function guideComposerKey(key) {
    return key === "saint-saens" ? "saint_saens" : key;
  }

  function guidePerson(key) {
    return composerGuide.find(person => person.key === guideComposerKey(key));
  }

  function guideNumber(value) {
    const code = guideFold(value);
    return /^(?:(?:bwv|k|op|woo|rv|hwv|wwv|d|s|l|cd|m|h|r|wab)\d+[a-z]?|hob[ivx]+[a-z]?\d+)(?:no\d+)?$/.test(code) ? code : "";
  }

  function compileGuide(composers) {
    const entries = [], numbers = new Map(), titles = new Map();
    for (const composer of composers) {
      for (const work of composer.works) {
        const labels = [work.code, ...(work.aliases || [])];
        const entry = {
          composer, work, codes: labels.map(guideNumber).filter(Boolean),
          search: [composer.name, composer.fullName, composer.latin, composer.key, composer.era,
            composer.origin, work.title, work.english, work.form, ...labels].map(guideFold)
        };
        entries.push(entry);
        const prefix = composer.key + ":";
        for (const label of labels) {
          const code = guideNumber(label);
          if (code) numbers.set(prefix + code, entry);
        }
        // Only the complete titles identify an unnumbered work. Nicknames and
        // movement titles are useful for searches but can refer to several works.
        for (const alias of work.aliases || []) {
          if (/^Symphony No\. \d+$/i.test(alias)) titles.set(prefix + guideFold(alias), entry);
        }
        if (!entry.codes.length) {
          for (const title of [work.english, work.title, work.code]) titles.set(prefix + guideFold(title), entry);
        }
      }
    }
    return { composers, entries, numbers, titles };
  }

  const classicalGuide = compileGuide(composerGuide);

  let classicalGuideIntroRev = -1;
  let classicalGuideIntroInflight = null;

  function applyClassicalGuideIntroductions(payload) {
    const map = payload && typeof payload.introductions === "object" && payload.introductions
      ? payload.introductions
      : null;
    if (!map) return false;
    let changed = false;
    for (const entry of classicalGuide.entries) {
      const k = entry.composer.key + "::" + entry.work.code;
      if (!Object.prototype.hasOwnProperty.call(map, k)) continue;
      const next = typeof map[k] === "string" ? map[k] : "";
      if (String(entry.work.introduction || "") !== next) {
        entry.work.introduction = next;
        changed = true;
      }
    }
    const rev = Number(payload.guideRevision);
    if (Number.isFinite(rev)) {
      if (classicalGuideIntroRev !== rev) changed = true;
      classicalGuideIntroRev = rev;
    }
    return changed;
  }

  function refreshClassicalGuideIntroductions() {
    if (classicalGuideIntroInflight) return classicalGuideIntroInflight;
    const req = (async () => {
      try {
        let data = null;
        if (typeof callCloud === "function" && (webPlayerMode || (typeof cloudScopeActive === "function" && cloudScopeActive()))) {
          data = await callCloud("library", { action: "classical-guide-introductions" });
        } else if (typeof fetch === "function") {
          const headers = {};
          const tok = typeof key === "string" ? key : "";
          if (tok) headers["Authorization"] = "Bearer " + tok;
          const resp = await fetch("/api/classical/guide-introductions", { cache: "no-store", headers });
          if (resp.ok) data = await resp.json();
        }
        return data ? applyClassicalGuideIntroductions(data) : false;
      } catch (_) {
        return false;
      } finally {
        classicalGuideIntroInflight = null;
      }
    })();
    classicalGuideIntroInflight = req;
    return req;
  }

  const guideCodePattern = /\b(?:Hob\.?\s*[IVX]+[a-z]?\s*[:.]?\s*\d+|(?:BWV|KV?|Op(?:us)?|WoO|RV|HWV|WWV|D|S|L|CD|M|H|R|WAB)\.?\s*\d+[a-z]?(?:\s*,?\s*No\.?\s*\d+)?)\b/i;

  function guideRecordingReference(summary, guide = classicalGuide) {
    const [owner, id = ""] = String(summary.key || "").split("::");
    if (owner && summary.composerKey && owner !== summary.composerKey) return;
    const prefix = guideComposerKey(summary.composerKey || owner) + ":";
    const identify = code => {
      const entry = guide.numbers.get(prefix + code);
      if (!entry) return;
      const caption = [entry.work.code, ...(entry.work.aliases || [])].find(label => guideNumber(label) === code);
      return { entry, code: caption };
    };
    if (prefix === "smetana:") {
      const entry = guide.titles.get(prefix + "frommylife");
      const title = guideFold(summary.title);
      const quartet = /^(?:弦乐四重奏第1首e小调|第一弦乐四重奏我的生活|stringquartetno1ineminor)(?:jb1)?$/.test(title);
      // JB 1 is shared by many works. Only accept the truncated key with a matching title.
      if (entry && (/^cat:jb1:105(?:#no1)?$/.test(id) ||
          (/^cat:jb1(?:#no1)?$/.test(id) && quartet))) {
        return { entry, code: "JB 1:105", joinByTitle: true };
      }
      if (entry && id.startsWith("title:") &&
          /^stringquartetno1ineminor(?:jb1105)?(?:frommylife|zmehozivota)$/.test(guideFold(id.slice(6)))) {
        return { entry, code: entry.work.code, joinByTitle: true };
      }
    }
    if (id.startsWith("cat:")) {
      const code = id.slice(4);
      // Older JB summaries can omit the part after the colon. JB 1 alone
      // is ambiguous, so require the cycle title as well.
      if (prefix === "smetana:" && code === "jb1" && /我的祖国|m[aá] vlast/i.test(summary.title)) {
        const entry = guide.titles.get(prefix + guideFold("Má vlast"));
        return entry && { entry, code: "" };
      }
      // '#no' may be a set member (Op. 28 No. 15) or simply the work's
      // ordinal in its genre (Cello Suite No. 1, BWV 1007).
      return identify(guideNumber(code)) || identify(guideNumber(code.split("#")[0]));
    }
    const original = id.replace(/^title:/, "");
    for (const text of [original, summary.title || ""]) {
      const code = text.match(guideCodePattern);
      if (code) return identify(guideNumber(code[0]));
      const title = guideFold(text.replace(/^(symphony\s+no\.?\s*\d+)\s+in\s+.+$/i, "$1"));
      const found = guide.titles.get(prefix + title);
      if (found) return { entry: found, code: "" };
    }
  }

  function guideEntryForRecording(summary, guide = classicalGuide) {
    return guideRecordingReference(summary, guide)?.entry;
  }

  function guideRecordings(works) {
    const links = new Map();
    for (const summary of works || []) {
      const entry = guideEntryForRecording(summary);
      if (!entry) continue;
      if (!links.has(entry.work)) links.set(entry.work, []);
      links.get(entry.work).push(summary);
    }
    return links;
  }

  function findGuideEntries(state, query, links) {
    const words = query.trim().normalize("NFKC")
      .replace(/\b(Hob)\.?\s*([ivx]+[a-z]?)\s*[:.]?\s*(?=\d)/gi, "$1$2")
      .replace(/\b(Op(?:us)?|S)\.?\s*(\d+)\s*,?\s*(?:No|Nr|\/)\.?\s*(\d+)/gi, "$1$2no$3")
      .replace(/\b(?:KV|K)[.\s]*(?=\d)/gi, "K")
      .replace(/\b(BWV|RV|Op|WoO|HWV|WWV|D|S|L|CD|M|H|R|WAB|No)[.\s]*(?=\d)/gi, "$1")
      .split(/\s+/).map(guideFold).filter(Boolean);
    return classicalGuide.entries.filter(({ composer, work, codes, search }) =>
      (!state.composerKey || composer.key === state.composerKey)
      && (!state.era || state.era === composer.era)
      && (!state.form || state.form === work.form)
      && (state.guideScope !== "owned" || links.has(work))
      && (state.guideScope !== "missing" || !links.has(work))
      && words.every(word => guideNumber(word)
        ? codes.some(code => code === word || code.startsWith(word + "no"))
        : search.some(s => s.includes(word)))
    );
  }

  function guideEl(tag, cls, text) {
    const el = document.createElement(tag);
    el.className = cls;
    if (text != null) el.textContent = text;
    return el;
  }

  function guideButton(cls, text, onClick) {
    const btn = guideEl("button", cls, text);
    btn.type = "button";
    btn.onclick = onClick;
    return btn;
  }

  function guidePortrait(c) {
    const frame = guideEl("span", "guide-portrait", c.latin.split(" ").pop()[0]);
    const portrait = guideEl("img", "");
    portrait.loading = "lazy";
    portrait.alt = "";
    if (Number.isFinite(c.portraitY)) portrait.style.objectPosition = "50% " + c.portraitY + "%";
    portrait.onerror = () => portrait.remove();
    portrait.src = "/classical/portraits/" + c.key + ".jpg";
    frame.setAttribute("aria-hidden", "true");
    frame.appendChild(portrait);
    return frame;
  }

  function guideDisplayTitle(summary) {
    const entry = guideEntryForRecording(summary);
    if (!entry) return summary.title;
    const { code, title } = entry.work;
    return guideNumber(code) ? title + " · " + code : title;
  }

  function guidePlatforms() {
    return ["qobuz", "tidal", "netease"].filter(isSearchPlatformAllowed);
  }

  async function guideSearch(query) {
    const platforms = guidePlatforms();
    if (!platforms.length) {
      try {
        await navigator.clipboard.writeText(query);
        toast("已复制检索词 · " + query, "i-info");
      } catch {
        openCustomModal("复制检索词", "当前账号未开启在线音乐搜索，请复制下方检索词：", query, () => {});
        setTimeout(() => $("customModalInput")?.select?.(), 20);
      }
      return;
    }
    currentSearchSource = platforms.filter(p => p !== "netease").join(",") || "netease";
    currentSearchKind = "ALBUM";
    $("globalSearchInput").value = query;
    syncSearchSourceControls();
    searchKindButtons.forEach(b => b.setAttribute("aria-current", String(b.dataset.searchKind === "ALBUM")));
    showView("search");
    executeGlobalSearch();
  }

  function guideQuery(c, w) {
    const surname = c.latin.split(" ").pop();
    return surname + " " + (guideNumber(w.code) ? w.code : w.english);
  }

  function appendGuideGallery(host, local, query, nav) {
    const { era, alpha, form, label, hiRes } = classicalWebState;
    if (alpha || form || label || hiRes) return;
    const people = composerGuide.filter(c => (!era || c.era === era) &&
      (!query || [c.name, c.fullName, c.latin, c.key].some(n => guideFold(n).includes(guideFold(query)))));
    if (!people.length) return;
    const counts = new Map(local.map(c => [guideComposerKey(c.key), c.workCount]));
    const rail = guideEl("div", "guide-gallery");
    const head = guideEl("div", "classical-section-head guide-section");
    head.append(guideEl("h3", "", "作曲家人物馆"), guideEl("span", "", people.length + " 位 · 按出生年份"));
    const pager = guideEl("div", "guide-pager");
    for (const direction of [-1, 1]) {
      const arrow = guideButton("icon-btn", "", () => {
        const first = rail.firstElementChild;
        const step = (rail.children[1]?.offsetLeft || 0) - first.offsetLeft || rail.clientWidth;
        rail.scrollBy({ left: direction * step * Math.max(1, Math.floor(rail.clientWidth / step)), behavior: "smooth" });
      });
      arrow.innerHTML = '<svg class="icon"><use href="#i-back"/></svg>';
      arrow.setAttribute("aria-label", direction === -1 ? "上一组作曲家" : "下一组作曲家");
      pager.appendChild(arrow);
    }
    function updateArrows() {
      pager.hidden = rail.classList.contains("expanded") || rail.scrollWidth <= rail.clientWidth;
      pager.firstChild.disabled = rail.scrollLeft < 2;
      pager.lastChild.disabled = rail.scrollLeft + rail.clientWidth >= rail.scrollWidth - 2;
    }
    rail.addEventListener("scroll", updateArrows, { passive: true });
    if (typeof ResizeObserver !== "undefined") {
      const observer = new ResizeObserver(() => rail.isConnected ? updateArrows() : observer.disconnect());
      observer.observe(rail);
    }
    if (people.length > 1) {
      const all = guideButton("guide-link guide-expand", "", () => {
        classicalWebState.galleryOpen = !classicalWebState.galleryOpen;
        syncRouteToHash(true);
        expand();
      });
      function expand() {
        const open = !!classicalWebState.galleryOpen;
        rail.classList.toggle("expanded", open);
        all.setAttribute("aria-expanded", String(open));
        all.textContent = open ? "收起" : "展开全部";
        updateArrows();
      }
      expand();
      head.appendChild(all);
    }
    head.appendChild(pager);
    for (const c of people) {
      const card = guideButton("guide-person", "", () => nav({ tab: "works", composerKey: c.key }));
      const count = counts.get(c.key);
      card.append(guidePortrait(c), guideEl("strong", "", c.name),
        guideEl("span", "guide-years", c.years), guideEl("small", "", c.era + (count ? " · " + count + " 部" : "")));
      rail.appendChild(card);
    }
    host.append(head, rail);
    requestAnimationFrame(updateArrows);
  }

  function appendGuideProfile(host, c, nav) {
    const hero = guideEl("section", "classical-editorial-hero guide-profile");
    const copy = guideEl("div", "guide-story");
    const line = guideEl("div", "ed-eyebrow");
    line.append(guideEl("span", "", c.era + "　/　" + c.origin + "　/　" + c.years),
      guideButton("guide-link", "返回名录", () => nav({ tab: "composers" })));
    const life = guideEl("ol", "guide-life");
    for (const [year, event] of c.timeline) {
      const point = guideEl("li", "");
      point.append(guideEl("time", "", year), guideEl("span", "", event));
      life.appendChild(point);
    }
    copy.append(line, guideEl("h2", "ed-title", c.fullName), guideEl("div", "ed-orig", c.latin), guideEl("p", "", c.bio));
    if (c.source || c.image) copy.appendChild(profileSources(c));
    hero.append(guidePortrait(c), copy, life);
    host.appendChild(hero);
  }

  function guideWorkAction(c, w, matches, compact = false) {
    const box = guideEl("div", "guide-actions");
    if (!matches.length) {
      const enabled = guidePlatforms().length > 0;
      const action = enabled ? "在线找录音" : "复制检索词";
      const btn = guideButton("guide-online", action, () => guideSearch(guideQuery(c, w)));
      btn.setAttribute("aria-label", action + " · " + w.title);
      btn.title = guideQuery(c, w);
      if (enabled) btn.innerHTML += '<svg class="icon"><use href="#i-search"/></svg>';
      box.appendChild(btn);
    } else {
      const start = matches.find(m => m.preferredAlbumKey) || matches.find(m => !m.rehearsal) || matches[0];
      const cross = matches.length > 1 && new Set(matches.map(m => guideRecordingReference(m)?.code)).size > 1;
      if (cross) {
        const open = guideButton("guide-link guide-cross", "跨编号对比", () => showClassicalWork(start));
        open.title = matches.map(m => guideRecordingReference(m).code).join(" / ");
        open.setAttribute("aria-label", w.title + " · 跨编号对比 · " + open.title);
        box.appendChild(open);
      } else {
        for (const summary of matches) {
          const label = summary.versionCount > 1 ? summary.versionCount + " 个版本" : "馆藏录音";
          const open = guideButton("guide-link", label, () => showClassicalWork(summary));
          open.title = summary.title;
          open.setAttribute("aria-label", summary.title + " · " + label);
          box.appendChild(open);
        }
      }
      if (!compact) {
        const play = guideButton("icon-btn shelf-play", "", () => playClassicalWork(play, () => start));
        play.setAttribute("aria-label", "播放 " + w.title);
        play.innerHTML = '<svg class="icon"><use href="#i-play"/></svg>';
        box.appendChild(play);
      }
    }
    return box;
  }

  function guideWorkDescription(w) {
    const description = guideEl("p", "guide-description");
    if (w.introduction) description.appendChild(guideEl("span", "guide-introduction", w.introduction));
    if (w.note) {
      const tip = guideEl("span", "guide-listening-tip");
      tip.append(guideEl("strong", "", "聆听提示："), document.createTextNode(w.note));
      description.appendChild(tip);
    }
    return description;
  }

  function appendGuidePicks(host, c, links, nav) {
    const head = guideEl("div", "classical-section-head guide-section");
    head.append(guideEl("h3", "", "从这里听起"),
      guideButton("guide-link", "全部代表作 · " + c.works.length, () => nav({ tab: "guide", composerKey: c.key })));
    const picks = guideEl("div", "guide-picks");
    c.works.slice(0, 3).forEach((w, i) => {
      const card = guideEl("article", "guide-pick");
      const top = guideEl("div", "guide-pick-head");
      top.append(guideEl("span", "", i ? w.form : "入门推荐"), guideEl("span", "", w.code));
      card.append(top, guideEl("h4", "", w.title), guideWorkDescription(w), guideWorkAction(c, w, links.get(w) || [], true));
      picks.appendChild(card);
    });
    host.append(head, picks);
    appendCycleLinks(host, c, c.works, links);
  }

  function renderGuide(host, works, query, nav, unavailable) {
    const links = guideRecordings(works);
    const state = classicalWebState;
    const entries = findGuideEntries(state, query, links);
    const count = entries.filter(e => links.has(e.work)).length;
    $("libraryCountText").textContent = entries.length + " 部代表作" + (unavailable ? " · 馆藏暂不可用" : " · 馆藏匹配 " + count + " 部");
    const tools = guideEl("div", "guide-filters");
    const people = state.era ? composerGuide.filter(c => c.era === state.era) : composerGuide;
    const pool = classicalGuide.entries.filter(e => people.includes(e.composer) && (!state.composerKey || e.composer.key === state.composerKey));
    const options = labels => Array.from(new Set(labels)).map(s => [s, s]);
    for (const [key, label, choices] of [
      ["era", "全部时期", options(composerGuide.map(c => c.era))],
      ["composerKey", "全部作曲家", people.map(c => [c.key, c.name])],
      ["form", "全部体裁", options(pool.map(e => e.work.form))],
      ["guideScope", "全部作品", [["owned", "已入藏"], ["missing", "未匹配馆藏"]]]
    ]) {
      const select = guideEl("select", "");
      select.setAttribute("aria-label", label);
      for (const [value, title] of [["", label], ...choices]) select.add(new Option(title, value, false, value === state[key]));
      select.onchange = () => {
        state[key] = select.value;
        if (key === "era") state.composerKey = "";
        if (key === "era" || key === "composerKey") state.form = "";
        loadLibrary();
      };
      tools.appendChild(select);
    }
    if (query || state.composerKey || state.era || state.form || state.guideScope) {
      tools.appendChild(guideButton("guide-link", "重置", () => nav({ tab: "guide" })));
    }
    host.appendChild(tools);
    if (!entries.length) {
      host.appendChild(guideEl("p", "guide-empty", "图鉴里没有匹配的作品，试试其他编号、曲名或作曲家。"));
      return;
    }
    let previous, group;
    for (const { composer: c, work: w } of entries) {
      if (c !== previous) {
        previous = c;
        group = guideEl("section", "guide-group");
        const profile = guideButton("guide-identity", "", () => nav({ tab: "works", composerKey: c.key }));
        profile.append(guidePortrait(c), guideEl("h3", "", c.name), guideEl("span", "", c.latin),
          guideEl("small", "", c.era + " · " + c.years));
        group.appendChild(profile);
        appendCycleLinks(group, c, entries.filter(e => e.composer === c).map(e => e.work), links);
        host.appendChild(group);
      }
      const row = guideEl("article", "guide-row");
      const copy = guideEl("div", "guide-work");
      copy.append(guideEl("h4", "", w.title), guideEl("small", "", w.english + " · " + w.form + (w.movements ? " · " + w.movements + " 个乐章" : "")));
      const code = guideEl("span", "guide-code", w.code);
      for (const alias of w.aliases || []) {
        if (guideNumber(alias)) code.append(guideEl("small", "", alias));
      }
      row.append(code, copy, guideWorkDescription(w),
        guideWorkAction(c, w, links.get(w) || []));
      group.appendChild(row);
    }
  }
