<template>
  <n-card v-if="open" size="small" style="margin-bottom: 14px" id="albumGovernanceCard">
    <template #header>
      <n-space align="center" :size="8" wrap>
        <span>🖼️ 专辑级治理 · 高清封面补齐 &amp; 自动入库规则</span>
        <n-tag v-if="summary" size="tiny" round :bordered="false" :type="summary.missingCover ? 'warning' : 'success'">
          缺封面 {{ summary.missingCover }} 张
        </n-tag>
        <n-tag v-if="summary && summary.lowResCover" size="tiny" round :bordered="false" type="warning">
          低清封面 {{ summary.lowResCover }} 张
        </n-tag>
        <n-tag size="tiny" round :bordered="false" type="info">
          自动规则 {{ Object.keys(genreRules).length + Object.keys(countryRules).length }} 条
        </n-tag>
      </n-space>
    </template>
    <template #header-extra>
      <n-space :size="6" align="center">
        <n-button size="tiny" secondary :loading="loadingAlbums" @click="loadAlbums">刷新专辑审计</n-button>
        <n-button size="tiny" quaternary @click="open = false">收起</n-button>
      </n-space>
    </template>

    <n-tabs v-model:value="activeTab" type="line" size="small" animated>
      <!-- Tab 1: Album Cover Governance -->
      <n-tab-pane name="albums" tab="专辑封面治理 & 批量补齐">
        <n-space align="center" justify="space-between" wrap style="margin-bottom: 10px">
          <n-space :size="8" align="center" wrap>
            <n-button
              v-for="f in filterOptions"
              :key="f.value"
              size="tiny"
              :type="albumFilter === f.value ? 'primary' : 'default'"
              :secondary="albumFilter !== f.value"
              @click="changeFilter(f.value)"
            >
              {{ f.label }}
            </n-button>
            <n-select
              v-model:value="sourceFilter"
              size="tiny"
              clearable
              placeholder="全部音源"
              :options="sourceOptions"
              style="width: 150px"
              @update:value="loadAlbums"
            />
            <n-input
              v-model:value="searchQuery"
              size="tiny"
              clearable
              placeholder="搜索专辑 / 艺人 / 目录…"
              style="width: 190px"
              @keyup.enter="loadAlbums"
            />
            <n-button size="tiny" secondary @click="loadAlbums">筛选</n-button>
          </n-space>

          <n-space :size="8" align="center">
            <n-checkbox
              :checked="albums.length > 0 && selectedKeys.length === albums.length"
              :indeterminate="selectedKeys.length > 0 && selectedKeys.length < albums.length"
              @update:checked="toggleSelectAll"
            >
              全选当前页 ({{ selectedKeys.length }})
            </n-checkbox>
            <n-button
              size="tiny"
              type="primary"
              :disabled="!selectedKeys.length"
              :loading="batchFilling"
              @click="runBatchFillCovers"
            >
              ✨ 批量自动匹配补齐高清封面 ({{ Math.min(selectedKeys.length, 25) }})
            </n-button>
          </n-space>
        </n-space>

        <n-spin :show="loadingAlbums">
          <n-empty
            v-if="!albums.length && !loadingAlbums"
            description="当前筛选条件下没有需要处理的专辑"
            style="padding: 28px 0"
          />
          <div v-else class="alb-gov-list">
            <div v-for="alb in albums" :key="alb.albumKey" class="alb-gov-row">
              <n-checkbox
                :checked="selectedKeys.includes(alb.albumKey)"
                @update:checked="(v: boolean) => toggleSelect(alb.albumKey, v)"
              />
              <div class="alb-cov-box">
                <img
                  v-if="alb.hasCover"
                  :src="`${alb.coverUrl}?v=${coverBump}`"
                  :alt="alb.title"
                  loading="lazy"
                />
                <span v-else class="alb-cov-miss">缺图</span>
              </div>
              <div class="alb-gov-main">
                <div class="alb-gov-title">
                  <strong>{{ alb.title }}</strong>
                  <n-tag v-if="!alb.hasCover" size="tiny" type="error" :bordered="false">缺封面</n-tag>
                  <n-tag v-else-if="alb.lowResCover" size="tiny" type="warning" :bordered="false">
                    低清 {{ alb.coverWidth ? `${alb.coverWidth}×${alb.coverHeight}` : "" }}
                  </n-tag>
                  <n-tag v-else-if="alb.coverWidth" size="tiny" type="success" :bordered="false">
                    {{ alb.coverWidth }}×{{ alb.coverHeight }}
                  </n-tag>
                  <n-tag v-if="alb.hasCue" size="tiny" type="info" :bordered="false">整轨 CUE</n-tag>
                  <n-tag size="tiny" :bordered="false">{{ alb.trackCount }} 首</n-tag>
                </div>
                <div class="alb-gov-sub">
                  {{ alb.artist }}
                  <span v-if="alb.year"> · {{ alb.year }}</span>
                  <span v-if="alb.genre"> · {{ alb.genre }}</span>
                  <span v-if="alb.sourceName"> · {{ alb.sourceName }}</span>
                </div>
                <div class="alb-gov-dir mono">{{ alb.relDir || "/" }}</div>
              </div>
              <n-space :size="6" align="center">
                <n-button size="tiny" type="info" secondary @click="openCoverPicker(alb)">
                  🔍 搜索高清封面
                </n-button>
              </n-space>
            </div>
          </div>
          <div v-if="totalMatched > albums.length" style="text-align: center; margin-top: 10px">
            <n-space justify="center" align="center">
              <span style="font-size: 12px; opacity: 0.7">共匹配 {{ totalMatched }} 张专辑（当前显示 {{ offset + 1 }}–{{ offset + albums.length }}）</span>
              <n-button size="tiny" secondary :disabled="offset <= 0" @click="turnPage(-1)">上一页</n-button>
              <n-button size="tiny" secondary :disabled="offset + albums.length >= totalMatched" @click="turnPage(1)">下一页</n-button>
            </n-space>
          </div>
        </n-spin>
      </n-tab-pane>

      <!-- Tab 2: Persistent Auto-Ingest Governance Rules -->
      <n-tab-pane name="rules" tab="⚙️ 自动入库治理规则">
        <n-space justify="space-between" align="center" wrap style="margin-bottom: 12px">
          <n-space align="center" :size="10" wrap>
            <n-switch v-model:value="autoApplyOnIngest" @update:value="saveRules(false)" />
            <span style="font-size: 13px; font-weight: 600">新下载 / 新扫描曲目入库时自动套用规范化规则</span>
            <n-tag size="tiny" type="success" round :bordered="false">
              已启用歌手归并规则 {{ artistMergeCount }} 条
            </n-tag>
          </n-space>
          <n-space :size="8">
            <n-button size="tiny" secondary :loading="applyingRules" @click="applyAllRulesNow">
              ⚡ 全库立即重跑规则
            </n-button>
            <n-button size="tiny" type="primary" :loading="savingRules" @click="saveRules(false)">
              保存规则
            </n-button>
          </n-space>
        </n-space>

        <div class="rules-grid">
          <div class="rules-col">
            <div class="rules-col-head">
              <strong>流派自动映射（{{ Object.keys(genreRules).length }}）</strong>
              <span style="font-size: 11.5px; opacity: 0.65">在 AI 治理中确认的流派映射也会自动沉淀到这里</span>
            </div>
            <n-space :size="6" style="margin-bottom: 8px">
              <n-input v-model:value="newGenreFrom" size="tiny" placeholder="原流派（如 Mandopop）" style="width: 150px" />
              <span>→</span>
              <n-input v-model:value="newGenreTo" size="tiny" placeholder="标准流派（如 华语流行）" style="width: 150px" />
              <n-button size="tiny" type="primary" secondary @click="addRule('genre')">添加</n-button>
            </n-space>
            <div class="rules-list">
              <div v-if="!Object.keys(genreRules).length" style="font-size: 12px; opacity: 0.6; padding: 8px 0">
                暂无流派映射规则
              </div>
              <div v-for="(toVal, fromKey) in genreRules" :key="fromKey" class="rule-row">
                <n-tag size="small" :bordered="false">{{ fromKey }}</n-tag>
                <span style="opacity: 0.5">→</span>
                <n-tag size="small" type="info" :bordered="false">{{ toVal }}</n-tag>
                <n-button size="tiny" text type="error" @click="removeRule('genre', String(fromKey))">移除</n-button>
              </div>
            </div>
          </div>

          <div class="rules-col">
            <div class="rules-col-head">
              <strong>国家 / 地区自动映射（{{ Object.keys(countryRules).length }}）</strong>
              <span style="font-size: 11.5px; opacity: 0.65">入库时忽略大小写匹配并自动归并</span>
            </div>
            <n-space :size="6" style="margin-bottom: 8px">
              <n-input v-model:value="newCountryFrom" size="tiny" placeholder="原地区（如 CN / Taiwan）" style="width: 150px" />
              <span>→</span>
              <n-input v-model:value="newCountryTo" size="tiny" placeholder="标准地区（如 中国大陆）" style="width: 150px" />
              <n-button size="tiny" type="primary" secondary @click="addRule('country')">添加</n-button>
            </n-space>
            <div class="rules-list">
              <div v-if="!Object.keys(countryRules).length" style="font-size: 12px; opacity: 0.6; padding: 8px 0">
                暂无地区映射规则
              </div>
              <div v-for="(toVal, fromKey) in countryRules" :key="fromKey" class="rule-row">
                <n-tag size="small" :bordered="false">{{ fromKey }}</n-tag>
                <span style="opacity: 0.5">→</span>
                <n-tag size="small" type="info" :bordered="false">{{ toVal }}</n-tag>
                <n-button size="tiny" text type="error" @click="removeRule('country', String(fromKey))">移除</n-button>
              </div>
            </div>
          </div>
        </div>
      </n-tab-pane>
    </n-tabs>

    <!-- High-Res Cover Picker Modal -->
    <n-modal
      v-model:show="pickerOpen"
      preset="card"
      :title="`搜索高清封面 · ${pickerAlbum?.title || ''}`"
      style="max-width: 760px; width: 94vw"
    >
      <n-space :size="8" style="margin-bottom: 12px">
        <n-input
          v-model:value="pickerQuery"
          placeholder="输入专辑名与艺人关键词…"
          style="width: 360px"
          @keyup.enter="searchCovers"
        />
        <n-button type="primary" :loading="searchingCovers" @click="searchCovers">重新搜索 (iTunes + 网易云)</n-button>
      </n-space>

      <n-spin :show="searchingCovers">
        <n-empty v-if="!coverCandidates.length && !searchingCovers" description="未找到候选封面，可调整关键词重试" />
        <div v-else class="cover-pick-grid">
          <div v-for="c in coverCandidates" :key="c.coverUrl" class="cover-pick-card">
            <img :src="c.thumbUrl || c.coverUrl" :alt="c.title" loading="lazy" />
            <div class="cover-pick-meta">
              <div class="cover-pick-title" :title="c.title">{{ c.title }}</div>
              <div class="cover-pick-sub">{{ c.artist }} <span v-if="c.year">· {{ c.year }}</span></div>
              <n-space justify="space-between" align="center" style="margin-top: 6px">
                <n-tag size="tiny" :type="c.source === 'iTunes' ? 'info' : 'warning'" :bordered="false">
                  {{ c.source }} · {{ c.resolution }}
                </n-tag>
                <n-button
                  size="tiny"
                  type="primary"
                  :loading="applyingCoverUrl === c.coverUrl"
                  @click="applyCoverCandidate(c)"
                >
                  应用封面
                </n-button>
              </n-space>
            </div>
          </div>
        </div>
      </n-spin>
    </n-modal>
  </n-card>
</template>

<script setup lang="ts">
import { computed, ref } from "vue";
import {
  NButton,
  NCard,
  NCheckbox,
  NEmpty,
  NInput,
  NModal,
  NSelect,
  NSpace,
  NSpin,
  NSwitch,
  NTabPane,
  NTabs,
  NTag,
  useMessage,
} from "naive-ui";
import { callAdmin } from "../api/client";
import type { SourceItem } from "../types/api";

interface AlbumAuditItem {
  albumKey: string;
  title: string;
  artist: string;
  year: string;
  genre: string;
  country: string;
  sourceId: string;
  sourceName: string;
  relDir: string;
  trackCount: number;
  trackIds: number[];
  sampleTrackId: number;
  coverUrl: string;
  hasCover: boolean;
  lowResCover: boolean;
  coverWidth: number;
  coverHeight: number;
  hasCue: boolean;
}

interface CoverCandidate {
  source: string;
  title: string;
  artist: string;
  year: string;
  coverUrl: string;
  thumbUrl: string;
  resolution: string;
}

const props = defineProps<{ sources: SourceItem[] }>();
const emit = defineEmits<{ (e: "changed"): void }>();
const message = useMessage();

const open = ref(false);
const activeTab = ref<"albums" | "rules">("albums");
const loadingAlbums = ref(false);
const albumFilter = ref("missing-cover");
const sourceFilter = ref<string | null>(null);
const searchQuery = ref("");
const offset = ref(0);
const pageSize = 40;
const totalMatched = ref(0);
const summary = ref<{ totalAlbums: number; missingCover: number; lowResCover: number; missingMeta: number } | null>(null);
const albums = ref<AlbumAuditItem[]>([]);
const selectedKeys = ref<string[]>([]);
const batchFilling = ref(false);
const coverBump = ref(Date.now());

// Cover picker modal
const pickerOpen = ref(false);
const pickerAlbum = ref<AlbumAuditItem | null>(null);
const pickerQuery = ref("");
const searchingCovers = ref(false);
const coverCandidates = ref<CoverCandidate[]>([]);
const applyingCoverUrl = ref("");

// Governance rules
const autoApplyOnIngest = ref(true);
const genreRules = ref<Record<string, string>>({});
const countryRules = ref<Record<string, string>>({});
const artistMergeCount = ref(0);
const newGenreFrom = ref("");
const newGenreTo = ref("");
const newCountryFrom = ref("");
const newCountryTo = ref("");
const savingRules = ref(false);
const applyingRules = ref(false);

const filterOptions = [
  { label: "缺封面专辑", value: "missing-cover" },
  { label: "低清封面 (<360px)", value: "low-res" },
  { label: "缺年份/流派/地区", value: "missing-meta" },
  { label: "全部专辑", value: "all" },
];

const sourceOptions = computed(() =>
  (props.sources || []).map((s) => ({ label: s.name, value: s.id })),
);

async function openPanel(tab: "albums" | "rules" = "albums") {
  open.value = true;
  activeTab.value = tab;
  await Promise.all([loadAlbums(), loadRules()]);
}

function changeFilter(val: string) {
  albumFilter.value = val;
  offset.value = 0;
  selectedKeys.value = [];
  loadAlbums();
}

function turnPage(delta: number) {
  offset.value = Math.max(0, offset.value + delta * pageSize);
  selectedKeys.value = [];
  loadAlbums();
}

async function loadAlbums() {
  loadingAlbums.value = true;
  try {
    const res = await callAdmin<{
      total: number;
      summary: { totalAlbums: number; missingCover: number; lowResCover: number; missingMeta: number };
      albums: AlbumAuditItem[];
    }>("library-albums-audit", {
      filter: albumFilter.value,
      sourceId: sourceFilter.value || "",
      q: searchQuery.value.trim(),
      limit: pageSize,
      offset: offset.value,
    });
    totalMatched.value = res.total || 0;
    summary.value = res.summary || null;
    albums.value = res.albums || [];
    selectedKeys.value = selectedKeys.value.filter((k) => albums.value.some((a) => a.albumKey === k));
  } catch (err) {
    message.error(err instanceof Error ? err.message : "加载专辑治理列表失败");
  } finally {
    loadingAlbums.value = false;
  }
}

function toggleSelect(key: string, checked: boolean) {
  if (checked) {
    if (!selectedKeys.value.includes(key)) selectedKeys.value = [...selectedKeys.value, key];
  } else {
    selectedKeys.value = selectedKeys.value.filter((k) => k !== key);
  }
}

function toggleSelectAll(checked: boolean) {
  selectedKeys.value = checked ? albums.value.map((a) => a.albumKey) : [];
}

async function openCoverPicker(alb: AlbumAuditItem) {
  pickerAlbum.value = alb;
  pickerQuery.value = `${alb.title} ${alb.artist === "未知艺人" ? "" : alb.artist}`.trim();
  coverCandidates.value = [];
  pickerOpen.value = true;
  await searchCovers();
}

async function searchCovers() {
  if (!pickerQuery.value.trim()) return;
  searchingCovers.value = true;
  try {
    const res = await callAdmin<{ candidates: CoverCandidate[] }>("library-cover-search", {
      query: pickerQuery.value.trim(),
    });
    coverCandidates.value = res.candidates || [];
  } catch (err) {
    message.error(err instanceof Error ? err.message : "搜索封面失败");
  } finally {
    searchingCovers.value = false;
  }
}

async function applyCoverCandidate(c: CoverCandidate) {
  if (!pickerAlbum.value) return;
  applyingCoverUrl.value = c.coverUrl;
  try {
    const res = await callAdmin<{ updatedTracks: number; wroteStorage: boolean }>("library-cover-apply", {
      trackIds: pickerAlbum.value.trackIds,
      coverUrl: c.coverUrl,
      title: pickerAlbum.value.title,
    });
    coverBump.value = Date.now();
    message.success(
      `已更新「${pickerAlbum.value.title}」封面（${res.updatedTracks} 首曲目${res.wroteStorage ? "，已写入 cover.jpg" : "，已写入缓存"}）`,
    );
    pickerOpen.value = false;
    await loadAlbums();
    emit("changed");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "写入封面失败");
  } finally {
    applyingCoverUrl.value = "";
  }
}

async function runBatchFillCovers() {
  const picked = albums.value.filter((a) => selectedKeys.value.includes(a.albumKey)).slice(0, 25);
  if (!picked.length) return;
  batchFilling.value = true;
  try {
    const res = await callAdmin<{ succeeded: number; failed: number }>("library-cover-batch-fill", {
      albums: picked.map((a) => ({ title: a.title, artist: a.artist, trackIds: a.trackIds })),
    });
    coverBump.value = Date.now();
    message.success(`批量补齐完成：成功 ${res.succeeded} 张${res.failed ? `，未匹配 ${res.failed} 张` : ""}`);
    selectedKeys.value = [];
    await loadAlbums();
    emit("changed");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "批量补齐封面失败");
  } finally {
    batchFilling.value = false;
  }
}

async function loadRules() {
  try {
    const res = await callAdmin<{
      autoApplyOnIngest: boolean;
      genreRules: Record<string, string>;
      countryRules: Record<string, string>;
      artistMergeCount: number;
    }>("library-governance-rules-get");
    autoApplyOnIngest.value = res.autoApplyOnIngest !== false;
    genreRules.value = { ...(res.genreRules || {}) };
    countryRules.value = { ...(res.countryRules || {}) };
    artistMergeCount.value = res.artistMergeCount || 0;
  } catch (_) {}
}

function addRule(kind: "genre" | "country") {
  if (kind === "genre") {
    const f = newGenreFrom.value.trim();
    const t = newGenreTo.value.trim();
    if (!f || !t || f === t) return;
    genreRules.value = { ...genreRules.value, [f]: t };
    newGenreFrom.value = "";
    newGenreTo.value = "";
  } else {
    const f = newCountryFrom.value.trim();
    const t = newCountryTo.value.trim();
    if (!f || !t || f === t) return;
    countryRules.value = { ...countryRules.value, [f]: t };
    newCountryFrom.value = "";
    newCountryTo.value = "";
  }
}

function removeRule(kind: "genre" | "country", key: string) {
  if (kind === "genre") {
    const next = { ...genreRules.value };
    delete next[key];
    genreRules.value = next;
  } else {
    const next = { ...countryRules.value };
    delete next[key];
    countryRules.value = next;
  }
}

async function saveRules(applyNow = false) {
  savingRules.value = true;
  try {
    const res = await callAdmin<{ updatedTracks?: number }>("library-governance-rules-save", {
      autoApplyOnIngest: autoApplyOnIngest.value,
      genreRules: genreRules.value,
      countryRules: countryRules.value,
      merge: false,
      applyNow,
    });
    message.success(
      applyNow ? `规则已保存并更新了 ${res.updatedTracks || 0} 首曲目` : "自动入库治理规则已保存",
    );
    if (applyNow) emit("changed");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "保存规则失败");
  } finally {
    savingRules.value = false;
  }
}

async function applyAllRulesNow() {
  applyingRules.value = true;
  try {
    await saveRules(true);
  } finally {
    applyingRules.value = false;
  }
}

defineExpose({ openPanel, loadRules });
</script>

<style scoped>
.alb-gov-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-height: 440px;
  overflow-y: auto;
  padding-right: 4px;
}
.alb-gov-row {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 10px;
  border-radius: 8px;
  background: rgba(128, 128, 128, 0.06);
  border: 1px solid rgba(128, 128, 128, 0.12);
}
.alb-cov-box {
  width: 48px;
  height: 48px;
  border-radius: 6px;
  overflow: hidden;
  flex-shrink: 0;
  background: rgba(128, 128, 128, 0.15);
  display: grid;
  place-items: center;
}
.alb-cov-box img {
  width: 100%;
  height: 100%;
  object-fit: cover;
  display: block;
}
.alb-cov-miss {
  font-size: 11px;
  opacity: 0.65;
}
.alb-gov-main {
  min-width: 0;
  flex: 1;
}
.alb-gov-title {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  font-size: 13.5px;
}
.alb-gov-sub {
  font-size: 12px;
  opacity: 0.72;
  margin-top: 2px;
}
.alb-gov-dir {
  font-size: 11px;
  opacity: 0.55;
  margin-top: 2px;
  word-break: break-all;
}
.rules-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(300px, 1fr));
  gap: 14px;
}
.rules-col {
  padding: 10px 12px;
  border-radius: 8px;
  background: rgba(128, 128, 128, 0.05);
  border: 1px solid rgba(128, 128, 128, 0.12);
}
.rules-col-head {
  display: flex;
  flex-direction: column;
  gap: 2px;
  margin-bottom: 8px;
}
.rules-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 240px;
  overflow-y: auto;
}
.rule-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.cover-pick-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(165px, 1fr));
  gap: 12px;
  max-height: 55vh;
  overflow-y: auto;
}
.cover-pick-card {
  border-radius: 8px;
  overflow: hidden;
  border: 1px solid rgba(128, 128, 128, 0.18);
  background: rgba(128, 128, 128, 0.05);
  display: flex;
  flex-direction: column;
}
.cover-pick-card img {
  width: 100%;
  aspect-ratio: 1 / 1;
  object-fit: cover;
  display: block;
}
.cover-pick-meta {
  padding: 8px;
}
.cover-pick-title {
  font-weight: 600;
  font-size: 12.5px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.cover-pick-sub {
  font-size: 11.5px;
  opacity: 0.7;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  margin-top: 2px;
}
</style>
