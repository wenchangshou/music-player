<template>
  <n-card size="small" style="margin-bottom: 14px">
    <template #header>
      <span>🈶 名称中文化（曲名 · 艺人 · 专辑艺人 · 专辑）</span>
    </template>
    <template #header-extra>
      <n-space :size="8">
        <n-button size="small" :loading="previewing" @click="loadPreview(false)">预览统计</n-button>
        <n-button size="small" secondary :loading="previewingAi" :disabled="!preview" @click="confirmSampleTranslate">
          试译样例
        </n-button>
        <n-button v-if="!running" size="small" type="primary" :disabled="!preview" @click="confirmStart">
          {{ canResume ? "继续任务" : "启动全库任务" }}
        </n-button>
        <n-button v-else size="small" type="warning" @click="pauseJob">暂停</n-button>
        <n-button size="small" quaternary @click="toggleOpen">{{ open ? "收起" : "展开" }}</n-button>
      </n-space>
    </template>

    <p class="zh-note">
      只修改线上曲库的展示名称并同步曲库镜像，不改音频文件、文件名和内嵌标签。已是中文的字段跳过；疑似乱码与 AI 拿不准的名称进入待复核清单，不会被覆盖。每次改动都保存原值，可按任务回滚。
    </p>

    <div class="zh-mode-bar">
      <div class="zh-mode-left">
        <span class="zh-mode-label">曲库展示语言</span>
        <n-radio-group
          :value="displayMode"
          size="small"
          :disabled="modeSaving"
          @update:value="onChangeDisplayMode"
        >
          <n-radio-button value="zh">中文</n-radio-button>
          <n-radio-button value="orig">原始</n-radio-button>
          <n-radio-button value="mixed">混合</n-radio-button>
        </n-radio-group>
        <n-tag v-if="translatedTracks > 0" size="small" :bordered="false" type="warning">
          已翻译 {{ translatedTracks }} 首
        </n-tag>
      </div>
      <span class="zh-mode-hint">{{ displayModeHint }}</span>
    </div>

    <div v-if="open">
      <!-- Job status -->
      <div v-if="job" class="zh-block">
        <n-space align="center" :size="10">
          <n-tag :type="statusType" size="small">{{ statusLabel }}</n-tag>
          <span class="zh-dim">任务 {{ job.id }} · {{ phaseLabel }}</span>
          <span v-if="job.error" class="zh-warn">{{ job.error }}</span>
        </n-space>
        <n-progress
          type="line"
          :percentage="progressPct"
          :processing="running"
          indicator-placement="inside"
          style="margin: 8px 0"
        />
        <n-space :size="18" class="zh-stats">
          <span>共 {{ s("total") }} 首</span>
          <span>已处理 {{ s("processed") }}</span>
          <span class="ok">成功 {{ s("succeeded") }}</span>
          <span>跳过 {{ s("skipped") }}</span>
          <span class="warn">待复核 {{ s("review") }}</span>
          <span class="bad">失败 {{ s("failed") }}</span>
          <span>改动字段 {{ s("fieldsChanged") }}</span>
          <span class="zh-dim">
            AI 请求 {{ s("aiRequests") }}（失败 {{ s("aiErrors") }}）· 译名 {{ s("namesTranslated") }} / 保留原文 {{ s("namesKept") }} /
            待复核 {{ s("namesReview") }} / 失败 {{ s("namesFailed") }}
            <template v-if="job.phase === 'translate'"> · 待翻译 {{ s("namesPending") }}</template>
          </span>
        </n-space>
        <div v-if="job.stats?.lastError" class="zh-warn">最近错误：{{ job.stats.lastError }}</div>
        <n-space v-if="!running && job.status === 'paused'" :size="8" style="margin-top: 6px">
          <n-button size="tiny" @click="cancelJob">终止此任务</n-button>
        </n-space>
      </div>

      <!-- Preview -->
      <div v-if="preview" class="zh-block">
        <n-space :size="18" class="zh-stats">
          <span>线上曲目 <b>{{ preview.totalTracks }}</b></span>
          <span>需处理曲目 <b>{{ preview.tracksNeedingWork }}</b></span>
          <span>含疑似乱码 {{ preview.tracksWithGarbled }}</span>
          <span>
            待翻译名称 <b>{{ preview.pendingNamesTotal }}</b>（艺人 {{ preview.pendingNames.artist }} · 专辑
            {{ preview.pendingNames.album }} · 曲名 {{ preview.pendingNames.title }}）
          </span>
          <span class="zh-dim">已有译名词典 {{ preview.dictionarySize }} 条</span>
        </n-space>
        <n-data-table size="small" :columns="fieldColumns" :data="fieldRows" :bordered="false" style="margin: 8px 0" />
        <n-alert type="info" :show-icon="false" style="margin-bottom: 8px">
          <div>
            <b>使用的服务：</b>{{ preview.service.configured ? "" : "（未配置）" }}{{ preview.service.host || "管理后台 AI 配置" }} ·
            模型 {{ preview.service.model || "—" }}（管理后台现有 AI 配置，不新增服务或密钥）
          </div>
          <div><b>出站数据：</b>{{ preview.outbound }}</div>
          <div>
            <b>预计：</b>{{ preview.estimate.requests }} 次请求（每次 {{ preview.estimate.namesPerRequest }} 个名称），输入约
            {{ fmtNum(preview.estimate.inputTokens) }} tokens、输出约 {{ fmtNum(preview.estimate.outputTokens) }} tokens，约
            {{ preview.estimate.minutes }} 分钟；{{ preview.estimate.rate }}
          </div>
          <div>
            <b>预计费用：</b>
            <template v-if="preview.estimate.cost.amount != null">¥{{ preview.estimate.cost.amount }}（{{ preview.estimate.cost.basis }}）</template>
            <template v-else>{{ preview.estimate.cost.basis }}</template>
          </div>
        </n-alert>

        <div v-for="(list, cat) in preview.samples" :key="cat" class="zh-sample">
          <div class="zh-cat">{{ catLabel(String(cat)) }}</div>
          <div v-for="row in list" :key="row.id" class="zh-row">
            <span v-for="f in fieldsOrder" :key="f" class="zh-cell">
              <i>{{ fieldLabel(f) }}</i>
              <span :class="'cls-' + row.fields[f].class">{{ row.fields[f].value || "—" }}</span>
              <template v-if="proposalOf(f, row.fields[f].value)">
                → <b :class="'st-' + proposalOf(f, row.fields[f].value)!.status">{{ proposalOf(f, row.fields[f].value)!.value || "（无）" }}</b>
                <small v-if="proposalOf(f, row.fields[f].value)!.reason">（{{ proposalOf(f, row.fields[f].value)!.reason }}）</small>
              </template>
              <template v-else-if="row.fields[f].decided">
                → <b :class="'st-' + row.fields[f].decided.status">{{ row.fields[f].decided.value }}</b>
              </template>
            </span>
          </div>
        </div>
      </div>

      <!-- Review / failed list -->
      <n-tabs type="line" size="small" v-model:value="issueTab" @update:value="loadIssues">
        <n-tab-pane name="review" tab="待复核" />
        <n-tab-pane name="failed" tab="失败" />
      </n-tabs>
      <n-space align="center" :size="8" style="margin: 6px 0">
        <n-button size="tiny" :loading="issuesLoading" @click="loadIssues">刷新清单</n-button>
        <span class="zh-dim">共 {{ issues.total }} 条；在此确认的译名会在下次执行任务时写入曲库。</span>
      </n-space>
      <n-data-table
        size="small"
        :columns="issueColumns"
        :data="issueRows"
        :max-height="360"
        :row-key="(r: Issue) => r.kind + ':' + r.original + ':' + (r.field || '')"
      />

      <!-- Jobs -->
      <n-divider style="margin: 12px 0 6px" />
      <n-space align="center" :size="8">
        <span class="zh-cat">历史任务</span>
        <n-button size="tiny" @click="loadJobs">刷新</n-button>
      </n-space>
      <n-data-table size="small" :columns="jobColumns" :data="jobs" :bordered="false" style="margin-top: 6px" />
    </div>
  </n-card>
</template>

<script setup lang="ts">
import { computed, h, onMounted, onUnmounted, ref } from "vue";
import {
  NAlert,
  NButton,
  NCard,
  NDataTable,
  NDivider,
  NInput,
  NProgress,
  NRadioButton,
  NRadioGroup,
  NSpace,
  NTabPane,
  NTabs,
  NTag,
  useDialog,
  useMessage,
  type DataTableColumns,
} from "naive-ui";
import { callAdmin } from "../api/client";

type Stats = Record<string, number | string | undefined>;
interface Job {
  id: string;
  status: string;
  phase: string;
  actor: string;
  createdAt: number;
  finishedAt: number;
  error: string;
  stats: Stats;
}
interface FieldInfo {
  value: string;
  class: string;
  decided: { value: string; status: string; reason: string } | null;
}
interface Sample {
  id: number;
  genre: string;
  classical: boolean;
  fields: Record<string, FieldInfo>;
}
interface Proposal {
  kind: string;
  original: string;
  value: string;
  status: string;
  reason: string;
}
interface Preview {
  totalTracks: number;
  tracksNeedingWork: number;
  tracksWithGarbled: number;
  fields: Record<string, Record<string, number>>;
  pendingNames: Record<string, number>;
  pendingNamesTotal: number;
  dictionarySize: number;
  service: { configured: boolean; provider: string; host: string; model: string };
  outbound: string;
  estimate: {
    requests: number;
    namesPerRequest: number;
    inputTokens: number;
    outputTokens: number;
    minutes: number;
    rate: string;
    cost: { currency: string; amount: number | null; basis: string };
  };
  samples: Record<string, Sample[]>;
  proposals: Proposal[];
  job: Job | null;
}
interface Issue {
  kind: string;
  field?: string;
  original: string;
  status: string;
  reason: string;
  value: string;
  tracks: number;
  trackIds: number[];
}

const message = useMessage();
const dialog = useDialog();
const open = ref(false);
const preview = ref<Preview | null>(null);
const previewing = ref(false);
const previewingAi = ref(false);
const job = ref<Job | null>(null);
const running = ref(false);
const jobs = ref<Job[]>([]);
const issueTab = ref("review");
const issuesLoading = ref(false);
const issues = ref<{ total: number; items: Issue[]; garbled: Issue[] }>({ total: 0, items: [], garbled: [] });
const drafts = ref<Record<string, string>>({});
const displayMode = ref<"zh" | "orig" | "mixed">("zh");
const translatedTracks = ref(0);
const modeSaving = ref(false);
let timer: number | undefined;

const displayModeHint = computed(() => {
  if (displayMode.value === "orig") return "示例：The Dark Side of the Moon（还原原始外文展示，仍支持中文搜索）";
  if (displayMode.value === "mixed") return "示例：月之暗面 (The Dark Side of the Moon)（中外双语并排，全端即时生效）";
  return "示例：月之暗面（优先中文译名，仍支持原始外文搜索）";
});

async function onChangeDisplayMode(next: string) {
  const mode = (next === "orig" || next === "mixed" ? next : "zh") as "zh" | "orig" | "mixed";
  if (mode === displayMode.value || modeSaving.value) return;
  const prev = displayMode.value;
  displayMode.value = mode;
  modeSaving.value = true;
  try {
    const res = await callAdmin<{ mode: string; translatedTracks?: number }>("zh-names-display-mode", { mode });
    displayMode.value = (res.mode === "orig" || res.mode === "mixed" ? res.mode : "zh") as "zh" | "orig" | "mixed";
    if (typeof res.translatedTracks === "number") translatedTracks.value = res.translatedTracks;
    const labelMap: Record<string, string> = { zh: "中文", orig: "原始", mixed: "混合（中文 + 原文）" };
    message.success(`曲库展示模式已切换为「${labelMap[displayMode.value]}」，全端即时生效`);
  } catch (e) {
    displayMode.value = prev;
    message.error((e as Error).message || "切换展示模式失败");
  } finally {
    modeSaving.value = false;
  }
}

const fieldsOrder = ["title", "artist", "albumArtist", "album"];
const fieldLabel = (f: string) => ({ title: "曲名", artist: "艺人", albumArtist: "专辑艺人", album: "专辑" })[f] || f;
const kindLabel = (k: string) => ({ title: "曲名", artist: "艺人", album: "专辑" })[k] || k;
const catLabel = (c: string) =>
  ({
    chinese: "中文内容（跳过）",
    rock: "摇滚 / 后摇",
    japaneseKorean: "日文 / 韩文",
    classical: "古典作品",
    version: "现场 / 重制 / 豪华等版本",
    mixed: "中外文混排",
    garbled: "疑似乱码（待复核）",
  })[c] || c;
const fmtNum = (n: number) => (n >= 10000 ? (n / 10000).toFixed(1) + " 万" : String(n));
const s = (k: string) => job.value?.stats?.[k] ?? 0;

const canResume = computed(() => job.value?.status === "paused");
const progressPct = computed(() => {
  const total = Number(s("total"));
  return total ? Math.min(100, Math.round((Number(s("processed")) / total) * 100)) : 0;
});
const statusLabel = computed(
  () => ({ running: "运行中", paused: "已暂停", completed: "已完成", cancelled: "已终止" })[job.value?.status || ""] || job.value?.status || ""
);
const statusType = computed(() =>
  job.value?.status === "running" ? "info" : job.value?.status === "completed" ? "success" : job.value?.status === "paused" ? "warning" : "default"
);
const phaseLabel = computed(
  () => ({ snapshot: "建立快照", translate: "翻译名称", apply: "写回曲库", done: "完成" })[job.value?.phase || ""] || job.value?.phase || ""
);

const fieldRows = computed(() =>
  fieldsOrder.map((f) => ({ field: fieldLabel(f), ...(preview.value?.fields?.[f] || {}) }))
);
const fieldColumns: DataTableColumns<Record<string, unknown>> = [
  { title: "字段", key: "field" },
  { title: "外文", key: "foreign" },
  { title: "中外混排", key: "mixed" },
  { title: "疑似乱码", key: "garbled" },
  { title: "已是中文", key: "chinese" },
  { title: "无文字", key: "noLetters" },
  { title: "空", key: "empty" },
];

function proposalOf(field: string, value: string): Proposal | undefined {
  const kind = field === "title" ? "title" : field === "album" ? "album" : "artist";
  return preview.value?.proposals?.find((p) => p.kind === kind && p.original === value);
}

const issueRows = computed(() => (issueTab.value === "review" ? [...issues.value.items, ...issues.value.garbled] : issues.value.items));
const issueKey = (r: Issue) => r.kind + ":" + r.original;
const issueColumns: DataTableColumns<Issue> = [
  { title: "类别", key: "kind", width: 64, render: (r) => (r.field ? fieldLabel(r.field) : kindLabel(r.kind)) },
  { title: "原文", key: "original", ellipsis: { tooltip: true } },
  { title: "原因", key: "reason", ellipsis: { tooltip: true } },
  { title: "AI 建议", key: "value", ellipsis: { tooltip: true } },
  { title: "曲目数", key: "tracks", width: 70 },
  {
    title: "人工确认",
    key: "actions",
    width: 300,
    render: (r) =>
      r.field
        ? h("span", { class: "zh-dim" }, "乱码请在曲目编辑中手工修正")
        : h(NSpace, { size: 4, wrap: false }, () => [
            h(NInput, {
              size: "tiny",
              style: "width: 150px",
              placeholder: r.value || "中文名称",
              value: drafts.value[issueKey(r)] ?? "",
              "onUpdate:value": (v: string) => (drafts.value[issueKey(r)] = v),
            }),
            h(NButton, { size: "tiny", type: "primary", onClick: () => resolve(r, false) }, () => "采用"),
            h(NButton, { size: "tiny", onClick: () => resolve(r, true) }, () => "保留原文"),
          ]),
  },
];

const jobColumns: DataTableColumns<Job> = [
  { title: "任务", key: "id" },
  { title: "状态", key: "status" },
  { title: "开始", key: "createdAt", render: (r) => new Date(r.createdAt * 1000).toLocaleString() },
  { title: "成功", key: "succeeded", render: (r) => String(r.stats?.succeeded ?? 0) },
  { title: "改动字段", key: "fieldsChanged", render: (r) => String(r.stats?.fieldsChanged ?? 0) },
  {
    title: "",
    key: "rollback",
    render: (r) =>
      r.status === "running"
        ? ""
        : h(NButton, { size: "tiny", type: "error", secondary: true, onClick: () => confirmRollback(r) }, () => "回滚"),
  },
];

async function loadPreview(translate: boolean) {
  const flag = translate ? previewingAi : previewing;
  flag.value = true;
  try {
    preview.value = await callAdmin<Preview>("zh-names-preview", { translate });
    if (preview.value.job) job.value = preview.value.job;
    open.value = true;
  } catch (e) {
    message.error((e as Error).message);
  } finally {
    flag.value = false;
  }
}

function confirmSampleTranslate() {
  dialog.info({
    title: "试译样例",
    content: "将把预览样例中的少量名称（最多 60 个，1–2 次请求）发送给已配置的 AI 服务试译，只显示结果，不写入曲库。继续？",
    positiveText: "试译",
    negativeText: "取消",
    onPositiveClick: () => loadPreview(true),
  });
}

function confirmStart() {
  const p = preview.value;
  if (!p) return;
  const cost = p.estimate.cost.amount != null ? `约 ¥${p.estimate.cost.amount}` : "单价未知";
  dialog.warning({
    title: canResume.value ? "继续名称中文化任务" : "启动全库名称中文化任务",
    content:
      `将处理 ${p.tracksNeedingWork} 首曲目、翻译约 ${p.pendingNamesTotal} 个名称：使用 ${p.service.host || "现有 AI 配置"}（${p.service.model}），` +
      `约 ${p.estimate.requests} 次请求、${p.estimate.minutes} 分钟，预计费用 ${cost}。只改展示名称，可回滚。确认开始？`,
    positiveText: "确认开始",
    negativeText: "取消",
    onPositiveClick: async () => {
      try {
        await callAdmin("zh-names-start", { confirm: true });
        message.success("任务已开始");
        running.value = true;
        poll();
      } catch (e) {
        message.error((e as Error).message);
      }
    },
  });
}

async function pauseJob() {
  await callAdmin("zh-names-pause");
  message.info("正在暂停，当前批次完成后停止");
}

async function cancelJob() {
  try {
    await callAdmin("zh-names-cancel", { jobId: job.value?.id });
    await refreshStatus();
    await loadJobs();
  } catch (e) {
    message.error((e as Error).message);
  }
}

function confirmRollback(r: Job) {
  dialog.error({
    title: "回滚任务 " + r.id,
    content: "恢复该任务改动的曲名、艺人名、专辑艺人名和专辑名原值；之后被人工修改过的字段保留不动。确认回滚？",
    positiveText: "回滚",
    negativeText: "取消",
    onPositiveClick: async () => {
      try {
        const res = await callAdmin<{ restored: number; conflicts: number; tracks: number }>("zh-names-rollback", {
          jobId: r.id,
          confirm: true,
        });
        message.success(`已恢复 ${res.restored} 个字段（${res.tracks} 首），${res.conflicts} 个已被修改的字段保留`);
        await loadJobs();
      } catch (e) {
        message.error((e as Error).message);
      }
    },
  });
}

async function resolve(r: Issue, keep: boolean) {
  const value = (drafts.value[issueKey(r)] || r.value || "").trim();
  if (!keep && !value) {
    message.warning("请填写中文名称");
    return;
  }
  try {
    await callAdmin("zh-names-resolve", { kind: r.kind, original: r.original, value, keep });
    message.success("已记录，下次执行任务时写入");
    await loadIssues();
  } catch (e) {
    message.error((e as Error).message);
  }
}

async function loadIssues() {
  issuesLoading.value = true;
  try {
    issues.value = await callAdmin("zh-names-issues", { status: issueTab.value, limit: 500 });
  } catch (e) {
    message.error((e as Error).message);
  } finally {
    issuesLoading.value = false;
  }
}

async function loadJobs() {
  try {
    jobs.value = (await callAdmin<{ jobs: Job[] }>("zh-names-jobs")).jobs;
  } catch {
    /* panel stays usable without history */
  }
}

async function refreshStatus() {
  const st = await callAdmin<{ running: boolean; job: Job | null; displayMode?: string; translatedTracks?: number }>("zh-names-status");
  running.value = st.running;
  job.value = st.job;
  if (st.displayMode === "zh" || st.displayMode === "orig" || st.displayMode === "mixed") {
    displayMode.value = st.displayMode;
  }
  if (typeof st.translatedTracks === "number") {
    translatedTracks.value = st.translatedTracks;
  }
}

let unmounted = false;

function poll() {
  window.clearTimeout(timer);
  if (unmounted) return;
  timer = window.setTimeout(async () => {
    if (unmounted) return;
    try {
      await refreshStatus();
    } catch {
      /* retry on the next tick */
    }
    if (unmounted) return;
    if (running.value) poll();
    else {
      loadJobs();
      loadIssues();
    }
  }, 3000);
}

function toggleOpen() {
  open.value = !open.value;
  if (open.value) {
    loadIssues();
    loadJobs();
  }
}

onMounted(async () => {
  try {
    await refreshStatus();
    if (!unmounted && running.value) {
      open.value = true;
      poll();
    }
  } catch {
    /* older server without this task */
  }
});
onUnmounted(() => {
  unmounted = true;
  window.clearTimeout(timer);
});
</script>

<style scoped>
.zh-note {
  margin: 0 0 8px;
  font-size: 12.5px;
  opacity: 0.75;
}
.zh-mode-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px 14px;
  padding: 8px 12px;
  margin-bottom: 10px;
  border-radius: 8px;
  background: rgba(212, 163, 89, 0.08);
  border: 1px solid rgba(212, 163, 89, 0.22);
}
.zh-mode-left {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
}
.zh-mode-label {
  font-size: 12.5px;
  font-weight: 600;
}
.zh-mode-hint {
  font-size: 12px;
  opacity: 0.72;
}
.zh-block {
  margin-bottom: 12px;
}
.zh-stats {
  font-size: 13px;
}
.zh-dim {
  opacity: 0.65;
  font-size: 12.5px;
}
.zh-warn,
.warn {
  color: #d39b2a;
}
.ok {
  color: #3aa675;
}
.bad {
  color: #d9534f;
}
.zh-sample {
  margin: 6px 0;
}
.zh-cat {
  font-weight: 600;
  font-size: 13px;
  margin-bottom: 2px;
}
.zh-row {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 16px;
  font-size: 12.5px;
  padding: 2px 0 2px 10px;
}
.zh-cell i {
  font-style: normal;
  opacity: 0.55;
  margin-right: 4px;
}
.cls-chinese,
.cls-empty,
.cls-noLetters {
  opacity: 0.6;
}
.cls-garbled {
  color: #d9534f;
}
.st-ok {
  color: #3aa675;
}
.st-review,
.st-failed {
  color: #d39b2a;
}
.st-keep {
  opacity: 0.7;
}
</style>
