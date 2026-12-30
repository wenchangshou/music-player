  // Work detail. A recording may skip, re-order or split movements. Disc/track
  // numbers describe a release, so never use them (or array positions) as IDs.
  function describeClassicalMovement(track) {
    function parseNumber(raw) {
      if (!raw) return 0;
      if (/^\d+$/.test(raw)) return Number(raw);
      if (/^[IVX]+$/i.test(raw)) {
        const roman = raw.toUpperCase();
        if (!/^X{0,3}(IX|IV|V?I{0,3})$/.test(roman)) return 0;
        const values = { I: 1, V: 5, X: 10 };
        return [...roman].reduce((n, c, i) => n + values[c] * (values[c] < values[roman[i + 1]] ? -1 : 1), 0);
      }
      const digits = "〇一二三四五六七八九";
      const [tens, units] = raw.split("十");
      if (units == null) return Math.max(0, digits.indexOf(raw));
      return (tens ? digits.indexOf(tens) : 1) * 10 + digits.indexOf(units);
    }

    const title = String(track.title || "").normalize("NFKC").trim();
    const fields = [track.part, track.movementLabel].map(s => String(s || "").normalize("NFKC").trim());
    // The mirror can translate “I. Allegro” to “快板”. Recover explicit
    // numbering from the unabridged title, not a work's opus or catalogue no.
    const prefix = /^(?:第\s*([一二三四五六七八九]?十[一二三四五六七八九]?|[一二三四五六七八九]|\d{1,3})\s*(?:乐章|樂章|曲)|([ivx]+|\d{1,3})(?=[.、:)\s\-–—]|$))[.、:)\s\-–—]*/i;
    function movementSegment(text) {
      const parts = text.split(/:\s*|\s[-–—]\s/);
      // A work title can itself start with a number, e.g. “4 Seasons”.
      // Ignore it if no explicit movement follows the catalogue reference.
      for (let i = parts.length - 1; i >= 0; i--) {
        if (!prefix.test(parts[i])) continue;
        if (i === 0 && /^\d/.test(text) && (/^\d+\s+Seasons\b/i.test(text) || /\b(?:Op|BWV|RV|KV?)\.?\s*\d/i.test(text))) continue;
        return parts.slice(i).join(" – ");
      }
      return "";
    }
    const originals = [title, track.origTitle, track.orig_title].filter(Boolean)
      .map(text => movementSegment(String(text).normalize("NFKC").trim())).filter(Boolean);
    const segment = originals[0] || title.split(":").pop().trim();
    const markers = fields.concat(originals).map(s => s.match(prefix)).filter(Boolean);
    const numbers = new Set(markers.map(m => parseNumber(m[1] || m[2])).filter(Boolean));
    if (numbers.size > 1) return { track, name: "", label: fields[1] || fields[0] || segment };
    const number = numbers.values().next().value;
    const label = [fields[1], fields[0], segment].map(s => s.replace(prefix, "").trim()).find(Boolean) || "";
    const name = label.toLowerCase().replace(/[\s\p{P}]+/gu, "");
    return { track, number, label, name };
  }

  function compareMovements(left, right) {
    function uniqueIndex(items, key) {
      const index = new Map();
      for (const item of items) {
        const k = item[key];
        if (k) index.set(k, index.has(k) ? null : item);
      }
      return index;
    }

    const a = left.map(describeClassicalMovement);
    const b = right.map(describeClassicalMovement);
    const pairs = new Map();
    const paired = new Set();
    const namesA = uniqueIndex(a, "name");
    const namesB = uniqueIndex(b, "name");
    for (const [from, to] of [[uniqueIndex(a, "number"), uniqueIndex(b, "number")], [namesA, namesB]]) {
      for (const [k, x] of from) {
        const y = to.get(k);
        if (!x || !y || pairs.has(x) || paired.has(y)) continue;
        if (x.number && y.number && x.number !== y.number) continue;
        // If each title points uniquely to a different movement in the other
        // recording, the tags disagree. Do not compare unrelated durations.
        if (x.name !== y.name && namesA.get(x.name) === x && namesB.get(y.name) === y &&
            namesA.get(y.name) && namesB.get(x.name)) continue;
        pairs.set(x, y);
        paired.add(y);
      }
    }

    const rows = a.map(x => [x, pairs.get(x)]);
    for (const y of b) if (!paired.has(y)) rows.push([null, y]);
    // A may itself be an excerpt. Keep the explicit order when B fills
    // in missing movements, but do not reorder unnumbered or repeated sets.
    const ordinal = ([x, y]) => x?.number || y?.number;
    if (rows.length > a.length && rows.every(ordinal) && new Set(rows.map(ordinal)).size === rows.length) {
      rows.sort((x, y) => ordinal(x) - ordinal(y));
    }
    return rows.map(row => {
      const [x, y] = row;
      const number = ordinal(row);
      const labels = [x?.label, x?.name !== y?.name && y?.label].filter(Boolean);
      const title = [number && `第 ${number} 乐章`, labels.join(" / ")].filter(Boolean).join(" · ") || "未命名乐章";
      const secondsA = Number(x?.track.duration);
      const secondsB = Number(y?.track.duration);
      const delta = secondsA > 0 && secondsB > 0 ? Math.round(secondsB) - Math.round(secondsA) : null;
      return { a: x?.track, b: y?.track, title, delta };
    });
  }

  function canAuditionPair(a, b) {
    return [a, b].every(t => t?.id && t.id !== "0") && String(a.id) !== String(b.id);
  }

  function findAlignedSwitchTarget(rows, currentTrackId, currentPositionMs = 0) {
    const curId = currentTrackId != null ? String(currentTrackId) : "";
    const rawPosMs = Math.max(0, Math.round(Number(currentPositionMs) || 0));
    const clampMs = track => {
      const dur = Number(track?.duration || 0);
      if (dur > 2) return Math.min(rawPosMs, Math.round((dur - 1.5) * 1000));
      return rawPosMs;
    };
    if (curId) {
      for (const row of rows || []) {
        if (!canAuditionPair(row.a, row.b)) continue;
        if (String(row.a.id) === curId) {
          return { fromSide: "A", toSide: "B", track: row.b, title: row.title, seekMs: clampMs(row.b) };
        }
        if (String(row.b.id) === curId) {
          return { fromSide: "B", toSide: "A", track: row.a, title: row.title, seekMs: clampMs(row.a) };
        }
      }
    }
    const firstPair = (rows || []).find(r => canAuditionPair(r.a, r.b));
    if (!firstPair) return null;
    return { fromSide: "", toSide: "A", track: firstPair.a, title: firstPair.title, seekMs: 0 };
  }

  function chooseComparisonB(performances) {
    const code = p => String(p.guideCode || "").normalize("NFKC").toLowerCase().replace(/[.\s]+/g, "");
    const a = performances[0];
    const source = code(a);
    const options = performances.slice(1).map((b, i) => {
      const rows = compareMovements(a.tracks, b.tracks);
      const paired = rows.filter(row => row.a && row.b).length;
      const other = code(b);
      return {
        index: i + 1,
        paired,
        complete: paired === rows.length,
        rehearsal: Boolean(b.rehearsal),
        cross: Boolean(source && other && source !== other)
      };
    });
    // A catalogue alias may only have one excerpt. Prefer a complete pair
    // over a partial one and keep the original order for matching editions.
    options.sort((x, y) =>
      Boolean(y.paired) - Boolean(x.paired) ||
      x.rehearsal - y.rehearsal ||
      y.complete - x.complete ||
      y.paired - x.paired ||
      (x.paired && y.cross - x.cross)
    );
    return options[0].index;
  }

  function comparisonIdentity(p) {
    const first = p.tracks?.[0]?.id;
    return JSON.stringify([p.sourceWorkKey, p.recordingKey || p.albumKey, first]);
  }

  function initialComparison(performances, previous) {
    // A list index changes when a recording is marked as preferred.
    if (Array.isArray(previous) && previous.length === 2) {
      const identities = performances.map(comparisonIdentity);
      const [a, b] = previous.map(key => identities.indexOf(key));
      if (a >= 0 && b >= 0 && a !== b) return [a, b];
    }
    return [0, chooseComparisonB(performances)];
  }

  function movementComparison(performances, previous, onSelection) {
    const section = document.createElement("section");
    section.className = "movement-compare";
    section.setAttribute("aria-label", "乐章对照");
    section.innerHTML = `
      <div class="mc-head">
        <h3>乐章对照</h3>
        <small>点时长试听单版，点 A → B 连听两版，或同秒瞬切实时盲听对比</small>
        <div class="mc-head-actions">
          <button type="button" class="subtle mc-instant-ab" title="保留当前乐章播放秒数，瞬间切换至另一版本的对应乐章同秒位置">
            ⚡ 同秒瞬切 A↔B
          </button>
          <button type="button" class="ghost mc-swap" aria-label="互换 A 和 B 的录音">
            <svg class="icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M3 7h17l-4-4M21 17H4l4 4"/></svg>
            互换 A/B
          </button>
        </div>
      </div>
      <div class="mc-picks"></div>
      <div class="mc-list"></div>
      <small class="mc-note" role="status"></small>
      <button type="button" class="ghost mc-more"></button>`;
    const picks = section.querySelector(".mc-picks");
    const list = section.querySelector(".mc-list");
    const note = section.querySelector(".mc-note");
    const more = section.querySelector(".mc-more");
    const selected = initialComparison(performances, previous);
    const remember = () => onSelection?.(selected.map(i => comparisonIdentity(performances[i])));
    let expanded = false;
    let currentRows = [];
    const instantBtn = section.querySelector(".mc-instant-ab");
    instantBtn.onclick = async () => {
      const [aPerf, bPerf] = selected.map(index => performances[index]);
      const curTrack = lastState?.nowPlaying || lastState?.queue?.[lastState?.index] || null;
      const live = (typeof webPlayerMode !== "undefined" && webPlayerMode && typeof getWebAudioProgress === "function")
        ? getWebAudioProgress()
        : null;
      const curSec = live
        ? live.pos
        : (typeof livePlaybackSeconds === "function" ? livePlaybackSeconds() : (Number(lastState?.position || 0) / 1000));
      const curPosMs = Math.max(0, Math.round((Number.isFinite(curSec) ? curSec : 0) * 1000));
      const plan = findAlignedSwitchTarget(currentRows, curTrack?.id, curPosMs);
      if (!plan) {
        toast("当前 A/B 录音没有可同秒瞬切的配对乐章", "i-info");
        return;
      }
      const targetPerf = plan.toSide === "B" ? bPerf : aPerf;
      const perfTracks = Array.isArray(targetPerf?.tracks) && targetPerf.tracks.length ? targetPerf.tracks : [plan.track];
      const targetIdx = Math.max(0, perfTracks.findIndex(t => String(t?.id) === String(plan.track.id)));
      instantBtn.disabled = true;
      try {
        await playTracks(perfTracks, false, targetIdx);
        if (plan.seekMs > 400) {
          if (typeof webPlayerMode !== "undefined" && webPlayerMode && typeof seekWebAudioMs === "function") {
            const el = typeof webAudioEl !== "undefined" ? webAudioEl : $("webLosslessAudio");
            if (el && el.readyState < 1) {
              el.addEventListener("loadedmetadata", function onInstantSeekMeta() {
                el.removeEventListener("loadedmetadata", onInstantSeekMeta);
                seekWebAudioMs(plan.seekMs);
              }, { once: true });
            } else {
              seekWebAudioMs(plan.seekMs);
            }
          }
          call("seek", { ms: plan.seekMs }).catch(() => {});
          toast(`⚡ 已同秒瞬切至版本 ${plan.toSide}（${plan.title} · ${clock(Math.round(plan.seekMs / 1000))}）`, "i-sparkles");
        } else if (!plan.fromSide) {
          toast(`⚡ 已开始播放版本 A（${plan.title}）· 再次点击即可同秒瞬切到版本 B`, "i-sparkles");
        } else {
          toast(`⚡ 已切换至版本 ${plan.toSide}（${plan.title}）`, "i-sparkles");
        }
      } finally {
        instantBtn.disabled = false;
      }
    };
    section.querySelector(".mc-swap").onclick = () => {
      selected.reverse();
      remember();
      draw();
    };
    const name = p => p.performerLine || p.album || "未知演绎";
    const choices = ["A", "B"].map((side, i) => {
      const pick = document.createElement("div");
      pick.className = "mc-pick";
      pick.innerHTML = `<div class="mc-art"></div><div class="mc-caption"><b>${side}</b><span class="mc-code"></span><small></small></div><select aria-label="录音 ${side}"></select>`;
      const select = pick.querySelector("select");
      performances.forEach((p, index) => {
        const status = p.rehearsal ? "排练" : p.coverage?.status !== "complete" && p.coverage?.label;
        const who = (p.credits || []).slice(0, 2).map(c => splitBilingualName(c.name).primary).join(" / ") || name(p);
        const label = [`录音 ${p.versionNumber || index + 1}`, status, who, recordingDateText(p), p.guideCode,
          p.album !== who && p.album].filter(Boolean).join(" · ");
        select.add(new Option(label, index));
      });
      select.onchange = () => {
        const value = Number(select.value);
        if (value === selected[1 - i]) selected[1 - i] = selected[i];
        else expanded = false;
        selected[i] = value;
        remember();
        draw();
      };
      picks.appendChild(pick);
      return { select, art: pick.querySelector(".mc-art"), code: pick.querySelector(".mc-code"), caption: pick.querySelector("small") };
    });

    function audition(track, side) {
      if (!track) {
        const gap = document.createElement("span");
        gap.className = "mc-gap";
        gap.textContent = "—";
        return gap;
      }
      const button = document.createElement("button");
      button.type = "button";
      button.className = "mc-play";
      button.innerHTML = `<svg class="icon" aria-hidden="true"><use href="#i-play"/></svg>`;
      button.append(side + "  " + (track.duration > 0 ? clock(Math.round(track.duration)) : "试听"));
      const code = performances[selected[side === "A" ? 0 : 1]].guideCode;
      button.title = [`试听 ${side}`, code, track.title || track.movementLabel || "未命名乐章"].filter(Boolean).join(" · ");
      button.setAttribute("aria-label", button.title);
      button.onclick = () => playTracks([track]);
      return button;
    }

    function draw() {
      const [a, b] = selected.map(index => performances[index]);
      choices.forEach(({ select, art, code, caption }, i) => {
        const perf = performances[selected[i]];
        select.selectedIndex = selected[i];
        select.title = select.selectedOptions[0].text;
        code.hidden = !perf.guideCode;
        code.textContent = code.title = perf.guideCode || "";
        art.replaceChildren(shelfCover(perf.cover, name(perf), false));
        caption.textContent = [perf.preferred && "首选", perf.rehearsal ? "排练" : perf.coverage?.label, recordingDateText(perf), classicalDuration(perf.duration), perf.audioBadge, perf.label].filter(Boolean).join(" · ");
      });
      const rows = compareMovements(a.tracks || [], b.tracks || []);
      currentRows = rows;
      const hasAnyPair = rows.some(row => canAuditionPair(row.a, row.b));
      instantBtn.hidden = !hasAnyPair;
      const missing = rows.filter(row => !row.a || !row.b).length;
      note.hidden = !missing;
      note.textContent = missing ? `${missing} 条音轨无法按乐章编号或名称配对，已单独列出。` : "";
      const limit = 6;
      more.hidden = rows.length <= limit;
      function showRows() {
        list.replaceChildren();
        for (const { a, b, title, delta } of rows.slice(0, expanded ? rows.length : limit)) {
          const row = document.createElement("div");
          row.className = "mc-row";
          const label = document.createElement("span");
          label.textContent = title;
          const diff = document.createElement("small");
          diff.className = "mc-delta";
          diff.textContent = delta == null ? "—" : delta === 0 ? "等长" : `B ${delta > 0 ? "长" : "短"} ${clock(Math.abs(delta))}`;
          row.append(label, audition(a, "A"), audition(b, "B"), diff);
          if (canAuditionPair(a, b)) {
            const pair = guideButton("mc-pair", "A → B", () => {
              const start = async () => {
                pair.disabled = true;
                try { await playTracks([a, b], false, 0, "A → B · " + title); }
                finally { pair.disabled = false; }
              };
              const modes = [lastState?.shuffle && "随机播放", lastState?.repeat === 2 && "单曲循环"].filter(Boolean);
              if (!modes.length) return start();
              openConfirmModal("按 A、B 顺序连听？", "将关闭" + modes.join("和") + "，依次播放同一乐章的两份录音。", start);
            });
            pair.title = "依次播放 A 和 B · " + title;
            pair.setAttribute("aria-label", pair.title);
            row.appendChild(pair);
          }
          list.appendChild(row);
        }
        more.textContent = expanded ? "收起" : `展开全部 ${rows.length} 行`;
        more.setAttribute("aria-expanded", String(expanded));
      }
      more.onclick = () => { expanded = !expanded; showRows(); };
      showRows();
    }
    draw();
    return section;
  }
