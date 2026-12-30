  // A listening pause is an account-wide, time-limited preference. The server
  // keeps the history and decides which plays are used, including offline plays.
  const tuningDefaults = { familiar: 60, rediscover: 20, explore: 20, taste: "balanced", fatigue: "balanced", smartMix: false };
  const tuningRatios = { familiar: "熟悉歌曲", rediscover: "久未听", explore: "新发现" };
  const tuningTaste = { balanced: "均衡", recent: "偏近期", longTerm: "偏长期" };
  const tuningFatigue = { balanced: "适中", gentle: "轻度", strong: "较强", off: "关闭" };

  function validPersonalMix(value) {
    const percentages = Object.keys(tuningRatios).map(k => value?.[k]);
    return percentages.every(v => Number.isInteger(v) && v >= 0 && v <= 100)
      && percentages.reduce((sum, v) => sum + v, 0) === 100
      && Object.hasOwn(tuningTaste, value.taste) && Object.hasOwn(tuningFatigue, value.fatigue)
      && (value.smartMix === undefined || typeof value.smartMix === "boolean");
  }

  function validPersonalTuning(value) {
    return validPersonalMix(value) && Number.isSafeInteger(value.version) && value.version >= 0
      && Number.isSafeInteger(value.pauseUntil) && value.pauseUntil >= 0;
  }

  function samePersonalMix(a, b) {
    return Object.keys(tuningDefaults).every(k => k === "smartMix" ? !!a[k] === !!b[k] : a[k] === b[k]);
  }

  // While a slider moves, keep the proportions of the two other pools.
  // Typed percentages allow setting all three precisely, without redistribution.
  function balancePersonalMix(mix, field, value) {
    const [other, last] = Object.keys(tuningRatios).filter(k => k !== field);
    const total = mix[other] + mix[last];
    const left = 100 - value;
    const next = total > 0 ? Math.round(left * mix[other] / total) : Math.round(left / 2);
    return { ...mix, [field]: value, [other]: next, [last]: left - next };
  }

  function learningPauseText(tuning) {
    if (!tuning || tuning.pauseUntil <= Date.now() / 1000) return "";
    const until = new Date(tuning.pauseUntil * 1000);
    const tomorrow = new Date().toDateString() === until.toDateString() ? "" : "明天 ";
    return tomorrow + until.toLocaleTimeString("zh-CN", { hour: "2-digit", minute: "2-digit", hour12: false });
  }

  function syncPersonalTuning(state, value) {
    if (state !== personalAccount()) return;
    const next = validPersonalTuning(value) ? value : null;
    if (next && state.tuning && next.version < state.tuning.version) return;
    if (state.radio && learningPauseText(next) && !learningPauseText(state.tuning)) clearRadioLearning(state);
    state.tuning = next;
    const pause = $("miniLearningPaused");
    if (pause) {
      const until = learningPauseText(next);
      pause.hidden = !until;
      pause.title = until ? "本次不计入偏好，" + until + " 恢复。点击调整推荐" : "";
      pause.onclick = event => {
        event.stopPropagation();
        openPersonalTuning(state);
      };
    }
    if (!next) state.tuningDialog?.close();
    else state.tuningDialog?.sync(next);
  }

  async function updatePersonalTuning(state, expectedVersion, changes) {
    if (state !== personalAccount() || !state.tuning || state.tuningPending) return;
    if (state.tuning.version !== expectedVersion) throw new Error("其他设备已调整推荐，请重新确认");
    const isPause = typeof changes.pauseLearning === "boolean";
    if (isPause) {
      if (!!learningPauseText(state.tuning) === changes.pauseLearning) return;
    } else {
      if (!validPersonalMix(changes.tuning)) throw new Error("请将三项比例合计调整为 100%");
      if (samePersonalMix(changes.tuning, state.tuning)) return;
    }
    state.tuningPending = true;
    async function reload() {
      const host = activeView === "home" && $("homeDiscoverBody")?.querySelector(".personal-home");
      if (host) await loadPersonalHome(host, true, true);
      else await readPersonalHome(state);
    }
    try {
      const payload = isPause ? { pauseLearning: changes.pauseLearning } : {
        tuning: Object.fromEntries(Object.keys(tuningDefaults)
          .filter(k => k !== "smartMix" || state.learning)
          .map(k => [k, k === "smartMix" ? !!changes.tuning[k] : changes.tuning[k]]))
      };
      const result = await personalRequest(state, "personal-tuning", { ...payload, expectedVersion });
      if (state !== personalAccount()) return;
      if (!result?.ok || !validPersonalTuning(result.tuning) || result.tuning.version < expectedVersion
          || (!isPause && !samePersonalMix(changes.tuning, result.tuning))) {
        throw new Error(result?.error || "服务器未确认推荐设置");
      }
      state.version++;
      smartPlaylistsCache = [];
      syncPersonalTuning(state, result.tuning);
      try { await reload(); }
      catch {
        if (state === personalAccount()) {
          state.signature = null;
          if (activeView === "home" && state.host?.isConnected && state.homeData) {
            renderPersonalHome(state.host, state, state.homeData);
          }
          toast("已保存，请刷新页面获取新的推荐", "i-info");
        }
      }
      if (state !== personalAccount()) return;
      // Another client can commit between our acknowledgement and the home
      // refresh. Never leave a draft associated with that client's version.
      if (state.tuning?.version !== result.tuning.version) throw new Error("其他设备已调整推荐，请重新确认");
      return result.tuning;
    } catch (error) {
      if (state !== personalAccount()) return;
      if (error.status !== 409) throw error;
      await reload();
      if (state === personalAccount()) throw new Error("其他设备已调整推荐，已更新，请重新确认");
    } finally {
      state.tuningPending = false;
    }
  }

  function appendPersonalTuning(state, head, shortcuts) {
    const entry = homeButton("调整推荐", () => openPersonalTuning(state), "ghost personal-tune", "sliders");
    entry.setAttribute("aria-haspopup", "dialog");
    shortcuts.append(entry);
    const until = learningPauseText(state.tuning);
    if (!until) return;
    const notice = document.createElement("div");
    notice.className = "tuning-notice";
    const version = state.tuning.version;
    const resume = homeButton("恢复计入偏好", async () => {
      resume.disabled = true;
      try {
        if (await updatePersonalTuning(state, version, { pauseLearning: false })) toast("已恢复计入偏好", "i-check");
      } catch (err) {
        if (state === personalAccount()) toast(err.message || "未能恢复，请重试", "i-info");
      } finally { resume.disabled = false; }
    }, "ghost tuning-resume");
    notice.append(homeText("span", "本次不计入偏好 · " + until + " 恢复"), resume);
    head.append(notice);
  }

  function openPersonalTuning(state) {
    if (state !== personalAccount() || !state.tuning || state.tuningPending) return;
    state.dialog?.close();
    const dialog = state.dialog = document.createElement("dialog");
    dialog.className = "personal-feedback personal-tuning";
    dialog.setAttribute("aria-label", "调整推荐");
    const header = document.createElement("header");
    const close = homeButton("", () => dialog.close(), "icon-btn", "close");
    close.setAttribute("aria-label", "关闭调整推荐");
    header.append(homeText("strong", "调整推荐"), close);
    const body = document.createElement("div");
    body.className = "tuning-body";
    const total = homeText("small", "");
    total.setAttribute("aria-live", "polite");
    const label = document.createElement("div");
    label.className = "tuning-label";
    label.append(homeText("strong", "随心听比例"), total);
    body.append(label);
    let saved = state.tuning;
    let draft = { ...saved };
    let busy = false;
    let dragging;
    const rows = {};
    for (const [field, text] of Object.entries(tuningRatios)) {
      const row = document.createElement("div");
      row.className = "tuning-row";
      const slider = document.createElement("input");
      const number = document.createElement("input");
      slider.type = "range";
      number.type = "number";
      number.name = field;
      number.inputMode = "numeric";
      for (const input of [slider, number]) {
        input.min = "0";
        input.max = "100";
        input.step = "1";
      }
      slider.setAttribute("aria-label", text + "占比");
      number.setAttribute("aria-label", text + "百分比");
      slider.oninput = () => {
        if (!dragging || dragging.field !== field) dragging = { field, start: validPersonalMix(draft) ? draft : saved };
        draft = balancePersonalMix(dragging.start, field, Number(slider.value));
        paint();
      };
      slider.onchange = () => { dragging = null; };
      number.oninput = () => {
        dragging = null;
        draft[field] = number.valueAsNumber;
        paint(number);
      };
      row.append(homeText("span", text), slider, number, homeText("span", "%"));
      rows[field] = { slider, number };
      body.append(row);
    }
    body.append(homeText("small", "拖动会自动平衡，也可输入百分比。每次最多 20 首，曲目不足时会少一些，0% 的类别不参与。"));
    let smart, hint;
    if (state.learning) {
      const line = document.createElement("label");
      line.className = "tuning-label tuning-smart";
      smart = document.createElement("input");
      smart.type = "checkbox";
      smart.name = "smartMix";
      smart.setAttribute("role", "switch");
      smart.onchange = () => { draft.smartMix = smart.checked; paint(); };
      line.append(homeText("strong", "智能调整比例"), smart);
      hint = homeText("small", "");
      body.append(line, hint);
    }
    const selects = {};
    for (const [field, title, choices, hint] of [
      ["taste", "听歌口味", tuningTaste, "偏近期会更快跟随最近的口味，偏长期更看重一直爱听的歌。"],
      ["fatigue", "听腻降频", tuningFatigue, "近期反复听的录音会暂时减少推荐，过一段时间再出现。"]
    ]) {
      const line = document.createElement("label");
      line.className = "tuning-label";
      const select = selects[field] = document.createElement("select");
      select.name = field;
      for (const [value, text] of Object.entries(choices)) {
        const option = homeText("option", text);
        option.value = value;
        select.append(option);
      }
      select.onchange = () => { draft[field] = select.value; paint(); };
      line.append(homeText("strong", title), select);
      body.append(line, homeText("small", hint));
    }
    const pause = homeButton("", () => submit(true), "subtle tuning-pause");
    const pauseHint = homeText("small", "");
    const temporary = document.createElement("div");
    temporary.className = "tuning-temporary";
    temporary.append(pause, pauseHint);
    body.append(temporary);
    const footer = document.createElement("footer");
    const status = homeText("small", "同账号同步");
    status.setAttribute("role", "status");
    const reset = homeButton("恢复默认", () => {
      draft = { ...tuningDefaults };
      paint();
    }, "ghost tuning-default");
    const save = homeButton("保存", () => submit(false), "primary tuning-save");
    footer.append(reset, status, save);
    dialog.append(header, body, footer);

    function paint(typing) {
      const valid = validPersonalMix(draft);
      let sum = 0;
      for (const [field, { slider, number }] of Object.entries(rows)) {
        const value = draft[field];
        sum += value;
        if (typing !== number) number.value = Number.isFinite(value) ? String(value) : "";
        slider.value = Number.isFinite(value) ? String(value) : "0";
        slider.style.setProperty("--pct", slider.value + "%");
        slider.setAttribute("aria-valuetext", slider.value + "%");
        slider.disabled = number.disabled = busy;
      }
      for (const [k, input] of Object.entries(selects)) {
        input.value = draft[k];
        input.disabled = busy;
      }
      if (smart) {
        smart.checked = !!draft.smartMix;
        smart.disabled = busy;
        const mix = state.effectiveMix;
        hint.textContent = state.dnaSupported && samePersonalMix(draft, saved) && mix?.adaptive
          ? "结合音乐 DNA，当前采用 " + Object.entries(tuningRatios).map(([k, title]) => title + " " + mix[k] + "%").join(" · ")
          : !smart.checked ? "按上面的比例选歌。开启后可根据你对推荐的反应微调。"
          : !samePersonalMix(draft, saved) ? "保存后会以你的比例为基准微调，0% 的类别保持关闭。"
          : mix?.adaptive ? "当前采用 " + Object.entries(tuningRatios).map(([k, title]) => title + " " + mix[k] + "%").join(" · ")
          : "正在积累反馈，暂时按你的比例选歌。";
      }
      total.textContent = valid ? "合计 100%" : Number.isInteger(sum) && sum !== 100 ? "合计 " + sum + "%，需为 100%" : "请输入 0–100 的整数";
      total.classList.toggle("danger-text", !valid);
      const until = learningPauseText(saved);
      pause.textContent = until ? "恢复计入偏好" : "本次不计入偏好";
      pauseHint.textContent = until ? until + " 自动恢复。暂停期间仍保留历史和红心。"
        : "立即生效。同账号 2 小时内开始的播放只记入历史，不影响推荐，可提前恢复。";
      pause.disabled = busy;
      reset.disabled = busy || samePersonalMix(draft, tuningDefaults);
      save.disabled = busy || !valid || samePersonalMix(draft, saved);
    }

    function sync(next) {
      if (busy) return;
      if (saved.version === next.version && saved.pauseUntil === next.pauseUntil) {
        if (smart && !dragging) paint(document.activeElement);
        return;
      }
      const changed = !samePersonalMix(saved, next);
      const editing = !samePersonalMix(saved, draft);
      dragging = null;
      saved = next;
      if (changed && editing) {
        // Never silently rebase stale edits onto someone else's choices.
        status.textContent = "其他设备已修改，请重新调整";
      } else status.textContent = "已从其他设备同步";
      if (changed || !editing) draft = { ...next };
      paint();
    }

    async function submit(toggle) {
      if (busy || state !== personalAccount() || state.dialog !== dialog) return;
      busy = true;
      status.textContent = "同步中…";
      paint();
      const dirty = !samePersonalMix(saved, draft);
      const change = toggle ? { pauseLearning: !learningPauseText(saved) } : { tuning: draft };
      try {
        const result = await updatePersonalTuning(state, saved.version, change);
        if (!result || state !== personalAccount()) return;
        saved = state.tuning;
        if (toggle && dirty && state.dialog === dialog) {
          status.textContent = "已切换，推荐设置尚未保存";
        } else {
          if (state.dialog === dialog) dialog.close();
          toast(toggle ? (change.pauseLearning ? "本次不计入偏好，2 小时后自动恢复" : "已恢复计入偏好") : "推荐设置已保存", "i-check");
        }
      } catch (error) {
        if (state !== personalAccount()) return;
        if (state.dialog !== dialog) toast(error.message || "保存失败", "i-info");
        else {
          if (state.tuning?.version !== saved.version && state.tuning) {
            saved = state.tuning;
            draft = { ...saved };
          }
          status.textContent = error.message || "保存失败，请重试";
        }
      } finally {
        busy = false;
        if (state.dialog === dialog) paint();
      }
    }

    state.tuningDialog = { sync, close: () => dialog.close() };
    dialog.onkeydown = event => event.stopPropagation();
    dialog.onclose = () => {
      if (state.dialog === dialog) state.dialog = null;
      if (state.tuningDialog?.sync === sync) state.tuningDialog = null;
      dialog.remove();
    };
    document.body.append(dialog);
    paint();
    dialog.showModal();
  }
