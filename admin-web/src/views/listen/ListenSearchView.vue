<template>
  <div>
    <div class="page-header">
      <div>
        <h2>全平台无损检索</h2>
        <p>一站式检索本地曲库与已授权流媒体，支持多关键词组合搜索（如「日本 后摇」「2020s 华语流行」）。</p>
      </div>
      <n-button v-if="albumDetailTitle" secondary size="small" @click="closeAlbumDetail">← 返回搜索结果</n-button>
    </div>

    <n-card size="small" style="margin-bottom: 16px">
      <n-space align="center" wrap :size="10">
        <n-radio-group v-model:value="platform" size="small" @update:value="onPlatformChange">
          <n-radio-button value="local">本地曲库</n-radio-button>
          <n-radio-button v-if="canQobuz" value="qobuz">Qobuz</n-radio-button>
          <n-radio-button v-if="canTidal" value="tidal">TIDAL</n-radio-button>
          <n-radio-button v-if="canNetease" value="netease">网易云</n-radio-button>
        </n-radio-group>
        <n-select
          v-model:value="kind"
          size="small"
          :options="[
            { label: '单曲', value: 'TRACK' },
            { label: '专辑', value: 'ALBUM' },
          ]"
          style="width: 96px"
          @update:value="() => { if (query.trim()) runSearch(); }"
        />
        <n-input
          v-model:value="query"
          size="small"
          clearable
          placeholder="输入歌名、专辑、艺人、流派或国家（如 日本 后摇）…"
          style="width: 320px"
          @keyup.enter="runSearch"
        />
        <n-button size="small" type="primary" :loading="loading" @click="runSearch">搜索</n-button>
      </n-space>
    </n-card>

    <n-spin :show="loading">
      <!-- Local Album Detail -->
      <div v-if="albumDetailTitle">
        <n-space align="center" justify="space-between" style="margin-bottom: 12px">
          <div>
            <strong style="font-size: 15px">{{ albumDetailTitle }}</strong>
            <span style="font-size: 12px; opacity: 0.65; margin-left: 8px">共 {{ albumDetailTracks.length }} 首</span>
          </div>
          <n-button size="small" type="primary" @click="player.playTracks(albumDetailTracks, 0, false)">
            ▶ 播放全部
          </n-button>
        </n-space>
        <div class="res-list">
          <div
            v-for="(tr, i) in albumDetailTracks"
            :key="tr.id"
            class="res-row"
            style="cursor: pointer"
            @click="player.playTracks(albumDetailTracks, i, false)"
          >
            <div style="min-width: 0; flex: 1">
              <div style="font-weight: 600; font-size: 13.5px">{{ i + 1 }}. {{ tr.title }}</div>
              <div style="font-size: 12px; opacity: 0.68">
                {{ tr.artist || "未知艺人" }}
                {{ tr.duration ? ` · ${fmtTrackTime(tr.duration)}` : "" }}
              </div>
            </div>
            <n-space :size="6">
              <n-button size="tiny" type="primary" secondary @click.stop="player.playTracks(albumDetailTracks, i, false)">
                ▶ 播放
              </n-button>
              <n-button
                v-if="canDownload && Number(tr.id) < 0"
                size="tiny"
                secondary
                @click.stop="downloadLocalTrack(tr)"
              >
                ⬇ 下载
              </n-button>
            </n-space>
          </div>
        </div>
      </div>

      <div v-else-if="!results.length && searched" style="padding: 36px 0; text-align: center; opacity: 0.6">
        未找到匹配结果
      </div>
      <div v-else class="res-list">
        <div v-for="(item, i) in results" :key="`${platform}-${item.id}-${i}`" class="res-row">
          <div style="min-width: 0; flex: 1">
            <div style="font-weight: 600; font-size: 13.5px; display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
              <span>{{ item.title || item.name }}</span>
              <n-tag v-if="formatRegionBadge(item)" size="tiny" type="info" :bordered="false">
                {{ formatRegionBadge(item) }}
              </n-tag>
              <n-tag v-if="item.specSummary && (item.editionCount || 0) > 1" size="tiny" type="success" :bordered="false">
                {{ item.specSummary }}（{{ item.editionCount }} 规格）
              </n-tag>
              <n-tag v-else-if="item.qualityLabel" size="tiny" type="success" :bordered="false">
                {{ item.qualityLabel }}
              </n-tag>
              <n-tag v-if="item.genre" size="tiny" type="warning" :bordered="false">{{ item.genre }}</n-tag>
              <n-tag v-if="item.country" size="tiny" :bordered="false">{{ item.country }}</n-tag>
            </div>
            <div style="font-size: 12px; opacity: 0.68">
              {{ item.artist || item.detail || "未知艺人" }}{{ item.album ? ` · ${item.album}` : "" }}
              {{ item.year ? ` · ${item.year}` : "" }}
              {{ item.count || item.tracks ? ` · ${item.count || item.tracks} 首` : "" }}
              {{ item.duration ? ` · ${fmtTrackTime(item.duration)}` : "" }}
            </div>
          </div>
          <n-space :size="6">
            <n-button
              v-if="platform === 'local' && kind === 'ALBUM'"
              size="tiny"
              type="primary"
              secondary
              @click="openLocalAlbum(item)"
            >
              展开曲目
            </n-button>
            <n-button
              v-else-if="platform === 'local' || kind === 'TRACK'"
              size="tiny"
              type="primary"
              secondary
              @click="playItem(item)"
            >
              ▶ 播放
            </n-button>
            <n-button
              v-if="platform === 'local' && kind === 'TRACK' && canDownload && Number(item.id) < 0"
              size="tiny"
              secondary
              @click="downloadLocalTrack(item)"
            >
              ⬇ 下载原盘
            </n-button>
            <n-button
              v-if="platform !== 'local' && canDownload"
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

    <n-modal v-model:show="editionModalOpen" preset="card" style="max-width: 460px" :title="`选择下载规格 · ${editionTarget?.title || editionTarget?.name || ''}`">
      <p style="margin: 0 0 12px; opacity: 0.72; font-size: 13px">该专辑有多个不同音质规格，请选择要下载的版本：</p>
      <n-radio-group v-model:value="selectedEditionId" style="width: 100%">
        <n-space vertical :size="8">
          <n-radio v-for="ed in (editionTarget?.editions || [])" :key="ed.id" :value="ed.id">
            {{ formatEditionLabel(ed) }}
          </n-radio>
        </n-space>
      </n-radio-group>
      <template #footer>
        <n-space justify="end">
          <n-button size="small" @click="editionModalOpen = false">取消</n-button>
          <n-button size="small" type="primary" @click="confirmEditionDownload">确认下载</n-button>
        </n-space>
      </template>
    </n-modal>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { NButton, NCard, NInput, NModal, NRadio, NRadioButton, NRadioGroup, NSelect, NSpace, NSpin, NTag, useMessage } from "naive-ui";
import { callControl, readStoredToken } from "../../api/client";
import { useAdminStore } from "../../stores/admin";
import { usePlayerStore, type PlayerTrack } from "../../stores/player";
import { fmtTrackTime } from "../../utils/format";

interface AlbumEdition {
  id: string;
  qualityLabel?: string;
  qualityTier?: string;
  audioMode?: string;
  trackCount?: number;
  regions?: string[];
}

interface SearchHit {
  id: number | string;
  title?: string;
  name?: string;
  artist?: string;
  detail?: string;
  album?: string;
  genre?: string;
  country?: string;
  region?: string;
  regions?: string[];
  qualityLabel?: string;
  qualityTier?: string;
  specSummary?: string;
  editionCount?: number;
  editions?: AlbumEdition[];
  year?: string;
  count?: number;
  tracks?: number;
  duration?: number;
  cover?: string;
}

const adminStore = useAdminStore();
const player = usePlayerStore();
const message = useMessage();

const canDownload = computed(() => adminStore.isAdmin || Boolean(adminStore.permissions.allowDownload));
const canTidal = computed(() => adminStore.isAdmin || Boolean(adminStore.permissions.allowTidal));
const canQobuz = computed(() => adminStore.isAdmin || Boolean(adminStore.permissions.allowQobuz));
const canNetease = computed(() => adminStore.isAdmin || Boolean(adminStore.permissions.allowNetease));

const REGION_NAMES: Record<string, string> = {
  US: "美区", JP: "日区", GB: "英区", UK: "英区", FR: "法区", DE: "德区",
  AU: "澳区", CA: "加区", NZ: "新西兰区", NL: "荷区", BE: "比区", CH: "瑞区",
  IT: "意区", ES: "西区", SE: "瑞典区", NO: "挪威区", DK: "丹麦区", FI: "芬兰区",
  AT: "奥区", IE: "爱尔兰区", BR: "巴西区", MX: "墨区", AR: "阿区", CL: "智利区",
  CO: "哥区", HK: "港区", TW: "台区", SG: "新坡区", KR: "韩区",
};

function formatRegionBadge(item: SearchHit): string {
  const list = Array.isArray(item.regions) && item.regions.length
    ? item.regions.map((r) => String(r || "").trim().toUpperCase()).filter(Boolean)
    : item.region ? [String(item.region).trim().toUpperCase()] : [];
  if (!list.length) return "";
  if (list.length === 1) {
    const code = list[0];
    return REGION_NAMES[code] ? `${REGION_NAMES[code]} ${code}` : `${code}区`;
  }
  return `${list.join("/")}区`;
}

const platform = ref<"local" | "qobuz" | "tidal" | "netease">("local");
const kind = ref<"TRACK" | "ALBUM">("TRACK");
const query = ref("");
const loading = ref(false);
const searched = ref(false);
const results = ref<SearchHit[]>([]);
const albumDetailTitle = ref("");
const albumDetailTracks = ref<PlayerTrack[]>([]);

watch([canQobuz, canTidal, canNetease], () => {
  if (
    (platform.value === "qobuz" && !canQobuz.value) ||
    (platform.value === "tidal" && !canTidal.value) ||
    (platform.value === "netease" && !canNetease.value)
  ) {
    platform.value = "local";
    results.value = [];
  }
});

function closeAlbumDetail() {
  albumDetailTitle.value = "";
  albumDetailTracks.value = [];
}

function onPlatformChange() {
  closeAlbumDetail();
  results.value = [];
  searched.value = false;
}

async function runSearch() {
  const q = query.value.trim();
  if (!q) return;
  closeAlbumDetail();
  loading.value = true;
  searched.value = true;
  try {
    if (platform.value === "local") {
      if (kind.value === "ALBUM") {
        const res = await callControl<{ groups?: SearchHit[] }>("library", {
          action: "local",
          category: 1,
          query: q,
          limit: 100,
        });
        results.value = res.groups || [];
      } else {
        const res = await callControl<{ tracks?: SearchHit[] }>("library", {
          action: "local",
          category: 0,
          query: q,
          limit: 80,
        });
        results.value = res.tracks || [];
      }
    } else {
      const action = kind.value === "ALBUM" ? `${platform.value}-collections` : `${platform.value}-search`;
      const res = await callControl<{ items?: SearchHit[]; tracks?: SearchHit[]; albums?: SearchHit[]; collections?: SearchHit[] }>("library", {
        action,
        query: q,
        kind: kind.value,
      });
      results.value = res.collections || res.items || (kind.value === "ALBUM" ? res.albums : res.tracks) || [];
    }
  } catch (err) {
    message.error(err instanceof Error ? err.message : "检索失败");
  } finally {
    loading.value = false;
  }
}

async function openLocalAlbum(item: SearchHit) {
  loading.value = true;
  try {
    const res = await callControl<{ tracks?: PlayerTrack[] }>("library", {
      action: "local",
      category: 1,
      group: String(item.id),
      limit: 500,
    });
    albumDetailTitle.value = item.title || item.name || "专辑";
    albumDetailTracks.value = res.tracks || [];
  } catch (err) {
    message.error(err instanceof Error ? err.message : "读取专辑失败");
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
    genre: item.genre,
    country: item.country,
    duration: item.duration,
    cover: item.cover,
  };
  await player.playTracks([tr], 0, false);
}

async function downloadLocalTrack(item: { id: number | string; title?: string; name?: string; artist?: string }) {
  const tid = Number(item.id);
  if (!tid || tid >= 0) return;
  const title = item.title || item.name || `track_${Math.abs(tid)}`;
  const safeBase = [item.artist, title]
    .filter(Boolean)
    .join(" - ")
    .replace(/[\\/:*?"<>|\r\n]+/g, "_")
    .trim();
  const url = `/api/stream/${tid}?raw=1&download=1`;
  const inferExt = (ct: string | null) => {
    const c = (ct || "").toLowerCase();
    if (c.includes("mp4") || c.includes("m4a") || c.includes("aac")) return ".m4a";
    if (c.includes("mpeg") || c.includes("mp3")) return ".mp3";
    if (c.includes("wav")) return ".wav";
    if (c.includes("ogg")) return ".ogg";
    return ".flac";
  };
  try {
    const head = await fetch(url, { method: "HEAD", credentials: "same-origin" });
    if (head.ok) {
      const a = document.createElement("a");
      a.href = url;
      a.download = `${safeBase}${inferExt(head.headers.get("content-type"))}`;
      a.style.display = "none";
      document.body.appendChild(a);
      a.click();
      a.remove();
      message.success(`已开始下载：${title}`);
      return;
    }
    if (head.status === 403) {
      message.error("当前账号未获下载授权，请联系管理员开启");
      return;
    }
    const tok = readStoredToken();
    if (head.status === 401 && tok) {
      const res = await fetch(url, { headers: { Authorization: `Bearer ${tok}` } });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const blob = await res.blob();
      const blobUrl = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = blobUrl;
      a.download = `${safeBase}${inferExt(res.headers.get("content-type") || blob.type)}`;
      a.style.display = "none";
      document.body.appendChild(a);
      a.click();
      a.remove();
      setTimeout(() => URL.revokeObjectURL(blobUrl), 60000);
      message.success(`已下载：${title}`);
      return;
    }
    throw new Error(`HTTP ${head.status}`);
  } catch (err) {
    message.error(err instanceof Error ? `下载失败：${err.message}` : "下载失败");
  }
}

const editionModalOpen = ref(false);
const editionTarget = ref<SearchHit | null>(null);
const selectedEditionId = ref("");

function formatEditionLabel(ed: AlbumEdition): string {
  const lbl = ed.qualityLabel || "默认规格";
  const main = lbl === "Max" ? "Max（Hi-Res 无损 FLAC）"
    : lbl === "High" ? "High（CD 16-bit 无损 FLAC）"
    : lbl === "Low" ? "Low（高品 AAC）"
    : lbl;
  const parts = [main];
  if (ed.trackCount && ed.trackCount > 0) parts.push(`${ed.trackCount} 首`);
  if (ed.regions && ed.regions.length) parts.push(ed.regions.join("/"));
  return parts.join(" · ");
}

async function enqueueDownload(item: SearchHit, collectionId?: string, quality?: string) {
  try {
    await callControl("download", {
      source: platform.value,
      kind: kind.value,
      collection: kind.value === "ALBUM" ? String(collectionId || item.id) : undefined,
      quality: quality || undefined,
      track: kind.value === "TRACK" ? item.id : undefined,
      title: item.title || item.name,
      artist: item.artist,
    });
    message.success(`已加入服务端下载队列：${item.title || item.name}`);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "加入下载失败");
  }
}

async function confirmEditionDownload() {
  const item = editionTarget.value;
  if (!item) return;
  const ed = (item.editions || []).find((e) => e.id === selectedEditionId.value) || item.editions?.[0];
  editionModalOpen.value = false;
  await enqueueDownload(item, ed?.id || String(item.id), ed?.qualityTier || ed?.qualityLabel);
}

async function downloadItem(item: SearchHit) {
  if (kind.value === "ALBUM" && Array.isArray(item.editions) && item.editions.length > 1) {
    editionTarget.value = item;
    selectedEditionId.value = item.editions[0].id;
    editionModalOpen.value = true;
    return;
  }
  const ed = item.editions?.[0];
  await enqueueDownload(item, ed?.id || String(item.id), ed?.qualityTier || item.qualityTier);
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
