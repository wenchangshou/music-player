import { defineStore } from "pinia";
import { computed, ref } from "vue";
import { callControl, fetchPlayerState, readStoredToken } from "../api/client";

export interface PlayerTrack {
  id: number;
  title: string;
  artist?: string;
  album?: string;
  genre?: string;
  country?: string;
  year?: string;
  cover?: string;
  duration?: number;
  kind?: string;
  format?: string;
  audioFormat?: string;
  sampleRate?: number;
  bitDepth?: number;
  bitrate?: number;
  favorite?: boolean;
  lyrics?: string;
  lufs?: number;
  dr?: number;
  rgTrackGain?: number;
  rgAlbumGain?: number;
  rgTrackPeak?: number;
  rgAlbumPeak?: number;
  losslessCheck?: { verdict?: string; label?: string; detail?: string };
}

export interface LyricLine {
  time: number;
  text: string;
  translation?: string;
}

export interface PeqPreset {
  id: string;
  name: string;
  desc?: string;
  preampDb: number;
  gains: number[];
}

export interface PeqProfile {
  enabled: boolean;
  presetId: string;
  preampDb: number;
  bands: Array<{ freq: number; gainDb: number; q: number }>;
  customPresets: PeqPreset[];
}

const PEQ_FREQS = [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000];

export function artworkUrl(track?: { id?: number | string; cover?: string } | null, size = 320): string {
  if (!track) return "";
  const cov = String(track.cover || "").trim();
  if (cov.startsWith("http://") || cov.startsWith("https://")) {
    try {
      const host = new URL(cov).hostname;
      if (host === "resources.tidal.com" || host === "static.qobuz.com") {
        return `/api/artwork/ext?u=${encodeURIComponent(cov)}`;
      }
    } catch {
      /* fall through */
    }
    return cov;
  }
  if (cov.startsWith("/")) return cov;
  const numId = Number(track.id);
  if (Number.isFinite(numId) && numId < 0) {
    return `/api/artwork/${numId}`;
  }
  if (cov && /^[0-9a-f-]{32,36}$/i.test(cov)) {
    const tidalUrl = `https://resources.tidal.com/images/${cov.replace(/-/g, "/")}/${size}x${size}.jpg`;
    return `/api/artwork/ext?u=${encodeURIComponent(tidalUrl)}`;
  }
  return "";
}

export function parseLrcText(text: string): LyricLine[] {
  if (!text) return [];
  const timeRe = /\[(\d{1,4}):(\d{2})(?:[.:](\d{1,3}))?\]/g;
  const rows: LyricLine[] = [];
  for (const raw of text.split(/\r?\n/)) {
    timeRe.lastIndex = 0;
    const times: number[] = [];
    let lastIdx = 0;
    let m: RegExpExecArray | null;
    while ((m = timeRe.exec(raw)) !== null) {
      const min = parseInt(m[1], 10);
      const sec = parseInt(m[2], 10);
      const ms = m[3] ? parseFloat("0." + m[3]) : 0;
      times.push(min * 60 + sec + ms);
      lastIdx = timeRe.lastIndex;
    }
    const content = raw.slice(lastIdx).trim();
    if (content && times.length > 0) {
      for (const t of times) rows.push({ time: t, text: content });
    }
  }
  rows.sort((a, b) => a.time - b.time);
  const folded: LyricLine[] = [];
  for (const line of rows) {
    const prev = folded[folded.length - 1];
    if (prev && Math.abs(prev.time - line.time) < 0.002 && !prev.translation && prev.text !== line.text) {
      prev.translation = line.text;
    } else {
      folded.push(line);
    }
  }
  return folded;
}

export const usePlayerStore = defineStore("player", () => {
  const queue = ref<PlayerTrack[]>([]);
  const index = ref(-1);
  const playing = ref(false);
  const currentTime = ref(0);
  const duration = ref(0);
  const volume = ref<number>(Number(localStorage.getItem("lr_vue_vol") || "88"));
  const savedVolume = ref<number>(volume.value > 0 ? volume.value : 80);
  const quality = ref<number>(Number(localStorage.getItem("lr_vue_quality") || "3"));
  const gapless = ref<boolean>(localStorage.getItem("lr_gapless") !== "0");
  const replayGainMode = ref<"off" | "album" | "track">(
    ((localStorage.getItem("lr_replaygain") as "off" | "album" | "track") || "off")
  );
  const shuffle = ref(false);
  const repeat = ref(0); // 0 off, 1 all, 2 one
  const drawerTab = ref<"queue" | "lyrics">("queue");

  // Lyrics & AI Translation state
  const lyricsLines = ref<LyricLine[]>([]);
  const rawLyricsText = ref("");
  const lyricsLoading = ref(false);
  const lyricsEmptyMsg = ref("暂无播放曲目");
  const lyricsHasTr = ref(false);
  const lyricsTrSource = ref("");
  const showTranslation = ref<boolean>(localStorage.getItem("lr_show_lyric_tr") !== "0");
  const aiTranslating = ref(false);
  const guideMode = ref(false);

  // PEQ state
  const peqModalOpen = ref(false);
  const queueDrawerOpen = ref(false);
  const peqPresets = ref<PeqPreset[]>([]);
  const peqProfile = ref<PeqProfile>({
    enabled: false,
    presetId: "flat",
    preampDb: 0,
    bands: PEQ_FREQS.map((f) => ({ freq: f, gainDb: 0, q: 1.41 })),
    customPresets: [],
  });

  // Dual-deck HTMLAudioElement engine (lives cleanly across all routes!)
  let deckA: HTMLAudioElement | null = null;
  let deckB: HTMLAudioElement | null = null;
  let activeDeck: HTMLAudioElement | null = null;
  let standbyDeck: HTMLAudioElement | null = null;
  let loadedTrackId = 0;
  let standbyTrackId = 0;
  let lastSyncAt = 0;
  let lyricsTrackId = 0;

  // Web Audio PEQ graph
  let audioCtx: AudioContext | null = null;
  let preampNode: GainNode | null = null;
  let filterNodes: BiquadFilterNode[] = [];
  const connectedDecks = new WeakSet<HTMLAudioElement>();

  const currentTrack = computed<PlayerTrack | null>(() => {
    if (index.value < 0 || index.value >= queue.value.length) return null;
    return queue.value[index.value] || null;
  });

  const nextTrack = computed<PlayerTrack | null>(() => {
    if (!queue.value.length || index.value < 0) return null;
    if (shuffle.value && queue.value.length > 1) return null;
    if (index.value + 1 < queue.value.length) return queue.value[index.value + 1];
    if (repeat.value === 1) return queue.value[0];
    return null;
  });

  const activeLyricIndex = computed(() => {
    if (!lyricsLines.value.length) return -1;
    const t = currentTime.value + 0.25;
    let hit = -1;
    for (let i = 0; i < lyricsLines.value.length; i++) {
      if (lyricsLines.value[i].time <= t) hit = i;
      else break;
    }
    return hit;
  });

  function buildStreamUrl(trackId: number): string {
    const params = new URLSearchParams({ q: String(quality.value) });
    return `/api/stream/${trackId}?${params.toString()}`;
  }

  function computeRgMultiplier(tr: PlayerTrack | null): number {
    if (!tr || replayGainMode.value === "off") return 1.0;
    const db =
      replayGainMode.value === "album"
        ? (tr.rgAlbumGain ?? tr.rgTrackGain)
        : (tr.rgTrackGain ?? tr.rgAlbumGain);
    if (typeof db !== "number" || !Number.isFinite(db)) return 1.0;
    let mult = Math.pow(10, Math.max(-18, Math.min(6, db)) / 20);
    const peak = replayGainMode.value === "album" ? (tr.rgAlbumPeak ?? tr.rgTrackPeak) : tr.rgTrackPeak;
    if (typeof peak === "number" && peak > 0 && mult * peak > 0.98) {
      mult = 0.98 / peak;
    }
    return Math.max(0.05, Math.min(1.0, mult));
  }

  function applyDeckVolume() {
    const rg = computeRgMultiplier(currentTrack.value);
    const gain = Math.max(0, Math.min(1, (volume.value / 100) * 0.93 * rg));
    if (activeDeck) {
      activeDeck.volume = gain;
      activeDeck.muted = volume.value <= 0;
    }
    if (standbyDeck) {
      standbyDeck.volume = gain;
      standbyDeck.muted = volume.value <= 0;
    }
  }

  function ensurePeqGraph() {
    if (!peqProfile.value.enabled) return;
    const AC = window.AudioContext || (window as unknown as { webkitAudioContext: typeof AudioContext }).webkitAudioContext;
    if (!AC) return;
    try {
      if (!audioCtx) {
        audioCtx = new AC();
        preampNode = audioCtx.createGain();
        filterNodes = PEQ_FREQS.map((freq, idx) => {
          const bq = audioCtx!.createBiquadFilter();
          bq.type = idx === 0 ? "lowshelf" : idx === PEQ_FREQS.length - 1 ? "highshelf" : "peaking";
          bq.frequency.value = freq;
          bq.Q.value = 1.41;
          bq.gain.value = 0;
          return bq;
        });
        let prev: AudioNode = preampNode;
        for (const n of filterNodes) {
          prev.connect(n);
          prev = n;
        }
        prev.connect(audioCtx.destination);
      }
      if (audioCtx.state === "suspended") void audioCtx.resume();
      for (const el of [deckA, deckB]) {
        if (el && !connectedDecks.has(el)) {
          try {
            const src = audioCtx.createMediaElementSource(el);
            src.connect(preampNode!);
            connectedDecks.add(el);
          } catch {
            // ignore already-connected or CORS-restricted stream
          }
        }
      }
    } catch {
      // ignore WebAudio unavailable
    }
  }

  function applyPeqNodes() {
    if (peqProfile.value.enabled) ensurePeqGraph();
    if (!audioCtx || !preampNode || !filterNodes.length) return;
    const now = audioCtx.currentTime;
    const preDb = peqProfile.value.enabled ? Number(peqProfile.value.preampDb || 0) : 0;
    preampNode.gain.setTargetAtTime(Math.pow(10, preDb / 20), now, 0.02);
    filterNodes.forEach((node, idx) => {
      const b = peqProfile.value.bands[idx] || { gainDb: 0, q: 1.41 };
      node.gain.setTargetAtTime(peqProfile.value.enabled ? Number(b.gainDb || 0) : 0, now, 0.02);
      if (node.type === "peaking") node.Q.setTargetAtTime(Number(b.q || 1.41), now, 0.02);
    });
  }

  function ensureDecks() {
    if (deckA && deckB) return;
    deckA = new Audio();
    deckB = new Audio();
    for (const d of [deckA, deckB]) {
      d.preload = "auto";
      (d as HTMLAudioElement & { referrerPolicy?: string }).referrerPolicy = "no-referrer";
    }
    activeDeck = deckA;
    standbyDeck = deckB;

    const bindDeck = (d: HTMLAudioElement) => {
      d.addEventListener("timeupdate", () => {
        if (d !== activeDeck) return;
        currentTime.value = d.currentTime || 0;
        if (Number.isFinite(d.duration) && d.duration > 0) {
          duration.value = d.duration;
        }
        // Gapless preload next track when <= 14s remaining
        if (gapless.value && duration.value > 15 && duration.value - currentTime.value <= 14) {
          const nxt = nextTrack.value;
          if (nxt && standbyDeck && standbyTrackId !== nxt.id) {
            standbyTrackId = nxt.id;
            standbyDeck.src = buildStreamUrl(nxt.id);
            standbyDeck.load();
          }
        }
        // Periodic server handoff / stats sync every 8s
        const now = Date.now();
        if (playing.value && loadedTrackId && now - lastSyncAt > 8000) {
          lastSyncAt = now;
          void callControl("client-sync", {
            positionMs: Math.round(currentTime.value * 1000),
            durationMs: Math.round(duration.value * 1000),
            playing: true,
          }).catch(() => {});
        }
      });
      d.addEventListener("loadedmetadata", () => {
        if (d !== activeDeck) return;
        if (Number.isFinite(d.duration) && d.duration > 0) duration.value = d.duration;
      });
      d.addEventListener("play", () => {
        if (d === activeDeck) playing.value = true;
      });
      d.addEventListener("pause", () => {
        if (d === activeDeck) playing.value = false;
      });
      d.addEventListener("ended", () => {
        if (d !== activeDeck) return;
        void handleTrackEnded();
      });
    };
    bindDeck(deckA);
    bindDeck(deckB);
    applyDeckVolume();
  }

  async function handleTrackEnded() {
    if (repeat.value === 2 && activeDeck) {
      activeDeck.currentTime = 0;
      await activeDeck.play().catch(() => {});
      return;
    }
    if (shuffle.value && queue.value.length > 1) {
      let randIdx = index.value;
      for (let tries = 0; tries < 6 && randIdx === index.value; tries++) {
        randIdx = Math.floor(Math.random() * queue.value.length);
      }
      await playIndex(randIdx, 0);
      return;
    }
    const nxt = nextTrack.value;
    if (!nxt) {
      playing.value = false;
      return;
    }
    const nextIdx = index.value + 1 < queue.value.length ? index.value + 1 : 0;
    // Zero-gap deck swap if standby already preloaded this exact next track!
    if (gapless.value && standbyDeck && standbyTrackId === nxt.id && standbyDeck.readyState >= 2) {
      const oldActive = activeDeck;
      activeDeck = standbyDeck;
      standbyDeck = oldActive;
      standbyTrackId = 0;
      if (standbyDeck) {
        standbyDeck.pause();
        standbyDeck.removeAttribute("src");
      }
      index.value = nextIdx;
      loadedTrackId = nxt.id;
      currentTime.value = 0;
      duration.value = nxt.duration || 0;
      applyDeckVolume();
      await activeDeck.play().catch(() => {});
      void callControl("play", { index: nextIdx }).catch(() => {});
      void loadLyricsForTrack(nxt, false);
      return;
    }
    await playIndex(nextIdx, 0);
  }

  async function hydrateFromServer() {
    try {
      const st = await fetchPlayerState<Record<string, unknown>>(false);
      if (typeof st.shuffle === "boolean") shuffle.value = st.shuffle;
      if (typeof st.repeat === "number") repeat.value = st.repeat;
      const q = Array.isArray(st.queue) ? (st.queue as PlayerTrack[]) : [];
      if (q.length) {
        queue.value = q;
        index.value = typeof st.index === "number" ? st.index : 0;
        const posMs = Number(st.position || 0);
        if (posMs > 0) currentTime.value = posMs / 1000;
        const cur = currentTrack.value;
        if (cur) {
          duration.value = cur.duration || 0;
          void loadLyricsForTrack(cur, false);
        }
      }
      await loadCloudPeq();
    } catch {
      // non-fatal
    }
  }

  async function playIndex(targetIdx: number, seekSec = 0) {
    ensureDecks();
    if (targetIdx < 0 || targetIdx >= queue.value.length || !activeDeck) return;
    const tr = queue.value[targetIdx];
    index.value = targetIdx;
    loadedTrackId = tr.id;
    standbyTrackId = 0;
    if (standbyDeck) {
      standbyDeck.pause();
      standbyDeck.removeAttribute("src");
    }
    activeDeck.src = buildStreamUrl(tr.id);
    currentTime.value = seekSec;
    duration.value = tr.duration || 0;
    applyDeckVolume();
    if (peqProfile.value.enabled) ensurePeqGraph();
    if (seekSec > 0.5) {
      const targetSeek = seekSec;
      activeDeck.addEventListener(
        "loadedmetadata",
        () => {
          if (activeDeck && loadedTrackId === tr.id) activeDeck.currentTime = targetSeek;
        },
        { once: true }
      );
    }
    await activeDeck.play().catch(() => {});
    playing.value = true;
    void callControl("play", { index: targetIdx }).catch(() => {});
    void loadLyricsForTrack(tr, false);
  }

  async function playTracks(tracks: PlayerTrack[], startIdx = 0, doShuffle = false, seekSec = 0) {
    if (!tracks.length) return;
    ensureDecks();
    try {
      const st = await callControl<Record<string, unknown>>("library", {
        action: "play-list",
        tracks: tracks.map((t) => t.id),
        index: startIdx,
        shuffle: doShuffle,
      });
      if (Array.isArray(st.queue) && (st.queue as PlayerTrack[]).length) {
        queue.value = st.queue as PlayerTrack[];
        const idx = typeof st.index === "number" ? st.index : 0;
        await playIndex(idx, seekSec);
        return;
      }
    } catch {
      // fallback to client-side queue
    }
    queue.value = [...tracks];
    await playIndex(Math.max(0, Math.min(startIdx, tracks.length - 1)), seekSec);
  }

  async function togglePlay() {
    ensureDecks();
    if (!activeDeck) return;
    const cur = currentTrack.value;
    if (!cur) return;
    if (loadedTrackId !== cur.id || !activeDeck.src) {
      await playIndex(index.value, currentTime.value);
      return;
    }
    if (activeDeck.paused) {
      if (peqProfile.value.enabled) ensurePeqGraph();
      await activeDeck.play().catch(() => {});
    } else {
      activeDeck.pause();
    }
  }

  async function next() {
    if (!queue.value.length) return;
    if (shuffle.value && queue.value.length > 1) {
      let randIdx = index.value;
      for (let tries = 0; tries < 6 && randIdx === index.value; tries++) {
        randIdx = Math.floor(Math.random() * queue.value.length);
      }
      await playIndex(randIdx, 0);
      return;
    }
    const nxtIdx = index.value + 1 < queue.value.length ? index.value + 1 : 0;
    await playIndex(nxtIdx, 0);
  }

  async function prev() {
    if (!queue.value.length) return;
    if (currentTime.value > 3 && activeDeck) {
      activeDeck.currentTime = 0;
      currentTime.value = 0;
      return;
    }
    const prevIdx = index.value > 0 ? index.value - 1 : queue.value.length - 1;
    await playIndex(prevIdx, 0);
  }

  function seekTo(sec: number) {
    if (!activeDeck) return;
    const clamped = Math.max(0, Math.min(duration.value || sec, sec));
    activeDeck.currentTime = clamped;
    currentTime.value = clamped;
  }

  function setVolume(v: number) {
    const nextVol = Math.max(0, Math.min(100, Math.round(v)));
    if (nextVol > 0) savedVolume.value = nextVol;
    volume.value = nextVol;
    try { localStorage.setItem("lr_vue_vol", String(volume.value)); } catch {}
    applyDeckVolume();
  }

  function toggleMute() {
    if (volume.value > 0) {
      savedVolume.value = volume.value;
      setVolume(0);
    } else {
      setVolume(savedVolume.value > 0 ? savedVolume.value : 80);
    }
  }

  function toggleShuffle() {
    shuffle.value = !shuffle.value;
    void callControl("shuffle").catch(() => {});
  }

  function cycleRepeat() {
    repeat.value = (repeat.value + 1) % 3;
    void callControl("repeat").catch(() => {});
  }

  function openDrawer(tab: "queue" | "lyrics" = "queue") {
    drawerTab.value = tab;
    queueDrawerOpen.value = true;
    if (tab === "lyrics" && currentTrack.value) {
      void loadLyricsForTrack(currentTrack.value, false);
    }
  }

  async function clearUpcomingQueue() {
    const cur = currentTrack.value;
    if (!cur) return;
    queue.value = [cur];
    index.value = 0;
    void callControl("clear").catch(() => {});
  }

  function setQuality(q: number) {
    quality.value = q;
    try { localStorage.setItem("lr_vue_quality", String(q)); } catch {}
    if (currentTrack.value && loadedTrackId === currentTrack.value.id) {
      const pos = currentTime.value;
      void playIndex(index.value, pos);
    }
  }

  function toggleGapless() {
    gapless.value = !gapless.value;
    try { localStorage.setItem("lr_gapless", gapless.value ? "1" : "0"); } catch {}
  }

  function cycleReplayGain() {
    replayGainMode.value =
      replayGainMode.value === "off" ? "album" : replayGainMode.value === "album" ? "track" : "off";
    try { localStorage.setItem("lr_replaygain", replayGainMode.value); } catch {}
    applyDeckVolume();
  }

  async function toggleFavorite(track?: PlayerTrack | null) {
    const tr = track || currentTrack.value;
    if (!tr || tr.id >= 0) return;
    const res = await callControl<{ favorite: boolean }>("library", { action: "local-favorite", id: tr.id });
    tr.favorite = Boolean(res.favorite);
    queue.value.forEach((q) => {
      if (q.id === tr.id) q.favorite = tr.favorite;
    });
    return tr.favorite;
  }

  async function verifyCurrentLossless() {
    const tr = currentTrack.value;
    if (!tr || tr.id >= 0) return null;
    const res = await callControl<{ results?: Array<Record<string, unknown>> }>("library", {
      action: "verify-lossless",
      id: tr.id,
    });
    const item = res.results?.[0];
    if (item && item.ok) {
      tr.losslessCheck = item.losslessCheck as PlayerTrack["losslessCheck"];
      if (typeof item.lufs === "number") tr.lufs = item.lufs;
      if (typeof item.dr === "number") tr.dr = item.dr;
      if (typeof item.rgTrackGain === "number") tr.rgTrackGain = item.rgTrackGain;
      applyDeckVolume();
    }
    return item || null;
  }

  // ─── Lyrics & AI Translation ──────────────────────────────────────────

  async function loadLyricsForTrack(track: PlayerTrack | null, force = false) {
    if (!track) {
      lyricsTrackId = 0;
      lyricsLines.value = [];
      rawLyricsText.value = "";
      lyricsHasTr.value = false;
      lyricsTrSource.value = "";
      lyricsEmptyMsg.value = "暂无播放曲目";
      return;
    }
    if (!force && lyricsTrackId === track.id && (lyricsLines.value.length || rawLyricsText.value)) return;
    lyricsTrackId = track.id;
    lyricsLoading.value = true;
    lyricsLines.value = [];
    rawLyricsText.value = "";
    lyricsHasTr.value = false;
    lyricsTrSource.value = "";
    lyricsEmptyMsg.value = guideMode.value ? "正在读取聆听指南…" : "正在载入动态歌词…";
    try {
      const res = await callControl<{
        lyrics?: string;
        subtitles?: string;
        hasTranslation?: boolean;
        translationSource?: string;
      }>("library", {
        action: guideMode.value ? "listening-guide" : "lyrics",
        id: track.id,
      });
      if (lyricsTrackId !== track.id) return;
      const txt = (res.subtitles || res.lyrics || "").trim();
      rawLyricsText.value = txt;
      const parsed = parseLrcText(txt);
      lyricsLines.value = parsed;
      lyricsHasTr.value = !guideMode.value && (Boolean(res.hasTranslation) || parsed.some((l) => Boolean(l.translation)));
      lyricsTrSource.value = !guideMode.value ? (res.translationSource || (lyricsHasTr.value ? "lrc" : "")) : "";
      if (!parsed.length) {
        lyricsEmptyMsg.value = txt || (guideMode.value ? "这首歌暂无聆听指南" : "暂无动态歌词，点击上方「更换歌词」即可搜索匹配");
      }
    } catch {
      if (lyricsTrackId === track.id) {
        lyricsEmptyMsg.value = "未能读取歌词，可点击上方「更换歌词」重新搜索";
      }
    } finally {
      if (lyricsTrackId === track.id) lyricsLoading.value = false;
    }
  }

  function toggleShowTranslation() {
    showTranslation.value = !showTranslation.value;
    try { localStorage.setItem("lr_show_lyric_tr", showTranslation.value ? "1" : "0"); } catch {}
  }

  async function aiTranslateLyrics() {
    const tr = currentTrack.value;
    if (!tr || !rawLyricsText.value || aiTranslating.value) return null;
    const force = lyricsTrSource.value === "ai";
    aiTranslating.value = true;
    try {
      const res = await callControl<{
        lyrics?: string;
        subtitles?: string;
        translationSource?: string;
        translatedCount?: number;
        cached?: boolean;
      }>("library", {
        action: "lyrics-translate",
        id: tr.id,
        lyrics: rawLyricsText.value,
        force,
      });
      const merged = (res.subtitles || res.lyrics || "").trim();
      if (merged) {
        rawLyricsText.value = merged;
        lyricsLines.value = parseLrcText(merged);
        lyricsHasTr.value = lyricsLines.value.some((l) => Boolean(l.translation));
        lyricsTrSource.value = res.translationSource || "ai";
        showTranslation.value = true;
        try { localStorage.setItem("lr_show_lyric_tr", "1"); } catch {}
      }
      return res;
    } finally {
      aiTranslating.value = false;
    }
  }

  // ─── PEQ Cloud Sync ───────────────────────────────────────────────────

  async function loadCloudPeq() {
    try {
      const res = await callControl<{ profile?: PeqProfile; presets?: PeqPreset[] }>("peq", { action: "get" });
      if (res.presets) peqPresets.value = res.presets;
      if (res.profile) {
        peqProfile.value = { ...peqProfile.value, ...res.profile };
        if (peqProfile.value.enabled) applyPeqNodes();
      }
    } catch {
      // ignore
    }
  }

  async function saveCloudPeq() {
    const res = await callControl<{ profile?: PeqProfile; presets?: PeqPreset[] }>("peq", {
      action: "save",
      enabled: peqProfile.value.enabled,
      presetId: peqProfile.value.presetId,
      preampDb: peqProfile.value.preampDb,
      bands: peqProfile.value.bands,
    });
    if (res.profile) peqProfile.value = res.profile;
    applyPeqNodes();
    return res;
  }

  // ─── Cross-Device Handoff ─────────────────────────────────────────────

  async function pushHandoff() {
    return callControl("handoff", { action: "push", deviceName: "Web 统一听音室 (Vue 3)" });
  }

  async function resumeHandoff() {
    const st = await callControl<Record<string, unknown>>("handoff", { action: "resume" });
    const q = Array.isArray(st.queue) ? (st.queue as PlayerTrack[]) : [];
    if (q.length) {
      queue.value = q;
      const idx = typeof st.index === "number" ? st.index : 0;
      const posSec = Number(st.position || 0) / 1000;
      await playIndex(idx, posSec);
    }
    return st;
  }

  return {
    queue,
    index,
    playing,
    currentTime,
    duration,
    volume,
    quality,
    gapless,
    replayGainMode,
    shuffle,
    repeat,
    currentTrack,
    nextTrack,
    lyricsLines,
    rawLyricsText,
    lyricsLoading,
    lyricsEmptyMsg,
    lyricsHasTr,
    lyricsTrSource,
    showTranslation,
    aiTranslating,
    guideMode,
    activeLyricIndex,
    peqModalOpen,
    queueDrawerOpen,
    drawerTab,
    peqPresets,
    peqProfile,
    hydrateFromServer,
    playIndex,
    playTracks,
    togglePlay,
    next,
    prev,
    seekTo,
    setVolume,
    toggleMute,
    toggleShuffle,
    cycleRepeat,
    openDrawer,
    clearUpcomingQueue,
    setQuality,
    toggleGapless,
    cycleReplayGain,
    toggleFavorite,
    verifyCurrentLossless,
    loadLyricsForTrack,
    toggleShowTranslation,
    aiTranslateLyrics,
    applyPeqNodes,
    loadCloudPeq,
    saveCloudPeq,
    pushHandoff,
    resumeHandoff,
  };
});
