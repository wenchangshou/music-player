<template>
  <div v-if="player.currentTrack" class="player-dock">
    <div class="dock-left" @click="router.push({ name: 'listen-now' })">
      <div class="dock-art">
        <img v-if="coverSrc" :src="coverSrc" alt="" />
        <n-icon v-else size="22" style="opacity: 0.5"><MusicalNotesOutline /></n-icon>
      </div>
      <div class="dock-meta">
        <div class="dock-title">{{ player.currentTrack.title }}</div>
        <div class="dock-sub">
          <span>{{ player.currentTrack.artist || "未知艺人" }}</span>
          <n-tag
            v-if="specLabel"
            size="tiny"
            :type="verdictTagType"
            :bordered="false"
            style="margin-left: 6px; cursor: pointer"
            title="点击进行 FFmpeg 真无损频谱验真"
            @click.stop="handleVerifyLossless"
          >
            {{ specLabel }}
          </n-tag>
        </div>
      </div>
    </div>

    <div class="dock-center">
      <n-space align="center" :size="10">
        <n-button quaternary circle size="small" @click="player.prev()" title="上一首">
          <template #icon><n-icon><PlaySkipBackOutline /></n-icon></template>
        </n-button>
        <n-button type="primary" circle size="medium" @click="player.togglePlay()" :title="player.playing ? '暂停' : '播放'">
          <template #icon>
            <n-icon size="18">
              <PauseOutline v-if="player.playing" />
              <PlayOutline v-else />
            </n-icon>
          </template>
        </n-button>
        <n-button quaternary circle size="small" @click="player.next()" title="下一首">
          <template #icon><n-icon><PlaySkipForwardOutline /></n-icon></template>
        </n-button>
      </n-space>

      <div class="dock-progress">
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
    </div>

    <div class="dock-right">
      <n-select
        :value="player.quality"
        size="tiny"
        :options="qualityOptions"
        style="width: 96px"
        @update:value="(v: number) => player.setQuality(v)"
      />
      <n-button
        size="tiny"
        :type="player.gapless ? 'primary' : 'default'"
        :secondary="true"
        @click="player.toggleGapless()"
      >
        无缝
      </n-button>
      <n-button
        size="tiny"
        :type="player.replayGainMode !== 'off' ? 'primary' : 'default'"
        :secondary="true"
        @click="player.cycleReplayGain()"
      >
        {{ rgLabel }}
      </n-button>
      <n-button
        size="tiny"
        :type="player.peqProfile.enabled ? 'primary' : 'default'"
        :secondary="true"
        @click="openPeq"
      >
        PEQ
      </n-button>
      <n-button size="tiny" secondary @click="handleHandoff">接力</n-button>
      <n-button size="tiny" secondary @click="player.queueDrawerOpen = true">
        队列 ({{ player.queue.length }})
      </n-button>
      <div class="dock-vol">
        <n-icon size="15" style="opacity: 0.65"><VolumeMediumOutline /></n-icon>
        <n-slider
          :value="player.volume"
          :max="100"
          :tooltip="false"
          style="width: 72px"
          @update:value="(v: number) => player.setVolume(v)"
        />
      </div>
    </div>

    <!-- Queue Drawer -->
    <n-drawer v-model:show="player.queueDrawerOpen" :width="380" placement="right">
      <n-drawer-content :title="`播放队列 (${player.queue.length} 首)`" closable>
        <div class="queue-list">
          <div
            v-for="(t, i) in player.queue"
            :key="`${t.id}-${i}`"
            class="queue-row"
            :class="{ active: i === player.index }"
            @click="player.playIndex(i)"
          >
            <span class="mono" style="width: 24px; opacity: 0.5; font-size: 11px">{{ i + 1 }}</span>
            <div style="min-width: 0; flex: 1">
              <div class="queue-title">{{ t.title }}</div>
              <div class="queue-sub">{{ t.artist || "未知艺人" }}{{ t.album ? ` · ${t.album}` : "" }}</div>
            </div>
            <span class="mono" style="font-size: 11px; opacity: 0.6">{{ fmtTrackTime(t.duration || 0) }}</span>
          </div>
        </div>
      </n-drawer-content>
    </n-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed } from "vue";
import { useRouter } from "vue-router";
import { NButton, NDrawer, NDrawerContent, NIcon, NSelect, NSlider, NSpace, NTag, useDialog, useMessage } from "naive-ui";
import {
  MusicalNotesOutline,
  PauseOutline,
  PlayOutline,
  PlaySkipBackOutline,
  PlaySkipForwardOutline,
  VolumeMediumOutline,
} from "@vicons/ionicons5";
import { callControl } from "../api/client";
import { artworkUrl, usePlayerStore } from "../stores/player";
import { fmtAudioSpec, fmtTrackTime } from "../utils/format";

const player = usePlayerStore();
const router = useRouter();
const message = useMessage();
const dialog = useDialog();

const coverSrc = computed(() => artworkUrl(player.currentTrack, 160));
const qualityOptions = [
  { label: "原盘直通", value: 3 },
  { label: "48k FLAC", value: 0 },
  { label: "320k AAC", value: 1 },
  { label: "96k AAC", value: 2 },
];

const rgLabel = computed(() =>
  player.replayGainMode === "album" ? "均衡:专" : player.replayGainMode === "track" ? "均衡:曲" : "均衡:关"
);

const specLabel = computed(() => {
  const tr = player.currentTrack;
  if (!tr) return "";
  const base = fmtAudioSpec(tr.audioFormat || tr.format, tr.bitDepth, tr.sampleRate);
  const lc = tr.losslessCheck?.verdict;
  if (lc === "hires_verified") return `✓ 真Hi-Res · ${base}`;
  if (lc === "cd_verified") return `✓ 真无损 · ${base}`;
  if (lc === "suspect_lossy") return `⚠ 疑假无损 · ${base}`;
  return base;
});

const verdictTagType = computed(() => {
  const lc = player.currentTrack?.losslessCheck?.verdict;
  if (lc === "hires_verified" || lc === "cd_verified") return "success";
  if (lc === "suspect_lossy" || lc === "upsampled_hires") return "warning";
  return "default";
});

function openPeq() {
  void player.loadCloudPeq();
  player.peqModalOpen = true;
}

async function handleVerifyLossless() {
  message.info("正在进行 FFmpeg 真假无损频谱验真…");
  try {
    const res = await player.verifyCurrentLossless();
    if (res && res.ok) {
      const lc = res.losslessCheck as { label?: string; detail?: string } | undefined;
      message.success(`验真完成：${lc?.label || "已校验"}${typeof res.dr === "number" ? ` · DR${res.dr}` : ""}`);
    }
  } catch (err) {
    message.error(err instanceof Error ? err.message : "验真失败");
  }
}

async function handleHandoff() {
  try {
    const res = await callControl<{ handoff?: { trackId?: number; title?: string; artist?: string; deviceName?: string; positionMs?: number } }>(
      "handoff",
      { action: "get" }
    );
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
</script>

<style scoped>
.player-dock {
  position: fixed;
  left: 0;
  right: 0;
  bottom: 0;
  height: 76px;
  z-index: 90;
  display: grid;
  grid-template-columns: minmax(200px, 1.1fr) minmax(240px, 1.5fr) auto;
  align-items: center;
  gap: 14px;
  padding: 0 18px;
  background: rgba(17, 19, 24, 0.94);
  backdrop-filter: blur(18px);
  border-top: 1px solid rgba(255, 255, 255, 0.09);
}
.dock-left {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
  cursor: pointer;
}
.dock-art {
  width: 50px;
  height: 50px;
  border-radius: 8px;
  overflow: hidden;
  background: rgba(128, 128, 128, 0.14);
  display: grid;
  place-items: center;
  flex: none;
}
.dock-art img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}
.dock-meta {
  min-width: 0;
  flex: 1;
}
.dock-title {
  font-size: 13.5px;
  font-weight: 650;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.dock-sub {
  font-size: 12px;
  opacity: 0.7;
  display: flex;
  align-items: center;
  overflow: hidden;
  white-space: nowrap;
}
.dock-center {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 4px;
}
.dock-progress {
  width: 100%;
  max-width: 480px;
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 11px;
  opacity: 0.72;
}
.dock-right {
  display: flex;
  align-items: center;
  gap: 6px;
}
.dock-vol {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-left: 4px;
}
.queue-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.queue-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 7px 8px;
  border-radius: 8px;
  cursor: pointer;
}
.queue-row:hover {
  background: rgba(128, 128, 128, 0.1);
}
.queue-row.active {
  background: rgba(229, 184, 105, 0.14);
  color: #e5b869;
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
@media (max-width: 960px) {
  .player-dock {
    grid-template-columns: 1fr auto;
    height: 68px;
  }
  .dock-center {
    display: none;
  }
  .dock-vol {
    display: none;
  }
}
</style>
