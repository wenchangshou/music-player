<template>
  <n-card v-if="s" class="update-card" size="small">
    <div class="heading">
      <h3>QNAP 系统升级</h3>
      <n-tag size="small" :type="tone" :bordered="false" role="status">{{ label }}</n-tag>
    </div>
    <div class="details">
      <span>当前版本 {{ s.currentVersion }}</span>
      <span v-if="s.version && s.version !== s.currentVersion">目标版本 {{ s.version }}</span>
      <span v-if="s.lastChecked">上次检查 {{ fmtDateTime(s.lastChecked) }}</span>
    </div>
    <template v-if="updates.installed">
      <p>已升级到 {{ updates.installed }}。刷新页面以加载新版管理后台。</p>
      <n-button type="primary" @click="reload">刷新页面</n-button>
    </template>
    <template v-else-if="updates.installing">
      <n-alert v-if="updates.longWait" type="warning" :bordered="false" role="status">
        已有 3 分钟未能连接。曲库较大时，升级前备份可能需要更久。请在 Container Station 查看容器日志，暂时不要重启容器。页面会继续自动重连。
      </n-alert>
      <p v-else role="status">{{ updates.offline ? '正在等待服务重新连接…' : '正在切换版本并检查服务，请勿关闭容器。' }}</p>
    </template>
    <template v-else>
      <p v-if="s.notes && s.version !== s.currentVersion" class="notes">{{ s.notes }}</p>
      <template v-if="s.state === 'downloading'">
        <n-progress v-if="s.size && s.size > 0" type="line" :percentage="percent" :height="7" />
        <span class="details">{{ fmtBytes(s.downloaded) }}{{ s.size ? ' / ' + fmtBytes(s.size) : ' 已下载' }}</span>
      </template>
      <p v-if="s.message">{{ s.message }}</p>
      <p v-else-if="s.state === 'incompatible'">此版本需要更新容器镜像，请在 Container Station 中手动升级。</p>
      <p v-else-if="s.state === 'rollback'">新版未通过启动检查，已回退至 {{ s.currentVersion }}。</p>
      <p v-if="s.state === 'ready' && !updates.ready">更新包信息不完整，请重新检查。</p>
      <p v-if="updates.ready">
        更新包已通过签名验证{{ s.size ? '（' + fmtBytes(s.size) + '）' : '' }}。点击升级后，听音室服务会短暂重启。
      </p>
      <p v-else-if="!updates.checking" class="details">每 6 小时自动检查并下载验证。只有管理员点击升级后才会安装。</p>
      <n-alert v-if="updates.ready && s.busy" type="warning" :bordered="false">
        {{ s.busyReason || '服务正忙，请等当前任务结束后再升级。' }}
      </n-alert>
      <p v-if="updates.error || updates.offline" role="alert">{{ updates.error || '暂时无法读取状态，正在重新连接…' }}</p>
      <div class="actions">
        <n-button v-if="updates.ready" type="primary" :disabled="!updates.canUpgrade" @click="updates.upgrade">
          升级到 {{ s.version }}
        </n-button>
        <n-button v-if="updates.offline" secondary @click="updates.refresh">刷新状态</n-button>
        <n-button v-else secondary :loading="updates.posting === 'check' || updates.checking"
                  :disabled="!!updates.posting || updates.checking" @click="updates.check">
          {{ updates.checking ? label : '立即检查' }}
        </n-button>
      </div>
    </template>
  </n-card>
</template>

<script setup lang="ts">
import { computed } from "vue";
import { NAlert, NButton, NCard, NProgress, NTag } from "naive-ui";
import { useQnapUpdate } from "../stores/qnapUpdate";
import { fmtBytes, fmtDateTime } from "../utils/format";

const updates = useQnapUpdate();
const s = computed(() => updates.info);
const states = {
  idle: "等待检查", unpublished: "等待发布", checking: "正在检查", downloading: "正在下载", verifying: "正在验签",
  ready: "更新就绪", installing: "正在升级", rollback: "已回退", error: "更新失败", incompatible: "需要更新镜像",
};
const label = computed(() => {
  if (updates.installed) return "升级成功";
  if (updates.longWait) return "等待重连";
  if (updates.installing) return "正在升级";
  if (updates.offline) return "正在重连";
  if (s.value?.state === "idle" && s.value.lastChecked) return "已是最新版本";
  return s.value ? states[s.value.state] || "状态未知" : "";
});
const tone = computed(() => {
  if (updates.installed) return "success";
  if (updates.longWait) return "warning";
  if (updates.installing) return "info";
  if (updates.offline || s.value?.state === "error") return "error";
  if (updates.ready) return "success";
  if (s.value?.state === "rollback" || s.value?.state === "incompatible") return "warning";
  return "default";
});
const percent = computed(() => Math.min(100, Math.max(0,
  Math.floor(100 * (s.value?.downloaded || 0) / (s.value?.size || 1)))));
function reload() { window.location.reload(); }
</script>

<style scoped>
.update-card { margin-bottom: 16px; overflow-wrap: anywhere; }
.heading, .details, .actions { display: flex; flex-wrap: wrap; gap: 6px 12px; align-items: center; }
h3 { margin: 0; font-size: 16px; }
.details { margin: 6px 0 10px; font-size: 13px; opacity: .76; }
p { margin: 10px 0; }
.notes { white-space: pre-line; max-height: 12em; overflow-y: auto; }
.actions { margin-top: 12px; gap: 8px; }
</style>
