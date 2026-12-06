<template>
  <div>
    <div class="page-header">
      <div>
        <h2>曲库治理与元数据中心</h2>
        <p>按音源、音质格式与歌词完整度筛查曲目，支持在线修订元数据、批量归类流派、匹配 LRCLIB 歌词与清理无效索引。</p>
      </div>
      <n-space>
        <n-button type="primary" secondary :loading="healthLoading" @click="runHealthScan">
          🩺 曲库体检（去重 / 缺轨 / 补全）
        </n-button>
        <n-button secondary :loading="loading" @click="reloadAll">刷新曲库统计</n-button>
      </n-space>
    </div>

    <!-- Stats Row -->
    <div class="kpi-grid" v-if="stats">
      <n-card size="small">
        <n-statistic label="已索引曲目" :value="stats.totalTracks" />
        <div class="kpi-sub">总计 {{ fmtBytes(stats.totalBytes) }}</div>
      </n-card>
      <n-card size="small">
        <n-statistic label="Hi-Res / DSD 母带" :value="stats.tiers.hiRes" />
        <div class="kpi-sub">CD 无损 {{ stats.tiers.cd }} · 其他 {{ stats.tiers.other }}</div>
      </n-card>
      <n-card size="small">
        <n-statistic label="已读内嵌标签" :value="stats.enrichedCount" />
        <div class="kpi-sub">
          占比 {{ stats.totalTracks ? Math.round((stats.enrichedCount / stats.totalTracks) * 100) : 0 }}%
        </div>
      </n-card>
      <n-card size="small">
        <n-statistic label="缺少歌词曲目" :value="stats.missingLyrics" />
        <div class="kpi-sub">
          <n-button text size="tiny" type="primary" @click="filterMissingOnly">仅筛选缺歌词 →</n-button>
        </div>
      </n-card>
    </div>

    <!-- Format Chips -->
    <n-card v-if="stats?.formats?.length" size="small" style="margin-bottom: 14px">
      <n-space align="center" :size="8">
        <span style="font-size: 12.5px; opacity: 0.7">格式分布：</span>
        <n-tag
          v-for="f in stats.formats.slice(0, 10)"
          :key="f.format"
          size="small"
          :type="filters.format === f.format ? 'warning' : 'default'"
          style="cursor: pointer"
          @click="toggleFormatFilter(f.format)"
        >
          {{ f.format }} ({{ f.count }})
        </n-tag>
        <n-button v-if="filters.format" text size="tiny" @click="toggleFormatFilter('')">清除格式筛选</n-button>
      </n-space>
    </n-card>

    <!-- Library Health Center (#2) -->
    <n-card v-if="healthData || enrichStatus.running" title="🩺 曲库体检中心（跨源去重 · 专辑缺轨 · 批量补全）" size="small" style="margin-bottom: 14px">
      <template #header-extra>
        <n-space size="small" align="center">
          <n-checkbox v-model:checked="dedupeDeleteFiles">清理时同时删除底层音频文件</n-checkbox>
          <n-button size="tiny" secondary :loading="healthLoading" @click="runHealthScan">重新体检</n-button>
          <n-button size="tiny" quaternary @click="healthData = null">收起</n-button>
        </n-space>
      </template>

      <n-space v-if="healthData" :size="8" wrap style="margin-bottom: 12px">
        <n-tag :type="healthData.summary.duplicateGroups ? 'warning' : 'success'" size="small" round>
          跨源重复：{{ healthData.summary.duplicateGroups }} 组（冗余 {{ healthData.summary.redundantTracks }} 首）
        </n-tag>
        <n-tag :type="healthData.summary.incompleteAlbums ? 'warning' : 'success'" size="small" round>
          疑似缺轨专辑：{{ healthData.summary.incompleteAlbums }} 张
        </n-tag>
        <n-tag size="small" round>缺歌词：{{ healthData.summary.missingLyrics }} 首</n-tag>
        <n-tag size="small" round>缺封面：{{ healthData.summary.missingCovers }} 首</n-tag>
        <n-tag size="small" round>缺古典作曲家/作品：{{ healthData.summary.missingClassicalTags }} 首</n-tag>
      </n-space>

      <n-tabs type="line" size="small" animated>
        <n-tab-pane name="dedupe" :tab="`跨源去重 (${healthData?.duplicateGroups.length ?? 0})`">
          <div v-if="!healthData?.duplicateGroups.length" style="font-size: 13px; opacity: 0.65; padding: 8px 0">
            未检测到跨源重复曲目，曲库非常整洁。
          </div>
          <div v-else>
            <n-space justify="space-between" align="center" style="margin-bottom: 10px">
              <span style="font-size: 12.5px; opacity: 0.72">
                按「真无损验真 &gt; 位深 &gt; 采样率 &gt; 码率 &gt; 体积」自动推荐保留最高音质版本。
              </span>
              <n-button size="small" type="warning" secondary :loading="deduping" @click="dedupeKeepBestAll">
                一键全部仅保留最高音质（移除 {{ totalDropCount }} 首冗余）
              </n-button>
            </n-space>
            <div class="health-scroll">
              <div v-for="grp in healthData.duplicateGroups" :key="grp.key" class="dedupe-card">
                <div class="dedupe-head">
                  <strong>{{ grp.artist }} — {{ grp.title }}</strong>
                  <n-button size="tiny" type="warning" secondary :loading="deduping" @click="dedupeDropIds(grp.dropIds, grp.key)">
                    仅保留最高音质 (-{{ grp.dropIds.length }})
                  </n-button>
                </div>
                <div v-for="c in grp.copies" :key="c.id" class="dedupe-copy">
                  <n-tag size="tiny" :type="c.recommendedKeep ? 'success' : 'default'" :bordered="false">
                    {{ c.recommendedKeep ? "★ 推荐保留" : "冗余副本" }}
                  </n-tag>
                  <span class="dedupe-src">{{ c.sourceName }}</span>
                  <span class="mono" style="font-size: 11.5px; opacity: 0.85">
                    {{ fmtAudioSpec(c.format, c.bitDepth, c.sampleRate) }} · {{ fmtBytes(c.fileSize) }}
                  </span>
                  <span class="dedupe-path mono" :title="c.relPath">{{ c.album || c.relPath }}</span>
                  <n-button
                    v-if="!c.recommendedKeep"
                    size="tiny"
                    type="error"
                    quaternary
                    :loading="deduping"
                    @click="dedupeDropIds([c.id], c.title)"
                  >
                    删除此份
                  </n-button>
                </div>
              </div>
            </div>
          </div>
        </n-tab-pane>

        <n-tab-pane name="missing" :tab="`专辑缺轨 (${healthData?.incompleteAlbums.length ?? 0})`">
          <div v-if="!healthData?.incompleteAlbums.length" style="font-size: 13px; opacity: 0.65; padding: 8px 0">
            未检测到曲目编号断层的残缺专辑。
          </div>
          <div v-else class="health-scroll">
            <div v-for="al in healthData.incompleteAlbums" :key="al.sourceId + al.album + al.disc" class="missing-row">
              <div style="min-width: 0; flex: 1">
                <div style="font-weight: 600; font-size: 13px">{{ al.album }}</div>
                <div style="font-size: 12px; opacity: 0.7">
                  {{ al.artist || "未知艺人" }} · {{ al.sourceName }} · 已有 {{ al.presentCount }}/{{ al.expectedTotal }} 首
                  <n-tag size="tiny" type="warning" :bordered="false" style="margin-left: 6px">
                    缺失曲目 #{{ al.missingNumbers.join(", #") }}
                  </n-tag>
                </div>
              </div>
              <n-button size="tiny" type="primary" secondary @click="jumpToSupplementAlbum(al.artist, al.album)">
                去补下载 →
              </n-button>
            </div>
          </div>
        </n-tab-pane>

        <n-tab-pane name="enrich" tab="批量补全队列">
          <n-space align="center" wrap style="margin-bottom: 10px">
            <n-button size="small" type="primary" :disabled="enrichStatus.running" @click="startBatchEnrich('lyrics')">
              批量补齐缺歌词 (LRCLIB · ≤100首)
            </n-button>
            <n-button size="small" type="warning" secondary :disabled="enrichStatus.running" @click="startBatchEnrich('metadata')">
              批量补全流派与国家 (规则+AI · ≤1500首)
            </n-button>
            <n-button size="small" type="info" secondary :disabled="enrichStatus.running" @click="startBatchEnrich('classical')">
              批量补齐古典作曲家/作品标签 (≤200首)
            </n-button>
            <n-button size="small" secondary :disabled="enrichStatus.running" @click="startBatchEnrich('all')">
              全项混合补全 (≤120首)
            </n-button>
            <n-button v-if="enrichStatus.running" size="small" type="error" secondary @click="stopBatchEnrich">
              停止补全
            </n-button>
          </n-space>
          <div v-if="enrichStatus.total > 0 || enrichStatus.running" class="enrich-box">
            <n-space justify="space-between" style="font-size: 12.5px; margin-bottom: 6px">
              <span>
                {{ enrichStatus.running ? `正在补全：${enrichStatus.current || "处理中…"}` : "最近一次补全已结束" }}
              </span>
              <span class="mono">
                {{ enrichStatus.done }}/{{ enrichStatus.total }} · 成功补齐 {{ enrichStatus.fixed }} 首
              </span>
            </n-space>
            <n-progress
              type="line"
              :percentage="enrichStatus.total ? Math.round((enrichStatus.done / enrichStatus.total) * 100) : 0"
              :processing="enrichStatus.running"
              :status="enrichStatus.running ? 'info' : 'success'"
            />
          </div>
        </n-tab-pane>
      </n-tabs>
    </n-card>

    <ZhNamesPanel />

    <!-- Filter & Batch Toolbar -->
    <n-card size="small" style="margin-bottom: 14px">
      <n-space align="center" wrap :size="10">
        <n-input
          v-model:value="filters.query"
          clearable
          placeholder="搜索曲名、艺人、专辑、作曲家、路径…"
          style="width: 280px"
          @keyup.enter="fetchTracks(1)"
          @clear="fetchTracks(1)"
        />
        <n-select
          v-model:value="filters.sourceId"
          clearable
          placeholder="全部音源"
          :options="sourceOptions"
          style="width: 200px"
          @update:value="fetchTracks(1)"
        />
        <n-select
          v-model:value="filters.libraryType"
          clearable
          placeholder="全部音乐馆"
          :options="[
            { label: '🎵 标准曲库', value: 'standard' },
            { label: '🎻 古典音乐馆', value: 'classical' },
          ]"
          style="width: 150px"
          @update:value="fetchTracks(1)"
        />
        <n-select
          v-model:value="filters.genre"
          clearable
          filterable
          placeholder="全部流派"
          :options="genreOptions"
          style="width: 150px"
          @update:value="fetchTracks(1)"
        />
        <n-select
          v-model:value="filters.country"
          clearable
          filterable
          placeholder="全部国家/地区"
          :options="countryOptions"
          style="width: 150px"
          @update:value="fetchTracks(1)"
        />
        <n-checkbox v-model:checked="filters.missingLyrics" @update:checked="fetchTracks(1)">
          仅看缺歌词
        </n-checkbox>
        <n-button type="primary" :loading="loading" @click="fetchTracks(1)">查询</n-button>
      </n-space>

      <div v-if="checkedKeys.length > 0" class="batch-bar">
        <n-space align="center" justify="space-between" style="width: 100%">
          <span>已选中 <strong>{{ checkedKeys.length }}</strong> 首曲目</span>
          <n-space align="center" wrap>
            <n-input v-model:value="batchGenre" size="small" placeholder="流派 (如 后摇 / 爵士)" style="width: 155px" />
            <n-button size="small" type="primary" secondary @click="applyBatchGenre">批量设流派</n-button>
            <n-input v-model:value="batchCountry" size="small" placeholder="国家/地区 (如 日本 / 北欧)" style="width: 165px" />
            <n-button size="small" type="primary" secondary @click="applyBatchCountry">批量设地区</n-button>
            <n-button size="small" type="info" secondary :loading="verifyingBatch" @click="verifySelectedLossless">
              批量无损验真 (≤10首)
            </n-button>
            <n-button size="small" type="error" secondary @click="confirmBatchDelete">移出索引库</n-button>
            <n-button size="small" quaternary @click="checkedKeys = []">取消选择</n-button>
          </n-space>
        </n-space>
      </div>
    </n-card>

    <!-- Tracks Table -->
    <n-card size="small">
      <n-data-table
        remote
        :columns="columns"
        :data="tracks"
        :loading="loading"
        :row-key="(r: AdminTrack) => r.id"
        v-model:checked-row-keys="checkedKeys"
        :pagination="pagination"
        :scroll-x="1080"
        size="small"
        @update:page="(p: number) => fetchTracks(p)"
        @update:page-size="(ps: number) => { pageSize = ps; fetchTracks(1); }"
      />
    </n-card>

    <!-- Edit Track Metadata Drawer -->
    <n-drawer v-model:show="editDrawerOpen" :width="480" placement="right">
      <n-drawer-content :title="`编辑元数据 #${editForm.id}`" closable>
        <n-form label-placement="top" size="small">
          <n-form-item label="曲目标题">
            <n-input v-model:value="editForm.title" />
          </n-form-item>
          <n-grid :cols="2" :x-gap="12">
            <n-form-item-gi label="艺人">
              <n-input v-model:value="editForm.artist" />
            </n-form-item-gi>
            <n-form-item-gi label="专辑艺人">
              <n-input v-model:value="editForm.albumArtist" />
            </n-form-item-gi>
            <n-form-item-gi :span="2" label="专辑名称">
              <n-input v-model:value="editForm.album" />
            </n-form-item-gi>
            <n-form-item-gi label="流派 (Genre)">
              <n-input v-model:value="editForm.genre" placeholder="如 后摇 / 爵士 / 古典" />
            </n-form-item-gi>
            <n-form-item-gi label="国家/地区 (Country)">
              <n-input
                v-model:value="editForm.country"
                :placeholder="editForm.inferredRegion ? `留空则自动识别 (${editForm.inferredRegion})` : '如 华语/中国 / 日本 / 北欧 / 英国'"
              />
            </n-form-item-gi>
            <n-form-item-gi label="年份">
              <n-input v-model:value="editForm.year" placeholder="如 1978" />
            </n-form-item-gi>
          </n-grid>

          <n-divider title-placement="left" style="margin: 12px 0">古典音乐馆字段（选填）</n-divider>
          <n-grid :cols="2" :x-gap="12">
            <n-form-item-gi label="作曲家 (Composer)">
              <n-input v-model:value="editForm.composer" />
            </n-form-item-gi>
            <n-form-item-gi label="指挥 (Conductor)">
              <n-input v-model:value="editForm.conductor" />
            </n-form-item-gi>
            <n-form-item-gi :span="2" label="作品名 (Work)">
              <n-input v-model:value="editForm.work" />
            </n-form-item-gi>
            <n-form-item-gi label="乐章 (Part)">
              <n-input v-model:value="editForm.part" />
            </n-form-item-gi>
            <n-form-item-gi label="乐团 / 演奏团">
              <n-input v-model:value="editForm.ensemble" />
            </n-form-item-gi>
          </n-grid>

          <n-alert type="info" :bordered="false" style="margin-top: 8px">
            路径：<span class="mono" style="font-size: 11.5px; word-break: break-all">{{ editForm.relPath }}</span>
          </n-alert>
        </n-form>
        <template #footer>
          <n-space justify="end">
            <n-button @click="editDrawerOpen = false">取消</n-button>
            <n-button type="primary" :loading="savingEdit" @click="saveTrackEdit">保存并同步曲库</n-button>
          </n-space>
        </template>
      </n-drawer-content>
    </n-drawer>

    <!-- Lyrics Match Modal -->
    <n-modal v-model:show="lyricsModalOpen" preset="card" :title="`歌词匹配：${lyricsTrack?.title || ''}`" style="width: 680px; max-width: 94vw">
      <div v-if="lyricsLoading" style="text-align: center; padding: 30px">
        <n-spin description="正在从 LRCLIB 检索候选歌词…" />
      </div>
      <div v-else>
        <div v-if="!lyricsCandidates.length" style="opacity: 0.7; padding: 14px 0">
          未在 LRCLIB 找到候选歌词，你也可以在下方直接粘贴 LRC 歌词后保存。
        </div>
        <n-list v-else hoverable bordered style="max-height: 220px; overflow-y: auto; margin-bottom: 12px">
          <n-list-item v-for="c in lyricsCandidates" :key="c.id">
            <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px">
              <div>
                <strong>{{ c.title }}</strong> — {{ c.artist }}
                <span style="opacity: 0.65; font-size: 12px"> · {{ c.album }} ({{ fmtTrackTime(c.duration) }})</span>
              </div>
              <n-space align="center">
                <n-tag size="tiny" :type="c.synced ? 'success' : 'default'">{{ c.synced ? "同步 LRC" : "纯文本" }}</n-tag>
                <n-button size="tiny" secondary @click="previewCandidate(c.id)">预览</n-button>
                <n-button size="tiny" type="primary" @click="saveLyricsCandidate(c.id)">采用并保存</n-button>
              </n-space>
            </div>
          </n-list-item>
        </n-list>

        <n-input
          v-model:value="lyricsDraft"
          type="textarea"
          :rows="8"
          placeholder="[00:12.00] 在此预览或手动粘贴歌词内容…"
        />
        <n-space justify="end" style="margin-top: 12px">
          <n-button @click="lyricsModalOpen = false">关闭</n-button>
          <n-button type="primary" :disabled="!lyricsDraft.trim()" :loading="savingLyrics" @click="saveManualLyrics">
            保存歌词文本
          </n-button>
        </n-space>
      </div>
    </n-modal>
  </div>
</template>

<script setup lang="ts">
import { computed, h, onMounted, onUnmounted, reactive, ref } from "vue";
import { useRouter } from "vue-router";
import {
  NAlert,
  NButton,
  NCard,
  NCheckbox,
  NDataTable,
  NDivider,
  NDrawer,
  NDrawerContent,
  NForm,
  NFormItem,
  NFormItemGi,
  NGrid,
  NInput,
  NList,
  NListItem,
  NModal,
  NProgress,
  NSelect,
  NSpace,
  NSpin,
  NStatistic,
  NTabPane,
  NTabs,
  NTag,
  useDialog,
  useMessage,
  type DataTableColumns,
  type DataTableRowKey,
} from "naive-ui";
import { callAdmin, callControl } from "../api/client";
import ZhNamesPanel from "../components/ZhNamesPanel.vue";
import { useAdminStore } from "../stores/admin";
import type { AdminTrack, LibraryStats, LyricsCandidate } from "../types/api";
import { fmtAudioSpec, fmtBytes, fmtTrackTime } from "../utils/format";

const store = useAdminStore();
const router = useRouter();
const message = useMessage();
const dialog = useDialog();

interface HealthCopy {
  id: number;
  sourceId: string;
  sourceName: string;
  relPath: string;
  title: string;
  artist: string;
  album: string;
  fileSize: number;
  sampleRate: number;
  bitDepth: number;
  bitrate: number;
  format: string;
  recommendedKeep: boolean;
}
interface HealthScanResp {
  summary: {
    totalTracks: number;
    duplicateGroups: number;
    redundantTracks: number;
    incompleteAlbums: number;
    missingLyrics: number;
    missingCovers: number;
    missingClassicalTags: number;
  };
  duplicateGroups: Array<{
    key: string;
    title: string;
    artist: string;
    keepId: number;
    dropIds: number[];
    copies: HealthCopy[];
  }>;
  incompleteAlbums: Array<{
    album: string;
    artist: string;
    sourceId: string;
    sourceName: string;
    disc: number;
    presentCount: number;
    expectedTotal: number;
    missingNumbers: number[];
  }>;
  enrichStatus?: EnrichStatus;
}
interface EnrichStatus {
  running: boolean;
  mode: string;
  done: number;
  total: number;
  fixed: number;
  failed: number;
  current: string;
}

const healthLoading = ref(false);
const deduping = ref(false);
const dedupeDeleteFiles = ref(false);
const healthData = ref<HealthScanResp | null>(null);
const enrichStatus = ref<EnrichStatus>({ running: false, mode: "", done: 0, total: 0, fixed: 0, failed: 0, current: "" });
let enrichTimer: number | null = null;

const totalDropCount = computed(() =>
  (healthData.value?.duplicateGroups ?? []).reduce((sum, g) => sum + g.dropIds.length, 0)
);

async function runHealthScan() {
  healthLoading.value = true;
  try {
    const res = await callAdmin<HealthScanResp>("library-health-scan");
    healthData.value = res;
    if (res.enrichStatus) enrichStatus.value = res.enrichStatus;
    if (enrichStatus.value.running) startEnrichPoll();
    message.success(
      `体检完成：重复 ${res.summary.duplicateGroups} 组 · 缺轨专辑 ${res.summary.incompleteAlbums} 张 · 缺歌词 ${res.summary.missingLyrics} 首`
    );
  } catch (err) {
    message.error(err instanceof Error ? err.message : "曲库体检失败");
  } finally {
    healthLoading.value = false;
  }
}

function dedupeDropIds(ids: number[], label: string) {
  if (!ids.length) return;
  const warnText = dedupeDeleteFiles.value
    ? `确认清理「${label}」的 ${ids.length} 首冗余副本并删除对应底层音频文件吗？该操作不可撤销。`
    : `确认从曲库索引移除「${label}」的 ${ids.length} 首低音质冗余副本吗？（不删磁盘文件）`;
  dialog.warning({
    title: "确认去重清理",
    content: warnText,
    positiveText: "确认清理",
    negativeText: "取消",
    onPositiveClick: async () => {
      deduping.value = true;
      try {
        const res = await callAdmin<{ removed: number; deletedFiles?: number }>("library-dedupe-delete", {
          ids,
          deleteFiles: dedupeDeleteFiles.value,
        });
        message.success(
          `已清理 ${res.removed} 首冗余记录${res.deletedFiles ? `（同时删除 ${res.deletedFiles} 个音频文件）` : ""}`
        );
        await Promise.all([runHealthScan(), reloadAll()]);
      } catch (err) {
        message.error(err instanceof Error ? err.message : "去重失败");
      } finally {
        deduping.value = false;
      }
    },
  });
}

function dedupeKeepBestAll() {
  const allDrop = (healthData.value?.duplicateGroups ?? []).flatMap((g) => g.dropIds);
  dedupeDropIds(allDrop, `全部 ${healthData.value?.duplicateGroups.length ?? 0} 组重复曲目`);
}

function jumpToSupplementAlbum(artist: string, album: string) {
  const q = `${artist} ${album}`.trim();
  router.push({ name: "downloads", query: { q } });
}

function startEnrichPoll() {
  if (enrichTimer !== null) return;
  enrichTimer = window.setInterval(async () => {
    try {
      const st = await callAdmin<EnrichStatus>("library-batch-enrich-status");
      enrichStatus.value = st;
      if (!st.running) {
        if (enrichTimer !== null) {
          clearInterval(enrichTimer);
          enrichTimer = null;
        }
        message.success(`批量补全完成：处理 ${st.done} 首，成功补齐 ${st.fixed} 首`);
        await reloadAll();
      }
    } catch (_) {}
  }, 2000);
}

async function startBatchEnrich(mode: "lyrics" | "classical" | "metadata" | "all") {
  try {
    const limit = mode === "metadata" ? 1500 : mode === "classical" ? 200 : mode === "all" ? 120 : 100;
    const st = await callAdmin<EnrichStatus>("library-batch-enrich", { mode, limit });
    enrichStatus.value = st;
    startEnrichPoll();
    message.info("已启动后台批量补全任务");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "启动补全失败");
  }
}

async function stopBatchEnrich() {
  try {
    await callAdmin("library-batch-enrich-stop");
    message.info("已发送停止指令");
  } catch (_) {}
}

const loading = ref(false);
const stats = ref<LibraryStats | null>(null);
const tracks = ref<AdminTrack[]>([]);
const total = ref(0);
const page = ref(1);
const pageSize = ref(50);
const checkedKeys = ref<DataTableRowKey[]>([]);
const batchGenre = ref("");
const batchCountry = ref("");
const verifyingId = ref<number>(0);
const verifyingBatch = ref(false);

const filters = reactive({
  query: "",
  sourceId: null as string | null,
  libraryType: null as string | null,
  genre: null as string | null,
  country: null as string | null,
  format: "",
  missingLyrics: false,
});

const sourceOptions = computed(() =>
  (store.overview?.sources ?? []).map((s) => ({
    label: `${s.name} (${s.trackCount})`,
    value: s.id,
  }))
);

const genreOptions = computed(() => {
  const list = (stats.value?.genres ?? []).map((g) => ({
    label: `${g.genre} (${g.count})`,
    value: g.genre,
  }));
  list.push({ label: "未分类流派", value: "__empty__" });
  return list;
});

const countryOptions = computed(() =>
  (stats.value?.countries ?? []).map((c) => ({
    label: `${c.country} (${c.count})`,
    value: c.country,
  }))
);

const pagination = computed(() => ({
  page: page.value,
  pageSize: pageSize.value,
  itemCount: total.value,
  showSizePicker: true,
  pageSizes: [30, 50, 100, 200],
  prefix: () => `共 ${total.value.toLocaleString()} 首`,
}));

// Edit drawer
const editDrawerOpen = ref(false);
const savingEdit = ref(false);
const editForm = reactive({
  id: 0,
  title: "",
  artist: "",
  album: "",
  albumArtist: "",
  genre: "",
  country: "",
  inferredRegion: "",
  year: "",
  composer: "",
  work: "",
  part: "",
  conductor: "",
  ensemble: "",
  relPath: "",
});

// Lyrics modal
const lyricsModalOpen = ref(false);
const lyricsLoading = ref(false);
const savingLyrics = ref(false);
const lyricsTrack = ref<AdminTrack | null>(null);
const lyricsCandidates = ref<LyricsCandidate[]>([]);
const lyricsDraft = ref("");

const columns: DataTableColumns<AdminTrack> = [
  { type: "selection" },
  {
    title: "曲目 / 艺人",
    key: "title",
    width: 260,
    ellipsis: { tooltip: true },
    render: (row) =>
      h("div", [
        h("div", { style: "font-weight:600; overflow:hidden; text-overflow:ellipsis; white-space:nowrap;" }, row.title),
        h(
          "div",
          { style: "font-size:12px; opacity:0.65; overflow:hidden; text-overflow:ellipsis; white-space:nowrap;" },
          row.artist || row.composer || "-"
        ),
      ]),
  },
  { title: "专辑", key: "album", width: 200, ellipsis: { tooltip: true } },
  {
    title: "流派",
    key: "genre",
    width: 100,
    render: (row) => (row.genre ? h(NTag, { size: "tiny", bordered: false }, { default: () => row.genre }) : "-"),
  },
  {
    title: "国家/地区",
    key: "region",
    width: 105,
    render: (row) => {
      const label = row.country || row.region;
      if (!label) return "-";
      return h(
        NTag,
        { size: "tiny", type: row.country ? "info" : "default", bordered: false },
        { default: () => label }
      );
    },
  },
  {
    title: "音质规格 / 验真",
    key: "audioFormat",
    width: 195,
    render: (row) => {
      const hi = row.sampleRate > 48000 || row.bitDepth > 16 || ["DSD", "DSF", "DFF"].includes(row.audioFormat);
      const lc = row.losslessCheck;
      const children = [
        h(
          NTag,
          { size: "tiny", type: hi ? "warning" : "info", bordered: false },
          { default: () => fmtAudioSpec(row.audioFormat, row.bitDepth, row.sampleRate) }
        ),
      ];
      if (lc && lc.label) {
        const tagType =
          lc.verdict === "hires_verified" || lc.verdict === "cd_verified"
            ? "success"
            : lc.verdict === "upsampled_hires" || lc.verdict === "suspect_lossy"
              ? "error"
              : "default";
        const extra: string[] = [lc.label];
        if (typeof lc.dr === "number") extra.push(`DR ${lc.dr}`);
        else if (typeof row.dr === "number") extra.push(`DR ${row.dr}`);
        children.push(
          h(
            "div",
            { style: "margin-top:3px; display:flex; align-items:center; gap:4px; flex-wrap:wrap;" },
            [
              h(NTag, { size: "tiny", type: tagType, bordered: false }, { default: () => extra.join(" · ") }),
              typeof lc.lufs === "number"
                ? h("span", { style: "font-size:11px; opacity:0.6;" }, `${lc.lufs} LUFS`)
                : null,
            ]
          )
        );
      }
      return h("div", children);
    },
  },
  {
    title: "歌词",
    key: "hasLyrics",
    width: 72,
    render: (row) =>
      h(
        NTag,
        { size: "tiny", type: row.hasLyrics ? "success" : "default", bordered: false },
        { default: () => (row.hasLyrics ? "有" : "缺") }
      ),
  },
  {
    title: "所属音源",
    key: "sourceName",
    width: 150,
    ellipsis: { tooltip: true },
    render: (row) => `${row.libraryType === "classical" ? "🎻 " : ""}${row.sourceName}`,
  },
  {
    title: "操作",
    key: "actions",
    width: 196,
    fixed: "right",
    render: (row) =>
      h(NSpace, { size: 5 }, () => [
        h(
          NButton,
          {
            size: "tiny",
            secondary: true,
            type: "success",
            loading: verifyingId.value === row.id,
            onClick: () => verifySingleLossless(row),
          },
          { default: () => "验真" }
        ),
        h(NButton, { size: "tiny", secondary: true, onClick: () => openEdit(row) }, { default: () => "编辑" }),
        h(NButton, { size: "tiny", secondary: true, type: "info", onClick: () => openLyrics(row) }, { default: () => "歌词" }),
      ]),
  },
];

async function verifySingleLossless(row: AdminTrack) {
  verifyingId.value = row.id;
  try {
    const res = await callAdmin<{ results: Array<{ id: number; ok: boolean; error?: string; losslessCheck?: AdminTrack["losslessCheck"]; lufs?: number; dr?: number; rgTrackGain?: number }> }>(
      "library-verify-lossless",
      { ids: [row.id] }
    );
    const item = res.results?.[0];
    if (!item || !item.ok) {
      message.error(`验真失败：${item?.error || "无法分析频谱"}`);
      return;
    }
    row.losslessCheck = item.losslessCheck || null;
    row.lufs = item.lufs ?? null;
    row.dr = item.dr ?? null;
    row.rgTrackGain = item.rgTrackGain ?? null;
    const lc = item.losslessCheck;
    const details = [
      lc?.label || "已校验",
      lc?.cutoffKhz ? `有效带宽 ~${lc.cutoffKhz} kHz` : "",
      typeof lc?.dr === "number" ? `DR ${lc.dr}` : "",
      typeof lc?.lufs === "number" ? `${lc.lufs} LUFS` : "",
      typeof item.rgTrackGain === "number" ? `RG ${item.rgTrackGain > 0 ? "+" : ""}${item.rgTrackGain} dB` : "",
    ]
      .filter(Boolean)
      .join(" · ");
    message.success(`「${row.title}」${details}`);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "无损验真失败");
  } finally {
    verifyingId.value = 0;
  }
}

async function verifySelectedLossless() {
  const ids = checkedKeys.value.map(Number).filter(Boolean).slice(0, 10);
  if (!ids.length) return;
  verifyingBatch.value = true;
  try {
    const res = await callAdmin<{ verified: number; results: Array<{ id: number; ok: boolean; losslessCheck?: AdminTrack["losslessCheck"]; lufs?: number; dr?: number; rgTrackGain?: number }> }>(
      "library-verify-lossless",
      { ids }
    );
    const byId = new Map((res.results || []).map((r) => [r.id, r]));
    for (const tr of tracks.value) {
      const hit = byId.get(tr.id);
      if (hit && hit.ok) {
        tr.losslessCheck = hit.losslessCheck || null;
        tr.lufs = hit.lufs ?? null;
        tr.dr = hit.dr ?? null;
        tr.rgTrackGain = hit.rgTrackGain ?? null;
      }
    }
    message.success(`已完成 ${res.verified} / ${ids.length} 首曲目的频谱无损验真与响度分析`);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "批量验真失败");
  } finally {
    verifyingBatch.value = false;
  }
}

async function fetchStats() {
  try {
    stats.value = await callAdmin<LibraryStats>("library-stats");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "加载曲库统计失败");
  }
}

async function fetchTracks(targetPage = page.value) {
  page.value = targetPage;
  loading.value = true;
  try {
    const res = await callAdmin<{ tracks: AdminTrack[]; total: number }>("library-tracks", {
      query: filters.query,
      sourceId: filters.sourceId || "",
      libraryType: filters.libraryType || "",
      genre: filters.genre || "",
      country: filters.country || "",
      format: filters.format,
      missingLyrics: filters.missingLyrics,
      offset: (page.value - 1) * pageSize.value,
      limit: pageSize.value,
    });
    tracks.value = res.tracks || [];
    total.value = res.total || 0;
  } catch (err) {
    message.error(err instanceof Error ? err.message : "查询曲目失败");
  } finally {
    loading.value = false;
  }
}

async function reloadAll() {
  await Promise.all([fetchStats(), fetchTracks(page.value)]);
}

function filterMissingOnly() {
  filters.missingLyrics = true;
  fetchTracks(1);
}

function toggleFormatFilter(fmt: string) {
  filters.format = filters.format === fmt ? "" : fmt;
  fetchTracks(1);
}

function openEdit(row: AdminTrack) {
  Object.assign(editForm, {
    id: row.id,
    title: row.title,
    artist: row.artist,
    album: row.album,
    albumArtist: row.albumArtist,
    genre: row.genre,
    country: row.country || "",
    inferredRegion: row.region || "",
    year: row.year,
    composer: row.composer,
    work: row.work,
    part: row.part,
    conductor: row.conductor,
    ensemble: row.ensemble,
    relPath: row.relPath,
  });
  editDrawerOpen.value = true;
}

async function saveTrackEdit() {
  savingEdit.value = true;
  try {
    await callAdmin("library-edit-track", { ...editForm });
    message.success("元数据已更新并同步曲库镜像");
    editDrawerOpen.value = false;
    await reloadAll();
  } catch (err) {
    message.error(err instanceof Error ? err.message : "保存失败");
  } finally {
    savingEdit.value = false;
  }
}

async function applyBatchGenre() {
  const g = batchGenre.value.trim();
  if (!g || !checkedKeys.value.length) {
    message.warning("请输入流派名称");
    return;
  }
  try {
    await callAdmin("library-batch-meta", { ids: checkedKeys.value, genre: g });
    message.success(`已为 ${checkedKeys.value.length} 首曲目设置流派「${g}」`);
    checkedKeys.value = [];
    batchGenre.value = "";
    await reloadAll();
  } catch (err) {
    message.error(err instanceof Error ? err.message : "批量更新失败");
  }
}

async function applyBatchCountry() {
  const c = batchCountry.value.trim();
  if (!c || !checkedKeys.value.length) {
    message.warning("请输入国家/地区名称");
    return;
  }
  try {
    await callAdmin("library-batch-meta", { ids: checkedKeys.value, country: c });
    message.success(`已为 ${checkedKeys.value.length} 首曲目设置国家/地区「${c}」`);
    checkedKeys.value = [];
    batchCountry.value = "";
    await reloadAll();
  } catch (err) {
    message.error(err instanceof Error ? err.message : "批量更新失败");
  }
}

function confirmBatchDelete() {
  if (!checkedKeys.value.length) return;
  dialog.warning({
    title: "移出曲库索引",
    content: `确定将选中的 ${checkedKeys.value.length} 首曲目从索引库移除吗？（不会删除网盘或磁盘上的原始音频文件）`,
    positiveText: "确认移除",
    negativeText: "取消",
    onPositiveClick: async () => {
      try {
        const res = await callAdmin<{ removed: number }>("library-delete-tracks", { ids: checkedKeys.value });
        message.success(`已从索引库移除 ${res.removed} 首曲目`);
        checkedKeys.value = [];
        await reloadAll();
        store.refreshOverview();
      } catch (err) {
        message.error(err instanceof Error ? err.message : "移除失败");
      }
    },
  });
}

async function openLyrics(row: AdminTrack) {
  lyricsTrack.value = row;
  lyricsCandidates.value = [];
  lyricsDraft.value = "";
  lyricsModalOpen.value = true;
  lyricsLoading.value = true;
  try {
    const [existing, candRes] = await Promise.all([
      callControl<{ lyrics?: string }>("library", { action: "lyrics", id: row.id }).catch(() => ({ lyrics: "" })),
      callControl<{ candidates?: LyricsCandidate[] }>("library", { action: "lyrics-candidates", id: row.id }),
    ]);
    lyricsDraft.value = existing?.lyrics || "";
    lyricsCandidates.value = candRes?.candidates || [];
  } catch (err) {
    message.error(err instanceof Error ? err.message : "检索歌词失败");
  } finally {
    lyricsLoading.value = false;
  }
}

async function previewCandidate(cid: string) {
  try {
    const res = await callControl<{ lyrics?: string }>("library", { action: "lyrics-preview", track: cid });
    lyricsDraft.value = res.lyrics || "";
  } catch (err) {
    message.error(err instanceof Error ? err.message : "预览失败");
  }
}

async function saveLyricsCandidate(cid: string) {
  if (!lyricsTrack.value) return;
  savingLyrics.value = true;
  try {
    await callControl("library", { action: "lyrics-save", id: lyricsTrack.value.id, track: cid });
    message.success("歌词已保存");
    lyricsModalOpen.value = false;
    await reloadAll();
  } catch (err) {
    message.error(err instanceof Error ? err.message : "保存歌词失败");
  } finally {
    savingLyrics.value = false;
  }
}

async function saveManualLyrics() {
  if (!lyricsTrack.value || !lyricsDraft.value.trim()) return;
  savingLyrics.value = true;
  try {
    await callControl("library", { action: "lyrics-save", id: lyricsTrack.value.id, lyrics: lyricsDraft.value });
    message.success("歌词已保存");
    lyricsModalOpen.value = false;
    await reloadAll();
  } catch (err) {
    message.error(err instanceof Error ? err.message : "保存歌词失败");
  } finally {
    savingLyrics.value = false;
  }
}

onMounted(() => {
  reloadAll();
});

onUnmounted(() => {
  if (enrichTimer !== null) {
    clearInterval(enrichTimer);
    enrichTimer = null;
  }
});
</script>

<style scoped>
.kpi-sub {
  margin-top: 4px;
  font-size: 12px;
  opacity: 0.65;
}
.batch-bar {
  margin-top: 12px;
  padding: 10px 12px;
  border-radius: 8px;
  background: rgba(229, 184, 105, 0.1);
  border: 1px solid rgba(229, 184, 105, 0.28);
}
.health-scroll {
  max-height: 360px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.dedupe-card {
  padding: 10px 12px;
  border-radius: 8px;
  background: rgba(128, 128, 128, 0.05);
  border: 1px solid rgba(128, 128, 128, 0.14);
}
.dedupe-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 6px;
  font-size: 13px;
}
.dedupe-copy {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 4px 0;
  font-size: 12px;
  border-top: 1px dashed rgba(128, 128, 128, 0.14);
}
.dedupe-src {
  font-weight: 600;
  min-width: 110px;
}
.dedupe-path {
  flex: 1;
  min-width: 120px;
  opacity: 0.65;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.missing-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 10px;
  border-radius: 8px;
  background: rgba(128, 128, 128, 0.05);
  border: 1px solid rgba(128, 128, 128, 0.12);
}
.enrich-box {
  padding: 10px 12px;
  border-radius: 8px;
  background: rgba(128, 128, 128, 0.05);
  border: 1px solid rgba(128, 128, 128, 0.12);
}
</style>
