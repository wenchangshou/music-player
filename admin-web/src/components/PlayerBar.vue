<template>
  <footer
    v-if="player.currentTrack"
    class="player-dock"
    :class="{ 'is-light': !adminStore.darkMode, 'is-playing': player.playing }"
  >
    <!-- Top Hairline Progress Indicator (always visible on mobile, subtle gold edge on desktop) -->
    <div class="dock-hairline" aria-hidden="true">
      <div class="dock-hairline-fill" :style="{ width: `${progressPct}%` }" />
    </div>

    <!-- Left Zone: Artwork + Track Identity + Favorite + Spec / Verification Badge -->
    <div class="dock-left">
      <button
        type="button"
        class="dock-art-btn"
        title="进入正在播放舞台"
        @click="openNowPlaying"
      >
        <div class="dock-art">
          <img v-if="coverSrc" :src="coverSrc" alt="" />
          <n-icon v-else size="20" class="dock-art-fallback"><MusicalNotesOutline /></n-icon>
          <span class="dock-art-hover" aria-hidden="true">
            <n-icon size="16"><ExpandOutline /></n-icon>
          </span>
        </div>
      </button>

      <div class="dock-meta">
        <div class="dock-title-row">
          <button type="button" class="dock-title" :title="player.currentTrack.title" @click="openNowPlaying">
            {{ player.currentTrack.title }}
          </button>
          <button
            v-if="player.currentTrack.id < 0"
            type="button"
            class="dock-fav-btn"
            :class="{ active: player.currentTrack.favorite }"
            :title="player.currentTrack.favorite ? '已收藏（点击取消）' : '加入「我喜欢」'"
            @click="handleToggleFav"
          >
            <n-icon size="15">
              <Heart v-if="player.currentTrack.favorite" />
              <HeartOutline v-else />
            </n-icon>
          </button>
        </div>

        <div class="dock-sub">
          <span class="dock-artist" :title="artistAlbumText">{{ artistAlbumText }}</span>
          <button
            v-if="specLabel"
            type="button"
            class="dock-spec-pill"
            :class="verdictClass"
            :title="specTooltip"
            @click.stop="handleVerifyLossless"
          >
            {{ specLabel }}
          </button>
        </div>
      </div>
    </div>

    <!-- Center Zone (Desktop): 5-Button Hi-Fi Transport + Scrub Bar -->
    <div class="dock-center">
      <div class="dock-transport">
        <button
          type="button"
          class="dock-icon-btn mode"
          :class="{ active: player.shuffle }"
          title="随机播放"
          @click="player.toggleShuffle()"
        >
          <n-icon size="16"><ShuffleOutline /></n-icon>
        </button>

        <button
          type="button"
          class="dock-icon-btn"
          title="上一首"
          @click="player.prev()"
        >
          <n-icon size="18"><PlaySkipBackOutline /></n-icon>
        </button>

        <button
          type="button"
          class="dock-play-hero"
          :title="player.playing ? '暂停' : '播放'"
          @click="player.togglePlay()"
        >
          <n-icon size="19">
            <PauseOutline v-if="player.playing" />
            <PlayOutline v-else />
          </n-icon>
        </button>

        <button
          type="button"
          class="dock-icon-btn"
          title="下一首"
          @click="player.next()"
        >
          <n-icon size="18"><PlaySkipForwardOutline /></n-icon>
        </button>

        <button
          type="button"
          class="dock-icon-btn mode"
          :class="{ active: player.repeat > 0 }"
          :title="repeatTitle"
          @click="player.cycleRepeat()"
        >
          <n-icon size="16"><RepeatOutline /></n-icon>
          <span v-if="player.repeat === 2" class="dock-repeat-one">1</span>
        </button>
      </div>

      <div class="dock-progress">
        <span class="dock-time mono">{{ fmtTrackTime(player.currentTime) }}</span>
        <div
          ref="wfWrapRef"
          class="dock-wf-wrap"
          title="点击或拖拽波形精准跳转"
          @pointerdown="onWfPointerDown"
          @pointermove="onWfPointerMove"
          @pointerup="onWfPointerUp"
          @pointercancel="onWfPointerCancel"
          @pointerleave="onWfPointerLeave"
        >
          <canvas ref="wfCanvasRef" class="dock-wf-canvas" />
          <div v-if="wfHoverPct !== null && player.duration > 0" class="dock-wf-tip mono" :style="{ left: `${(wfHoverPct * 100).toFixed(1)}%` }">
            {{ fmtTrackTime(wfHoverPct * player.duration) }}
          </div>
        </div>
        <button
          type="button"
          class="dock-time dock-time-btn mono"
          title="点击切换总时长 / 剩余时间"
          @click="showRemaining = !showRemaining"
        >
          {{ durationLabel }}
        </button>
      </div>
    </div>

    <!-- Mobile Compact Controls (<= 960px) -->
    <div class="dock-mobile-actions">
      <button
        type="button"
        class="dock-play-hero mobile"
        :title="player.playing ? '暂停' : '播放'"
        @click="player.togglePlay()"
      >
        <n-icon size="18">
          <PauseOutline v-if="player.playing" />
          <PlayOutline v-else />
        </n-icon>
      </button>
      <button type="button" class="dock-icon-btn" title="下一首" @click="player.next()">
        <n-icon size="18"><PlaySkipForwardOutline /></n-icon>
      </button>
      <button
        type="button"
        class="dock-icon-btn"
        title="歌词与队列"
        @click="player.openDrawer('queue')"
      >
        <n-icon size="18"><ListOutline /></n-icon>
      </button>
    </div>

    <!-- Right Zone (Desktop): Audio Engine Popover + PEQ + Lyrics + Queue + Volume -->
    <div class="dock-right">
      <!-- Structured Audio Engine & Signal Popover -->
      <n-popover trigger="click" placement="top-end" :width="316" raw>
        <template #trigger>
          <button
            type="button"
            class="dock-dsp-pill"
            :class="{ 'has-dsp': hasActiveDsp }"
            title="音质档位、无缝播放、响度均衡、PEQ 与跨端接力"
          >
            <span class="dsp-tier">{{ qualityShortLabel }}</span>
            <span v-if="hasActiveDsp" class="dsp-dot" aria-hidden="true" />
          </button>
        </template>

        <div class="dsp-sheet" :class="{ 'is-light': !adminStore.darkMode }">
          <div class="dsp-sheet-head">
            <span class="dsp-sheet-title">音频引擎与信号控制</span>
            <span class="dsp-sheet-spec mono">{{ audioTechSpec || "Hi-Res" }}</span>
          </div>

          <div class="dsp-section">
            <div class="dsp-label">流媒体传输档位</div>
            <div class="dsp-chip-grid">
              <button
                v-for="opt in qualityOptions"
                :key="opt.value"
                type="button"
                class="dsp-chip"
                :class="{ active: player.quality === opt.value }"
                @click="player.setQuality(opt.value)"
              >
                <strong>{{ opt.short }}</strong>
                <small>{{ opt.desc }}</small>
              </button>
            </div>
          </div>

          <div class="dsp-section">
            <div class="dsp-label">响度均衡 (ReplayGain)</div>
            <div class="dsp-seg">
              <button
                v-for="m in rgModes"
                :key="m.value"
                type="button"
                :class="{ active: player.replayGainMode === m.value }"
                @click="setReplayGainMode(m.value)"
              >
                {{ m.label }}
              </button>
            </div>
          </div>

          <div class="dsp-actions-grid">
            <button
              type="button"
              class="dsp-tile"
              :class="{ active: player.gapless }"
              @click="player.toggleGapless()"
            >
              <span>双缓冲无缝</span>
              <small>{{ player.gapless ? "已开启" : "已关闭" }}</small>
            </button>

            <button
              type="button"
              class="dsp-tile"
              :class="{ active: player.peqProfile.enabled }"
              @click="openPeq"
            >
              <span>10 段 PEQ</span>
              <small>{{ peqStateLabel }}</small>
            </button>

            <button type="button" class="dsp-tile" @click="handleHandoff">
              <span>跨端接力</span>
              <small>推送 / 续播</small>
            </button>

            <button
              v-if="player.currentTrack.id < 0"
              type="button"
              class="dsp-tile"
              :class="{ active: isVerifiedLossless }"
              @click="handleVerifyLossless"
            >
              <span>频谱验真</span>
              <small>{{ verifyShortLabel }}</small>
            </button>
          </div>
        </div>
      </n-popover>

      <button
        type="button"
        class="dock-icon-btn"
        :class="{ active: player.peqProfile.enabled }"
        :title="player.peqProfile.enabled ? `PEQ 已启用（${peqStateLabel}）` : '10 段参数均衡器 (PEQ)'"
        @click="openPeq"
      >
        <n-icon size="17"><OptionsOutline /></n-icon>
      </button>

      <button
        type="button"
        class="dock-icon-btn"
        :class="{ active: player.queueDrawerOpen && player.drawerTab === 'lyrics' }"
        title="动态歌词面板（不离开当前管理页）"
        @click="toggleStudioDrawer('lyrics')"
      >
        <n-icon size="17"><MusicalNoteOutline /></n-icon>
      </button>

      <button
        type="button"
        class="dock-icon-btn dock-queue-btn"
        :class="{ active: player.queueDrawerOpen && player.drawerTab === 'queue' }"
        :title="`播放队列 (${player.queue.length} 首)`"
        @click="toggleStudioDrawer('queue')"
      >
        <n-icon size="18"><ListOutline /></n-icon>
        <span v-if="player.queue.length" class="dock-badge">
          {{ player.queue.length > 99 ? "99+" : player.queue.length }}
        </span>
      </button>

      <div class="dock-vol">
        <button
          type="button"
          class="dock-icon-btn"
          :title="player.volume <= 0 ? '取消静音' : `静音 (${player.volume}%)`"
          @click="player.toggleMute()"
        >
          <n-icon size="17">
            <VolumeMuteOutline v-if="player.volume <= 0" />
            <VolumeLowOutline v-else-if="player.volume < 45" />
            <VolumeMediumOutline v-else-if="player.volume < 80" />
            <VolumeHighOutline v-else />
          </n-icon>
        </button>
        <n-slider
          class="dock-vol-slider"
          :value="player.volume"
          :max="100"
          :tooltip="false"
          @update:value="(v: number) => player.setVolume(v)"
        />
      </div>
    </div>

    <!-- Unified Slide-Over Listening Drawer (Queue + Synced Lyrics without leaving /admin) -->
    <n-drawer v-model:show="player.queueDrawerOpen" :width="400" placement="right">
      <n-drawer-content closable :body-content-style="{ padding: '12px 14px', display: 'flex', flexDirection: 'column', height: '100%' }">
        <template #header>
          <div class="drawer-header-bar">
            <div class="drawer-tabs">
              <button
                type="button"
                :class="{ active: player.drawerTab === 'queue' }"
                @click="player.drawerTab = 'queue'"
              >
                播放队列 ({{ player.queue.length }})
              </button>
              <button
                type="button"
                :class="{ active: player.drawerTab === 'lyrics' }"
                @click="switchToLyricsTab"
              >
                动态歌词
              </button>
            </div>
          </div>
        </template>

        <!-- Drawer Pane 1: Queue -->
        <div v-if="player.drawerTab === 'queue'" class="drawer-pane">
          <div class="drawer-subbar">
            <span class="mono" style="font-size: 12px; opacity: 0.68">
              共 {{ player.queue.length }} 首{{ totalQueueDur ? ` · ${fmtTrackTime(totalQueueDur)}` : "" }}
            </span>
            <n-space :size="6">
              <n-button size="tiny" quaternary @click="openNowPlaying">完整舞台 ↗</n-button>
              <n-button
                v-if="player.queue.length > 1"
                size="tiny"
                quaternary
                type="error"
                @click="handleClearQueue"
              >
                清空后续
              </n-button>
            </n-space>
          </div>

          <div class="queue-list">
            <div
              v-for="(t, i) in player.queue"
              :key="`${t.id}-${i}`"
              class="queue-row"
              :class="{ active: i === player.index }"
              @click="player.playIndex(i)"
            >
              <span class="queue-idx mono">
                <span v-if="i === player.index" class="eq-bars" :class="{ paused: !player.playing }">
                  <i /><i /><i />
                </span>
                <template v-else>{{ i + 1 }}</template>
              </span>
              <div class="queue-thumb">
                <img v-if="artworkUrl(t, 80)" :src="artworkUrl(t, 80)" alt="" loading="lazy" />
                <n-icon v-else size="14" style="opacity: 0.45"><MusicalNotesOutline /></n-icon>
              </div>
              <div class="queue-info">
                <div class="queue-title">{{ t.title }}</div>
                <div class="queue-sub">{{ t.artist || "未知艺人" }}{{ t.album ? ` · ${t.album}` : "" }}</div>
              </div>
              <span class="queue-dur mono">{{ fmtTrackTime(t.duration || 0) }}</span>
            </div>
          </div>
        </div>

        <!-- Drawer Pane 2: Synced Lyrics (stays inside /admin!) -->
        <div v-else class="drawer-pane">
          <div class="drawer-subbar">
            <n-space :size="6" wrap>
              <n-button
                size="tiny"
                round
                :type="player.guideMode ? 'primary' : 'default'"
                secondary
                @click="toggleGuide"
              >
                {{ player.guideMode ? "返回歌词" : "聆听指南" }}
              </n-button>
              <n-button
                v-if="!player.guideMode && player.lyricsHasTr"
                size="tiny"
                round
                :type="player.showTranslation ? 'primary' : 'default'"
                secondary
                @click="player.toggleShowTranslation()"
              >
                {{ player.showTranslation ? "译文: 开" : "译文: 关" }}
              </n-button>
              <n-button
                v-if="!player.guideMode && player.lyricsLines.length && (adminStore.isAdmin || adminStore.permissions.allowAi)"
                size="tiny"
                round
                secondary
                :loading="player.aiTranslating"
                @click="handleAiTranslate"
              >
                {{ player.lyricsTrSource === "ai" ? "✨ 重译" : "✨ AI 翻译" }}
              </n-button>
            </n-space>
          </div>

          <div ref="drawerLyricsRef" class="drawer-lyrics-scroll">
            <div v-if="!player.lyricsLines.length" class="drawer-lyrics-empty">
              {{ player.lyricsEmptyMsg }}
            </div>
            <div
              v-for="(line, i) in player.lyricsLines"
              :key="`${line.time}-${i}`"
              :ref="(el) => setDrawerLineRef(i, el)"
              class="drawer-lyric-line"
              :class="{ active: i === player.activeLyricIndex }"
              @click="player.seekTo(line.time)"
            >
              <div class="drawer-lyric-orig">{{ line.text }}</div>
              <div v-if="line.translation && player.showTranslation" class="drawer-lyric-tr">
                {{ line.translation }}
              </div>
            </div>
          </div>
        </div>
      </n-drawer-content>
    </n-drawer>
  </footer>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from "vue";
import { useRouter } from "vue-router";
import {
  NButton,
  NDrawer,
  NDrawerContent,
  NIcon,
  NPopover,
  NSlider,
  NSpace,
  useDialog,
  useMessage,
} from "naive-ui";
import {
  ExpandOutline,
  Heart,
  HeartOutline,
  ListOutline,
  MusicalNoteOutline,
  MusicalNotesOutline,
  OptionsOutline,
  PauseOutline,
  PlayOutline,
  PlaySkipBackOutline,
  PlaySkipForwardOutline,
  RepeatOutline,
  ShuffleOutline,
  VolumeHighOutline,
  VolumeLowOutline,
  VolumeMediumOutline,
  VolumeMuteOutline,
} from "@vicons/ionicons5";
import { callControl, readStoredToken } from "../api/client";
import { useAdminStore } from "../stores/admin";
import { artworkUrl, usePlayerStore } from "../stores/player";
import { fmtAudioSpec, fmtTrackTime } from "../utils/format";

const adminStore = useAdminStore();
const player = usePlayerStore();
const router = useRouter();
const message = useMessage();
const dialog = useDialog();

const showRemaining = ref(false);
const drawerLyricsRef = ref<HTMLElement | null>(null);
const drawerLineEls = new Map<number, HTMLElement>();

// Roon-style Waveform Seekbar state
const wfWrapRef = ref<HTMLElement | null>(null);
const wfCanvasRef = ref<HTMLCanvasElement | null>(null);
const wfHoverPct = ref<number | null>(null);
const wfDragPct = ref<number | null>(null);
const wfPeaks = ref<number[]>([]);
const wfIsReal = ref(false);
const wfCache = new Map<number, { peaks: number[]; real: boolean }>();

function synthWf(seed: string, bins = 110): number[] {
  let h = 2166136261;
  for (let i = 0; i < seed.length; i++) {
    h ^= seed.charCodeAt(i);
    h = Math.imul(h, 16777619);
  }
  const out: number[] = [];
  for (let i = 0; i < bins; i++) {
    const env = Math.sin((i / bins) * Math.PI) * 0.55 + 0.35;
    h ^= h << 13; h ^= h >>> 17; h ^= h << 5;
    const n = ((h >>> 0) % 1000) / 1000;
    out.push(Math.round(Math.max(12, Math.min(82, (env * 0.65 + n * 0.35) * 76))));
  }
  return out;
}

function drawDockWaveform() {
  const canvas = wfCanvasRef.value;
  if (!canvas) return;
  const rect = canvas.getBoundingClientRect();
  if (rect.width < 16 || rect.height < 8) return;
  const dpr = Math.min(window.devicePixelRatio || 1, 2);
  const cw = Math.round(rect.width * dpr);
  const ch = Math.round(rect.height * dpr);
  if (canvas.width !== cw || canvas.height !== ch) {
    canvas.width = cw;
    canvas.height = ch;
  }
  const ctx = canvas.getContext("2d");
  if (!ctx) return;
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  ctx.clearRect(0, 0, rect.width, rect.height);

  const isLight = !adminStore.darkMode;
  const gold = isLight ? "#b88228" : "#e5b869";
  const unplayed = isLight ? "rgba(20, 24, 31, 0.14)" : "rgba(240, 244, 248, 0.18)";
  const hoverFill = isLight ? "rgba(184, 130, 40, 0.45)" : "rgba(229, 184, 105, 0.46)";
  const peaks = wfPeaks.value.length ? wfPeaks.value : synthWf("idle", 96);
  const barW = 2;
  const count = Math.max(24, Math.min(peaks.length, Math.floor(rect.width / 3.5)));
  const step = rect.width / count;
  const midY = rect.height * 0.56;
  const activePct = wfDragPct.value !== null ? wfDragPct.value : progressPct.value / 100;

  for (let i = 0; i < count; i++) {
    const idx = Math.min(peaks.length - 1, Math.floor((i / count) * peaks.length));
    const amp = Math.max(0.08, Math.min(1, (peaks[idx] || 14) / 100));
    const x = i * step + (step - barW) * 0.5;
    const frac = (i + 0.5) / count;
    const hUp = Math.max(1.5, amp * rect.height * 0.46);
    const hDn = Math.max(1, amp * rect.height * 0.34);
    ctx.fillStyle = frac <= activePct ? gold : (wfHoverPct.value !== null && frac <= wfHoverPct.value ? hoverFill : unplayed);
    ctx.fillRect(x, midY - hUp, barW, hUp);
    ctx.globalAlpha = 0.38;
    ctx.fillRect(x, midY + 1, barW, hDn);
    ctx.globalAlpha = 1;
  }
  const px = Math.max(1, Math.min(rect.width - 1, activePct * rect.width));
  ctx.fillStyle = gold;
  ctx.fillRect(px - 0.75, 1, 1.5, rect.height - 2);
}

async function loadDockWaveform(trackId?: number, title = "") {
  if (!trackId) {
    wfPeaks.value = [];
    wfIsReal.value = false;
    drawDockWaveform();
    return;
  }
  const hit = wfCache.get(trackId);
  if (hit) {
    wfPeaks.value = hit.peaks;
    wfIsReal.value = hit.real;
    drawDockWaveform();
    return;
  }
  wfPeaks.value = synthWf(`${trackId}:${title}`, 110);
  wfIsReal.value = false;
  drawDockWaveform();
  try {
    const tok = readStoredToken();
    const res = await fetch(`/api/waveform/${encodeURIComponent(String(trackId))}`, {
      headers: tok ? { Authorization: `Bearer ${tok}` } : {},
      credentials: "same-origin",
    });
    if (!res.ok) return;
    const data = (await res.json()) as { peaks?: number[]; real?: boolean };
    if (player.currentTrack?.id !== trackId) return;
    if (Array.isArray(data.peaks) && data.peaks.length >= 16) {
      wfPeaks.value = data.peaks;
      wfIsReal.value = Boolean(data.real);
      wfCache.set(trackId, { peaks: data.peaks, real: wfIsReal.value });
      drawDockWaveform();
    }
  } catch {
    // keep smooth fallback
  }
}

function pctFromPointer(e: PointerEvent): number {
  const el = wfCanvasRef.value;
  if (!el) return 0;
  const r = el.getBoundingClientRect();
  if (r.width <= 0) return 0;
  return Math.max(0, Math.min(1, (e.clientX - r.left) / r.width));
}

function onWfPointerDown(e: PointerEvent) {
  if (e.button !== 0) return;
  wfWrapRef.value?.setPointerCapture?.(e.pointerId);
  const p = pctFromPointer(e);
  wfDragPct.value = p;
  wfHoverPct.value = p;
  drawDockWaveform();
}

function onWfPointerMove(e: PointerEvent) {
  const p = pctFromPointer(e);
  wfHoverPct.value = p;
  if (wfDragPct.value !== null) wfDragPct.value = p;
  drawDockWaveform();
}

function onWfPointerUp(e: PointerEvent) {
  if (wfDragPct.value === null) return;
  const p = pctFromPointer(e);
  wfDragPct.value = null;
  if (player.duration > 0) player.seekTo(p * player.duration);
  drawDockWaveform();
}

function onWfPointerCancel() {
  wfDragPct.value = null;
  drawDockWaveform();
}

function onWfPointerLeave() {
  if (wfDragPct.value === null) {
    wfHoverPct.value = null;
    drawDockWaveform();
  }
}

watch(
  () => player.currentTrack?.id,
  (id) => {
    void loadDockWaveform(id, player.currentTrack?.title || "");
  },
  { immediate: true }
);

watch(
  () => [progressPct.value, adminStore.darkMode],
  () => drawDockWaveform()
);

onMounted(() => {
  window.addEventListener("resize", drawDockWaveform);
  void nextTick(drawDockWaveform);
});
onUnmounted(() => {
  window.removeEventListener("resize", drawDockWaveform);
});

function setDrawerLineRef(i: number, el: unknown) {
  if (el instanceof HTMLElement) drawerLineEls.set(i, el);
  else drawerLineEls.delete(i);
}

watch(
  () => [player.activeLyricIndex, player.queueDrawerOpen, player.drawerTab] as const,
  async ([idx, open, tab]) => {
    if (!open || tab !== "lyrics" || idx < 0) return;
    await nextTick();
    const el = drawerLineEls.get(idx);
    const scroller = drawerLyricsRef.value;
    if (!el || !scroller) return;
    const lineRect = el.getBoundingClientRect();
    const paneRect = scroller.getBoundingClientRect();
    scroller.scrollTo({
      top: scroller.scrollTop + lineRect.top - paneRect.top - (scroller.clientHeight - lineRect.height) / 2,
      behavior: "smooth",
    });
  }
);

const coverSrc = computed(() => artworkUrl(player.currentTrack, 160));

const artistAlbumText = computed(() => {
  const tr = player.currentTrack;
  if (!tr) return "";
  const artist = tr.artist || "未知艺人";
  return tr.album ? `${artist} · ${tr.album}` : artist;
});

const progressPct = computed(() => {
  if (!player.duration || player.duration <= 0) return 0;
  return Math.max(0, Math.min(100, (player.currentTime / player.duration) * 100));
});

const durationLabel = computed(() => {
  if (!player.duration || player.duration <= 0) return "0:00";
  if (showRemaining.value) {
    return `-${fmtTrackTime(Math.max(0, player.duration - player.currentTime))}`;
  }
  return fmtTrackTime(player.duration);
});

const repeatTitle = computed(() =>
  player.repeat === 2 ? "单曲循环" : player.repeat === 1 ? "列表循环" : "顺序播放（点击切换循环）"
);

const qualityOptions = [
  { value: 3, short: "MAX", desc: "原盘直通" },
  { value: 0, short: "FLAC", desc: "48k 无损" },
  { value: 1, short: "320k", desc: "AAC 畅听" },
  { value: 2, short: "96k", desc: "极速省流" },
];

const rgModes: Array<{ value: "off" | "album" | "track"; label: string }> = [
  { value: "off", label: "关闭" },
  { value: "album", label: "专辑均衡" },
  { value: "track", label: "单曲均衡" },
];

const qualityShortLabel = computed(
  () => qualityOptions.find((o) => o.value === player.quality)?.short || "MAX"
);

const hasActiveDsp = computed(
  () => player.peqProfile.enabled || player.replayGainMode !== "off"
);

const peqStateLabel = computed(() => {
  if (!player.peqProfile.enabled) return "直通";
  const all = [...(player.peqPresets || []), ...(player.peqProfile.customPresets || [])];
  const hit = all.find((p) => p.id === player.peqProfile.presetId);
  return hit?.name || "已启用";
});

const audioTechSpec = computed(() => {
  const tr = player.currentTrack;
  if (!tr) return "";
  return fmtAudioSpec(tr.audioFormat || tr.format, tr.bitDepth, tr.sampleRate);
});

const isVerifiedLossless = computed(() => {
  const v = player.currentTrack?.losslessCheck?.verdict;
  return v === "hires_verified" || v === "cd_verified";
});

const verifyShortLabel = computed(() => {
  const tr = player.currentTrack;
  const lc = tr?.losslessCheck;
  if (lc?.label) {
    const dr = typeof tr?.dr === "number" ? ` · DR${tr.dr}` : "";
    return `${lc.label}${dr}`;
  }
  return "点击验真";
});

const specLabel = computed(() => {
  const tr = player.currentTrack;
  if (!tr) return "";
  const base = audioTechSpec.value;
  const lc = tr.losslessCheck?.verdict;
  const dr = typeof tr.dr === "number" ? ` · DR${tr.dr}` : "";
  if (lc === "hires_verified") return `✓ 真Hi-Res${base ? ` · ${base}` : ""}${dr}`;
  if (lc === "cd_verified") return `✓ 真无损${base ? ` · ${base}` : ""}${dr}`;
  if (lc === "suspect_lossy") return `⚠ 疑假无损${base ? ` · ${base}` : ""}`;
  return base;
});

const specTooltip = computed(() => {
  const tr = player.currentTrack;
  if (!tr || tr.id >= 0) return audioTechSpec.value || "音频规格";
  const lufs = typeof tr.lufs === "number" ? ` · ${tr.lufs.toFixed(1)} LUFS` : "";
  return `${specLabel.value}${lufs}（点击执行 FFmpeg 真假无损频谱验真）`;
});

const verdictClass = computed(() => {
  const lc = player.currentTrack?.losslessCheck?.verdict;
  if (lc === "hires_verified" || lc === "cd_verified") return "verified";
  if (lc === "suspect_lossy" || lc === "upsampled_hires") return "warning";
  return "";
});

const totalQueueDur = computed(() =>
  player.queue.reduce((acc, t) => acc + (Number(t.duration) || 0), 0)
);

function openNowPlaying() {
  player.queueDrawerOpen = false;
  void router.push({ name: "listen-now" });
}

function toggleStudioDrawer(tab: "queue" | "lyrics") {
  if (player.queueDrawerOpen && player.drawerTab === tab) {
    player.queueDrawerOpen = false;
  } else {
    player.openDrawer(tab);
  }
}

function switchToLyricsTab() {
  player.drawerTab = "lyrics";
  if (player.currentTrack) {
    void player.loadLyricsForTrack(player.currentTrack, false);
  }
}

function setReplayGainMode(mode: "off" | "album" | "track") {
  player.replayGainMode = mode;
  try { localStorage.setItem("lr_replaygain", mode); } catch {}
  player.setVolume(player.volume);
}

function openPeq() {
  void player.loadCloudPeq();
  player.peqModalOpen = true;
}

async function handleToggleFav() {
  try {
    const liked = await player.toggleFavorite();
    message.success(liked ? "已加入「我喜欢」（跨端同步）" : "已取消收藏");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "操作失败");
  }
}

async function handleVerifyLossless() {
  const tr = player.currentTrack;
  if (!tr || tr.id >= 0) return;
  message.info("正在进行 FFmpeg 真假无损频谱验真…");
  try {
    const res = await player.verifyCurrentLossless();
    if (res && res.ok) {
      const lc = res.losslessCheck as { label?: string } | undefined;
      message.success(
        `验真完成：${lc?.label || "已校验"}${typeof res.dr === "number" ? ` · DR${res.dr}` : ""}`
      );
    }
  } catch (err) {
    message.error(err instanceof Error ? err.message : "验真失败");
  }
}

async function handleHandoff() {
  try {
    const res = await callControl<{
      handoff?: { trackId?: number; title?: string; artist?: string; deviceName?: string; positionMs?: number };
    }>("handoff", { action: "get" });
    const ho = res.handoff;
    if (!ho || !ho.trackId) {
      await player.pushHandoff();
      message.success("已推送当前播放进度至云端接力，手机/M7 可一键续播");
      return;
    }
    const posStr = fmtTrackTime((ho.positionMs || 0) / 1000);
    dialog.info({
      title: "跨端播放接力",
      content: `最近记录来自「${ho.deviceName || "其他设备"}」：${ho.title || ""}${ho.artist ? " — " + ho.artist : ""}（进度 ${posStr}）。是否在此接力续播？`,
      positiveText: "接力续播",
      negativeText: "推送本机进度",
      onPositiveClick: async () => {
        await player.resumeHandoff();
        message.success(`已接力续播：${ho.title || ""}`);
      },
      onNegativeClick: async () => {
        await player.pushHandoff();
        message.success("已将本机播放进度推送至云端接力");
      },
    });
  } catch (err) {
    message.error(err instanceof Error ? err.message : "跨端接力失败");
  }
}

function handleClearQueue() {
  void player.clearUpcomingQueue();
  message.info("已清空后续队列");
}

function toggleGuide() {
  player.guideMode = !player.guideMode;
  void player.loadLyricsForTrack(player.currentTrack, true);
}

async function handleAiTranslate() {
  message.info("正在调用 AI 大模型逐行翻译歌词…");
  try {
    const res = await player.aiTranslateLyrics();
    if (res) {
      message.success(res.cached ? "已载入缓存的 AI 双语译文" : `AI 翻译完成（共 ${res.translatedCount || 0} 行）`);
    }
  } catch (err) {
    message.error(err instanceof Error ? err.message : "AI 翻译失败");
  }
}
</script>

<style scoped>
.player-dock {
  --dock-bg: rgba(13, 16, 22, 0.92);
  --dock-border: rgba(255, 255, 255, 0.09);
  --dock-ink: #f0f4f8;
  --dock-muted: rgba(240, 244, 248, 0.56);
  --dock-surface: rgba(255, 255, 255, 0.06);
  --dock-surface-hover: rgba(255, 255, 255, 0.12);
  --dock-gold: #e5b869;
  --dock-gold-hover: #f0c87e;
  --dock-gold-ink: #1a1206;
  --dock-gold-bg: rgba(229, 184, 105, 0.15);
  --dock-gold-border: rgba(229, 184, 105, 0.36);
  --dock-success: #5ec28f;
  --dock-success-bg: rgba(94, 194, 143, 0.14);
  --dock-warn: #f0a020;
  --dock-warn-bg: rgba(240, 160, 32, 0.14);
  --dock-shadow: 0 -8px 28px rgba(0, 0, 0, 0.34);

  position: relative;
  flex-shrink: 0;
  width: 100%;
  height: 78px;
  z-index: 90;
  display: grid;
  grid-template-columns: minmax(220px, 1.05fr) minmax(290px, 1.35fr) minmax(220px, 1fr);
  align-items: center;
  gap: 16px;
  padding: 0 20px;
  color: var(--dock-ink);
  background: var(--dock-bg);
  backdrop-filter: blur(26px) saturate(160%);
  -webkit-backdrop-filter: blur(26px) saturate(160%);
  border-top: 1px solid var(--dock-border);
  box-shadow: var(--dock-shadow);
  transition: background 0.2s ease, border-color 0.2s ease;
}

.player-dock.is-light {
  --dock-bg: rgba(255, 255, 255, 0.92);
  --dock-border: rgba(15, 23, 42, 0.10);
  --dock-ink: #14181f;
  --dock-muted: rgba(20, 24, 31, 0.58);
  --dock-surface: rgba(15, 23, 42, 0.05);
  --dock-surface-hover: rgba(15, 23, 42, 0.10);
  --dock-gold: #b88228;
  --dock-gold-hover: #cb9334;
  --dock-gold-ink: #ffffff;
  --dock-gold-bg: rgba(184, 130, 40, 0.12);
  --dock-gold-border: rgba(184, 130, 40, 0.32);
  --dock-success: #1f8a5b;
  --dock-success-bg: rgba(31, 138, 91, 0.12);
  --dock-warn: #c77700;
  --dock-warn-bg: rgba(199, 119, 0, 0.12);
  --dock-shadow: 0 -6px 24px rgba(15, 23, 42, 0.07);
}

/* Top Progress Hairline */
.dock-hairline {
  position: absolute;
  top: -1px;
  left: 0;
  right: 0;
  height: 2px;
  background: transparent;
  pointer-events: none;
}
.dock-hairline-fill {
  height: 100%;
  background: linear-gradient(90deg, transparent, var(--dock-gold));
  opacity: 0.55;
  transition: width 0.25s linear;
}

/* Left Zone */
.dock-left {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}
.dock-art-btn {
  padding: 0;
  border: 0;
  background: transparent;
  cursor: pointer;
  flex: none;
}
.dock-art {
  position: relative;
  width: 50px;
  height: 50px;
  border-radius: 9px;
  overflow: hidden;
  background: var(--dock-surface);
  border: 1px solid var(--dock-border);
  display: grid;
  place-items: center;
  box-shadow: 0 4px 12px rgba(0, 0, 0, 0.22);
  transition: transform 0.18s ease, border-color 0.18s ease;
}
.dock-art-btn:hover .dock-art {
  transform: scale(1.03);
  border-color: var(--dock-gold-border);
}
.dock-art img {
  width: 100%;
  height: 100%;
  object-fit: cover;
  display: block;
}
.dock-art-fallback {
  color: var(--dock-muted);
}
.dock-art-hover {
  position: absolute;
  inset: 0;
  display: grid;
  place-items: center;
  background: rgba(9, 12, 16, 0.52);
  color: #fff;
  opacity: 0;
  transition: opacity 0.16s ease;
}
.dock-art-btn:hover .dock-art-hover {
  opacity: 1;
}

.dock-meta {
  min-width: 0;
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.dock-title-row {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}
.dock-title {
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--dock-ink);
  font-size: 13.8px;
  font-weight: 660;
  text-align: left;
  cursor: pointer;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.dock-title:hover {
  color: var(--dock-gold);
}
.dock-fav-btn {
  padding: 2px;
  border: 0;
  background: transparent;
  color: var(--dock-muted);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  flex: none;
  transition: color 0.14s ease, transform 0.12s ease;
}
.dock-fav-btn:hover {
  color: var(--dock-ink);
  transform: scale(1.1);
}
.dock-fav-btn.active {
  color: #f06565;
}

.dock-sub {
  display: flex;
  align-items: center;
  gap: 7px;
  min-width: 0;
}
.dock-artist {
  font-size: 12px;
  color: var(--dock-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.dock-spec-pill {
  flex: none;
  padding: 1px 6px;
  border-radius: 4px;
  font-size: 10px;
  font-weight: 700;
  letter-spacing: 0.02em;
  background: var(--dock-gold-bg);
  border: 1px solid var(--dock-gold-border);
  color: var(--dock-gold);
  cursor: pointer;
  white-space: nowrap;
  transition: filter 0.15s ease;
}
.dock-spec-pill:hover {
  filter: brightness(1.12);
}
.dock-spec-pill.verified {
  background: var(--dock-success-bg);
  border-color: rgba(94, 194, 143, 0.34);
  color: var(--dock-success);
}
.dock-spec-pill.warning {
  background: var(--dock-warn-bg);
  border-color: rgba(240, 160, 32, 0.34);
  color: var(--dock-warn);
}

/* Center Zone */
.dock-center {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 3px;
  width: 100%;
  max-width: 540px;
  justify-self: center;
}
.dock-transport {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 10px;
}
.dock-icon-btn {
  position: relative;
  width: 32px;
  height: 32px;
  padding: 0;
  border-radius: 50%;
  border: 0;
  background: transparent;
  color: var(--dock-ink);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  transition: background 0.14s ease, color 0.14s ease, transform 0.12s ease;
}
.dock-icon-btn:hover {
  background: var(--dock-surface-hover);
}
.dock-icon-btn.mode {
  color: var(--dock-muted);
}
.dock-icon-btn.mode:hover {
  color: var(--dock-ink);
}
.dock-icon-btn.active {
  color: var(--dock-gold);
  background: var(--dock-gold-bg);
}
.dock-repeat-one {
  position: absolute;
  top: 2px;
  right: 3px;
  font-size: 8.5px;
  font-weight: 800;
  line-height: 1;
}

.dock-play-hero {
  width: 38px;
  height: 38px;
  padding: 0;
  border-radius: 50%;
  border: 0;
  background: var(--dock-gold);
  color: var(--dock-gold-ink);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  box-shadow: 0 3px 14px rgba(229, 184, 105, 0.30);
  transition: background 0.14s ease, transform 0.12s ease, box-shadow 0.16s ease;
}
.dock-play-hero:hover {
  background: var(--dock-gold-hover);
  transform: scale(1.05);
}
.dock-play-hero.mobile {
  width: 36px;
  height: 36px;
}

.dock-progress {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 9px;
}
.dock-time {
  font-size: 11px;
  color: var(--dock-muted);
  font-variant-numeric: tabular-nums;
  min-width: 36px;
  text-align: right;
}
.dock-time-btn {
  padding: 0;
  border: 0;
  background: transparent;
  text-align: left;
  cursor: pointer;
}
.dock-time-btn:hover {
  color: var(--dock-ink);
}
.dock-wf-wrap {
  position: relative;
  flex: 1;
  min-width: 0;
  height: 24px;
  display: flex;
  align-items: center;
  cursor: pointer;
  touch-action: none;
  user-select: none;
}
.dock-wf-canvas {
  width: 100%;
  height: 100%;
  display: block;
}
.dock-wf-tip {
  position: absolute;
  bottom: calc(100% + 6px);
  transform: translateX(-50%);
  padding: 2px 7px;
  border-radius: 5px;
  background: var(--dock-bg);
  border: 1px solid var(--dock-border);
  color: var(--dock-ink);
  font-size: 11px;
  font-weight: 600;
  pointer-events: none;
  white-space: nowrap;
  box-shadow: 0 4px 12px rgba(0, 0, 0, 0.3);
}

/* Mobile Compact Controls (hidden on desktop) */
.dock-mobile-actions {
  display: none;
  align-items: center;
  gap: 4px;
}

/* Right Zone */
.dock-right {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 5px;
  min-width: 0;
}
.dock-dsp-pill {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 28px;
  padding: 0 10px;
  border-radius: 7px;
  background: var(--dock-gold-bg);
  border: 1px solid var(--dock-gold-border);
  color: var(--dock-gold);
  font-size: 11.5px;
  font-weight: 720;
  letter-spacing: 0.03em;
  cursor: pointer;
  white-space: nowrap;
  transition: background 0.14s ease, filter 0.14s ease;
}
.dock-dsp-pill:hover {
  filter: brightness(1.1);
}
.dsp-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--dock-gold);
  box-shadow: 0 0 6px var(--dock-gold);
}
.dock-queue-btn .dock-badge {
  position: absolute;
  top: 0;
  right: -1px;
  min-width: 15px;
  height: 15px;
  padding: 0 3.5px;
  border-radius: 999px;
  background: var(--dock-gold);
  color: var(--dock-gold-ink);
  font-size: 9px;
  font-weight: 800;
  line-height: 15px;
  text-align: center;
}
.dock-vol {
  display: flex;
  align-items: center;
  gap: 4px;
  margin-left: 2px;
}
.dock-vol-slider {
  width: 82px;
}

/* Audio Engine Popover Sheet */
.dsp-sheet {
  background: #171a22;
  color: #f0f4f8;
  border: 1px solid rgba(255, 255, 255, 0.11);
  border-radius: 14px;
  padding: 14px;
  box-shadow: 0 18px 46px rgba(0, 0, 0, 0.48);
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.dsp-sheet.is-light {
  background: #ffffff;
  color: #14181f;
  border-color: rgba(15, 23, 42, 0.12);
  box-shadow: 0 14px 36px rgba(15, 23, 42, 0.14);
}
.dsp-sheet-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.dsp-sheet-title {
  font-size: 13px;
  font-weight: 700;
}
.dsp-sheet-spec {
  font-size: 11px;
  padding: 2px 7px;
  border-radius: 999px;
  background: rgba(229, 184, 105, 0.15);
  color: #e5b869;
  font-weight: 650;
}
.dsp-sheet.is-light .dsp-sheet-spec {
  background: rgba(184, 130, 40, 0.12);
  color: #b88228;
}
.dsp-section {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.dsp-label {
  font-size: 11px;
  font-weight: 650;
  opacity: 0.6;
  letter-spacing: 0.04em;
}
.dsp-chip-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 6px;
}
.dsp-chip {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  padding: 7px 10px;
  border-radius: 9px;
  border: 1px solid rgba(128, 138, 152, 0.22);
  background: rgba(128, 138, 152, 0.08);
  color: inherit;
  cursor: pointer;
  transition: border-color 0.14s ease, background 0.14s ease;
}
.dsp-chip strong {
  font-size: 12px;
  font-weight: 700;
}
.dsp-chip small {
  font-size: 10.5px;
  opacity: 0.68;
}
.dsp-chip.active {
  border-color: rgba(229, 184, 105, 0.55);
  background: rgba(229, 184, 105, 0.16);
  color: #e5b869;
}
.dsp-sheet.is-light .dsp-chip.active {
  border-color: rgba(184, 130, 40, 0.5);
  background: rgba(184, 130, 40, 0.12);
  color: #b88228;
}
.dsp-seg {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 4px;
  padding: 3px;
  border-radius: 9px;
  background: rgba(128, 138, 152, 0.10);
}
.dsp-seg button {
  padding: 5px 6px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: inherit;
  opacity: 0.72;
  font-size: 11.5px;
  font-weight: 600;
  cursor: pointer;
}
.dsp-seg button.active {
  background: #e5b869;
  color: #1a1206;
  opacity: 1;
  font-weight: 700;
}
.dsp-sheet.is-light .dsp-seg button.active {
  background: #b88228;
  color: #fff;
}
.dsp-actions-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 6px;
}
.dsp-tile {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 2px;
  padding: 8px 10px;
  border-radius: 9px;
  border: 1px solid rgba(128, 138, 152, 0.20);
  background: rgba(128, 138, 152, 0.08);
  color: inherit;
  font-size: 12px;
  font-weight: 620;
  cursor: pointer;
}
.dsp-tile:hover {
  border-color: rgba(229, 184, 105, 0.4);
}
.dsp-tile small {
  font-size: 10.5px;
  opacity: 0.65;
  font-weight: 500;
}
.dsp-tile.active {
  border-color: rgba(229, 184, 105, 0.48);
  background: rgba(229, 184, 105, 0.15);
  color: #e5b869;
}
.dsp-sheet.is-light .dsp-tile.active {
  border-color: rgba(184, 130, 40, 0.45);
  background: rgba(184, 130, 40, 0.12);
  color: #b88228;
}

/* Studio Drawer (Queue + Synced Lyrics) */
.drawer-header-bar {
  display: flex;
  align-items: center;
}
.drawer-tabs {
  display: inline-flex;
  gap: 4px;
  padding: 3px;
  border-radius: 9px;
  background: rgba(128, 138, 152, 0.12);
}
.drawer-tabs button {
  padding: 5px 12px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: inherit;
  opacity: 0.7;
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
}
.drawer-tabs button.active {
  background: rgba(229, 184, 105, 0.20);
  color: #e5b869;
  opacity: 1;
  font-weight: 700;
}
.drawer-pane {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
  height: 100%;
}
.drawer-subbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding-bottom: 10px;
  margin-bottom: 8px;
  border-bottom: 1px solid rgba(128, 138, 152, 0.14);
  flex-shrink: 0;
}
.queue-list {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.queue-row {
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 7px 8px;
  border-radius: 9px;
  border: 1px solid transparent;
  cursor: pointer;
  transition: background 0.14s ease;
}
.queue-row:hover {
  background: rgba(128, 138, 152, 0.10);
}
.queue-row.active {
  background: rgba(229, 184, 105, 0.14);
  border-color: rgba(229, 184, 105, 0.28);
  color: #e5b869;
}
.queue-idx {
  width: 22px;
  font-size: 11px;
  opacity: 0.58;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
}
.queue-row.active .queue-idx {
  opacity: 1;
}
.queue-thumb {
  width: 34px;
  height: 34px;
  border-radius: 6px;
  overflow: hidden;
  background: rgba(128, 138, 152, 0.12);
  display: grid;
  place-items: center;
  flex: none;
}
.queue-thumb img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}
.queue-info {
  min-width: 0;
  flex: 1;
}
.queue-title {
  font-size: 13px;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.queue-sub {
  font-size: 11.5px;
  opacity: 0.65;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.queue-dur {
  font-size: 11px;
  opacity: 0.58;
  flex: none;
}

.eq-bars {
  display: inline-flex;
  align-items: flex-end;
  gap: 2px;
  height: 12px;
}
.eq-bars i {
  display: block;
  width: 2px;
  border-radius: 2px;
  background: currentColor;
  animation: dockEq 0.85s ease-in-out infinite alternate;
}
.eq-bars i:nth-child(1) { height: 5px; animation-delay: 0s; }
.eq-bars i:nth-child(2) { height: 12px; animation-delay: 0.2s; }
.eq-bars i:nth-child(3) { height: 7px; animation-delay: 0.4s; }
.eq-bars.paused i { animation-play-state: paused; }
@keyframes dockEq {
  0% { transform: scaleY(0.35); }
  100% { transform: scaleY(1); }
}

/* Drawer Synced Lyrics */
.drawer-lyrics-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 20% 4px 44%;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.drawer-lyrics-empty {
  text-align: center;
  opacity: 0.62;
  font-size: 13px;
  padding: 36px 12px;
}
.drawer-lyric-line {
  padding: 7px 10px;
  border-radius: 8px;
  cursor: pointer;
  opacity: 0.44;
  transition: opacity 0.2s ease, background 0.16s ease, transform 0.2s ease;
}
.drawer-lyric-line:hover {
  opacity: 0.82;
  background: rgba(128, 138, 152, 0.10);
}
.drawer-lyric-line.active {
  opacity: 1;
  background: rgba(229, 184, 105, 0.12);
  transform: scale(1.01);
}
.drawer-lyric-orig {
  font-size: 15px;
  line-height: 1.48;
  font-weight: 550;
}
.drawer-lyric-line.active .drawer-lyric-orig {
  font-weight: 720;
  color: #e5b869;
}
.drawer-lyric-tr {
  font-size: 12.5px;
  opacity: 0.72;
  margin-top: 3px;
}

@media (max-width: 1120px) {
  .dock-vol-slider {
    width: 62px;
  }
}

@media (max-width: 960px) {
  .player-dock {
    grid-template-columns: minmax(0, 1fr) auto;
    height: 66px;
    padding: 0 12px;
    gap: 10px;
  }
  .dock-hairline {
    height: 2.5px;
    background: rgba(128, 138, 152, 0.18);
  }
  .dock-hairline-fill {
    background: var(--dock-gold);
    opacity: 1;
  }
  .dock-art {
    width: 44px;
    height: 44px;
  }
  .dock-center,
  .dock-right {
    display: none;
  }
  .dock-mobile-actions {
    display: flex;
  }
}
</style>
