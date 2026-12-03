<template>
  <div class="now-playing-stage">
    <div v-if="!player.currentTrack" class="empty-stage">
      <n-empty description="尚未开始播放 — 去曲库或古典音乐馆挑选一张专辑吧">
        <template #extra>
          <n-space>
            <n-button type="primary" @click="router.push({ name: 'listen-library' })">浏览标准曲库</n-button>
            <n-button secondary @click="router.push({ name: 'listen-classical' })">进入古典音乐馆</n-button>
          </n-space>
        </template>
      </n-empty>
    </div>

    <div v-else class="stage-grid">
      <!-- Left Column: Cover Art + Transport -->
      <div class="stage-left">
        <div class="cover-frame">
          <img v-if="coverSrc" :src="coverSrc" alt="" />
          <div v-else class="cover-placeholder">🎵</div>
        </div>
        <div class="track-info">
          <h2 class="track-title">{{ player.currentTrack.title }}</h2>
          <div class="track-sub">
            {{ player.currentTrack.artist || "未知艺人" }}
            <span v-if="player.currentTrack.album"> · {{ player.currentTrack.album }}</span>
          </div>
          <n-space justify="center" :size="6" style="margin-top: 10px" wrap>
            <n-tag v-if="audioSpec" size="small" :bordered="false" round>{{ audioSpec }}</n-tag>
            <n-tag
              v-if="player.currentTrack.losslessCheck?.label"
              size="small"
              :type="player.currentTrack.losslessCheck.verdict?.includes('verified') ? 'success' : 'warning'"
              :bordered="false"
              round
            >
              {{ player.currentTrack.losslessCheck.label }}
            </n-tag>
            <n-tag v-if="typeof player.currentTrack.dr === 'number'" size="small" :bordered="false" round>
              DR{{ player.currentTrack.dr }}
            </n-tag>
          </n-space>
        </div>

        <div class="stage-progress">
          <span class="mono">{{ fmtTrackTime(player.currentTime) }}</span>
          <n-slider
            :value="player.currentTime"
            :max="Math.max(1, player.duration)"
            :step="0.5"
            :tooltip="false"
            style="flex: 1"
            @update:value="(v: number) => player.seekTo(v)"
          />
          <span class="mono">{{ fmtTrackTime(player.duration) }}</span>
        </div>

        <n-space align="center" justify="center" :size="14" style="margin-top: 8px">
          <n-button
            quaternary
            circle
            :type="player.currentTrack.favorite ? 'error' : 'default'"
            @click="handleToggleFav"
            title="收藏 / 取消收藏"
          >
            {{ player.currentTrack.favorite ? "♥" : "♡" }}
          </n-button>
          <n-button quaternary circle size="large" @click="player.prev()">
            <template #icon><n-icon size="22"><PlaySkipBackOutline /></n-icon></template>
          </n-button>
          <n-button type="primary" circle size="large" style="width: 52px; height: 52px" @click="player.togglePlay()">
            <template #icon>
              <n-icon size="24">
                <PauseOutline v-if="player.playing" />
                <PlayOutline v-else />
              </n-icon>
            </template>
          </n-button>
          <n-button quaternary circle size="large" @click="player.next()">
            <template #icon><n-icon size="22"><PlaySkipForwardOutline /></n-icon></template>
          </n-button>
          <n-button quaternary circle @click="player.peqModalOpen = true" title="10 段 PEQ 均衡器">
            🎛️
          </n-button>
        </n-space>
      </div>

      <!-- Right Column: Editorial Synced Lyrics + AI Translation + Replace Subtitles -->
      <div class="stage-right">
        <div class="lyrics-toolbar">
          <n-button
            size="tiny"
            round
            :type="player.guideMode ? 'primary' : 'default'"
            :secondary="true"
            @click="toggleGuide"
          >
            {{ player.guideMode ? "返回歌词" : "聆听指南" }}
          </n-button>
          <n-button
            v-if="!player.guideMode && player.lyricsHasTr"
            size="tiny"
            round
            :type="player.showTranslation ? 'primary' : 'default'"
            :secondary="true"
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
          <n-button
            v-if="!player.guideMode && player.currentTrack.id < 0"
            size="tiny"
            round
            secondary
            @click="openReplaceModal"
          >
            {{ player.lyricsLines.length ? "更换歌词" : "匹配歌词" }}
          </n-button>
        </div>

        <div ref="lyricsScrollRef" class="lyrics-scroll">
          <div v-if="!player.lyricsLines.length" class="lyrics-empty">
            {{ player.lyricsEmptyMsg }}
          </div>
          <div
            v-for="(line, i) in player.lyricsLines"
            :key="`${line.time}-${i}`"
            :ref="(el) => setLineRef(i, el)"
            class="lyric-line"
            :class="{ active: i === player.activeLyricIndex }"
            @click="player.seekTo(line.time)"
          >
            <span class="lyric-orig">{{ line.text }}</span>
            <span v-if="line.translation && player.showTranslation" class="lyric-tr">{{ line.translation }}</span>
          </div>
        </div>
      </div>
    </div>

    <!-- Replace / Search Lyrics Modal -->
    <n-modal v-model:show="replaceOpen" preset="card" title="搜索并更换歌词字幕" style="width: 580px; max-width: 94vw">
      <n-space style="margin-bottom: 12px" align="center">
        <n-input v-model:value="lrcTitle" size="small" placeholder="歌名" style="width: 210px" @keyup.enter="searchCandidates" />
        <n-input v-model:value="lrcArtist" size="small" placeholder="艺人（可选）" style="width: 170px" @keyup.enter="searchCandidates" />
        <n-button size="small" type="primary" :loading="lrcSearching" @click="searchCandidates">搜索</n-button>
      </n-space>

      <div v-if="previewText" style="margin-bottom: 12px">
        <n-space justify="space-between" align="center" style="margin-bottom: 6px">
          <span style="font-size: 12.5px; font-weight: 600">预览：{{ pickedCand?.title }}（{{ pickedCand?.source }}）</span>
          <n-space :size="6">
            <n-button size="tiny" secondary @click="previewText = ''">返回列表</n-button>
            <n-button size="tiny" type="primary" :loading="lrcSaving" @click="savePickedLyrics">保存并覆盖</n-button>
          </n-space>
        </n-space>
        <pre class="lrc-preview">{{ previewText }}</pre>
      </div>

      <div v-else class="cand-list">
        <div v-if="!candidates.length && !lrcSearching" style="font-size: 12.5px; opacity: 0.65; padding: 12px 0">
          未找到候选字幕，可修改歌名后重搜。
        </div>
        <div v-for="c in candidates" :key="`${c.source}-${c.id}`" class="cand-row" @click="previewCandidate(c)">
          <div style="min-width: 0; flex: 1">
            <div style="font-weight: 600; font-size: 13px">{{ c.title }}</div>
            <div style="font-size: 12px; opacity: 0.68">
              {{ c.artist }}{{ c.album ? ` · ${c.album}` : "" }} · {{ c.source }}
            </div>
          </div>
          <n-button size="tiny" secondary>预览</n-button>
        </div>
      </div>
    </n-modal>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, ref, watch } from "vue";
import { useRouter } from "vue-router";
import { NButton, NEmpty, NIcon, NInput, NModal, NSlider, NSpace, NTag, useMessage } from "naive-ui";
import { PauseOutline, PlayOutline, PlaySkipBackOutline, PlaySkipForwardOutline } from "@vicons/ionicons5";
import { callControl } from "../../api/client";
import { useAdminStore } from "../../stores/admin";
import { artworkUrl, usePlayerStore } from "../../stores/player";
import { fmtAudioSpec, fmtTrackTime } from "../../utils/format";

const adminStore = useAdminStore();
const player = usePlayerStore();
const router = useRouter();
const message = useMessage();

const lyricsScrollRef = ref<HTMLElement | null>(null);
const lineEls = new Map<number, HTMLElement>();

function setLineRef(i: number, el: unknown) {
  if (el instanceof HTMLElement) lineEls.set(i, el);
  else lineEls.delete(i);
}

watch(
  () => player.activeLyricIndex,
  async (idx) => {
    if (idx < 0) return;
    await nextTick();
    const el = lineEls.get(idx);
    const scroller = lyricsScrollRef.value;
    if (!el || !scroller) return;
    const lineRect = el.getBoundingClientRect();
    const paneRect = scroller.getBoundingClientRect();
    scroller.scrollTo({
      top: scroller.scrollTop + lineRect.top - paneRect.top - (scroller.clientHeight - lineRect.height) / 2,
      behavior: "smooth",
    });
  }
);

const coverSrc = computed(() => artworkUrl(player.currentTrack, 640));
const audioSpec = computed(() => {
  const tr = player.currentTrack;
  return tr ? fmtAudioSpec(tr.audioFormat || tr.format, tr.bitDepth, tr.sampleRate) : "";
});

async function handleToggleFav() {
  try {
    const liked = await player.toggleFavorite();
    message.success(liked ? "已加入「我喜欢」（跨端同步）" : "已取消收藏");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "操作失败");
  }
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
      message.success(res.cached ? "已加载缓存的 AI 双语译文" : `AI 歌词翻译完成（${res.translatedCount || 0} 行）`);
    }
  } catch (err) {
    message.error(err instanceof Error ? err.message : "AI 翻译失败");
  }
}

// Replace lyrics modal
interface LrcCandidate {
  id: string;
  title: string;
  artist?: string;
  album?: string;
  source: string;
}
const replaceOpen = ref(false);
const lrcTitle = ref("");
const lrcArtist = ref("");
const lrcSearching = ref(false);
const lrcSaving = ref(false);
const candidates = ref<LrcCandidate[]>([]);
const pickedCand = ref<LrcCandidate | null>(null);
const previewText = ref("");

function openReplaceModal() {
  if (!player.currentTrack) return;
  lrcTitle.value = player.currentTrack.title || "";
  lrcArtist.value = player.currentTrack.artist || "";
  previewText.value = "";
  pickedCand.value = null;
  replaceOpen.value = true;
  void searchCandidates();
}

async function searchCandidates() {
  if (!player.currentTrack) return;
  lrcSearching.value = true;
  previewText.value = "";
  try {
    const res = await callControl<{ candidates?: LrcCandidate[] }>("library", {
      action: "lyrics-candidates",
      id: player.currentTrack.id,
      title: lrcTitle.value.trim(),
      artist: lrcArtist.value.trim(),
    });
    candidates.value = res.candidates || [];
  } catch (err) {
    message.error(err instanceof Error ? err.message : "搜索歌词失败");
  } finally {
    lrcSearching.value = false;
  }
}

async function previewCandidate(c: LrcCandidate) {
  pickedCand.value = c;
  try {
    const res = await callControl<{ synced?: string; plain?: string; lyrics?: string }>("library", {
      action: "lyrics-preview",
      source: c.source,
      track: c.id,
    });
    previewText.value = (res.synced || res.plain || res.lyrics || "").trim() || "(该候选无歌词正文)";
  } catch (err) {
    message.error(err instanceof Error ? err.message : "读取预览失败");
  }
}

async function savePickedLyrics() {
  if (!player.currentTrack || !pickedCand.value || !previewText.value) return;
  lrcSaving.value = true;
  try {
    await callControl("library", {
      action: "lyrics-save",
      id: player.currentTrack.id,
      source: pickedCand.value.source,
      track: pickedCand.value.id,
      lyrics: previewText.value,
    });
    replaceOpen.value = false;
    message.success("已更新歌词字幕");
    await player.loadLyricsForTrack(player.currentTrack, true);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "保存失败");
  } finally {
    lrcSaving.value = false;
  }
}
</script>

<style scoped>
.empty-stage {
  min-height: 60vh;
  display: grid;
  place-items: center;
}
.stage-grid {
  display: grid;
  grid-template-columns: minmax(280px, 420px) minmax(0, 1fr);
  gap: 36px;
  align-items: center;
  min-height: min(560px, calc(100dvh - 180px));
}
.stage-left {
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
}
.cover-frame {
  width: min(340px, 72vw);
  aspect-ratio: 1 / 1;
  border-radius: 18px;
  overflow: hidden;
  box-shadow: 0 22px 54px rgba(0, 0, 0, 0.45);
  background: rgba(128, 128, 128, 0.14);
  margin-bottom: 20px;
}
.cover-frame img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}
.cover-placeholder {
  width: 100%;
  height: 100%;
  display: grid;
  place-items: center;
  font-size: 64px;
  opacity: 0.4;
}
.track-title {
  margin: 0;
  font-size: 22px;
  font-weight: 750;
}
.track-sub {
  margin-top: 6px;
  font-size: 13.5px;
  opacity: 0.72;
}
.stage-progress {
  width: 100%;
  max-width: 360px;
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 16px;
  font-size: 11.5px;
  opacity: 0.72;
}
.stage-right {
  display: flex;
  flex-direction: column;
  height: min(560px, 68vh);
  gap: 8px;
}
.lyrics-toolbar {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.lyrics-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  scrollbar-width: none;
  padding: 20% 10px 44% 6px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  mask-image: linear-gradient(180deg, transparent 0%, black 14%, black 84%, transparent 100%);
  -webkit-mask-image: linear-gradient(180deg, transparent 0%, black 14%, black 84%, transparent 100%);
}
.lyrics-scroll::-webkit-scrollbar {
  display: none;
}
.lyrics-empty {
  padding: 40px 12px;
  font-size: 14px;
  opacity: 0.6;
}
.lyric-line {
  font-size: clamp(18px, 1.9vw, 24px);
  font-weight: 600;
  line-height: 1.44;
  letter-spacing: -0.01em;
  opacity: 0.34;
  padding: 8px 12px;
  border-radius: 12px;
  cursor: pointer;
  transform: scale(0.97);
  transform-origin: left center;
  transition: opacity 0.32s cubic-bezier(0.22, 1, 0.36, 1),
    transform 0.36s cubic-bezier(0.22, 1, 0.36, 1),
    background-color 0.2s ease;
}
.lyric-line:hover {
  opacity: 0.78;
  background: rgba(128, 128, 128, 0.08);
}
.lyric-line.active {
  opacity: 1;
  font-weight: 780;
  transform: scale(1.03);
}
.lyric-orig {
  display: block;
}
.lyric-tr {
  display: block;
  margin-top: 5px;
  font-size: 0.72em;
  font-weight: 460;
  line-height: 1.5;
  opacity: 0.78;
}
.lyric-line.active .lyric-tr {
  color: #e5b869;
  opacity: 0.94;
  font-weight: 520;
}
.cand-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 320px;
  overflow-y: auto;
}
.cand-row {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 10px;
  border-radius: 8px;
  background: rgba(128, 128, 128, 0.07);
  cursor: pointer;
}
.cand-row:hover {
  background: rgba(229, 184, 105, 0.14);
}
.lrc-preview {
  max-height: 280px;
  overflow-y: auto;
  padding: 10px 12px;
  border-radius: 8px;
  background: rgba(128, 128, 128, 0.08);
  font-size: 12px;
  line-height: 1.6;
  white-space: pre-wrap;
}
@media (max-width: 900px) {
  .stage-grid {
    grid-template-columns: 1fr;
    gap: 20px;
  }
  .stage-right {
    height: 360px;
  }
  .lyric-line {
    text-align: center;
    transform-origin: center center;
  }
}
</style>
