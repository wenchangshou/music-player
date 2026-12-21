<template>
  <div>
    <div class="page-header">
      <div>
        <h2>总览仪表盘</h2>
        <p v-if="ov">
          主机 {{ ov.server.hostName }} · 版本 v{{ ov.server.version }}<span v-if="ov.server.gitSha && ov.server.gitSha !== 'unknown'"> ({{ ov.server.gitSha }})</span> · 运行 {{ fmtDuration(ov.server.uptimeSec) }} · 数据目录
          <span class="mono">{{ ov.server.dataDir }}</span>
        </p>
        <p v-else>加载运行状态中…</p>
      </div>
      <n-space>
        <n-button type="primary" :loading="scanning" @click="handleScanAll">
          <template #icon><n-icon><RefreshOutline /></n-icon></template>
          扫描全部音源
        </n-button>
        <n-button secondary @click="handleClearCache">清理音频缓存</n-button>
        <n-button quaternary :loading="store.loadingOverview" @click="store.refreshOverview()">刷新</n-button>
      </n-space>
    </div>

    <n-alert
      v-if="unhealthySources.length"
      type="warning"
      :bordered="false"
      title="检测到存储源访问异常或限流"
      style="margin-bottom: 16px"
    >
      <div style="display: flex; flex-direction: column; gap: 4px; font-size: 12.5px">
        <div v-for="s in unhealthySources" :key="s.id">
          <strong>{{ s.name }}</strong>
          · {{ s.health?.status === "rate_limited" ? "已触发防封熔断限流" : "连续流读取异常" }}
          <span v-if="s.health?.cooldownRemaining">（冷却剩余 {{ s.health.cooldownRemaining }}s）</span>
          <span v-if="s.health?.lastError || s.lastError" style="opacity: 0.78"> — {{ s.health?.lastError || s.lastError }}</span>
        </div>
        <div style="margin-top: 4px">
          <n-button text type="primary" size="tiny" @click="router.push({ name: 'sources' })">前往存储源管理查看 →</n-button>
          <n-button text type="primary" size="tiny" style="margin-left: 12px" @click="router.push({ name: 'system' })">配置异常告警 Webhook →</n-button>
        </div>
      </div>
    </n-alert>

    <div class="kpi-grid">
      <n-card size="small">
        <n-statistic label="曲库总曲目" :value="ov?.library.tracks ?? 0" />
        <div class="kpi-sub">{{ (ov?.library.albums ?? 0).toLocaleString() }} 张专辑</div>
      </n-card>
      <n-card size="small">
        <n-statistic label="古典音乐馆作品" :value="ov?.library.classical.works ?? 0" />
        <div class="kpi-sub">
          {{ ov?.library.classical.composers ?? 0 }} 位作曲家 · {{ ov?.library.classical.albums ?? 0 }} 张唱片
        </div>
      </n-card>
      <n-card size="small">
        <n-statistic label="已挂载音源" :value="ov?.sources.length ?? 0" />
        <div class="kpi-sub">标准馆 {{ stdSources }} · 古典馆 {{ clsSources }}</div>
      </n-card>
      <n-card size="small" style="cursor: pointer" @click="router.push({ name: 'downloads' })">
        <n-statistic label="进行中下载" :value="ov?.downloads.counts.active ?? 0" />
        <div class="kpi-sub">
          <template v-if="(ov?.downloads.transferring ?? 0) > 0">
            处理中 {{ ov?.downloads.transferring }} 首{{ downloadRates ? ` · ${downloadRates}` : "" }}
          </template>
          <template v-else>
            已完成 {{ ov?.downloads.counts.complete ?? 0 }} · 失败 {{ ov?.downloads.counts.failed ?? 0 }}
          </template>
        </div>
      </n-card>
      <n-card size="small">
        <n-statistic label="账号 / 活跃播放端" :value="`${ov?.users.length ?? 0} / ${ov?.activePlayers.length ?? 0}`" />
        <div class="kpi-sub">{{ playingNow }} 端播放中 · {{ ov?.sessions.length ?? 0 }} 个活跃会话</div>
      </n-card>
      <n-card size="small">
        <n-statistic label="存储与缓存占用" :value="fmtBytes(ov?.storage?.totalBytes ?? ov?.cache?.bytes ?? 0)" />
        <div class="kpi-sub">音频缓存 {{ fmtBytes(ov?.cache?.bytes ?? 0) }}（{{ ov?.cache?.files ?? 0 }} 文件）</div>
      </n-card>
    </div>

    <div class="two-col-grid">
      <n-card title="服务接入状态" size="small">
        <template #header-extra>
          <n-button text type="primary" size="small" @click="router.push({ name: 'streaming' })">去配置 →</n-button>
        </template>
        <n-list hoverable :show-divider="true">
          <n-list-item v-for="item in serviceItems" :key="item.name">
            <div style="display: flex; align-items: center; justify-content: space-between; gap: 10px">
              <strong style="font-size: 13.5px">{{ item.name }}</strong>
              <n-tag :type="item.ok ? 'success' : 'default'" size="small" round :bordered="false">
                {{ item.text }}
              </n-tag>
            </div>
          </n-list-item>
        </n-list>
      </n-card>

      <n-card title="活跃播放端实时监控" size="small">
        <template #header-extra>
          <n-tag size="small" round :bordered="false">{{ ov?.activePlayers.length ?? 0 }} 端</n-tag>
        </template>
        <n-data-table
          :columns="playerColumns"
          :data="ov?.activePlayers ?? []"
          :bordered="false"
          size="small"
          :pagination="false"
          :max-height="320"
        />
      </n-card>
    </div>

    <n-card title="🎧 听音统计仪表盘" size="small" style="margin-top: 16px">
      <template #header-extra>
        <n-space size="small" align="center">
          <n-button
            v-for="opt in statsRangeOptions"
            :key="opt.days"
            size="tiny"
            :type="statsDays === opt.days ? 'primary' : 'default'"
            :secondary="statsDays !== opt.days"
            @click="loadListeningStats(opt.days)"
          >
            {{ opt.label }}
          </n-button>
        </n-space>
      </template>
      <div v-if="listeningStats" class="stats-wrap">
        <div class="storage-grid" style="margin-bottom: 14px">
          <div class="storage-item">
            <div class="storage-label">累计听音时长</div>
            <strong>{{ fmtListeningHours(listeningStats.totalSeconds) }}</strong>
            <small>共播放 {{ listeningStats.totalPlays }} 次 · {{ listeningStats.uniqueTracks }} 首不同曲目</small>
          </div>
          <div class="storage-item">
            <div class="storage-label">Hi-Res 高解析占比</div>
            <strong>{{ listeningStats.hiresRatio }}%</strong>
            <small>Hi-Res / DSD {{ listeningStats.hiresPlays }} 次 · 无损总占比 {{ listeningStats.losslessRatio }}%</small>
          </div>
          <div class="storage-item">
            <div class="storage-label">聆听艺人广度</div>
            <strong>{{ listeningStats.uniqueArtists }} 位</strong>
            <small>涵盖跨端 Web / Android / M7 播放记录</small>
          </div>
        </div>

        <div v-if="listeningStats.formatBreakdown.length" style="margin-bottom: 14px">
          <div class="storage-label" style="margin-bottom: 6px">音质规格分布</div>
          <div class="fmt-bars">
            <div v-for="fb in listeningStats.formatBreakdown" :key="fb.label" class="fmt-bar-row">
              <span class="fmt-bar-label">{{ fb.label }}</span>
              <n-progress
                type="line"
                :percentage="fb.pct"
                :show-indicator="false"
                :height="8"
                style="flex: 1"
                :status="fb.label.includes('Hi-Res') || fb.label === 'DSD' ? 'success' : 'info'"
              />
              <span class="fmt-bar-val mono">{{ fb.count }} 次 ({{ fb.pct }}%)</span>
            </div>
          </div>
        </div>

        <div class="stats-cols">
          <div class="stats-col">
            <div class="stats-col-title">常听艺人 Top</div>
            <div v-if="!listeningStats.topArtists.length" class="stats-empty">暂无播放记录</div>
            <div v-for="(a, idx) in listeningStats.topArtists.slice(0, 6)" :key="a.name" class="stats-row">
              <span class="stats-rank">{{ idx + 1 }}</span>
              <span class="stats-name">{{ a.name }}</span>
              <span class="stats-meta mono">{{ a.plays }}次 · {{ fmtListeningHours(a.seconds) }}</span>
            </div>
          </div>
          <div class="stats-col">
            <div class="stats-col-title">古典作曲家 Top</div>
            <div v-if="!listeningStats.topComposers.length" class="stats-empty">暂无古典作曲家记录</div>
            <div v-for="(c, idx) in listeningStats.topComposers.slice(0, 6)" :key="c.name" class="stats-row">
              <span class="stats-rank">{{ idx + 1 }}</span>
              <span class="stats-name">{{ c.name }}</span>
              <span class="stats-meta mono">{{ c.plays }}次 · {{ fmtListeningHours(c.seconds) }}</span>
            </div>
          </div>
          <div class="stats-col">
            <div class="stats-col-title">常听专辑 Top</div>
            <div v-if="!listeningStats.topAlbums.length" class="stats-empty">暂无专辑记录</div>
            <div v-for="(al, idx) in listeningStats.topAlbums.slice(0, 6)" :key="al.album + al.artist" class="stats-row">
              <span class="stats-rank">{{ idx + 1 }}</span>
              <span class="stats-name">{{ al.album }}</span>
              <span class="stats-meta mono">{{ al.plays }}次</span>
            </div>
          </div>
        </div>
      </div>
      <div v-else style="font-size: 13px; opacity: 0.65">正在加载听音统计…</div>
    </n-card>

    <n-card v-if="ov?.storage" title="本地存储占用明细" size="small" style="margin-top: 16px">
      <template #header-extra>
        <n-button text type="primary" size="small" @click="router.push({ name: 'system' })">缓存与日志管理 →</n-button>
      </template>
      <div class="storage-grid">
        <div class="storage-item">
          <div class="storage-label">音频磁盘缓存 (audio_cache)</div>
          <strong>{{ fmtBytes(ov.storage.audioCache.bytes) }}</strong>
          <small>{{ ov.storage.audioCache.files }} 文件 / 上限 {{ fmtBytes(ov.storage.audioCache.maxBytes) }}</small>
        </div>
        <div class="storage-item">
          <div class="storage-label">外链封面缓存 (ext_art_cache)</div>
          <strong>{{ fmtBytes(ov.storage.extArtCache.bytes) }}</strong>
          <small>{{ ov.storage.extArtCache.files }} 张图片</small>
        </div>
        <div class="storage-item">
          <div class="storage-label">曲库镜像封面 (mirror_artwork)</div>
          <strong>{{ fmtBytes(ov.storage.mirrorArt.bytes) }}</strong>
          <small>{{ ov.storage.mirrorArt.files }} 张封面</small>
        </div>
        <div class="storage-item">
          <div class="storage-label">下载暂存目录 (dl_staging)</div>
          <strong>{{ fmtBytes(ov.storage.dlStaging.bytes) }}</strong>
          <small>{{ ov.storage.dlStaging.files }} 个临时文件</small>
        </div>
        <div class="storage-item">
          <div class="storage-label">SQLite 数据库</div>
          <strong>{{ fmtBytes(ov.storage.databases.bytes) }}</strong>
          <small>{{ ov.storage.databases.files }} 个库文件</small>
        </div>
      </div>
    </n-card>
  </div>
</template>

<script setup lang="ts">
import { computed, h, onMounted, ref } from "vue";
import { useRouter } from "vue-router";
import {
  NAlert,
  NButton,
  NCard,
  NDataTable,
  NIcon,
  NList,
  NListItem,
  NProgress,
  NSpace,
  NStatistic,
  NTag,
  useDialog,
  useMessage,
  type DataTableColumns,
} from "naive-ui";
import { RefreshOutline } from "@vicons/ionicons5";
import { callAdmin, callControl } from "../api/client";
import { useAdminStore } from "../stores/admin";
import type { ActivePlayerItem, ScanStatus } from "../types/api";
import { fmtBytes, fmtDuration, fmtTimeAgo, qualityLabel } from "../utils/format";
import { rateSummary } from "../utils/downloadProgress";

const store = useAdminStore();
const router = useRouter();
const message = useMessage();
const dialog = useDialog();

const scanning = ref(false);
const ov = computed(() => store.overview);
const downloadRates = computed(() => rateSummary(ov.value?.downloads.jobs ?? [], ov.value?.downloads));

interface ListeningStatsResp {
  rangeDays: number;
  totalPlays: number;
  totalSeconds: number;
  uniqueTracks: number;
  uniqueArtists: number;
  hiresPlays: number;
  hiresRatio: number;
  losslessRatio: number;
  formatBreakdown: Array<{ label: string; count: number; pct: number }>;
  topArtists: Array<{ name: string; plays: number; seconds: number }>;
  topComposers: Array<{ name: string; plays: number; seconds: number }>;
  topAlbums: Array<{ album: string; artist: string; plays: number; seconds: number }>;
}

const statsRangeOptions = [
  { label: "近 7 天", days: 7 },
  { label: "近 30 天", days: 30 },
  { label: "今年", days: 365 },
  { label: "全部", days: 0 },
];
const statsDays = ref(30);
const listeningStats = ref<ListeningStatsResp | null>(null);

function fmtListeningHours(sec: number): string {
  const s = Math.max(0, Math.floor(sec || 0));
  if (s < 60) return `${s} 秒`;
  const m = Math.floor(s / 60);
  if (m < 60) return `${m} 分钟`;
  const h = (s / 3600).toFixed(1);
  return `${h} 小时`;
}

async function loadListeningStats(days: number = statsDays.value) {
  statsDays.value = days;
  try {
    listeningStats.value = await callAdmin<ListeningStatsResp>("listening-stats", { days });
  } catch (_) {}
}

const stdSources = computed(() => (ov.value?.sources ?? []).filter((s) => s.libraryType !== "classical").length);
const clsSources = computed(() => (ov.value?.sources ?? []).filter((s) => s.libraryType === "classical").length);
const unhealthySources = computed(() =>
  (ov.value?.sources ?? []).filter(
    (s) => s.enabled && (s.health?.status === "rate_limited" || s.health?.status === "error")
  )
);
const playingNow = computed(() => (ov.value?.activePlayers ?? []).filter((p) => p.playing).length);

const serviceItems = computed(() => {
  const stm = ov.value?.streaming;
  const tidalOk = Boolean(stm?.tidal?.loggedIn);
  const qbTotal = stm?.qobuz?.totalCount ?? stm?.qobuz?.accounts?.length ?? 0;
  const qbActive = stm?.qobuz?.activeCount ?? 0;
  const qbOk = Boolean(stm?.qobuz?.loggedIn || qbActive > 0);
  const neOk = Boolean(stm?.netease?.loggedIn);
  return [
    {
      name: "TIDAL Max Hi-Res",
      ok: tidalOk,
      text: tidalOk
        ? `已登录 · ${stm?.tidal?.username || stm?.tidal?.userId || ""} (${stm?.tidal?.country || "Global"})`
        : "未登录",
    },
    {
      name: "Qobuz Studio 多号池",
      ok: qbOk,
      text: qbTotal ? `${qbActive} / ${qbTotal} 账号可用` : "未配置",
    },
    {
      name: "网易云音乐 VIP",
      ok: neOk,
      text: neOk ? stm?.netease?.nickname || "已登录" : "未绑定 VIP",
    },
    {
      name: "海外网络代理 (TIDAL/Qobuz)",
      ok: Boolean(stm?.proxy?.enabled),
      text: stm?.proxy?.enabled ? stm.proxy.url || "已启用" : "直连",
    },
    {
      name: "AI 音乐助理大模型",
      ok: Boolean(ov.value?.aiConfig?.configured),
      text: ov.value?.aiConfig?.configured ? `${ov.value.aiConfig.provider} · ${ov.value.aiConfig.model}` : "未配置",
    },
    {
      name: "多端云控中枢",
      ok: Boolean(ov.value?.centralRelay?.connected),
      text: ov.value?.centralRelay?.connected
        ? `在线 (${ov.value.centralRelay.username})`
        : ov.value?.centralRelay?.enabled
          ? ov.value.centralRelay.statusText || "连接中"
          : "未接入",
    },
  ];
});

const playerColumns: DataTableColumns<ActivePlayerItem> = [
  { title: "用户", key: "username", width: 90 },
  {
    title: "状态",
    key: "playing",
    width: 150,
    render: (row) =>
      h(
        NTag,
        { size: "small", type: row.playing ? "success" : "default", bordered: false, round: true },
        { default: () => (row.playing ? `▶ ${qualityLabel(row.quality)}` : "⏸ 已暂停") }
      ),
  },
  {
    title: "当前曲目",
    key: "nowPlaying",
    ellipsis: { tooltip: true },
    render: (row) =>
      row.nowPlaying
        ? `${row.nowPlaying.title}${row.nowPlaying.artist ? " — " + row.nowPlaying.artist : ""}`
        : `队列 ${row.queueTotal} 首`,
  },
  {
    title: "活跃",
    key: "lastActive",
    width: 82,
    render: (row) => fmtTimeAgo(row.lastActive),
  },
];

async function handleScanAll() {
  scanning.value = true;
  try {
    const res = await callControl<{ scan?: ScanStatus } & ScanStatus>("sources", { action: "scan" });
    store.watchScan(res.scan || res);
    message.success("已触发全部音源后台扫描");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "启动扫描失败");
  } finally {
    scanning.value = false;
  }
}

function handleClearCache() {
  dialog.warning({
    title: "清理音频磁盘缓存",
    content: "确定清理 audio_cache 音频磁盘缓存吗？正在播放的曲目不会中断。",
    positiveText: "确认清理",
    negativeText: "取消",
    onPositiveClick: async () => {
      try {
        const res = await callAdmin<{ removed: number; freedBytes: number }>("cache-clear", { target: "audio" });
        message.success(`已清理 ${res.removed} 个缓存文件，释放 ${fmtBytes(res.freedBytes)}`);
        await store.refreshOverview();
      } catch (err) {
        message.error(err instanceof Error ? err.message : "清理失败");
      }
    },
  });
}

onMounted(() => {
  store.refreshOverview();
  loadListeningStats(30);
});
</script>

<style scoped>
.kpi-sub {
  margin-top: 4px;
  font-size: 12px;
  opacity: 0.65;
}
.storage-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
  gap: 12px;
}
.storage-item {
  padding: 12px;
  border-radius: 10px;
  background: rgba(128, 128, 128, 0.06);
  border: 1px solid rgba(128, 128, 128, 0.12);
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.storage-label {
  font-size: 12px;
  opacity: 0.68;
}
.storage-item strong {
  font-size: 18px;
}
.storage-item small {
  font-size: 11.5px;
  opacity: 0.58;
}
.fmt-bars {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.fmt-bar-row {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 12px;
}
.fmt-bar-label {
  min-width: 155px;
  opacity: 0.8;
}
.fmt-bar-val {
  min-width: 96px;
  text-align: right;
  font-size: 11.5px;
  opacity: 0.72;
}
.stats-cols {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 12px;
}
.stats-col {
  padding: 10px 12px;
  border-radius: 10px;
  background: rgba(128, 128, 128, 0.05);
  border: 1px solid rgba(128, 128, 128, 0.12);
}
.stats-col-title {
  font-size: 12.5px;
  font-weight: 600;
  margin-bottom: 8px;
}
.stats-empty {
  font-size: 12px;
  opacity: 0.55;
}
.stats-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 4px 0;
  font-size: 12.5px;
  border-bottom: 1px dashed rgba(128, 128, 128, 0.14);
}
.stats-row:last-child {
  border-bottom: none;
}
.stats-rank {
  width: 18px;
  font-weight: 700;
  opacity: 0.55;
  text-align: center;
}
.stats-name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.stats-meta {
  font-size: 11.5px;
  opacity: 0.65;
  flex: none;
}
</style>
