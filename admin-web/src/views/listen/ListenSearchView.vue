<template>
  <div>
    <div class="page-header">
      <div>
        <h2>全平台无损检索</h2>
        <p>一站式检索本地曲库、Qobuz Hi-Res、TIDAL Max 与网易云音乐，支持在线直放与一键下载入库。</p>
      </div>
    </div>

    <n-card size="small" style="margin-bottom: 16px">
      <n-space align="center" wrap :size="10">
        <n-radio-group v-model:value="platform" size="small">
          <n-radio-button value="local">本地曲库</n-radio-button>
          <n-radio-button value="qobuz">Qobuz</n-radio-button>
          <n-radio-button value="tidal">TIDAL</n-radio-button>
          <n-radio-button value="netease">网易云</n-radio-button>
        </n-radio-group>
        <n-select
          v-if="platform !== 'local'"
          v-model:value="kind"
          size="small"
          :options="[
            { label: '单曲', value: 'TRACK' },
            { label: '专辑', value: 'ALBUM' },
          ]"
          style="width: 96px"
        />
        <n-input
          v-model:value="query"
          size="small"
          clearable
          placeholder="输入歌名、专辑名、艺人或作曲家…"
          style="width: 300px"
          @keyup.enter="runSearch"
        />
        <n-button size="small" type="primary" :loading="loading" @click="runSearch">搜索</n-button>
      </n-space>
    </n-card>

    <n-spin :show="loading">
      <div v-if="!results.length && searched" style="padding: 36px 0; text-align: center; opacity: 0.6">
        未找到匹配结果
      </div>
      <div class="res-list">
        <div v-for="(item, i) in results" :key="`${platform}-${item.id}-${i}`" class="res-row">
          <div style="min-width: 0; flex: 1">
            <div style="font-weight: 600; font-size: 13.5px">{{ item.title || item.name }}</div>
            <div style="font-size: 12px; opacity: 0.68">
              {{ item.artist || "未知艺人" }}{{ item.album ? ` · ${item.album}` : "" }}
              {{ item.tracks ? ` · ${item.tracks} 首` : "" }}
              {{ item.duration ? ` · ${fmtTrackTime(item.duration)}` : "" }}
            </div>
          </div>
          <n-space :size="6">
            <n-button
              v-if="platform === 'local' || kind === 'TRACK'"
              size="tiny"
              type="primary"
              secondary
              @click="playItem(item)"
            >
              ▶ 播放
            </n-button>
            <n-button
              v-if="platform !== 'local'"
              size="tiny"
              secondary
              @click="downloadItem(item)"
            >
              ⬇ 下载入库
            </n-button>
          </n-space>
        </div>
      </div>
    </n-spin>
  </div>
</template>

<script setup lang="ts">
import { ref } from "vue";
import { NButton, NCard, NInput, NRadioButton, NRadioGroup, NSelect, NSpace, NSpin, useMessage } from "naive-ui";
import { callControl } from "../../api/client";
import { usePlayerStore, type PlayerTrack } from "../../stores/player";
import { fmtTrackTime } from "../../utils/format";

interface SearchHit {
  id: number | string;
  title?: string;
  name?: string;
  artist?: string;
  album?: string;
  tracks?: number;
  duration?: number;
  cover?: string;
}

const player = usePlayerStore();
const message = useMessage();

const platform = ref<"local" | "qobuz" | "tidal" | "netease">("local");
const kind = ref<"TRACK" | "ALBUM">("TRACK");
const query = ref("");
const loading = ref(false);
const searched = ref(false);
const results = ref<SearchHit[]>([]);

async function runSearch() {
  const q = query.value.trim();
  if (!q) return;
  loading.value = true;
  searched.value = true;
  try {
    if (platform.value === "local") {
      const res = await callControl<{ tracks?: SearchHit[] }>("library", {
        action: "local",
        category: 0,
        query: q,
        limit: 80,
      });
      results.value = res.tracks || [];
    } else {
      const actionMap = {
        qobuz: "qobuz-search",
        tidal: "tidal-search",
        netease: "netease-search",
      };
      const res = await callControl<{ items?: SearchHit[]; tracks?: SearchHit[]; albums?: SearchHit[] }>("library", {
        action: actionMap[platform.value],
        query: q,
        kind: kind.value,
      });
      results.value = res.items || (kind.value === "ALBUM" ? res.albums : res.tracks) || [];
    }
  } catch (err) {
    message.error(err instanceof Error ? err.message : "检索失败");
  } finally {
    loading.value = false;
  }
}

async function playItem(item: SearchHit) {
  const tr: PlayerTrack = {
    id: Number(item.id),
    title: item.title || item.name || "未知曲目",
    artist: item.artist,
    album: item.album,
    duration: item.duration,
    cover: item.cover,
  };
  await player.playTracks([tr], 0, false);
}

async function downloadItem(item: SearchHit) {
  try {
    await callControl("download", {
      source: platform.value,
      kind: kind.value,
      collection: kind.value === "ALBUM" ? String(item.id) : undefined,
      track: kind.value === "TRACK" ? item.id : undefined,
      title: item.title || item.name,
      artist: item.artist,
    });
    message.success(`已加入服务端下载队列：${item.title || item.name}`);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "加入下载失败");
  }
}
</script>

<style scoped>
.res-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.res-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 14px;
  border-radius: 10px;
  background: rgba(128, 128, 128, 0.06);
}
.res-row:hover {
  background: rgba(128, 128, 128, 0.11);
}
</style>
