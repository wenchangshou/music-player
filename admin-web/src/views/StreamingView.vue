<template>
  <div>
    <div class="page-header">
      <div>
        <h2>流媒体平台与网络代理</h2>
        <p>可按平台精细化配置代理生效范围（例如仅 Qobuz 走代理、TIDAL 直连）；WebDAV 与局域网 SMB 始终保持直连。</p>
      </div>
      <n-button secondary :loading="loading" @click="loadStatus">刷新状态</n-button>
    </div>

    <!-- Network Proxy & Scopes -->
    <n-card title="🌐 网络代理与分流范围" size="small" style="margin-bottom: 16px">
      <template #header-extra>
        <n-space align="center" :size="10">
          <n-tag v-if="proxyEnabled" size="small" type="info" round :bordered="false">
            生效范围：{{ activeScopeSummary }}
          </n-tag>
          <n-switch v-model:value="proxyEnabled">
            <template #checked>已启用</template>
            <template #unchecked>直连</template>
          </n-switch>
        </n-space>
      </template>
      <n-space wrap align="center">
        <n-input
          v-model:value="proxyUrl"
          placeholder="http://127.0.0.1:7890 或 socks5h://127.0.0.1:1080"
          style="width: 380px; max-width: 100%"
        />
        <n-button secondary :loading="testingProxy" @click="testProxy">测试连通性</n-button>
        <n-button type="primary" :loading="savingProxy" @click="saveProxy">保存代理</n-button>
      </n-space>

      <div class="proxy-scopes-box">
        <div class="proxy-scopes-head">
          <span class="proxy-scopes-title">代理生效范围（未勾选的服务自动直连）</span>
          <n-space :size="6" wrap>
            <n-button size="tiny" quaternary @click="applyScopePreset('qobuz-only')">仅 Qobuz</n-button>
            <n-button size="tiny" quaternary @click="applyScopePreset('tidal-only')">仅 TIDAL</n-button>
            <n-button size="tiny" quaternary @click="applyScopePreset('overseas')">TIDAL + Qobuz</n-button>
            <n-button size="tiny" quaternary @click="applyScopePreset('all')">全部启用</n-button>
          </n-space>
        </div>
        <div class="proxy-scopes-grid">
          <n-checkbox v-model:checked="proxyScopes.tidal">
            <strong>TIDAL</strong>
            <span class="scope-hint">授权 / 搜索 / 封面 / 播放与下载</span>
          </n-checkbox>
          <n-checkbox v-model:checked="proxyScopes.qobuz">
            <strong>Qobuz</strong>
            <span class="scope-hint">号池 / 搜索 / 封面 / 播放与下载</span>
          </n-checkbox>
          <n-checkbox v-model:checked="proxyScopes.netease">
            <strong>网易云音乐</strong>
            <span class="scope-hint">默认直连（海外机房按需开启）</span>
          </n-checkbox>
          <n-checkbox v-model:checked="proxyScopes.lyrics">
            <strong>在线歌词 (LRCLIB)</strong>
            <span class="scope-hint">默认直连</span>
          </n-checkbox>
          <n-checkbox v-model:checked="proxyScopes.ai">
            <strong>AI 乐评与对话</strong>
            <span class="scope-hint">OpenAI / Gemini 等海外接口按需开启</span>
          </n-checkbox>
        </div>
      </div>

      <n-alert
        v-if="proxyMsg"
        :type="proxyMsg.ok ? 'success' : 'warning'"
        :bordered="false"
        style="margin-top: 10px"
      >
        {{ proxyMsg.text }}
      </n-alert>
    </n-card>

    <div class="two-col-grid" style="margin-bottom: 16px">
      <!-- TIDAL -->
      <n-card title="TIDAL · Max Hi-Res 无损" size="small">
        <template #header-extra>
          <n-tag :type="status?.tidal?.loggedIn ? 'success' : 'default'" size="small" round :bordered="false">
            {{
              status?.tidal?.loggedIn
                ? `✓ ${status.tidal.username || status.tidal.userId || "已登录"} (${status.tidal.country || "Global"})`
                : "未登录"
            }}
          </n-tag>
        </template>

        <n-space style="margin-bottom: 10px">
          <n-button type="primary" size="small" :loading="tidalStarting" @click="startTidalDevice">
            扫码 / 设备码网页授权
          </n-button>
          <n-button v-if="status?.tidal?.loggedIn" size="small" type="error" secondary @click="logoutTidal">
            退出登录
          </n-button>
        </n-space>

        <div v-if="tidalDevice" class="qr-box">
          <img :src="`/api/qr?data=${encodeURIComponent(tidalDevice.verificationUri)}&t=${tidalQrTs}`" class="qr-img" alt="TIDAL QR" />
          <div style="flex: 1; min-width: 160px; font-size: 12.5px; line-height: 1.65">
            <div>
              打开：<a :href="tidalDevice.verificationUri" target="_blank" rel="noopener" style="color: #e5b869">{{
                tidalDevice.verificationUri
              }}</a>
            </div>
            <div>
              设备授权码：<strong style="font-size: 16px; color: #e5b869; letter-spacing: 1px">{{ tidalDevice.userCode }}</strong>
            </div>
            <div style="opacity: 0.7">{{ tidalPollText }}</div>
          </div>
        </div>

        <n-collapse style="margin-top: 10px">
          <n-collapse-item title="高级：手动粘贴 Access Token / Refresh Token" name="tidal-token">
            <n-space vertical :size="8">
              <n-input v-model:value="tidalAccess" type="password" size="small" placeholder="TIDAL Access Token" />
              <n-input
                v-model:value="tidalRefresh"
                type="password"
                size="small"
                placeholder="Refresh Token（可选，用于自动续期与 24-bit Max）"
              />
              <n-button size="small" secondary @click="saveTidalToken">验证并保存 Token</n-button>
            </n-space>
          </n-collapse-item>
        </n-collapse>
      </n-card>

      <!-- NetEase -->
      <n-card title="网易云音乐 · 黑胶 VIP / 母带" size="small">
        <template #header-extra>
          <n-tag :type="status?.netease?.loggedIn ? 'success' : 'default'" size="small" round :bordered="false">
            {{ status?.netease?.loggedIn ? `✓ ${status.netease.nickname || "已登录"}` : "免登推荐 · 未绑 VIP" }}
          </n-tag>
        </template>

        <n-space style="margin-bottom: 10px">
          <n-button type="primary" size="small" :loading="neStarting" @click="startNeteaseQr">
            网易云 App 扫码登录
          </n-button>
          <n-button v-if="status?.netease?.loggedIn" size="small" type="error" secondary @click="logoutNetease">
            退出登录
          </n-button>
        </n-space>

        <div v-if="neQr" class="qr-box">
          <img :src="neQr.img" class="qr-img" alt="NetEase QR" />
          <div style="flex: 1; min-width: 160px; font-size: 12.5px; line-height: 1.65">
            <strong>请用手机「网易云音乐」扫一扫</strong>
            <div style="opacity: 0.7; margin-top: 4px">{{ nePollText }}</div>
          </div>
        </div>

        <n-collapse style="margin-top: 10px">
          <n-collapse-item title="高级：手动粘贴 MUSIC_U Cookie" name="ne-cookie">
            <n-space>
              <n-input v-model:value="neCookie" type="password" size="small" placeholder="MUSIC_U=... 或完整 Cookie" style="width: 280px" />
              <n-button size="small" secondary @click="saveNeteaseCookie">保存 Cookie</n-button>
            </n-space>
          </n-collapse-item>
        </n-collapse>
      </n-card>
    </div>

    <!-- Qobuz Multi-Account Pool -->
    <n-card title="🎯 Qobuz · Studio 多账号防封轮询池" size="small">
      <template #header-extra>
        <n-space align="center">
          <n-tag :type="qobuzAccounts.length ? 'success' : 'default'" size="small" round :bordered="false">
            {{ qobuzAccounts.length ? `✓ ${status?.qobuz?.activeCount ?? 0} / ${qobuzAccounts.length} 处于启用状态` : "未配置号池" }}
          </n-tag>
          <n-tag
            v-if="(status?.qobuz?.activeRegions?.length ?? 0) > 1"
            type="info"
            size="small"
            round
            :bordered="false"
          >
            🌐 多区联合检索 ({{ status?.qobuz?.activeRegions?.join(" / ") }})
          </n-tag>
          <n-button v-if="qobuzAccounts.length" size="tiny" secondary :loading="loading" @click="loadStatus">刷新全部订阅记录</n-button>
          <n-button v-if="hasDeadQobuz" size="tiny" secondary type="warning" @click="purgeDeadQobuz">清理失效号</n-button>
          <n-button v-if="qobuzAccounts.length" size="tiny" secondary type="error" @click="clearQobuzPool">清空号池</n-button>
        </n-space>
      </template>

      <n-data-table
        v-if="qobuzAccounts.length"
        :row-key="(r: QobuzAccountItem) => r.id"
        :scroll-x="1120"
        :columns="qobuzColumns"
        :data="qobuzAccounts"
        size="small"
        :bordered="false"
        :pagination="false"
        style="margin-bottom: 14px"
      />

      <p v-if="qobuzAccounts.length" style="font-size:12px;opacity:.75">
        刷新全部仅读取本机保存的订阅记录。单独检测会更新该账号的订阅记录，未返回的信息显示为未知。停用保留账号并暂停使用，删除仅移除本系统中的账号。
      </p>
      <div class="qobuz-add-box">
        <n-space justify="space-between" align="center" wrap style="margin-bottom: 8px">
          <strong style="font-size: 13px; color: #e5b869">➕ 添加 Qobuz 账号入池（支持每行一个批量粘贴）</strong>
          <n-space :size="8">
            <n-button
              tag="a"
              size="tiny"
              secondary
              href="https://www.qobuz.com/signin/oauth?ext_app_id=798273057&redirect_url=https%3A%2F%2Fplay.qobuz.com%2Fdiscover"
              target="_blank"
            >
              1. 打开 Qobuz 登录 ↗
            </n-button>
            <n-button size="tiny" secondary @click="copyQobuzExtractor">2. 复制 Console 提取命令</n-button>
          </n-space>
        </n-space>
        <n-space vertical :size="8">
          <n-input
            v-model:value="qobuzTokenInput"
            type="textarea"
            :rows="3"
            placeholder="在此粘贴 localuser JSON 或 X-User-Auth-Token（支持每行一个批量导入，不会覆盖已有账号）"
          />
          <n-space justify="end">
            <n-button type="primary" :loading="addingQobuz" @click="addQobuzAccounts">+ 验证并加入轮询池</n-button>
          </n-space>
        </n-space>
      </div>
    </n-card>
  </div>
</template>

<script setup lang="ts">
import { computed, h, onMounted, onUnmounted, reactive, ref } from "vue";
import {
  NAlert,
  NButton,
  NCard,
  NCheckbox,
  NCollapse,
  NCollapseItem,
  NDataTable,
  NInput,
  NSpace,
  NSwitch,
  NTag,
  useDialog,
  useMessage,
  type DataTableColumns,
} from "naive-ui";
import { callControl } from "../api/client";
import { useAdminStore } from "../stores/admin";
import type { ProxyScopes, QobuzAccountItem, StreamingStatus } from "../types/api";

const store = useAdminStore();
const message = useMessage();
const dialog = useDialog();

const loading = ref(false);
const status = ref<StreamingStatus | null>(store.overview?.streaming ?? null);

// Proxy
const proxyEnabled = ref(false);
const proxyUrl = ref("");
const proxyScopes = reactive<ProxyScopes>({
  tidal: true,
  qobuz: true,
  netease: false,
  lyrics: false,
  ai: false,
});
const testingProxy = ref(false);
const savingProxy = ref(false);
const proxyMsg = ref<{ ok: boolean; text: string } | null>(null);

const activeScopeSummary = computed(() => {
  const names: string[] = [];
  if (proxyScopes.tidal) names.push("TIDAL");
  if (proxyScopes.qobuz) names.push("Qobuz");
  if (proxyScopes.netease) names.push("网易云");
  if (proxyScopes.lyrics) names.push("歌词");
  if (proxyScopes.ai) names.push("AI");
  return names.length ? names.join(" · ") : "未勾选（全部直连）";
});

function applyScopePreset(preset: "qobuz-only" | "tidal-only" | "overseas" | "all") {
  if (preset === "qobuz-only") {
    Object.assign(proxyScopes, { tidal: false, qobuz: true, netease: false, lyrics: false, ai: false });
  } else if (preset === "tidal-only") {
    Object.assign(proxyScopes, { tidal: true, qobuz: false, netease: false, lyrics: false, ai: false });
  } else if (preset === "overseas") {
    Object.assign(proxyScopes, { tidal: true, qobuz: true, netease: false, lyrics: false, ai: false });
  } else {
    Object.assign(proxyScopes, { tidal: true, qobuz: true, netease: true, lyrics: true, ai: true });
  }
}

// TIDAL
const tidalStarting = ref(false);
const tidalDevice = ref<{ verificationUri: string; userCode: string } | null>(null);
const tidalQrTs = ref(Date.now());
const tidalPollText = ref("");
const tidalAccess = ref("");
const tidalRefresh = ref("");
let tidalTimer: ReturnType<typeof setInterval> | null = null;

// NetEase
const neStarting = ref(false);
const neQr = ref<{ img: string } | null>(null);
const nePollText = ref("");
const neCookie = ref("");
let neTimer: ReturnType<typeof setInterval> | null = null;

// Qobuz
const qobuzTokenInput = ref("");
const addingQobuz = ref(false);

const qobuzAccounts = computed(() => status.value?.qobuz?.accounts ?? []);
const hasDeadQobuz = computed(() => qobuzAccounts.value.some((a) => !a.disabled && a.status && !["active", "cooldown"].includes(a.status)));

const checkingId = ref("");
const checks = reactive(new Map<string, { state: string; time: string }>());
const checkLabels: Record<string, string> = {
  reachable: "资料可访问", unauthorized: "授权失效，请重新登录", blocked: "平台确认封禁（USER_BLOCKED）",
  forbidden: "访问被拒，无法确认封禁", limited: "请求受限，稍后再试", unavailable: "服务暂不可用",
  unknown: "未能确认账号", incomplete: "缺少账号信息", cooldown: "冷却中，暂不检测",
  timeout: "查询超时", network: "连接失败", failed: "检测失败",
};

async function checkAccount(id: string) {
  if (!id || checkingId.value) return;
  checkingId.value = id;
  try {
    const result = await callControl<{ state: string; checkedAt: number }>("streaming-auth", {
      action: "qobuz-account-status", accountId: id,
    });
    if (!Number.isFinite(result.checkedAt)) throw new Error("服务器不支持账号检测");
    if (result.state === "reachable") await loadStatus();
    checks.set(id, { state: result.state, time: new Date(result.checkedAt * 1000).toLocaleString() });
  } catch (err) {
    checks.set(id, { state: "failed", time: new Date().toLocaleString() });
    message.error(err instanceof Error ? err.message : "账号检测失败");
  } finally {
    checkingId.value = "";
  }
}

const qobuzColumns: DataTableColumns<QobuzAccountItem> = [
  { title: "#", key: "idx", width: 45, render: (_r, i) => `#${i + 1}` },
  {
    title: "账号",
    key: "name",
    render: (r) =>
      h("div", [
        h("strong", r.name || r.id),
        h("div", { style: "font-size:11.5px; opacity:0.65" }, `${r.label || "套餐未知"} · ${r.country || "-"} ${r.hires ? "· Hi-Res" : ""}`),
      ]),
  },
  {
    title: "号池状态",
    key: "status",
    width: 110,
    render: (r) => {
      if (r.disabled) return "已停用";
      const ok = r.status === "active";
      return h(
        NTag,
        { size: "tiny", type: ok ? "success" : "warning", bordered: false },
        { default: () => (ok ? "正常" : r.cooldownLeft > 0 ? `冷却 ${r.cooldownLeft}s` : r.status === "expired" ? "授权已过期" : r.status === "blocked" ? "曾被限制" : "待确认") }
      );
    },
  },
  {
    title: "会员状态 / 到期时间", key: "subscription", width: 205,
    render: (r) => {
      const sub = r.subscription;
      if (!sub) return "暂无记录";
      const raw = sub.end || "";
      const dateOnly = /^\d{4}-\d{2}-\d{2}$/.test(raw);
      const ms = /^\d{10}(?:\d{3})?$/.test(raw)
        ? Number(raw) * (raw.length === 10 ? 1000 : 1)
        : Date.parse(dateOnly ? raw + "T00:00:00" : raw);
      const end = Number.isFinite(ms) ? (dateOnly ? raw : new Date(ms).toLocaleString()) : "到期时间未知";
      const deadline = new Date(ms);
      if (dateOnly) deadline.setDate(deadline.getDate() + 1);
      const passed = deadline.getTime() <= Date.now();
      const label = sub.state === "已到期" ? "会员已到期"
        : passed ? "到期日已过，请核实续费"
        : sub.state === "未知" && Number.isFinite(ms) ? "未到记录期限" : sub.state;
      return h("div", [h("div", label + " · " + end),
        h("small", "记录于 " + new Date(sub.at * 1000).toLocaleString())]);
    },
  },
  {
    title: "最近检测", key: "health", width: 175,
    render: (r) => {
      if (checkingId.value === r.id) return "检测中…";
      const check = checks.get(r.id);
      if (!check) return "未检测";
      return h("div", [
        h(NTag, { size: "small", type: check.state === "reachable" ? "success" : "warning", bordered: false },
          { default: () => checkLabels[check.state] || checkLabels.unknown }),
        h("div", { style: "font-size:12px;opacity:.7;margin-top:4px" }, check.time),
      ]);
    },
  },
  { title: "已调用", key: "usedCount", width: 80, render: (r) => `${r.usedCount ?? 0} 次` },
  {
    title: "备注 / 错误",
    key: "lastError",
    ellipsis: { tooltip: true },
    render: (r) => r.lastError || "-",
  },
  {
    title: "操作",
    key: "actions",
    width: 198, fixed: "right",
    render: (r) => h(NSpace, { size: 6 }, { default: () => [
      h(NButton, { size: "tiny", secondary: true, type: "primary", loading: checkingId.value === r.id,
        disabled: !!r.disabled || !!checkingId.value || !r.id, onClick: () => checkAccount(r.id) }, { default: () => "检测" }),
      h(NButton, { size: "tiny", secondary: true, type: "error", disabled: !!checkingId.value,
        onClick: () => toggleAccount(r) }, { default: () => r.disabled ? "恢复" : "停用" }),
      h(NButton, { size: "tiny", secondary: true, type: "error", disabled: !!checkingId.value,
        onClick: () => dialog.warning({
          title: "删除 Qobuz 账号",
          content: `确定从本系统删除 ${r.name || r.id}？重新使用需要再次添加。不会注销 Qobuz 账号或取消订阅。`,
          positiveText: "确认删除", negativeText: "取消",
          onPositiveClick: () => removeQobuzAccount(r.id),
        }) }, { default: () => "删除" }),
    ] }),
  },
];

function applyStatus(st: StreamingStatus) {
  status.value = st;
  proxyEnabled.value = Boolean(st.proxy?.enabled);
  proxyUrl.value = st.proxy?.url || "";
  const sc = st.proxy?.scopes;
  proxyScopes.tidal = sc?.tidal ?? true;
  proxyScopes.qobuz = sc?.qobuz ?? true;
  proxyScopes.netease = sc?.netease ?? false;
  proxyScopes.lyrics = sc?.lyrics ?? false;
  proxyScopes.ai = sc?.ai ?? false;
  if (st.tidal?.loggedIn) tidalDevice.value = null;
  if (st.netease?.loggedIn) neQr.value = null;
  if (store.overview) store.overview.streaming = st;
}

function stopPolls() {
  if (tidalTimer) { clearInterval(tidalTimer); tidalTimer = null; }
  if (neTimer) { clearInterval(neTimer); neTimer = null; }
}

async function loadStatus() {
  loading.value = true;
  try {
    const st = await callControl<StreamingStatus>("streaming-auth", { action: "status" });
    applyStatus(st);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "获取流媒体状态失败");
  } finally {
    loading.value = false;
  }
}

async function testProxy() {
  testingProxy.value = true;
  proxyMsg.value = null;
  try {
    const u = proxyUrl.value.trim();
    const res = await callControl<{
      proxy: string;
      results: Record<string, { ok: boolean; ms?: number; error?: string; via?: string }>;
    }>("streaming-auth", {
      action: "test-proxy",
      url: u,
      enabled: proxyEnabled.value || Boolean(u),
      scopes: { ...proxyScopes },
    });
    const parts = Object.entries(res.results || {}).map(([k, v]) => {
      const via = v.via === "proxy" ? "代理" : v.via === "direct" ? "直连" : "";
      const tag = via ? `(${via})` : "";
      return v.ok ? `${k}${tag}: ✓ ${v.ms}ms` : `${k}${tag}: ✕ ${v.error || "失败"}`;
    });
    const allOk = Object.values(res.results || {}).every((v) => v.ok);
    proxyMsg.value = { ok: allOk, text: `测试完成 (${res.proxy}) — ${parts.join(" | ")}` };
  } catch (err) {
    proxyMsg.value = { ok: false, text: err instanceof Error ? err.message : "代理测试失败" };
  } finally {
    testingProxy.value = false;
  }
}

async function saveProxy() {
  savingProxy.value = true;
  try {
    const u = proxyUrl.value.trim();
    if (u && !proxyEnabled.value) proxyEnabled.value = true;
    const res = await callControl<{ status: StreamingStatus }>("streaming-auth", {
      action: "save-proxy",
      enabled: proxyEnabled.value,
      url: u,
      scopes: { ...proxyScopes },
    });
    applyStatus(res.status);
    message.success(`代理设置已保存（${proxyEnabled.value ? activeScopeSummary.value : "全部直连"}）`);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "保存代理失败");
  } finally {
    savingProxy.value = false;
  }
}

async function startTidalDevice() {
  stopPolls();
  tidalStarting.value = true;
  try {
    const res = await callControl<{ verificationUri: string; userCode: string }>("streaming-auth", {
      action: "tidal-device-start",
    });
    tidalDevice.value = res;
    tidalQrTs.value = Date.now();
    tidalPollText.value = "请扫码或打开上方链接确认授权，自动检测中…";
    let tidalPolling = false;
    tidalTimer = setInterval(async () => {
      if (tidalPolling) return;
      tidalPolling = true;
      try {
        const p = await callControl<{ pending?: boolean; status?: StreamingStatus }>("streaming-auth", {
          action: "tidal-device-poll",
        });
        if (!tidalTimer) return;
        if (!p.pending && p.status) {
          stopPolls();
          applyStatus(p.status);
          message.success("TIDAL 账号授权成功！");
        }
      } catch (err) {
        if (!tidalTimer) return;
        stopPolls();
        tidalPollText.value = err instanceof Error ? err.message : "授权终止";
      } finally {
        tidalPolling = false;
      }
    }, 3500);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "获取 TIDAL 设备码失败");
  } finally {
    tidalStarting.value = false;
  }
}

async function saveTidalToken() {
  try {
    const res = await callControl<{ status: StreamingStatus }>("streaming-auth", {
      action: "tidal-token",
      accessToken: tidalAccess.value.trim(),
      refreshToken: tidalRefresh.value.trim(),
    });
    tidalAccess.value = "";
    tidalRefresh.value = "";
    applyStatus(res.status);
    message.success("TIDAL Token 登录成功");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "TIDAL 登录失败");
  }
}

async function logoutTidal() {
  const res = await callControl<{ status: StreamingStatus }>("streaming-auth", { action: "tidal-logout" });
  applyStatus(res.status);
  message.info("已退出 TIDAL 账号");
}

async function startNeteaseQr() {
  stopPolls();
  neStarting.value = true;
  try {
    const res = await callControl<{ qrImg?: string; qrUrl?: string }>("streaming-auth", { action: "netease-qr-start" });
    neQr.value = { img: res.qrImg || `/api/qr?data=${encodeURIComponent(res.qrUrl || "")}&t=${Date.now()}` };
    nePollText.value = "等待网易云音乐 App 扫码确认…";
    let nePolling = false;
    neTimer = setInterval(async () => {
      if (nePolling) return;
      nePolling = true;
      try {
        const p = await callControl<{ pending?: boolean; code?: number; status?: StreamingStatus }>("streaming-auth", {
          action: "netease-qr-poll",
        });
        if (!neTimer) return;
        if (!p.pending && p.status) {
          stopPolls();
          applyStatus(p.status);
          message.success("网易云扫码登录成功！");
        } else if (p.code === 802) {
          nePollText.value = "已扫码！请在手机点击确认登录…";
        }
      } catch (err) {
        if (!neTimer) return;
        stopPolls();
        nePollText.value = err instanceof Error ? err.message : "扫码失效";
      } finally {
        nePolling = false;
      }
    }, 2500);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "获取网易云二维码失败");
  } finally {
    neStarting.value = false;
  }
}

async function saveNeteaseCookie() {
  try {
    const res = await callControl<{ status: StreamingStatus }>("streaming-auth", {
      action: "netease-cookie",
      cookie: neCookie.value.trim(),
    });
    neCookie.value = "";
    applyStatus(res.status);
    message.success("网易云 Cookie 保存成功");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "Cookie 无效");
  }
}

async function logoutNetease() {
  const res = await callControl<{ status: StreamingStatus }>("streaming-auth", { action: "netease-logout" });
  applyStatus(res.status);
  message.info("已退出网易云账号");
}

async function copyQobuzExtractor() {
  const snippet =
    "if(location.hostname!=='play.qobuz.com'){location.href='https://www.qobuz.com/signin/oauth?ext_app_id=798273057&redirect_url=https%3A%2F%2Fplay.qobuz.com%2Fdiscover'}else{var _q=localStorage.getItem('localuser');if(_q){copy(_q);console.log('✅ 已复制 Qobuz localuser 凭证！')}else{location.href='https://www.qobuz.com/signin/oauth?ext_app_id=798273057&redirect_url=https%3A%2F%2Fplay.qobuz.com%2Fdiscover'}}";
  try {
    await navigator.clipboard.writeText(snippet);
    message.success("已复制智能提取命令！请到 play.qobuz.com 的 F12 Console 运行");
  } catch {
    qobuzTokenInput.value = snippet;
    message.info("已填入下方文本框，请手动复制");
  }
}

async function addQobuzAccounts() {
  if (!qobuzTokenInput.value.trim()) {
    message.warning("请先粘贴 localuser JSON 或 Token");
    return;
  }
  addingQobuz.value = true;
  try {
    const res = await callControl<{
      status?: StreamingStatus;
      addedCount?: number;
      updatedCount?: number;
      importedNames?: string[];
      partialErrors?: string[];
      resumedDownloads?: number;
    }>(
      "streaming-auth",
      { action: "qobuz-login", token: qobuzTokenInput.value.trim() }
    );
    checks.clear();
    qobuzTokenInput.value = "";
    if (res.status) {
      applyStatus(res.status);
    } else {
      await loadStatus();
    }
    const added = Number(res.addedCount ?? 0);
    const updated = Number(res.updatedCount ?? 0);
    const names = (res.importedNames || []).filter(Boolean).join("、");
    const suffix = names ? `（${names}）` : "";
    if (added > 0 && updated > 0) {
      message.success(`成功新增 ${added} 个、更新 ${updated} 个已有 Qobuz 账号${suffix}`);
    } else if (added === 0 && updated > 0) {
      message.info(`该 Qobuz 账号已在轮询池中${suffix}，已自动刷新最新凭证（未重复新增）`);
    } else {
      message.success(`成功导入 ${added || 1} 个 Qobuz 账号至轮询池${suffix}！`);
    }
    if (res.partialErrors?.length) {
      message.warning(`部分凭证导入失败：${res.partialErrors.join("；")}`);
    }
  } catch (err) {
    message.error(err instanceof Error ? err.message : "导入失败");
  } finally {
    addingQobuz.value = false;
  }
}

async function toggleAccount(r: QobuzAccountItem) {
  try {
    const res = await callControl<{ status: StreamingStatus }>("streaming-auth", {
      action: "qobuz-set-disabled", accountId: r.id, disabled: !r.disabled,
    });
    applyStatus(res.status);
    checks.delete(r.id);
    message.success(r.disabled ? "已恢复账号原有状态" : "已停用并保留账号");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "操作失败");
  }
}

async function removeQobuzAccount(id: string) {
  try {
    const res = await callControl<{ status: StreamingStatus }>("streaming-auth", {
      action: "qobuz-remove",
      accountId: id,
    });
    applyStatus(res.status);
    checks.delete(id);
    message.success("已从号池移除该账号");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "移除失败");
    return false;
  }
}

async function purgeDeadQobuz() {
  const res = await callControl<{ status: StreamingStatus }>("streaming-auth", {
    action: "qobuz-remove",
    accountId: "__dead__",
  });
  applyStatus(res.status);
  message.success("已清理所有失效/受限账号");
}

function clearQobuzPool() {
  dialog.warning({
    title: "清空 Qobuz 号池",
    content: "确定移除号池中的全部 Qobuz 账号吗？",
    positiveText: "确认清空",
    negativeText: "取消",
    onPositiveClick: async () => {
      const res = await callControl<{ status: StreamingStatus }>("streaming-auth", { action: "qobuz-logout" });
      applyStatus(res.status);
      message.info("已清空 Qobuz 号池");
    },
  });
}

onMounted(() => loadStatus());
onUnmounted(() => stopPolls());
</script>

<style scoped>
.qr-box {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
  padding: 12px;
  border-radius: 10px;
  background: rgba(128, 128, 128, 0.08);
  border: 1px solid rgba(128, 128, 128, 0.16);
}
.qr-img {
  width: 126px;
  height: 126px;
  background: #ffffff;
  padding: 6px;
  border-radius: 8px;
  object-fit: contain;
}
.qobuz-add-box {
  padding: 14px;
  border-radius: 10px;
  background: rgba(229, 184, 105, 0.05);
  border: 1px dashed rgba(229, 184, 105, 0.35);
}
.proxy-scopes-box {
  margin-top: 12px;
  padding: 10px 12px;
  border-radius: 10px;
  background: rgba(128, 128, 128, 0.06);
  border: 1px solid rgba(128, 128, 128, 0.14);
}
.proxy-scopes-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}
.proxy-scopes-title {
  font-size: 12.5px;
  font-weight: 600;
  opacity: 0.78;
}
.proxy-scopes-grid {
  display: flex;
  flex-wrap: wrap;
  gap: 10px 18px;
  align-items: center;
}
.scope-hint {
  margin-left: 5px;
  font-size: 11.5px;
  opacity: 0.62;
}
</style>
