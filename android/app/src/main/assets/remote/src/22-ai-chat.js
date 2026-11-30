  // =========================================================================
  // AI 对话：悬浮按钮 + 抽屉。模型用文字 JSON 调用工具（搜索 / 曲目 / 播放 / 下载），
  // 只能引用工具结果里的编号（r1、r2…），前端据此渲染封面卡片。离线时退回本地曲库搜索。
  // =========================================================================

  const CHAT_STORE_KEY = "tidal_ai_chat_v1";
  const CHAT_MAX_STEPS = 5;
  const CHAT_MAX_SAVED = 60;

  const chat = {
    messages: [],   // { role: "user" | "assistant", text, cards: [{ ref, note }], notes: [] }
    items: {},      // ref -> 条目（专辑 / 单曲 / 艺人）
    seq: 0,
    busy: false,
    open: false
  };

  function chatLoad() {
    try {
      const saved = JSON.parse(localStorage.getItem(CHAT_STORE_KEY) || "null");
      if (saved && Array.isArray(saved.messages)) {
        chat.messages = saved.messages.slice(-CHAT_MAX_SAVED);
        chat.items = saved.items || {};
        chat.seq = saved.seq || 0;
      }
    } catch {}
  }

  function chatSave() {
    // 只保留仍被消息引用、或最近产生的条目，避免本地存储无限增长。
    const used = new Set();
    chat.messages.forEach(m => (m.cards || []).forEach(c => used.add(c.ref)));
    const items = {};
    Object.entries(chat.items).forEach(([ref, item]) => {
      if (used.has(ref) || Number(ref.slice(1)) > chat.seq - 60) items[ref] = item;
    });
    chat.items = items;
    try {
      localStorage.setItem(CHAT_STORE_KEY, JSON.stringify({ messages: chat.messages.slice(-CHAT_MAX_SAVED), items, seq: chat.seq }));
    } catch {}
  }

  // --- 条目登记：工具结果统一成精简结构，并分配编号 ---
  function chatRegister(raw, type, source) {
    const ref = "r" + (++chat.seq);
    const item = {
      ref, type, source,
      id: String(raw.id ?? raw.uuid ?? ""),
      title: raw.title || raw.name || "",
      artist: raw.artist || raw.subtitle || raw.detail || "",
      album: raw.album || "",
      cover: getArtworkUrl(raw, 320) || "",
      year: raw.year || "",
      count: raw.count || 0,
      duration: raw.duration || 0
    };
    // 在线专辑的 subtitle 是「艺人 · 年份」。
    const m = !raw.artist && /^(.*?)(?:\s*·\s*)?(\d{4})$/.exec(item.artist);
    if (m) { item.artist = m[1]; item.year = item.year || m[2]; }
    if (type === "album" && source === "local") item.tracks = (raw.tracks || []).map(t => chatTrackLite(t));
    chat.items[ref] = item;
    return item;
  }

  function chatTrackLite(t) {
    return { id: t.id, title: t.title, artist: t.artist, album: t.album, cover: t.cover };
  }

  function chatDescribe(item) {
    const kind = { album: "专辑", track: "单曲", artist: "艺人" }[item.type] || item.type;
    const src = { local: "本地", tidal: "TIDAL", qobuz: "Qobuz", netease: "网易云" }[item.source] || item.source;
    const parts = [`${item.ref} ${kind}|${src}`, item.title];
    if (item.artist && item.type !== "artist") parts.push(item.artist);
    if (item.type === "track" && item.album) parts.push(`《${item.album}》`);
    if (item.year) parts.push(item.year);
    if (item.count) parts.push(`${item.count}首`);
    if (item.duration) parts.push(formatChatDuration(item.duration));
    return parts.join(" | ");
  }

  function formatChatDuration(sec) {
    const s = Math.round(Number(sec) || 0);
    return s ? `${Math.floor(s / 60)}:${String(s % 60).padStart(2, "0")}` : "";
  }

  // --- 工具 ---
  const CHAT_TOOLS = {
    async search_local({ query }) {
      const res = await call("library", { action: "local", query: String(query || ""), limit: 200 });
      const tracks = res.tracks || [];
      const albums = new Map();
      tracks.forEach(t => {
        const key = `${t.album || ""}|${t.artist || ""}`;
        if (!t.album) return;
        if (!albums.has(key)) albums.set(key, { id: "local:" + key, title: t.album, artist: t.artist, cover: t.cover, year: t.year, tracks: [] });
        albums.get(key).tracks.push(t);
      });
      const out = [];
      [...albums.values()].slice(0, 8).forEach(a => {
        a.count = a.tracks.length;
        out.push(chatRegister(a, "album", "local"));
      });
      tracks.slice(0, 12).forEach(t => out.push(chatRegister(t, "track", "local")));
      return out.length ? out.map(chatDescribe).join("\n") : "本地曲库无结果";
    },

    async search_online({ query, kind = "album", source = "tidal" }) {
      const src = source === "netease" || source === "qobuz" ? source : "tidal";
      const q = String(query || "").trim();
      if (!q) return "缺少 query";
      const k = String(kind).toLowerCase();
      if (k === "track") {
        const res = await call("library", { action: `${src}-search`, query: q });
        const list = (res.tracks || []).slice(0, 12).map(t => chatRegister(t, "track", src));
        return list.length ? list.map(chatDescribe).join("\n") : "无结果";
      }
      const KIND = k === "artist" ? "ARTIST" : "ALBUM";
      const res = await call("library", { action: `${src}-collections`, kind: KIND, query: q });
      const list = (res.collections || []).slice(0, 10).map(c => chatRegister(c, KIND === "ARTIST" ? "artist" : "album", src));
      return list.length ? list.map(chatDescribe).join("\n") : "无结果";
    },

    async album_tracks({ ref }) {
      const item = chat.items[ref];
      if (!item) return `未知编号 ${ref}`;
      if (item.type === "artist") {
        const res = await call("library", { action: `${item.source}-artist-albums`, collection: item.id });
        const list = (res.collections || []).slice(0, 20).map(c => chatRegister(c, "album", item.source));
        return list.length ? list.map(chatDescribe).join("\n") : "该艺人暂无专辑";
      }
      const tracks = await chatAlbumTracks(item);
      return tracks.length
        ? tracks.slice(0, 30).map((t, i) => `${i + 1}. ${t.title}${t.duration ? " " + formatChatDuration(t.duration) : ""}`).join("\n")
        : "没有曲目";
    },

    async play({ ref, queue }) {
      const item = chat.items[ref];
      if (!item) return `未知编号 ${ref}`;
      if (queue && item.type === "track") {
        await call("add", { id: item.id, next: true });
        return `已把「${item.title}」排到下一首`;
      }
      const tracks = item.type === "track" ? [item] : await chatAlbumTracks(item);
      if (!tracks.length) return "没有可播放的曲目";
      await playTracks(tracks.map(chatTrackLite));
      return `开始播放「${item.title}」`;
    },

    async download({ refs, target = "" }) {
      const list = (Array.isArray(refs) ? refs : [refs]).map(r => chat.items[r]).filter(Boolean);
      if (!list.length) return "没有有效编号";
      let targetSourceId = "";
      let targetDesc = "";
      if (target) {
        try {
          const dlCfg = await call("downloads", { action: "settings" });
          const sources = dlCfg?.settings?.sources || [];
          const needle = String(target).trim().toLowerCase();
          const hit = sources.find(s =>
            s.id.toLowerCase() === needle ||
            s.name.toLowerCase().includes(needle) ||
            (needle.includes("古典") || needle === "classical" ? s.libraryType === "classical" : false) ||
            (needle.includes("本地") || needle === "local" ? s.kind === "local" : false)
          );
          if (hit) {
            targetSourceId = hit.id;
            targetDesc = `（目标：${hit.name}）`;
          }
        } catch (_) {}
      }
      const lines = [];
      const tidalTrackIds = [];
      const neteaseTracks = [];
      for (const item of list.slice(0, 10)) {
        if (item.source === "local") {
          lines.push(`${item.ref}：已在本地曲库中，无需下载`);
          continue;
        }
        if (item.type === "artist") {
          lines.push(`${item.ref}：艺人不能直接下载，请先用 album_tracks 查专辑`);
          continue;
        }
        if (item.type === "track" && item.source === "tidal") {
          tidalTrackIds.push(Number(item.id));
          continue;
        }
        if (item.type === "track" && item.source === "netease") {
          neteaseTracks.push({
            id: Number(item.id),
            kind: "netease",
            source: "网易云",
            title: item.title || "",
            artist: item.artist || "",
            album: item.album || "",
            cover: item.cover || "",
          });
          continue;
        }
        try {
          let req;
          if (item.source === "qobuz") {
            req = item.type === "track"
              ? { source: "qobuz", ids: [Number(item.id)] }
              : { source: "qobuz", album: item.id };
          } else if (item.source === "netease") {
            req = { source: "netease", album: item.id };
          } else {
            req = { album: item.id };
          }
          if (targetSourceId) req.targetSourceId = targetSourceId;
          const res = await call("download", { ...req, quality: "BEST" });
          lines.push(`${item.ref}：「${item.title}」已加入 ${res.queued ?? 0} 首${res.skipped ? `，${res.skipped} 首已存在` : ""}${targetDesc}`);
        } catch (err) {
          lines.push(`${item.ref}：下载失败（${err.message}）`);
        }
      }
      if (tidalTrackIds.length) {
        try {
          const req = { ids: tidalTrackIds, quality: "BEST" };
          if (targetSourceId) req.targetSourceId = targetSourceId;
          const res = await call("download", req);
          lines.push(`TIDAL 单曲已加入 ${res.queued ?? 0} 首${res.skipped ? `，${res.skipped} 首已存在` : ""}${targetDesc}`);
        } catch (err) {
          lines.push(`TIDAL 单曲下载失败（${err.message}）`);
        }
      }
      if (neteaseTracks.length) {
        try {
          const req = { source: "netease", netease: neteaseTracks, quality: "BEST" };
          if (targetSourceId) req.targetSourceId = targetSourceId;
          const res = await call("download", req);
          lines.push(`网易云单曲已加入 ${res.queued ?? 0} 首${res.skipped ? `，${res.skipped} 首已存在` : ""}${targetDesc}`);
        } catch (err) {
          lines.push(`网易云单曲下载失败（${err.message}）`);
        }
      }
      toast("AI 已提交下载任务", "i-download");
      return lines.join("\n");
    },

    async release_radar({ artists, scan = false } = {}) {
      const action = scan || (Array.isArray(artists) && artists.length) ? "release-radar-scan" : "release-radar";
      const res = await call("library", {
        action,
        artists: Array.isArray(artists) ? artists : undefined,
        sync: Boolean(scan || (Array.isArray(artists) && artists.length)),
      });
      const items = (res.items || []).slice(0, 12).map(a => chatRegister({
        id: a.id,
        title: a.title,
        artist: a.artist,
        year: a.year || "",
        cover: a.cover || "",
        tracks: a.tracks || 0,
      }, "album", a.source || "qobuz"));
      if (!items.length) return "新碟雷达暂未发现库外近期新发行专辑（可传入 scan=true 或指定艺人名重新扫描）";
      return items.map(chatDescribe).join("\n");
    }
  };

  async function chatAlbumTracks(item) {
    if (item.source === "local") return item.tracks || [];
    const res = await call("library", { action: `${item.source}-collection`, kind: "ALBUM", collection: item.id });
    return res.tracks || [];
  }

  // --- 提示词与对话循环 ---
  function chatSystemPrompt() {
    const now = lastState && Array.isArray(lastState.queue) ? lastState.queue[lastState.index] : null;
    const playing = now ? `当前正在播放：${now.title} — ${now.artist}${now.album ? `《${now.album}》` : ""}` : "当前没有播放";
    return `你是「听音室」播放器里的音乐助理，懂古典、爵士、摇滚、流行与发烧录音。用户用中文和你聊天来找歌、找专辑、了解音乐、播放和下载。
${playing}。

你每次只输出一个 JSON 对象，不要输出任何其他文字：
{"say":"给用户看的话","actions":[{"tool":"工具名","args":{...}}],"show":[{"ref":"r3","note":"一句话介绍"}]}

工具：
- search_local {"query":"关键词"}：搜机内/云端已有曲库（优先查重）。
- search_online {"query":"艺人 专辑名","kind":"album|track|artist","source":"tidal|qobuz|netease"}：在线搜索。TIDAL 与 Qobuz 有 Hi-Res，古典和爵士优先试 Qobuz；中文/华语可搜 netease。
- album_tracks {"ref":"r3"}：查看专辑曲目；对艺人编号则列出其专辑。
- play {"ref":"r3","queue":false}：播放专辑或单曲；queue=true 时单曲排到下一首。
- download {"refs":["r3","r5"],"target":""}：把 TIDAL / Qobuz / 网易云 的专辑或单曲以最高无损音质加入下载队列；若用户指定落盘位置（如“古典馆”“本地缓存”），把关键词填到 target。
- release_radar {"artists":[],"scan":false}：查看或扫描常听艺人/作曲家近期新发行的库外 Hi-Res 专辑。

规则：
1. 需要信息时先只给 actions（say 可以简短说明在做什么），系统会把结果以「[工具结果]」发回给你，然后你再继续。
2. 只能引用工具结果里出现过的编号，绝不编造编号、专辑或曲目。搜不到就换关键词（英文原名、艺人名）再搜，最多尝试几次后如实告诉用户。
3. 最终回复时 actions 为空，show 列出要展示成封面卡片的编号（最多 8 个），note 写一句有信息量的介绍（年代、厂牌、录音、地位等你确知的内容，不确定就不写）。say 里可以做更完整的介绍和推荐理由，用 **粗体** 强调，不要重复罗列卡片里已有的标题。
4. 用户明确要求下载时直接调用 download，不必再确认；推荐类请求只展示，不要擅自下载。用户说「本地有没有」就查 search_local。
5. 同一专辑有多个版本时，优先原版/重制版中最权威的一个，并在 note 说明版本区别。`;
  }

  function chatHistoryForModel() {
    const msgs = [];
    let budget = 9000;
    for (let i = chat.messages.length - 1; i >= 0 && msgs.length < 16; i--) {
      const m = chat.messages[i];
      if (m.pending) continue;
      let text = m.text || "";
      if (m.role === "assistant" && m.cards && m.cards.length) {
        text += "\n[已展示] " + m.cards.map(c => chat.items[c.ref] ? chatDescribe(chat.items[c.ref]) : c.ref).join("；");
      }
      if (m.role === "assistant") text = JSON.stringify({ say: text, actions: [], show: [] });
      budget -= text.length;
      if (budget < 0) break;
      msgs.unshift({ role: m.role, content: text });
    }
    return msgs;
  }

  function parseChatReply(text) {
    const data = extractJson(text);
    if (data && typeof data === "object") {
      return {
        say: typeof data.say === "string" ? data.say : "",
        actions: Array.isArray(data.actions) ? data.actions.filter(a => a && CHAT_TOOLS[a.tool]).slice(0, 4) : [],
        show: Array.isArray(data.show) ? data.show : []
      };
    }
    return { say: String(text || "").trim(), actions: [], show: [] };
  }

  async function chatRunTurn(userText, liveMsg) {
    const convo = [{ role: "system", content: chatSystemPrompt() }, ...chatHistoryForModel()];
    const shown = [];
    const sayParts = [];
    for (let step = 0; step < CHAT_MAX_STEPS; step++) {
      const reply = parseChatReply(await callAiChat({ messages: convo, temperature: 0.4, scene: "chat", maxTokens: 1600, timeout: 60000 }));
      convo.push({ role: "assistant", content: JSON.stringify(reply) });
      reply.show.forEach(s => {
        const ref = typeof s === "string" ? s : s && s.ref;
        if (ref && chat.items[ref] && !shown.some(x => x.ref === ref)) shown.push({ ref, note: (s && s.note) || "" });
      });
      if (!reply.actions.length) {
        if (reply.say) sayParts.push(reply.say);
        break;
      }
      if (reply.say) chatSetStatus(liveMsg, reply.say);
      const results = [];
      for (const action of reply.actions) {
        chatSetStatus(liveMsg, chatActionLabel(action));
        let out;
        try {
          out = await CHAT_TOOLS[action.tool](action.args || {});
        } catch (err) {
          out = `出错：${err.message}`;
        }
        results.push(`${action.tool} ${JSON.stringify(action.args || {})}\n${out}`);
        if (action.tool === "download" || action.tool === "play") liveMsg.notes.push(out);
      }
      convo.push({ role: "user", content: "[工具结果]\n" + results.join("\n\n") });
      if (step === CHAT_MAX_STEPS - 2) convo.push({ role: "user", content: "请根据已有结果给出最终回复（actions 为空）。" });
    }
    liveMsg.text = sayParts.join("\n\n") || (shown.length ? "" : "这次没有找到合适的结果，换个说法试试？");
    liveMsg.cards = shown.slice(0, 8);
  }

  function chatActionLabel(action) {
    const a = action.args || {};
    switch (action.tool) {
      case "search_local": return `正在搜本地曲库：${a.query || ""}`;
      case "search_online": return `正在 ${a.source === "netease" ? "网易云" : "TIDAL"} 搜索：${a.query || ""}`;
      case "album_tracks": return "正在查看曲目…";
      case "play": return "正在播放…";
      case "download": return "正在提交下载…";
      case "release_radar": return "正在扫描新碟雷达…";
      default: return "处理中…";
    }
  }

  // 离线兜底：不经 AI，直接拿用户原话搜本地曲库。
  async function chatOfflineTurn(userText, liveMsg) {
    const before = chat.seq;
    await CHAT_TOOLS.search_local({ query: userText });
    const refs = Object.keys(chat.items).filter(r => Number(r.slice(1)) > before);
    liveMsg.text = refs.length ? "AI 暂不可用（播放器未联网或未配置），先给你本地曲库里的匹配：" : "AI 暂不可用，本地曲库里也没有找到匹配。";
    liveMsg.cards = refs.slice(0, 8).map(ref => ({ ref, note: "" }));
  }

  async function chatSend(text) {
    text = String(text || "").trim();
    if (!text || chat.busy) return;
    chat.busy = true;
    chat.messages.push({ role: "user", text });
    const liveMsg = { role: "assistant", text: "", cards: [], notes: [], pending: true, status: "思考中…" };
    chat.messages.push(liveMsg);
    renderChat();
    try {
      await refreshAiStatus();
      if (!aiReady()) await chatOfflineTurn(text, liveMsg);
      else await chatRunTurn(text, liveMsg);
    } catch (err) {
      if (err instanceof AiUnavailableError && !liveMsg.cards.length) {
        try { await chatOfflineTurn(text, liveMsg); } catch { liveMsg.text = err.message; }
      } else {
        liveMsg.text = `出错了：${err.message}`;
      }
    } finally {
      delete liveMsg.pending;
      delete liveMsg.status;
      chat.busy = false;
      chatSave();
      renderChat();
    }
  }

  // --- 界面 ---
  const CHAT_CSS = `
.ai-chat-fab { display: none !important; }
.ai-chat-drawer { position: fixed; top: 0; right: 0; bottom: 0; z-index: 160; width: min(440px, 100vw); display: flex; flex-direction: column;
  background: var(--surface); border-left: 1px solid var(--border-strong); box-shadow: var(--shadow-lg);
  transform: translateX(100%); transition: transform .26s cubic-bezier(.2,0,0,1); }
body.ai-chat-open .ai-chat-drawer { transform: none; }
.ai-chat-head { display: flex; align-items: center; gap: 8px; padding: 14px 16px; border-bottom: 1px solid var(--border); }
.ai-chat-head h2 { margin: 0; font-size: 15.5px; font-weight: 700; flex: 1; display: flex; align-items: center; gap: 8px; }
.ai-chat-head h2 .icon { color: var(--accent); width: 18px; height: 18px; }
.ai-chat-head button { background: none; border: 0; color: var(--muted); padding: 6px 8px; border-radius: var(--radius-sm); cursor: pointer; font: inherit; font-size: 13px; }
.ai-chat-head button:hover { color: var(--ink); background: var(--surface-hover); }
.ai-chat-log { flex: 1; overflow-y: auto; padding: 16px; display: flex; flex-direction: column; gap: 14px; overscroll-behavior: contain; }
.ai-chat-msg { max-width: 92%; line-height: 1.55; overflow-wrap: anywhere; font-size: 13.5px; }
.ai-chat-msg.user { align-self: flex-end; background: var(--accent); color: var(--accent-ink); font-weight: 550; padding: 8px 13px; border-radius: 14px 14px 4px 14px; }
.ai-chat-msg.assistant { align-self: stretch; max-width: 100%; color: var(--ink); }
.ai-chat-msg.assistant p { margin: 0 0 8px; }
.ai-chat-status { color: var(--muted); font-size: 13px; display: flex; align-items: center; gap: 8px; }
.ai-chat-status::before { content: ""; width: 8px; height: 8px; border-radius: 50%; background: var(--accent); animation: aiChatPulse 1s infinite alternate; }
@keyframes aiChatPulse { from { opacity: .25; } to { opacity: 1; } }
.ai-chat-note { font-size: 12.5px; color: var(--muted); background: var(--surface-raised); border-radius: var(--radius-sm); padding: 6px 10px; margin: 6px 0; white-space: pre-line; }
.ai-chat-cards { display: flex; flex-direction: column; gap: 8px; margin-top: 8px; }
.ai-chat-card { display: grid; grid-template-columns: 60px 1fr; gap: 12px; padding: 8px; border-radius: var(--radius-md);
  background: var(--surface-raised); border: 1px solid var(--border); }
.ai-chat-card img, .ai-chat-card .ph { width: 60px; height: 60px; border-radius: var(--radius-sm); object-fit: cover; background: var(--surface-hover); display: grid; place-items: center; color: var(--dim); }
.ai-chat-card.artist img { border-radius: 50%; }
.ai-chat-card .t { font-weight: 640; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.ai-chat-card .s { font-size: 12px; color: var(--muted); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.ai-chat-card .n { font-size: 12px; color: var(--ink); opacity: .85; margin-top: 2px; }
.ai-chat-card .b { display: inline-block; font-size: 10px; font-weight: 650; padding: 0 6px; border-radius: 4px; border: 1px solid var(--border-focus); color: var(--accent); margin-right: 6px; vertical-align: 1px; }
.ai-chat-card .b.netease { color: var(--danger); border-color: rgba(255,123,123,.35); }
.ai-chat-card .b.qobuz { color: #7fb2ff; border-color: rgba(127,178,255,.35); }
.ai-chat-card .b.local { color: var(--gold); border-color: rgba(var(--accent-rgb),.35); }
.ai-chat-card .acts { display: flex; gap: 5px; margin-top: 6px; flex-wrap: wrap; }
.ai-chat-card .acts button { font: inherit; font-size: 12px; padding: 3px 10px; border-radius: var(--radius-full); border: 1px solid var(--border); background: transparent; color: var(--ink); cursor: pointer; }
.ai-chat-card .acts button:hover { border-color: var(--border-focus); color: var(--accent); }
.ai-chat-suggest { display: flex; flex-wrap: wrap; gap: 6px; }
.ai-chat-suggest button { font: inherit; font-size: 12.5px; padding: 6px 12px; border-radius: var(--radius-full); border: 1px solid var(--border); background: var(--surface-raised); color: var(--ink); cursor: pointer; }
.ai-chat-suggest button:hover { border-color: var(--border-focus); color: var(--accent); }
.ai-chat-input { display: flex; gap: 8px; padding: 12px 16px calc(12px + env(safe-area-inset-bottom)); border-top: 1px solid var(--border); }
.ai-chat-input textarea { flex: 1; resize: none; font: inherit; color: var(--ink); background: var(--surface-raised); border: 1px solid var(--border);
  border-radius: var(--radius-sm); padding: 9px 12px; max-height: 120px; outline: none; }
.ai-chat-input textarea:focus { border-color: var(--accent); }
.ai-chat-input button { border: 0; border-radius: var(--radius-sm); background: var(--accent); color: var(--accent-ink); font: inherit; font-weight: 650; padding: 0 16px; cursor: pointer; }
.ai-chat-input button:disabled { opacity: .5; cursor: default; }
`;

  const CHAT_SUGGESTIONS = ["帮我找卡拉扬 1963 年的贝多芬交响曲全集", "本地有哪些 Keith Jarrett 的专辑？", "推荐几张录音特别好的后摇专辑", "下载 Radiohead 的 OK Computer"];

  function chatFormat(text) {
    return escapeHtml(text || "")
      .split(/\n{2,}/)
      .map(p => `<p>${p.replace(/\*\*(.+?)\*\*/g, "<strong>$1</strong>").replace(/\n/g, "<br>")}</p>`)
      .join("");
  }

  function chatSetStatus(msg, status) {
    msg.status = status;
    renderChat();
  }

  function chatCard(c) {
    const item = chat.items[c.ref];
    if (!item) return null;
    const el = document.createElement("div");
    el.className = "ai-chat-card" + (item.type === "artist" ? " artist" : "");
    const srcName = { local: "本地", tidal: "TIDAL", qobuz: "Qobuz", netease: "网易云" }[item.source] || "";
    const kind = { album: "专辑", track: "单曲", artist: "艺人" }[item.type] || "";
    const sub = [kind, item.type !== "artist" ? item.artist : "", item.type === "track" ? item.album : "", item.year, item.count ? `${item.count} 首` : ""].filter(Boolean).join(" · ");
    el.innerHTML = `${item.cover ? `<img alt="" loading="lazy" decoding="async">` : `<div class="ph"><svg class="icon"><use href="#i-music"/></svg></div>`}
      <div style="min-width:0">
        <div class="t"><span class="b ${escapeHtml(item.source)}">${escapeHtml(srcName)}</span>${escapeHtml(item.title)}</div>
        <div class="s">${escapeHtml(sub)}</div>
        ${c.note ? `<div class="n">${escapeHtml(c.note)}</div>` : ""}
        <div class="acts"></div>
      </div>`;
    if (item.cover) {
      const img = el.querySelector("img");
      img.addEventListener("error", () => {
        const ph = document.createElement("div");
        ph.className = "ph";
        ph.innerHTML = `<svg class="icon"><use href="#i-music"/></svg>`;
        img.replaceWith(ph);
      }, { once: true });
      img.src = item.cover;
    }
    const acts = el.querySelector(".acts");
    const add = (label, fn) => {
      const b = document.createElement("button");
      b.type = "button";
      b.textContent = label;
      b.addEventListener("click", async () => {
        b.disabled = true;
        try { const out = await fn(); if (out) toast(out); } catch (err) { toast(err.message, "i-trash"); }
        b.disabled = false;
      });
      acts.append(b);
    };
    if (item.type !== "artist") add("播放", () => CHAT_TOOLS.play({ ref: item.ref }));
    if (item.type === "track") add("下一首", () => CHAT_TOOLS.play({ ref: item.ref, queue: true }));
    if ((item.source === "tidal" || item.source === "qobuz" || item.source === "netease") && item.type !== "artist") add("下载", () => CHAT_TOOLS.download({ refs: [item.ref] }));
    if (item.source !== "local" && item.type !== "track") add("详情", () => {
      closeChat();
      showView("search");
      openSearchCollection({ id: item.id, title: item.title, subtitle: item.artist, cover: item.cover, source: item.source }, item.type === "artist" ? "ARTIST" : "ALBUM");
    });
    return el;
  }

  function renderChat() {
    const log = $("aiChatLog");
    if (!log) return;
    log.replaceChildren();
    if (!chat.messages.length) {
      const hello = document.createElement("div");
      hello.className = "ai-chat-msg assistant";
      hello.innerHTML = `<p>想听什么？可以用自然语言找专辑、单曲，问问作品背景，或者直接让我下载到播放器。</p>`;
      const sug = document.createElement("div");
      sug.className = "ai-chat-suggest";
      CHAT_SUGGESTIONS.forEach(s => {
        const b = document.createElement("button");
        b.type = "button";
        b.textContent = s;
        b.addEventListener("click", () => chatSend(s));
        sug.append(b);
      });
      hello.append(sug);
      log.append(hello);
    }
    chat.messages.forEach(m => {
      const el = document.createElement("div");
      el.className = `ai-chat-msg ${m.role}`;
      if (m.role === "user") {
        el.textContent = m.text;
      } else {
        if (m.text) el.innerHTML = chatFormat(m.text);
        (m.notes || []).forEach(n => {
          const note = document.createElement("div");
          note.className = "ai-chat-note";
          note.textContent = n;
          el.append(note);
        });
        if (m.cards && m.cards.length) {
          const box = document.createElement("div");
          box.className = "ai-chat-cards";
          m.cards.forEach(c => { const card = chatCard(c); if (card) box.append(card); });
          el.append(box);
        }
        if (m.pending) {
          const st = document.createElement("div");
          st.className = "ai-chat-status";
          st.textContent = m.status || "思考中…";
          el.append(st);
        }
      }
      log.append(el);
    });
    log.scrollTop = log.scrollHeight;
    if ($("aiChatSend")) $("aiChatSend").disabled = chat.busy;
  }

  function openChat() {
    chat.open = true;
    document.body.classList.add("ai-chat-open");
    renderChat();
    setTimeout(() => $("aiChatText")?.focus(), 250);
    refreshAiStatus();
  }

  function closeChat() {
    chat.open = false;
    document.body.classList.remove("ai-chat-open");
  }

  function mountAiChat() {
    if ($("aiChatDrawer")) return;
    chatLoad();
    const style = document.createElement("style");
    style.textContent = CHAT_CSS;
    document.head.append(style);

    const fab = document.createElement("button");
    fab.type = "button";
    fab.className = "ai-chat-fab";
    fab.id = "aiChatFab";
    fab.title = "AI 音乐助理";
    fab.innerHTML = `<svg class="icon"><use href="#i-sparkles"/></svg>`;
    fab.addEventListener("click", openChat);

    const drawer = document.createElement("aside");
    drawer.className = "ai-chat-drawer";
    drawer.id = "aiChatDrawer";
    drawer.setAttribute("aria-label", "AI 音乐助理");
    drawer.innerHTML = `
      <div class="ai-chat-head">
        <h2><svg class="icon"><use href="#i-sparkles"/></svg>AI 音乐助理</h2>
        <button type="button" id="aiChatClear" title="清空对话">清空</button>
        <button type="button" id="aiChatClose" title="关闭">✕</button>
      </div>
      <div class="ai-chat-log" id="aiChatLog"></div>
      <form class="ai-chat-input" id="aiChatForm">
        <textarea id="aiChatText" rows="1" placeholder="找歌、找专辑、让我下载…" maxlength="500"></textarea>
        <button type="submit" id="aiChatSend">发送</button>
      </form>`;
    document.body.append(fab, drawer);
    $("btnOpenAiChat")?.addEventListener("click", openChat);
    $("btnMobileAiChat")?.addEventListener("click", openChat);

    $("aiChatClose").addEventListener("click", closeChat);
    $("aiChatClear").addEventListener("click", () => {
      if (chat.busy) return;
      chat.messages = [];
      chat.items = {};
      chatSave();
      renderChat();
    });
    const input = $("aiChatText");
    $("aiChatForm").addEventListener("submit", e => {
      e.preventDefault();
      const text = input.value;
      input.value = "";
      input.style.height = "";
      chatSend(text);
    });
    input.addEventListener("keydown", e => {
      if (e.key === "Enter" && !e.shiftKey && !e.isComposing) {
        e.preventDefault();
        $("aiChatForm").requestSubmit();
      }
    });
    input.addEventListener("input", () => {
      input.style.height = "";
      input.style.height = Math.min(input.scrollHeight, 120) + "px";
    });
    document.addEventListener("keydown", e => { if (e.key === "Escape" && chat.open) closeChat(); });
  }
