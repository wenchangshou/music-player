<template>
  <div>
    <div class="page-header">
      <div>
        <h2>{{ detailTitle || "标准无损曲库" }}</h2>
        <p>{{ detailSub || `统一曲库视图 · ${totalLabel}` }}</p>
      </div>
      <n-space align="center" wrap>
        <n-button v-if="detailTracks.length" secondary size="small" @click="closeDetail">← 返回列表</n-button>
        <n-button v-if="detailTracks.length" type="primary" size="small" @click="player.playTracks(detailTracks, 0, false)">
          ▶ 播放全部 ({{ detailTracks.length }})
        </n-button>
        <n-input
          v-model:value="query"
          clearable
          size="small"
          placeholder="搜索专辑、艺人、流派、国家（如 日本 后摇）…"
          style="width: 280px"
          @keyup.enter="reload"
          @clear="reload"
        />
      </n-space>
    </div>

    <n-space v-if="!detailTitle" :size="8" wrap style="margin-bottom: 12px">
      <n-button
        v-for="t in tabs"
        :key="t.key"
        size="small"
        round
        :type="activeTab === t.key ? 'primary' : 'default'"
        :secondary="activeTab !== t.key"
        @click="switchTab(t.key)"
      >
        {{ t.label }}
      </n-button>
    </n-space>

    <!-- Multi-dimensional searchable facet filters (Albums & Songs) -->
    <div v-if="!detailTitle && supportsFacets && (facets || hasActiveFilters)" class="facet-bar">
      <n-space align="center" wrap :size="8">
        <n-select
          v-model:value="filters.genre"
          size="small"
          clearable
          filterable
          placeholder="全部流派"
          :options="genreOptions"
          style="width: 170px"
          @update:value="reload"
        />
        <n-select
          v-model:value="filters.country"
          size="small"
          clearable
          filterable
          placeholder="全部国家/地区"
          :options="countryOptions"
          style="width: 160px"
          @update:value="reload"
        />
        <n-select
          v-model:value="filters.artist"
          size="small"
          clearable
          filterable
          placeholder="全部歌手（可搜中英文）"
          :options="artistOptions"
          :filter="filterArtistOption"
          style="width: 210px"
          @update:value="reload"
        />
        <n-select
          v-model:value="filters.decade"
          size="small"
          clearable
          placeholder="全部年代"
          :options="decadeOptions"
          style="width: 135px"
          @update:value="reload"
        />
        <n-button v-if="hasActiveFilters" size="small" quaternary type="primary" @click="resetFilters">
          清除筛选
        </n-button>
      </n-space>

      <n-space v-if="quickGenres.length" :size="6" wrap style="margin-top: 8px">
        <n-tag
          size="small"
          round
          :type="!filters.genre ? 'warning' : 'default'"
          :bordered="Boolean(filters.genre)"
          style="cursor: pointer"
          @click="toggleQuickGenre('')"
        >
          全部流派
        </n-tag>
        <n-tag
          v-for="g in quickGenres"
          :key="g.value"
          size="small"
          round
          :type="filters.genre === g.value ? 'warning' : 'default'"
          :bordered="filters.genre !== g.value"
          style="cursor: pointer"
          @click="toggleQuickGenre(g.value)"
        >
          {{ g.label }} ({{ activeTab === "albums" && g.albums ? g.albums : g.count }})
        </n-tag>
      </n-space>
    </div>

    <n-spin :show="loading">
      <!-- Detail Track View (Album / Artist / Playlist) -->
      <div v-if="detailTitle" class="track-list">
        <div
          v-for="(tr, i) in detailTracks"
          :key="tr.id"
          class="track-row"
          :class="{ playing: player.currentTrack?.id === tr.id }"
          @click="player.playTracks(detailTracks, i, false)"
        >
          <span class="mono idx">{{ i + 1 }}</span>
          <div style="min-width: 0; flex: 1">
            <div class="t-title">{{ tr.title }}</div>
            <div class="t-sub">
              <span>{{ tr.artist || "未知艺人" }}{{ tr.album ? ` · ${tr.album}` : "" }}</span>
              <n-tag
                v-if="tr.genre"
                size="tiny"
                :bordered="false"
                type="warning"
                style="margin-left: 6px; cursor: pointer"
                @click.stop="quickFilter('genre', tr.genre, 'songs')"
              >
                {{ tr.genre }}
              </n-tag>
            </div>
          </div>
          <n-tag v-if="tr.sampleRate || tr.audioFormat" size="tiny" :bordered="false">
            {{ fmtAudioSpec(tr.audioFormat || tr.format, tr.bitDepth, tr.sampleRate) }}
          </n-tag>
          <span class="mono dur">{{ fmtTrackTime(tr.duration || 0) }}</span>
          <n-button text size="small" @click.stop="toggleTrackFav(tr)">
            {{ tr.favorite ? "♥" : "♡" }}
          </n-button>
        </div>
      </div>

      <!-- Group Grid (Albums / Artists / Playlists) -->
      <div v-else-if="isGroupTab" class="album-grid">
        <div v-for="g in groups" :key="g.id" class="album-card" @click="openGroup(g)">
          <div class="album-cover" :class="{ round: activeTab === 'artists' }">
            <img v-if="artworkUrl(g, 320)" :src="artworkUrl(g, 320)" loading="lazy" alt="" />
            <div v-else class="cover-fallback">💿</div>
          </div>
          <div class="album-title" :title="g.title">{{ g.title }}</div>
          <div class="album-sub">
            {{ [g.detail, g.year, g.count ? `${g.count}首` : ""].filter(Boolean).join(" · ") || `${g.count || 0} 首` }}
          </div>
          <div v-if="activeTab === 'albums' && (g.genre || g.country)" class="album-tags">
            <n-tag
              v-if="g.genre"
              size="tiny"
              round
              type="warning"
              :bordered="false"
              @click.stop="quickFilter('genre', g.genre, 'albums')"
            >
              {{ g.genre }}
            </n-tag>
            <n-tag
              v-if="g.country"
              size="tiny"
              round
              :bordered="false"
              @click.stop="quickFilter('country', g.country, 'albums')"
            >
              {{ g.country }}
            </n-tag>
          </div>
        </div>
      </div>

      <!-- Track List (All Songs / Recent / Favorites) -->
      <div v-else class="track-list">
        <div
          v-for="(tr, i) in tracks"
          :key="tr.id"
          class="track-row"
          :class="{ playing: player.currentTrack?.id === tr.id }"
          @click="player.playTracks(tracks, i, false)"
        >
          <span class="mono idx">{{ i + 1 }}</span>
          <div style="min-width: 0; flex: 1">
            <div class="t-title">{{ tr.title }}</div>
            <div class="t-sub">
              <span>{{ tr.artist || "未知艺人" }}{{ tr.album ? ` · ${tr.album}` : "" }}</span>
              <n-tag
                v-if="tr.genre"
                size="tiny"
                :bordered="false"
                type="warning"
                style="margin-left: 6px; cursor: pointer"
                @click.stop="quickFilter('genre', tr.genre, 'songs')"
              >
                {{ tr.genre }}
              </n-tag>
              <n-tag
                v-if="tr.country"
                size="tiny"
                :bordered="false"
                style="margin-left: 4px; cursor: pointer"
                @click.stop="quickFilter('country', tr.country, 'songs')"
              >
                {{ tr.country }}
              </n-tag>
            </div>
          </div>
          <n-tag v-if="tr.sampleRate || tr.audioFormat" size="tiny" :bordered="false">
            {{ fmtAudioSpec(tr.audioFormat || tr.format, tr.bitDepth, tr.sampleRate) }}
          </n-tag>
          <span class="mono dur">{{ fmtTrackTime(tr.duration || 0) }}</span>
          <n-button text size="small" @click.stop="toggleTrackFav(tr)">
            {{ tr.favorite ? "♥" : "♡" }}
          </n-button>
        </div>
      </div>

      <div v-if="!detailTitle && nextOffset >= 0" style="text-align: center; margin-top: 18px">
        <n-button secondary size="small" :loading="loading" @click="loadMore">加载更多</n-button>
      </div>
    </n-spin>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from "vue";
import { NButton, NInput, NSelect, NSpace, NSpin, NTag, useMessage, type SelectOption } from "naive-ui";
import { callControl } from "../../api/client";
import { artworkUrl, usePlayerStore, type PlayerTrack } from "../../stores/player";
import { fmtAudioSpec, fmtTrackTime } from "../../utils/format";

interface GroupItem {
  id: string;
  title: string;
  detail?: string;
  count?: number;
  cover?: string;
  year?: string;
  genre?: string;
  country?: string;
}

interface FacetEntry {
  value: string;
  label: string;
  count: number;
  albums?: number;
  search?: string;
}

interface LibraryFacets {
  genres: FacetEntry[];
  countries: FacetEntry[];
  artists: FacetEntry[];
  decades: FacetEntry[];
}

const player = usePlayerStore();
const message = useMessage();

const tabs = [
  { key: "albums", label: "专辑" },
  { key: "artists", label: "艺人" },
  { key: "songs", label: "全部歌曲" },
  { key: "playlists", label: "歌单 / 收藏" },
  { key: "recent", label: "最近播放" },
] as const;

type TabKey = (typeof tabs)[number]["key"];
const activeTab = ref<TabKey>("albums");
const query = ref("");
const loading = ref(false);
const groups = ref<GroupItem[]>([]);
const tracks = ref<PlayerTrack[]>([]);
const total = ref(0);
const nextOffset = ref(-1);
const facets = ref<LibraryFacets | null>(null);

const filters = reactive({
  genre: null as string | null,
  country: null as string | null,
  artist: null as string | null,
  decade: null as string | null,
});

const detailTitle = ref("");
const detailSub = ref("");
const detailTracks = ref<PlayerTrack[]>([]);

const isGroupTab = computed(() => activeTab.value === "albums" || activeTab.value === "artists" || activeTab.value === "playlists");
const supportsFacets = computed(() => activeTab.value === "albums" || activeTab.value === "songs");
const hasActiveFilters = computed(() => Boolean(filters.genre || filters.country || filters.artist || filters.decade));
const totalLabel = computed(() => {
  if (!total.value) return hasActiveFilters.value ? "无匹配结果" : "就绪";
  return hasActiveFilters.value ? `筛选命中 ${total.value.toLocaleString()} 项` : `共 ${total.value.toLocaleString()} 项`;
});

const genreOptions = computed<SelectOption[]>(() =>
  (facets.value?.genres ?? []).map((g) => ({
    label: `${g.label} (${activeTab.value === "albums" && g.albums ? g.albums : g.count})`,
    value: g.value,
  }))
);

const countryOptions = computed<SelectOption[]>(() =>
  (facets.value?.countries ?? []).map((c) => ({
    label: `${c.label} (${activeTab.value === "albums" && c.albums ? c.albums : c.count})`,
    value: c.value,
  }))
);

const artistOptions = computed<SelectOption[]>(() =>
  (facets.value?.artists ?? []).map((a) => ({
    label: `${a.label} (${a.count})`,
    value: a.value,
    search: a.search || `${a.label} ${a.value}`.toLowerCase(),
  }))
);

const decadeOptions = computed<SelectOption[]>(() =>
  (facets.value?.decades ?? []).map((d) => ({
    label: `${d.label} (${d.count})`,
    value: d.value,
  }))
);

const quickGenres = computed(() =>
  (facets.value?.genres ?? []).filter((g) => g.value && g.value !== "__empty__").slice(0, 12)
);

function filterArtistOption(pattern: string, option: SelectOption): boolean {
  const q = pattern.trim().toLowerCase();
  if (!q) return true;
  const hay = String((option as { search?: string }).search || option.label || "").toLowerCase();
  return hay.includes(q);
}

function toggleQuickGenre(val: string) {
  filters.genre = val ? (filters.genre === val ? null : val) : null;
  void reload();
}

function quickFilter(field: "genre" | "country", value: string, targetTab: TabKey) {
  filters[field] = filters[field] === value ? null : value;
  activeTab.value = targetTab;
  closeDetail();
  void reload();
}

function resetFilters() {
  filters.genre = null;
  filters.country = null;
  filters.artist = null;
  filters.decade = null;
  void reload();
}

function switchTab(k: TabKey) {
  activeTab.value = k;
  closeDetail();
  void reload();
}

function closeDetail() {
  detailTitle.value = "";
  detailSub.value = "";
  detailTracks.value = [];
}

async function fetchPage(offset: number, append: boolean) {
  loading.value = true;
  try {
    if (activeTab.value === "recent") {
      const res = await callControl<{ tracks?: PlayerTrack[] }>("library", { action: "recent", limit: 120 });
      tracks.value = res.tracks || [];
      total.value = tracks.value.length;
      nextOffset.value = -1;
      return;
    }
    const catMap: Record<TabKey, number> = { songs: 0, albums: 1, playlists: 2, artists: 3, recent: 0 };
    const req: Record<string, unknown> = {
      action: "local",
      category: catMap[activeTab.value],
      query: query.value.trim(),
      offset,
      limit: 80,
    };
    if (supportsFacets.value) {
      if (filters.genre) req.genre = filters.genre;
      if (filters.country) req.country = filters.country;
      if (filters.artist) req.artist = filters.artist;
      if (filters.decade) req.decade = filters.decade;
    }
    const res = await callControl<{
      groups?: GroupItem[];
      tracks?: PlayerTrack[];
      total?: number;
      next?: number;
      facets?: LibraryFacets;
    }>("library", req);
    if (res.facets) facets.value = res.facets;
    total.value = res.total ?? 0;
    nextOffset.value = res.next ?? -1;
    if (isGroupTab.value) {
      const list = res.groups || [];
      groups.value = append ? [...groups.value, ...list] : list;
    } else {
      const list = res.tracks || [];
      tracks.value = append ? [...tracks.value, ...list] : list;
    }
  } catch (err) {
    message.error(err instanceof Error ? err.message : "加载曲库失败");
  } finally {
    loading.value = false;
  }
}

async function reload() {
  groups.value = [];
  tracks.value = [];
  await fetchPage(0, false);
}

async function loadMore() {
  if (nextOffset.value >= 0) await fetchPage(nextOffset.value, true);
}

async function openGroup(g: GroupItem) {
  loading.value = true;
  try {
    const cat = activeTab.value === "albums" ? 1 : activeTab.value === "playlists" ? 2 : 3;
    const res = await callControl<{ tracks?: PlayerTrack[] }>("library", {
      action: "local",
      category: cat,
      group: g.id,
      playlist: activeTab.value === "playlists" ? g.title : undefined,
      limit: 500,
    });
    detailTitle.value = g.title;
    const subParts = [
      g.detail,
      g.year ? `${g.year}年` : "",
      g.genre,
      g.country,
      `${res.tracks?.length || 0} 首歌曲`,
    ].filter(Boolean);
    detailSub.value = subParts.join(" · ");
    detailTracks.value = res.tracks || [];
  } catch (err) {
    message.error(err instanceof Error ? err.message : "打开详情失败");
  } finally {
    loading.value = false;
  }
}

async function toggleTrackFav(tr: PlayerTrack) {
  try {
    const liked = await player.toggleFavorite(tr);
    message.success(liked ? "已收藏" : "已取消收藏");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "操作失败");
  }
}

onMounted(() => {
  void reload();
});
</script>

<style scoped>
.facet-bar {
  margin-bottom: 16px;
  padding: 12px 14px;
  border-radius: 12px;
  background: rgba(128, 128, 128, 0.06);
  border: 1px solid rgba(128, 128, 128, 0.14);
}
.album-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(168px, 1fr));
  gap: 18px;
}
.album-card {
  cursor: pointer;
  transition: transform 0.2s ease;
}
.album-card:hover {
  transform: translateY(-3px);
}
.album-cover {
  width: 100%;
  aspect-ratio: 1 / 1;
  border-radius: 12px;
  overflow: hidden;
  background: rgba(128, 128, 128, 0.14);
  margin-bottom: 8px;
}
.album-cover.round {
  border-radius: 999px;
}
.album-cover img {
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
.album-title {
  font-size: 13.5px;
  font-weight: 650;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.album-sub {
  font-size: 12px;
  opacity: 0.65;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.album-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  margin-top: 5px;
}
.track-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.track-row {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 9px 12px;
  border-radius: 10px;
  cursor: pointer;
  transition: background-color 0.16s ease;
}
.track-row:hover {
  background: rgba(128, 128, 128, 0.09);
}
.track-row.playing {
  background: rgba(229, 184, 105, 0.14);
  color: #e5b869;
}
.idx {
  width: 28px;
  font-size: 12px;
  opacity: 0.5;
  text-align: right;
}
.t-title {
  font-size: 13.5px;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.t-sub {
  font-size: 12px;
  opacity: 0.72;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  display: flex;
  align-items: center;
}
.dur {
  font-size: 12px;
  opacity: 0.65;
  min-width: 44px;
  text-align: right;
}
</style>
