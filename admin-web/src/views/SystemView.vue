<template>
  <div>
    <div class="page-header">
      <div>
        <h2>{{ updates.info ? "系统升级 · AI · 集成 · 日志" : "AI · 扩展集成 · 系统日志" }}</h2>
        <p>集中管理 AI 音乐助理大模型、云控中枢、MCP 智能体接口、缓存治理与实时运行日志。</p>
      </div>
      <n-button secondary :loading="store.loadingOverview" @click="refreshAll">刷新全部</n-button>
    </div>

    <QnapUpdate />

    <div class="two-col-grid" style="margin-bottom: 16px">
      <!-- AI Config -->
      <n-card title="✦ 全局云端 AI 大模型配置" size="small">
        <template #header-extra>
          <n-tag :type="aiConfigured ? 'success' : 'default'" size="small" round :bordered="false">
            {{ aiConfigured ? `✓ ${aiForm.model || "已配置"}` : "未配置" }}
          </n-tag>
        </template>
        <p style="font-size: 12px; opacity: 0.72; margin: 0 0 10px">
          此处为云端全局模型配置，可在「用户与权限」中按账号分配调用权限；手机/边缘端也可自行填写独立密钥覆盖使用。
        </p>
        <n-form label-placement="top" size="small">
          <n-grid :cols="2" :x-gap="12">
            <n-form-item-gi label="服务商预设">
              <n-select
                v-model:value="aiForm.provider"
                :options="[
                  { label: 'DeepSeek', value: 'deepseek' },
                  { label: '火山方舟', value: 'ark' },
                  { label: 'OpenAI', value: 'openai' },
                  { label: 'OpenRouter', value: 'openrouter' },
                  { label: '自定义兼容接口', value: 'custom' },
                ]"
                @update:value="applyAiPreset"
              />
            </n-form-item-gi>
            <n-form-item-gi label="模型名称 (Model)">
              <n-input v-model:value="aiForm.model" placeholder="deepseek-chat / gpt-4o-mini" />
            </n-form-item-gi>
            <n-form-item-gi :span="2" label="API Base URL">
              <n-input v-model:value="aiForm.endpoint" placeholder="https://api.deepseek.com/v1" />
            </n-form-item-gi>
            <n-form-item-gi :span="2" label="API Key（留空保持已有密钥不变）">
              <n-input
                v-model:value="aiForm.apiKey"
                type="password"
                show-password-on="click"
                :placeholder="aiHasKey ? '已保存密钥（留空保持不变）' : 'sk-...'"
              />
            </n-form-item-gi>
          </n-grid>
          <n-space align="center">
            <n-button secondary :loading="testingAi" @click="testAi">测试连通性</n-button>
            <n-button type="primary" :loading="savingAi" @click="saveAi">保存配置</n-button>
          </n-space>
          <n-alert v-if="aiTestMsg" :type="aiTestMsg.ok ? 'success' : 'error'" :bordered="false" style="margin-top: 10px">
            {{ aiTestMsg.text }}
          </n-alert>
        </n-form>
      </n-card>

      <!-- Central Relay -->
      <n-card title="☁️ 多端云控中枢接入 (stream.5ifly.art)" size="small">
        <template #header-extra>
          <n-tag :type="central?.connected ? 'success' : 'default'" size="small" round :bordered="false">
            {{
              central?.connected
                ? `✓ ${central.statusText || "在线"} · ${central.username}`
                : central?.enabled
                  ? central.statusText || "连接中"
                  : "未接入"
            }}
          </n-tag>
        </template>
        <n-form label-placement="top" size="small">
          <n-grid :cols="2" :x-gap="12">
            <n-form-item-gi label="中枢地址">
              <n-input v-model:value="crForm.origin" placeholder="https://stream.5ifly.art" />
            </n-form-item-gi>
            <n-form-item-gi label="设备显示名称">
              <n-input v-model:value="crForm.deviceName" placeholder="5ifly 云端流媒体" />
            </n-form-item-gi>
            <n-form-item-gi label="中枢账号">
              <n-input v-model:value="crForm.username" placeholder="wcs" />
            </n-form-item-gi>
            <n-form-item-gi label="中枢密码">
              <n-input v-model:value="crForm.password" type="password" show-password-on="click" placeholder="输入密码上线" />
            </n-form-item-gi>
          </n-grid>
          <n-space>
            <n-button type="primary" :loading="connectingCr" @click="connectCentral">登录并上线</n-button>
            <n-button v-if="central?.enabled" type="error" secondary @click="disconnectCentral">断开中枢</n-button>
          </n-space>
        </n-form>
      </n-card>
    </div>

    <!-- MCP + Storage Cache -->
    <div class="two-col-grid" style="margin-bottom: 16px">
      <n-card title="🤖 MCP 智能体控制接口 (Streamable HTTP)" size="small">
        <template #header-extra>
          <n-space :size="6" align="center">
            <n-tag type="success" size="small" round :bordered="false">
              ✓ {{ mcp?.toolsCount ?? 0 }} 工具 · {{ mcp?.resourcesCount ?? 6 }} 资源
            </n-tag>
          </n-space>
        </template>
        <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 8px; flex-wrap: wrap">
          <n-radio-group v-model:value="mcpTokenMode" size="small">
            <n-radio-button value="admin">管理员 Token（完整读写）</n-radio-button>
            <n-radio-button value="readonly">只读 Token（体检 / 预览 / 导出）</n-radio-button>
          </n-radio-group>
          <span class="sub" style="margin-top: 0">
            {{ mcpTokenMode === "readonly" ? "禁止一切写操作，适合外部检索与巡检 Agent" : "支持歌单/流派/曲库/运维等全部控制操作" }}
          </span>
        </div>
        <n-input :value="mcpUrl" readonly size="small" style="margin-bottom: 10px" />
        <n-space wrap style="margin-bottom: 12px">
          <n-button size="small" secondary @click="copyMcpUrl">复制 URL</n-button>
          <n-button size="small" type="primary" @click="copyMcpJson">复制 mcpServers JSON</n-button>
          <n-button size="small" type="error" secondary @click="rotateMcpToken">
            {{ mcpTokenMode === "readonly" ? "重置只读 Token" : "重置管理员 Token" }}
          </n-button>
        </n-space>
        <n-space :size="6" wrap>
          <n-tag v-for="t in mcp?.tools ?? []" :key="t.name" size="tiny" :bordered="false" :title="t.description">
            {{ t.name }}
          </n-tag>
        </n-space>
      </n-card>

      <n-card title="💾 磁盘缓存与数据治理" size="small">
        <template #header-extra>
          <n-tag size="small" round :bordered="false">总计 {{ fmtBytes(storage?.totalBytes) }}</n-tag>
        </template>
        <n-list v-if="storage" :show-divider="true">
          <n-list-item>
            <div class="cache-row">
              <div>
                <strong>音频磁盘缓存 (audio_cache)</strong>
                <div class="sub">
                  {{ storage.audioCache.files }} 文件 · {{ fmtBytes(storage.audioCache.bytes) }} / 上限 {{ fmtBytes(storage.audioCache.maxBytes) }}
                  <span v-if="pinnedCacheStats.pinnedFiles > 0" style="color: #d4a359">
                    · 已锁定 {{ pinnedCacheStats.pinnedFiles }} 文件 ({{ fmtBytes(pinnedCacheStats.pinnedBytes) }}) 免淘汰
                  </span>
                </div>
              </div>
              <n-button size="tiny" secondary @click="clearCache('audio')">清理</n-button>
            </div>
          </n-list-item>
          <n-list-item>
            <div class="cache-row">
              <div>
                <strong>外链封面缓存 (ext_art_cache)</strong>
                <div class="sub">{{ storage.extArtCache.files }} 张图片 · {{ fmtBytes(storage.extArtCache.bytes) }}</div>
              </div>
              <n-button size="tiny" secondary @click="clearCache('ext_art')">清理</n-button>
            </div>
          </n-list-item>
          <n-list-item>
            <div class="cache-row">
              <div>
                <strong>镜像封面 & 下载暂存 & 数据库</strong>
                <div class="sub">
                  封面 {{ fmtBytes(storage.mirrorArt.bytes) }} · 暂存 {{ fmtBytes(storage.dlStaging.bytes) }} · DB {{ fmtBytes(storage.databases.bytes) }}
                </div>
              </div>
              <n-button size="tiny" type="warning" secondary @click="clearCache('all')">清理全部缓存</n-button>
            </div>
          </n-list-item>
        </n-list>
      </n-card>
    </div>

    <!-- MCP Change Batches Audit & One-Click Rollback -->
    <n-card title="🧾 MCP 变更批次审计与一键回滚" size="small" style="margin-bottom: 16px">
      <template #header-extra>
        <n-space align="center" wrap>
          <n-select
            v-model:value="batchKindFilter"
            :options="batchKindOptions"
            size="small"
            clearable
            placeholder="全部类型"
            style="width: 148px"
            @update:value="loadMcpBatches"
          />
          <n-radio-group v-model:value="batchStatusFilter" size="small" @update:value="loadMcpBatches">
            <n-radio-button value="">全部</n-radio-button>
            <n-radio-button value="applied">已生效</n-radio-button>
            <n-radio-button value="rolled_back">已回滚</n-radio-button>
          </n-radio-group>
          <n-button size="tiny" secondary :loading="loadingBatches" @click="loadMcpBatches">刷新批次</n-button>
        </n-space>
      </template>
      <n-data-table
        v-if="mcpBatches.length"
        :columns="batchColumns"
        :data="mcpBatches"
        :scroll-x="780"
        size="small"
        :bordered="false"
        :pagination="{ pageSize: 8 }"
      />
      <n-empty v-else description="暂无 MCP 变更批次记录（Agent 执行歌单、流派、元数据或别名批量修改后会自动记录在此）" style="padding: 16px 0" />
    </n-card>

    <n-modal v-model:show="showBatchModal" preset="card" :title="`变更批次清单 · ${activeBatchDetail?.batchId ?? ''}`" style="width: min(760px, 94vw)">
      <div v-if="activeBatchDetail">
        <n-space style="margin-bottom: 10px" align="center" wrap>
          <n-tag size="small" :type="activeBatchDetail.status === 'rolled_back' ? 'default' : 'success'" :bordered="false">
            {{ activeBatchDetail.status === "rolled_back" ? "已回滚" : "已生效" }}
          </n-tag>
          <n-tag size="small" type="info" :bordered="false">{{ batchKindLabel(activeBatchDetail.kind) }}</n-tag>
          <span class="sub" style="margin-top: 0">
            {{ activeBatchDetail.summary }} · 目标 {{ activeBatchDetail.rollbackTargetCount }} 项 · {{ fmtDateTime(activeBatchDetail.createdAt) }}
          </span>
        </n-space>
        <pre class="log-terminal mono">{{ JSON.stringify(activeBatchDetail.manifest, null, 2) }}</pre>
        <n-space justify="end" style="margin-top: 12px">
          <n-button
            v-if="activeBatchDetail.status === 'applied'"
            size="small"
            type="warning"
            @click="confirmRollbackBatch(activeBatchDetail)"
          >
            预览并回滚此批次
          </n-button>
          <n-button size="small" secondary @click="showBatchModal = false">关闭</n-button>
        </n-space>
      </div>
    </n-modal>

    <FullBackup />
    <FullRestore />
    <!-- Asset Backup & Restore, Alert Webhook, Pinned Cache Protection -->
    <div class="two-col-grid" style="margin-bottom: 16px">
      <n-card title="🛡️ 用户资产备份恢复 · 异常告警 Webhook" size="small">
        <div class="safety-sec">
          <div class="safety-title">一键资产备份与恢复（收藏 / 歌单 / 自定义标签 / 书签 / 中文词典 / 听音历史）</div>
          <n-space align="center" wrap style="margin-top: 8px">
            <n-button size="small" type="primary" :loading="exportingBackup" @click="handleExportBackup">
              导出备份 (.json)
            </n-button>
            <n-button size="small" secondary :loading="restoringBackup" @click="triggerRestoreFile">
              从备份文件恢复（合并安全）
            </n-button>
            <input
              ref="backupFileInput"
              type="file"
              accept="application/json,.json"
              style="display: none"
              @change="handleRestoreFileChange"
            />
          </n-space>
        </div>

        <div class="safety-sec" style="margin-top: 14px; padding-top: 14px; border-top: 1px solid rgba(255, 255, 255, 0.08)">
          <div class="safety-title">存储源异常自动告警 Webhook（飞书 / 钉钉 / 自定义，连续失败 3 次触发，15 分钟冷却）</div>
          <div style="display: flex; gap: 8px; margin-top: 8px">
            <n-input
              v-model:value="webhookUrl"
              size="small"
              placeholder="https://open.feishu.cn/open-apis/bot/v2/hook/... 或钉钉/自定义 Webhook URL"
            />
            <n-button size="small" type="primary" :loading="savingWebhook" @click="saveWebhook">保存</n-button>
            <n-button size="small" secondary :loading="testingWebhook" :disabled="!webhookUrl.trim()" @click="testWebhook">
              发送测试
            </n-button>
          </div>
        </div>
      </n-card>

      <n-card title="📌 已锁定缓存曲目（免 LRU 淘汰与清空保护）" size="small">
        <template #header-extra>
          <n-tag size="small" round :bordered="false">
            {{ cachePins.length }} 首锁定
          </n-tag>
        </template>
        <div style="display: flex; gap: 8px; margin-bottom: 10px">
          <n-input
            v-model:value="pinTrackIdInput"
            size="small"
            placeholder="输入曲目 Track ID 锁定缓存保护（如 1024）"
            @keyup.enter="pinTrackById"
          />
          <n-button size="small" secondary :loading="loadingPins" @click="pinTrackById">锁定保护</n-button>
        </div>
        <div v-if="cachePins.length" style="max-height: 170px; overflow-y: auto">
          <n-list :show-divider="true">
            <n-list-item v-for="p in cachePins" :key="p.id">
              <div class="cache-row">
                <div style="min-width: 0">
                  <strong style="font-size: 13px">{{ p.title }}</strong>
                  <div class="sub">#{{ p.id }} · {{ [p.artist, p.album, p.audioBadge].filter(Boolean).join(" · ") || "音频缓存曲目" }}</div>
                </div>
                <n-button size="tiny" type="warning" secondary @click="unpinTrack(p.id)">取消锁定</n-button>
              </div>
            </n-list-item>
          </n-list>
        </div>
        <n-empty v-else description="暂无锁定曲目（锁定后的缓存文件不会被 LRU 自动清理）" style="padding: 16px 0" />
      </n-card>
    </div>

    <!-- Real-time Operational & Service Logs -->
    <n-card title="📜 运行日志与操作审计" size="small">
      <template #header-extra>
        <n-space align="center">
          <n-radio-group v-model:value="logTab" size="small">
            <n-radio-button value="events">操作审计 ({{ logEvents.length }})</n-radio-button>
            <n-radio-button value="service">服务日志 ({{ serviceLogs.length }})</n-radio-button>
          </n-radio-group>
          <n-button size="tiny" secondary :loading="loadingLogs" @click="loadLogs">刷新日志</n-button>
        </n-space>
      </template>

      <div v-if="logTab === 'events'">
        <n-data-table
          :columns="logColumns"
          :data="logEvents"
          size="small"
          :bordered="false"
          :pagination="{ pageSize: 15 }"
        />
      </div>
      <div v-else>
        <pre v-if="serviceLogs.length" class="log-terminal mono">{{ serviceLogs.join("\n") }}</pre>
        <n-empty v-else description="当前环境无 systemd journalctl 服务日志输出" style="padding: 20px 0" />
      </div>
    </n-card>
  </div>
</template>

<script setup lang="ts">
import FullBackup from "../components/FullBackup.vue";
import QnapUpdate from "../components/QnapUpdate.vue";
import { useQnapUpdate } from "../stores/qnapUpdate";
import FullRestore from "../components/FullRestore.vue";
import { computed, h, onMounted, reactive, ref, watch } from "vue";
import {
  NAlert,
  NButton,
  NCard,
  NDataTable,
  NEmpty,
  NForm,
  NFormItemGi,
  NGrid,
  NInput,
  NList,
  NListItem,
  NModal,
  NRadioButton,
  NRadioGroup,
  NSelect,
  NSpace,
  NTag,
  useDialog,
  useMessage,
  type DataTableColumns,
} from "naive-ui";
import { callAdmin, callControl } from "../api/client";
import { useAdminStore } from "../stores/admin";
import type { CentralRelayStatus, LogEvent, McpBatchDetail, McpBatchItem } from "../types/api";
import { fmtBytes, fmtDateTime } from "../utils/format";

const store = useAdminStore();
const updates = useQnapUpdate();
const message = useMessage();
const dialog = useDialog();

const AI_PRESETS: Record<string, { endpoint: string; model: string }> = {
  deepseek: { endpoint: "https://api.deepseek.com/v1", model: "deepseek-chat" },
  ark: { endpoint: "https://ark.cn-beijing.volces.com/api/v3", model: "deepseek-v4-1-flash-261017" },
  openai: { endpoint: "https://api.openai.com/v1", model: "gpt-4o-mini" },
  openrouter: { endpoint: "https://openrouter.ai/api/v1", model: "google/gemini-2.5-flash" },
  custom: { endpoint: "", model: "" },
};

const aiForm = reactive({ provider: "deepseek", endpoint: "", model: "", apiKey: "" });
const aiConfigured = ref(false);
const aiHasKey = ref(false);
const testingAi = ref(false);
const savingAi = ref(false);
const aiTestMsg = ref<{ ok: boolean; text: string } | null>(null);

const crForm = reactive({
  origin: "https://stream.5ifly.art",
  deviceName: "5ifly 云端流媒体",
  username: "",
  password: "",
});
const connectingCr = ref(false);

const logTab = ref<"events" | "service">("events");
const loadingLogs = ref(false);
const logEvents = ref<LogEvent[]>([]);
const serviceLogs = ref<string[]>([]);

interface CachePinItem {
  id: number;
  title: string;
  artist: string;
  album: string;
  audioBadge: string;
}
const exportingBackup = ref(false);
const restoringBackup = ref(false);
const backupFileInput = ref<HTMLInputElement | null>(null);
const webhookUrl = ref("");
const savingWebhook = ref(false);
const testingWebhook = ref(false);
const cachePins = ref<CachePinItem[]>([]);
const pinnedCacheStats = reactive({ pinnedFiles: 0, pinnedBytes: 0 });
const pinTrackIdInput = ref("");
const loadingPins = ref(false);

const central = computed(() => store.overview?.centralRelay ?? null);
const mcp = computed(() => store.overview?.mcp ?? null);
const storage = computed(() => store.overview?.storage ?? null);
const mcpTokenMode = ref<"admin" | "readonly">("admin");
const activeMcpToken = computed(() =>
  mcpTokenMode.value === "readonly" ? mcp.value?.readonlyToken || "" : mcp.value?.token || ""
);
const mcpUrl = computed(() => (activeMcpToken.value ? `${location.origin}/mcp?token=${activeMcpToken.value}` : ""));

const mcpBatches = ref<McpBatchItem[]>([]);
const loadingBatches = ref(false);
const batchStatusFilter = ref<"" | "applied" | "rolled_back">("");
const batchKindFilter = ref<string | null>(null);
const showBatchModal = ref(false);
const activeBatchDetail = ref<McpBatchDetail | null>(null);

const BATCH_KIND_LABELS: Record<string, string> = {
  playlist_links_repair: "歌单失效修复",
  playlist_manage: "歌单管理",
  playlist_restore: "歌单备份恢复",
  genre_synonyms: "流派同义合并",
  genre_batch_set: "批量改流派",
  library_track_edit: "单曲元数据",
  library_batch_meta: "批量流派/地区",
  artist_merge: "歌手别名合并",
  artist_merge_batch: "批量歌手合并",
  artist_unmerge: "撤销歌手合并",
  tag_mappings: "标签规范化",
  ai_enrich_apply: "AI 元数据补全",
  classical_batch_edit: "古典索引修订",
  classical_guide_introductions: "古典作品介绍",
};

const batchKindOptions = Object.entries(BATCH_KIND_LABELS).map(([value, label]) => ({ label, value }));

function batchKindLabel(kind: string): string {
  return BATCH_KIND_LABELS[kind] || kind;
}

const batchColumns: DataTableColumns<McpBatchItem> = [
  { title: "时间", key: "createdAt", width: 155, render: (r) => fmtDateTime(r.createdAt) },
  {
    title: "类型",
    key: "kind",
    width: 115,
    render: (r) => h(NTag, { size: "tiny", type: "info", bordered: false }, { default: () => batchKindLabel(r.kind) }),
  },
  { title: "摘要", key: "summary" },
  {
    title: "状态",
    key: "status",
    width: 82,
    render: (r) =>
      h(
        NTag,
        { size: "tiny", type: r.status === "rolled_back" ? "default" : "success", bordered: false },
        { default: () => (r.status === "rolled_back" ? "已回滚" : "已生效") }
      ),
  },
  { title: "操作人", key: "actor", width: 72 },
  {
    title: "操作",
    key: "actions",
    width: 155,
    render: (r) =>
      h(NSpace, { size: 6 }, () => [
        h(NButton, { size: "tiny", secondary: true, onClick: () => openBatchDetail(r.batchId) }, { default: () => "清单" }),
        r.status === "applied"
          ? h(
              NButton,
              { size: "tiny", type: "warning", secondary: true, onClick: () => confirmRollbackBatch(r) },
              { default: () => "一键回滚" }
            )
          : null,
      ]),
  },
];

const logColumns: DataTableColumns<LogEvent> = [
  { title: "时间", key: "ts", width: 165, render: (r) => fmtDateTime(r.ts) },
  {
    title: "级别",
    key: "level",
    width: 75,
    render: (r) =>
      h(
        NTag,
        { size: "tiny", type: r.level === "ERROR" ? "error" : r.level === "WARN" ? "warning" : "info", bordered: false },
        { default: () => r.level }
      ),
  },
  { title: "模块", key: "category", width: 90 },
  { title: "操作人", key: "actor", width: 90, render: (r) => r.actor || "system" },
  { title: "内容", key: "message" },
];

function syncFromOverview() {
  const ai = store.overview?.aiConfig;
  if (ai) {
    aiConfigured.value = Boolean(ai.configured);
    aiHasKey.value = Boolean(ai.hasKey);
    aiForm.provider = ai.provider || "deepseek";
    aiForm.endpoint = ai.endpoint || "";
    aiForm.model = ai.model || "";
  }
  const cr = store.overview?.centralRelay;
  if (cr) {
    if (cr.origin) crForm.origin = cr.origin;
    if (cr.deviceName) crForm.deviceName = cr.deviceName;
    if (cr.username) crForm.username = cr.username;
  }
}

watch(() => store.overview, syncFromOverview, { immediate: true });

function applyAiPreset(val: string) {
  const p = AI_PRESETS[val];
  if (p && p.endpoint) {
    aiForm.endpoint = p.endpoint;
    aiForm.model = p.model;
  }
}

async function saveAi() {
  savingAi.value = true;
  try {
    const save: Record<string, string> = {
      provider: aiForm.provider,
      endpoint: aiForm.endpoint.trim(),
      model: aiForm.model.trim(),
    };
    if (aiForm.apiKey.trim()) save.apiKey = aiForm.apiKey.trim();
    const res = await callControl<{ configured: boolean; hasKey: boolean }>("ai-config", { save });
    aiForm.apiKey = "";
    aiConfigured.value = res.configured;
    aiHasKey.value = res.hasKey;
    message.success("AI 大模型配置已保存");
    await store.refreshOverview();
  } catch (err) {
    message.error(err instanceof Error ? err.message : "保存 AI 配置失败");
  } finally {
    savingAi.value = false;
  }
}

async function testAi() {
  testingAi.value = true;
  aiTestMsg.value = null;
  try {
    const res = await callControl<{ job: string }>("ai", {
      testConfig: {
        endpoint: aiForm.endpoint.trim(),
        model: aiForm.model.trim(),
        apiKey: aiForm.apiKey.trim(),
      },
      messages: [{ role: "user", content: "Reply with OK only." }],
      temperature: 0,
    });
    for (let i = 0; i < 20; i++) {
      await new Promise((r) => setTimeout(r, 1200));
      const j = await callControl<{ pending: boolean; content?: string; error?: string }>("ai", { job: res.job });
      if (!j.pending) {
        if (j.error) throw new Error(j.error);
        aiTestMsg.value = { ok: true, text: `连接成功：${(j.content || "OK").slice(0, 80)}` };
        return;
      }
    }
    throw new Error("测试超时");
  } catch (err) {
    aiTestMsg.value = { ok: false, text: err instanceof Error ? err.message : "测试失败" };
  } finally {
    testingAi.value = false;
  }
}

async function connectCentral() {
  connectingCr.value = true;
  try {
    const r = await callControl<CentralRelayStatus>("central-relay", {
      action: "login",
      origin: crForm.origin.trim() || "https://stream.5ifly.art",
      deviceName: crForm.deviceName.trim() || "5ifly 云端流媒体",
      username: crForm.username.trim(),
      password: crForm.password,
    });
    crForm.password = "";
    if (store.overview) store.overview.centralRelay = r;
    message.success("已提交接入云控中枢");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "接入失败");
  } finally {
    connectingCr.value = false;
  }
}

async function disconnectCentral() {
  try {
    const r = await callControl<CentralRelayStatus>("central-relay", { action: "disconnect" });
    if (store.overview) store.overview.centralRelay = r;
    message.info("已断开云控中枢");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "断开失败");
  }
}

async function copyMcpUrl() {
  try {
    await navigator.clipboard.writeText(mcpUrl.value);
    message.success("已复制 MCP Streamable HTTP 地址");
  } catch {
    message.error("复制失败");
  }
}

async function copyMcpJson() {
  const serverName = mcpTokenMode.value === "readonly" ? "listening-room-readonly" : "listening-room";
  const cfg = JSON.stringify(
    {
      mcpServers: {
        [serverName]: {
          type: "streamable-http",
          url: `${location.origin}/mcp`,
          headers: { Authorization: `Bearer ${activeMcpToken.value}` },
        },
      },
    },
    null,
    2
  );
  try {
    await navigator.clipboard.writeText(cfg);
    message.success(mcpTokenMode.value === "readonly" ? "已复制只读 mcpServers JSON 配置" : "已复制管理员 mcpServers JSON 配置");
  } catch {
    message.error("复制失败");
  }
}

function rotateMcpToken() {
  const isRo = mcpTokenMode.value === "readonly";
  dialog.warning({
    title: isRo ? "重置 MCP 只读 Token" : "重置 MCP 管理员 Token",
    content: isRo
      ? "重置后，使用旧只读 Token 接入的 Agent 需要更新为新只读 Token（不影响管理员 Token）。"
      : "重置后，原有已接入此服务器的管理员 Agent 客户端需要更新为新 Token。",
    positiveText: "确认重置",
    negativeText: "取消",
    onPositiveClick: async () => {
      const res = await callControl<{ token: string; readonlyToken?: string }>(
        "mcp-config",
        isRo ? { rotateReadonly: true } : { rotate: true }
      );
      if (store.overview?.mcp) {
        store.overview.mcp.token = res.token;
        if (res.readonlyToken) store.overview.mcp.readonlyToken = res.readonlyToken;
      }
      message.success(isRo ? "MCP 只读 Token 已重置" : "MCP 管理员 Token 已重置");
    },
  });
}

async function loadMcpBatches() {
  loadingBatches.value = true;
  try {
    const res = await callAdmin<{ batches?: McpBatchItem[] }>("mcp-batches-list", {
      kind: batchKindFilter.value || "",
      status: batchStatusFilter.value,
      limit: 50,
    });
    mcpBatches.value = res.batches || [];
  } catch (err) {
    message.error(err instanceof Error ? err.message : "加载 MCP 变更批次失败");
  } finally {
    loadingBatches.value = false;
  }
}

async function openBatchDetail(batchId: string) {
  try {
    activeBatchDetail.value = await callAdmin<McpBatchDetail>("mcp-batch-detail", { batchId });
    showBatchModal.value = true;
  } catch (err) {
    message.error(err instanceof Error ? err.message : "读取批次清单失败");
  }
}

async function confirmRollbackBatch(batch: McpBatchItem) {
  try {
    const preview = await callAdmin<{ restored: number; conflicts: number }>("mcp-batch-rollback", {
      batchId: batch.batchId,
      preview: true,
    });
    const hasConflicts = (preview.conflicts || 0) > 0;
    const runRollback = async (force: boolean) => {
      const res = await callAdmin<{ restored: number; conflicts: number }>("mcp-batch-rollback", {
        batchId: batch.batchId,
        preview: false,
        force,
      });
      message.success(`已回滚批次 ${batch.batchId}：恢复 ${res.restored} 项${res.conflicts ? `，跳过冲突 ${res.conflicts} 项` : ""}`);
      showBatchModal.value = false;
      await Promise.all([store.refreshOverview(), loadMcpBatches(), loadLogs()]);
    };
    dialog.warning({
      title: `回滚批次 ${batch.batchId}`,
      content: `摘要：${batch.summary}\n预计恢复 ${preview.restored} 项${hasConflicts ? `，检测到 ${preview.conflicts} 项后续已改动冲突（默认跳过冲突项）` : "，无冲突"}。确认执行回滚？`,
      positiveText: hasConflicts ? "安全回滚（跳过冲突）" : "确认回滚",
      negativeText: "取消",
      onPositiveClick: () => runRollback(false),
    });
  } catch (err) {
    message.error(err instanceof Error ? err.message : "预览回滚失败");
  }
}

function clearCache(target: "audio" | "ext_art" | "all") {
  const label = target === "audio" ? "音频磁盘缓存" : target === "ext_art" ? "外链封面缓存" : "全部缓存";
  dialog.warning({
    title: `清理${label}`,
    content: `确定清理${label}吗？不会影响正在播放的曲目或曲库元数据。`,
    positiveText: "确认清理",
    negativeText: "取消",
    onPositiveClick: async () => {
      const res = await callAdmin<{ removed: number; freedBytes: number }>("cache-clear", { target });
      message.success(`已清理 ${res.removed} 个文件，释放 ${fmtBytes(res.freedBytes)}`);
      await store.refreshOverview();
      await loadLogs();
    },
  });
}

async function loadLogs() {
  loadingLogs.value = true;
  try {
    const res = await callAdmin<{ events: LogEvent[]; serviceLogs: string[] }>("logs", { limit: 150 });
    logEvents.value = res.events || [];
    serviceLogs.value = res.serviceLogs || [];
  } catch (err) {
    message.error(err instanceof Error ? err.message : "加载日志失败");
  } finally {
    loadingLogs.value = false;
  }
}

async function loadSafetyState() {
  try {
    const [wh, pinsRes] = await Promise.all([
      callAdmin<{ url?: string }>("alert-webhook", { op: "get" }),
      callAdmin<{ pins?: CachePinItem[]; cacheStats?: { pinnedFiles?: number; pinnedBytes?: number } }>("cache-pins", { op: "list" }),
    ]);
    webhookUrl.value = wh.url || "";
    cachePins.value = pinsRes.pins || [];
    pinnedCacheStats.pinnedFiles = pinsRes.cacheStats?.pinnedFiles ?? 0;
    pinnedCacheStats.pinnedBytes = pinsRes.cacheStats?.pinnedBytes ?? 0;
  } catch (_) {}
}

async function handleExportBackup() {
  exportingBackup.value = true;
  try {
    const data = await callAdmin<Record<string, unknown>>("backup-export");
    const blob = new Blob([JSON.stringify(data, null, 2)], { type: "application/json;charset=utf-8" });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    const stamp = new Date().toISOString().slice(0, 19).replace(/[:T]/g, "-");
    a.href = url;
    a.download = `listening-room-backup-${stamp}.json`;
    a.click();
    URL.revokeObjectURL(url);
    message.success("已导出全库用户资产备份 JSON");
    await loadLogs();
  } catch (err) {
    message.error(err instanceof Error ? err.message : "导出备份失败");
  } finally {
    exportingBackup.value = false;
  }
}

function triggerRestoreFile() {
  backupFileInput.value?.click();
}

async function handleRestoreFileChange(ev: Event) {
  const input = ev.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = "";
  if (!file) return;
  restoringBackup.value = true;
  try {
    const text = await file.text();
    const parsed = JSON.parse(text);
    const res = await callAdmin<{ ok: boolean; restored?: Record<string, number> }>("backup-restore", { data: parsed });
    const r = res.restored || {};
    message.success(
      `已安全合并恢复：收藏 ${r.favorites ?? 0} · 歌单 ${r.playlists ?? 0} · 标签 ${r.userTags ?? 0} · 书签/偏好 ${r.kv ?? 0} · 词典 ${r.zhDict ?? 0}`
    );
    await Promise.all([store.refreshOverview(), loadLogs()]);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "备份文件解析或恢复失败");
  } finally {
    restoringBackup.value = false;
  }
}

async function saveWebhook() {
  savingWebhook.value = true;
  try {
    await callAdmin("alert-webhook", { op: "save", url: webhookUrl.value.trim() });
    message.success(webhookUrl.value.trim() ? "告警 Webhook 已保存" : "已清除告警 Webhook");
    await loadLogs();
  } catch (err) {
    message.error(err instanceof Error ? err.message : "保存 Webhook 失败");
  } finally {
    savingWebhook.value = false;
  }
}

async function testWebhook() {
  testingWebhook.value = true;
  try {
    const res = await callAdmin<{ ok: boolean; detail?: string }>("alert-webhook", {
      op: "test",
      url: webhookUrl.value.trim(),
    });
    if (res.ok) message.success(`测试告警已送达 (${res.detail || "OK"})`);
    else message.error(`测试发送失败：${res.detail || "未知错误"}`);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "测试 Webhook 失败");
  } finally {
    testingWebhook.value = false;
  }
}

async function pinTrackById() {
  const tid = Number(pinTrackIdInput.value.trim());
  if (!Number.isInteger(tid) || tid === 0) {
    message.warning("请输入有效的非零整数曲目 Track ID（本地/云端曲库为负数 ID）");
    return;
  }
  loadingPins.value = true;
  try {
    const res = await callAdmin<{ pins?: CachePinItem[]; cacheStats?: { pinnedFiles?: number; pinnedBytes?: number } }>("cache-pins", {
      op: "pin",
      trackId: tid,
    });
    cachePins.value = res.pins || [];
    pinnedCacheStats.pinnedFiles = res.cacheStats?.pinnedFiles ?? 0;
    pinnedCacheStats.pinnedBytes = res.cacheStats?.pinnedBytes ?? 0;
    pinTrackIdInput.value = "";
    message.success(`已锁定曲目 #${tid} 免 LRU 淘汰`);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "锁定失败");
  } finally {
    loadingPins.value = false;
  }
}

async function unpinTrack(tid: number) {
  loadingPins.value = true;
  try {
    const res = await callAdmin<{ pins?: CachePinItem[]; cacheStats?: { pinnedFiles?: number; pinnedBytes?: number } }>("cache-pins", {
      op: "unpin",
      trackId: tid,
    });
    cachePins.value = res.pins || [];
    pinnedCacheStats.pinnedFiles = res.cacheStats?.pinnedFiles ?? 0;
    pinnedCacheStats.pinnedBytes = res.cacheStats?.pinnedBytes ?? 0;
    message.info(`已取消曲目 #${tid} 缓存锁定`);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "取消锁定失败");
  } finally {
    loadingPins.value = false;
  }
}

async function refreshAll() {
  await Promise.all([updates.refresh(), store.refreshOverview(), loadMcpBatches(), loadLogs(), loadSafetyState()]);
}

onMounted(() => {
  refreshAll();
});
</script>

<style scoped>
.cache-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.sub {
  font-size: 12px;
  opacity: 0.65;
  margin-top: 2px;
}
.safety-title {
  font-size: 12.5px;
  font-weight: 600;
  opacity: 0.85;
}
.log-terminal {
  margin: 0;
  padding: 12px;
  border-radius: 8px;
  background: rgba(0, 0, 0, 0.35);
  max-height: 380px;
  overflow: auto;
  font-size: 12px;
  line-height: 1.55;
  white-space: pre-wrap;
  word-break: break-all;
}
</style>
