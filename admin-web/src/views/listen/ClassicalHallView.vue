<template>
  <div>
    <div class="page-header">
      <div>
        <h2>{{ workDetail ? workDetail.title : "🎻 古典音乐馆" }}</h2>
        <p>{{ workDetail ? `${workDetail.composer || ""} · ${workDetail.performances.length} 个演绎版本` : statsSummary }}</p>
      </div>
      <n-space align="center">
        <n-button v-if="workDetail || filterTitle" secondary size="small" @click="goBack">← 返回</n-button>
        <n-input
          v-model:value="query"
          clearable
          size="small"
          placeholder="筛选作曲家、作品、指挥或乐团…"
          style="width: 240px"
          @keyup.enter="loadHall"
          @clear="loadHall"
        />
      </n-space>
    </div>

    <n-space v-if="!workDetail" :size="8" wrap style="margin-bottom: 16px">
      <n-button
        v-for="t in tabs"
        :key="t.key"
        size="small"
        round
        :type="activeTab === t.key && !filterTitle ? 'primary' : 'default'"
        :secondary="activeTab !== t.key || Boolean(filterTitle)"
        @click="selectTab(t.key)"
      >
        {{ t.label }}
      </n-button>
    </n-space>

    <n-spin :show="loading">
      <!-- Multi-Edition Work Comparison View (with A/B Instant Switch!) -->
      <div v-if="workDetail" class="editions-list">
        <n-card
          v-for="(perf, idx) in workDetail.performances"
          :key="`${perf.albumKey || perf.album}-${idx}`"
          size="small"
          style="margin-bottom: 14px"
        >
          <div class="perf-head">
            <div class="perf-cover">
              <img v-if="artworkUrl({ cover: perf.cover }, 240)" :src="artworkUrl({ cover: perf.cover }, 240)" alt="" />
              <div v-else class="cover-fallback">🎻</div>
            </div>
            <div style="min-width: 0; flex: 1">
              <div style="font-weight: 700; font-size: 14.5px">
                <n-tag v-if="workDetail.performances.length > 1" size="tiny" type="warning" :bordered="false" style="margin-right: 6px">
                  版本 {{ idx + 1 }}
                </n-tag>
                {{ perf.performerLine || perf.album || "未知演绎" }}
              </div>
              <div style="font-size: 12px; opacity: 0.68; margin-top: 4px">
                {{ [perf.album, perf.editionMeta, fmtTrackTime(perf.duration || 0)].filter(Boolean).join(" · ") }}
              </div>
            </div>
            <n-space :size="6">
              <n-button
                v-if="workDetail.performances.length > 1"
                size="small"
                secondary
                type="warning"
                @click="switchEditionAB(perf, idx + 1)"
              >
                A/B 同乐章瞬切
              </n-button>
              <n-button size="small" type="primary" @click="player.playTracks(perf.tracks, 0, false)">
                ▶ 整曲连播
              </n-button>
            </n-space>
          </div>

          <div class="move-list">
            <div
              v-for="(m, mi) in perf.tracks"
              :key="m.id"
              class="move-row"
              :class="{ playing: player.currentTrack?.id === m.id }"
              @click="player.playTracks(perf.tracks, mi, false)"
            >
              <span class="mono" style="width: 24px; opacity: 0.55; font-size: 12px">{{ String(mi + 1).padStart(2, "0") }}</span>
              <span style="flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap">
                {{ m.movementLabel || m.title }}
              </span>
              <span class="mono" style="font-size: 11.5px; opacity: 0.65">{{ fmtTrackTime(m.duration || 0) }}</span>
            </div>
          </div>
        </n-card>
      </div>

      <!-- Composers Grid -->
      <div v-else-if="activeTab === 'composers' && !filterTitle" class="card-grid">
        <div v-for="c in composers" :key="c.key" class="cls-card" @click="openComposer(c)">
          <div class="cls-cover round">
            <img v-if="artworkUrl({ cover: c.cover }, 320)" :src="artworkUrl({ cover: c.cover }, 320)" loading="lazy" alt="" />
            <div v-else class="cover-fallback">🎼</div>
          </div>
          <div class="cls-title">{{ c.name }}</div>
          <div class="cls-sub">{{ c.workCount }} 部作品 · {{ c.trackCount }} 个乐章</div>
        </div>
      </div>

      <!-- Albums Grid -->
      <div v-else-if="activeTab === 'albums'" class="card-grid">
        <div v-for="al in albums" :key="al.key || al.title" class="cls-card" @click="openAlbum(al)">
          <div class="cls-cover">
            <img v-if="artworkUrl({ cover: al.cover }, 320)" :src="artworkUrl({ cover: al.cover }, 320)" loading="lazy" alt="" />
            <div v-else class="cover-fallback">💿</div>
          </div>
          <div class="cls-title">{{ al.title }}</div>
          <div class="cls-sub">{{ al.composer || al.performerLine || `${al.trackCount || 0} 乐章` }}</div>
        </div>
      </div>

      <!-- Performers Grid -->
      <div v-else-if="activeTab === 'performers' && !filterTitle" class="card-grid">
        <div v-for="p in performers" :key="p.key" class="cls-card" @click="openPerformer(p)">
          <div class="cls-cover round">
            <img v-if="artworkUrl({ cover: p.cover }, 320)" :src="artworkUrl({ cover: p.cover }, 320)" loading="lazy" alt="" />
            <div v-else class="cover-fallback">🎻</div>
          </div>
          <div class="cls-title">{{ p.name }}</div>
          <div class="cls-sub">{{ p.role || "指挥 / 演奏" }} · {{ p.workCount || p.trackCount || 0 }} 作品</div>
        </div>
      </div>

      <!-- Works List -->
      <div v-else class="works-list">
        <div v-for="w in works" :key="w.key" class="work-row" @click="openWork(w.key)">
          <div style="min-width: 0; flex: 1">
            <div style="font-weight: 650; font-size: 14px">{{ w.title }}</div>
            <div style="font-size: 12px; opacity: 0.68">{{ w.composer || "" }}</div>
          </div>
          <n-space :size="6" align="center">
            <n-tag v-if="(w.editionCount || 0) > 1" size="tiny" type="warning" :bordered="false" round>
              {{ w.editionCount }} 版本可对比
            </n-tag>
            <n-tag size="tiny" :bordered="false" round>{{ w.trackCount || 0 }} 乐章</n-tag>
          </n-space>
        </div>
      </div>
    </n-spin>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { NButton, NCard, NInput, NSpace, NSpin, NTag, useMessage } from "naive-ui";
import { callControl } from "../../api/client";
import { artworkUrl, usePlayerStore, type PlayerTrack } from "../../stores/player";
import { fmtTrackTime } from "../../utils/format";

interface PerformanceItem {
  album?: string;
  albumKey?: string;
  performerLine?: string;
  editionMeta?: string;
  cover?: string;
  duration?: number;
  tracks: Array<PlayerTrack & { movementLabel?: string }>;
}

const player = usePlayerStore();
const message = useMessage();

const tabs = [
  { key: "composers", label: "作曲家" },
  { key: "albums", label: "古典专辑" },
  { key: "works", label: "作品目录" },
  { key: "performers", label: "指挥与乐团" },
] as const;

type ClsTab = (typeof tabs)[number]["key"];
const activeTab = ref<ClsTab>("composers");
const query = ref("");
const composerKey = ref("");
const performerKey = ref("");
const filterTitle = ref("");
const loading = ref(false);

const stats = ref<{ works?: number; albums?: number; composers?: number; tracks?: number }>({});
const composers = ref<Array<{ key: string; name: string; workCount: number; trackCount: number; cover?: string }>>([]);
const albums = ref<Array<{ key: string; title: string; composer?: string; performerLine?: string; trackCount?: number; cover?: string }>>([]);
const performers = ref<Array<{ key: string; name: string; role?: string; workCount?: number; trackCount?: number; cover?: string }>>([]);
const works = ref<Array<{ key: string; title: string; composer?: string; editionCount?: number; trackCount?: number }>>([]);
const workDetail = ref<{ title: string; composer?: string; performances: PerformanceItem[] } | null>(null);

const statsSummary = computed(() => {
  const s = stats.value;
  return [
    s.works ? `${s.works} 部作品` : "",
    s.albums ? `${s.albums} 张专辑` : "",
    s.composers ? `${s.composers} 位作曲家` : "",
    s.tracks ? `${s.tracks} 个乐章` : "",
  ]
    .filter(Boolean)
    .join(" · ") || "四维古典音乐馆";
});

function selectTab(k: ClsTab) {
  activeTab.value = k;
  composerKey.value = "";
  performerKey.value = "";
  filterTitle.value = "";
  workDetail.value = null;
  void loadHall();
}

function goBack() {
  if (workDetail.value) {
    workDetail.value = null;
    return;
  }
  composerKey.value = "";
  performerKey.value = "";
  filterTitle.value = "";
  void loadHall();
}

async function loadHall() {
  loading.value = true;
  try {
    const res = await callControl<Record<string, unknown>>("library", {
      action: "classical",
      tab: activeTab.value,
      composerKey: composerKey.value,
      performerKey: performerKey.value,
      query: query.value.trim(),
    });
    stats.value = (res.stats as typeof stats.value) || {};
    filterTitle.value = String(res.filterTitle || "");
    composers.value = (res.composers as typeof composers.value) || [];
    albums.value = (res.albums as typeof albums.value) || [];
    performers.value = (res.performers as typeof performers.value) || [];
    works.value = (res.works as typeof works.value) || [];
  } catch (err) {
    message.error(err instanceof Error ? err.message : "加载古典馆失败");
  } finally {
    loading.value = false;
  }
}

function openComposer(c: { key: string }) {
  composerKey.value = c.key;
  performerKey.value = "";
  activeTab.value = "works";
  void loadHall();
}

function openPerformer(p: { key: string }) {
  performerKey.value = p.key;
  composerKey.value = "";
  activeTab.value = "works";
  void loadHall();
}

async function openWork(workKey: string) {
  loading.value = true;
  try {
    const res = await callControl<{ title: string; composer?: string; performances?: PerformanceItem[] }>("library", {
      action: "classical",
      workKey,
    });
    workDetail.value = {
      title: res.title || "古典作品",
      composer: res.composer || "",
      performances: res.performances || [],
    };
  } catch (err) {
    message.error(err instanceof Error ? err.message : "读取作品演绎失败");
  } finally {
    loading.value = false;
  }
}

async function openAlbum(al: { key: string; title: string }) {
  loading.value = true;
  try {
    const res = await callControl<{ tracks?: PlayerTrack[] }>("library", {
      action: "classical",
      albumKey: al.key || al.title,
    });
    const list = res.tracks || [];
    if (list.length) {
      await player.playTracks(list, 0, false);
      message.success(`开始播放古典专辑：${al.title}`);
    }
  } catch (err) {
    message.error(err instanceof Error ? err.message : "读取古典专辑失败");
  } finally {
    loading.value = false;
  }
}

async function switchEditionAB(targetPerf: PerformanceItem, editionNum: number) {
  if (!workDetail.value || !targetPerf.tracks.length) return;
  let movIdx = 0;
  let posSec = 0;
  const cur = player.currentTrack;
  if (cur) {
    for (const p of workDetail.value.performances) {
      const hit = p.tracks.findIndex((t) => t.id === cur.id);
      if (hit >= 0) {
        movIdx = Math.min(hit, targetPerf.tracks.length - 1);
        posSec = Math.max(0, player.currentTime);
        break;
      }
    }
  }
  await player.playTracks(targetPerf.tracks, movIdx, false, posSec);
  message.success(`A/B 瞬切至版本 ${editionNum} · 第 ${movIdx + 1} 乐章 (${fmtTrackTime(posSec)})`);
}

onMounted(() => {
  void loadHall();
});
</script>

<style scoped>
.card-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(164px, 1fr));
  gap: 18px;
}
.cls-card {
  cursor: pointer;
  transition: transform 0.2s ease;
}
.cls-card:hover {
  transform: translateY(-3px);
}
.cls-cover {
  width: 100%;
  aspect-ratio: 1 / 1;
  border-radius: 12px;
  overflow: hidden;
  background: rgba(128, 128, 128, 0.14);
  margin-bottom: 8px;
}
.cls-cover.round {
  border-radius: 999px;
}
.cls-cover img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}
.cover-fallback {
  width: 100%;
  height: 100%;
  display: grid;
  place-items: center;
  font-size: 36px;
  opacity: 0.45;
}
.cls-title {
  font-size: 13.5px;
  font-weight: 650;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.cls-sub {
  font-size: 12px;
  opacity: 0.65;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.works-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.work-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 11px 14px;
  border-radius: 10px;
  background: rgba(128, 128, 128, 0.06);
  cursor: pointer;
}
.work-row:hover {
  background: rgba(229, 184, 105, 0.12);
}
.perf-head {
  display: flex;
  align-items: center;
  gap: 14px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}
.perf-cover {
  width: 64px;
  height: 64px;
  border-radius: 10px;
  overflow: hidden;
  background: rgba(128, 128, 128, 0.14);
  flex: none;
}
.perf-cover img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}
.move-list {
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.move-row {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 7px 10px;
  border-radius: 8px;
  cursor: pointer;
  font-size: 13px;
}
.move-row:hover {
  background: rgba(128, 128, 128, 0.09);
}
.move-row.playing {
  background: rgba(229, 184, 105, 0.14);
  color: #e5b869;
  font-weight: 600;
}
</style>
