<template>
  <div>
    <div class="page-header">
      <div>
        <h2>AI · 扩展集成 · 系统日志</h2>
        <p>集中管理 AI 音乐助理大模型、云控中枢、MCP 智能体接口、缓存治理与实时运行日志。</p>
      </div>
      <n-button secondary :loading="store.loadingOverview" @click="refreshAll">刷新全部</n-button>
    </div>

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
          <n-tag type="success" size="small" round :bordered="false">
            ✓ {{ mcp?.toolsCount ?? 0 }} 个工具
          </n-tag>
        </template>
        <n-input :value="mcpUrl" readonly size="small" style="margin-bottom: 10px" />
        <n-space wrap style="margin-bottom: 12px">
          <n-button size="small" secondary @click="copyMcpUrl">复制 URL</n-button>
          <n-button size="small" type="primary" @click="copyMcpJson">复制 mcpServers JSON</n-button>
          <n-button size="small" type="error" secondary @click="rotateMcpToken">重置 Token</n-button>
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
                <div class="sub">{{ storage.audioCache.files }} 文件 · {{ fmtBytes(storage.audioCache.bytes) }} / 上限 {{ fmtBytes(storage.audioCache.maxBytes) }}</div>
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
import type { CentralRelayStatus, LogEvent } from "../types/api";
import { fmtBytes, fmtDateTime } from "../utils/format";

const store = useAdminStore();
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

const central = computed(() => store.overview?.centralRelay ?? null);
const mcp = computed(() => store.overview?.mcp ?? null);
const storage = computed(() => store.overview?.storage ?? null);
const mcpUrl = computed(() => (mcp.value?.token ? `${location.origin}/mcp?token=${mcp.value.token}` : ""));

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
  const cfg = JSON.stringify(
    {
      mcpServers: {
        "listening-room": {
          type: "streamable-http",
          url: `${location.origin}/mcp`,
          headers: { Authorization: `Bearer ${mcp.value?.token || ""}` },
        },
      },
    },
    null,
    2
  );
  try {
    await navigator.clipboard.writeText(cfg);
    message.success("已复制 mcpServers JSON 配置");
  } catch {
    message.error("复制失败");
  }
}

function rotateMcpToken() {
  dialog.warning({
    title: "重置 MCP Token",
    content: "重置后，原有已接入此服务器的 Agent 客户端需要更新为新 Token。",
    positiveText: "确认重置",
    negativeText: "取消",
    onPositiveClick: async () => {
      const res = await callControl<{ token: string }>("mcp-config", { rotate: true });
      if (store.overview?.mcp) store.overview.mcp.token = res.token;
      message.success("MCP Token 已重置");
    },
  });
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

async function refreshAll() {
  await Promise.all([store.refreshOverview(), loadLogs()]);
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
