<template>
  <n-card title="从完整备份恢复" size="small" style="margin-bottom:16px">
    <n-space vertical>
      <div>选择可信的 QNAP.tar.gz 或听音室完整备份，不用解压。上传校验期间仍可使用当前曲库。</div>
      <input type="file" accept=".gz,.tgz" :disabled="!!stage" @change="select" />
      <n-checkbox v-model:checked="convert" :disabled="!!stage">把 /115/ 下的 WebDAV 音源改为 /music/ 下的本地目录</n-checkbox>
      <n-space v-if="!stage" align="center">
        <n-input v-model:value="password" type="password" placeholder="当前管理员密码" autocomplete="current-password" />
        <n-button type="primary" :disabled="!file || !password" @click="upload">上传并校验</n-button>
      </n-space>
      <n-progress v-if="stage === 'upload'" type="line" :percentage="progress" />
      <span v-if="stage === 'upload'" style="font-size:12.5px; opacity:0.8">
        已上传 {{ fmtBytes(sentBytes) }} / {{ fmtBytes(totalBytes) }}
        <template v-if="speedBps > 0"> · {{ fmtBytes(speedBps) }}/s · 预计剩余 {{ etaText }}</template>
      </span>
      <span v-if="stage === 'check'">正在检查数据库、配置和封面，请保持页面打开…</span>
      <n-alert v-if="preview && stage === 'ready'" title="请核对恢复内容" :type="preview.missing.length ? 'warning' : 'info'">
        <div>{{ preview.tracks }} 首曲目 · {{ preview.sources }} 个音源（本地 {{ preview.local }} 个）· {{ preview.users }} 个账号 · {{ preview.covers }} 个图片文件</div>
        <div v-if="preview.missing.length">以下目录未挂载或无法访问，相关音乐可能无法播放。</div>
        <div v-for="path in preview.missing" :key="path" style="overflow-wrap:anywhere">{{ path }}</div>
        <p>恢复将切换曲库、账号和服务配置，保留旧数据目录。服务将短暂重启，所有设备需用备份中的账号重新登录。音乐文件保持不变。</p>
        <n-checkbox v-model:checked="confirmed">我知道备份中的管理员密码，确认切换到此版本</n-checkbox>
      </n-alert>
      <n-space v-if="stage && stage !== 'restart'">
        <n-button v-if="stage === 'ready'" type="error" :disabled="!confirmed" @click="apply">确认恢复并重启</n-button>
        <n-button @click="cancel">取消恢复</n-button>
      </n-space>
      <n-alert v-if="stage === 'restart'" type="info">正在重启并确认新曲库，完成后将自动返回登录页…</n-alert>
      <n-alert v-if="error" type="error">{{ error }}</n-alert>
    </n-space>
  </n-card>
</template>
<script setup lang="ts">
import { computed, ref, onBeforeUnmount } from "vue";
import { NCard, NButton, NCheckbox, NInput, NSpace, NProgress, NAlert } from "naive-ui";
import { readStoredToken, saveStoredToken } from "../api/client";
import { fmtBytes } from "../utils/format";

interface Preview { tracks:number; users:number; covers:number; sources:number; local:number; missing:string[] }
const stage = ref<""|"upload"|"check"|"ready"|"restart">("");
const preview = ref<Preview>();
const file = ref<File>();
const password = ref("");
const convert = ref(false);
const confirmed = ref(false);
const progress = ref(0);
const sentBytes = ref(0);
const totalBytes = ref(0);
const speedBps = ref(0);
const error = ref("");
let id = "";
let controller = new AbortController();
const wait = (ms = 1500) => new Promise(resolve => setTimeout(resolve, ms));

const etaText = computed(() => {
  if (speedBps.value <= 0 || sentBytes.value >= totalBytes.value) return "即将完成";
  const sec = Math.max(1, Math.round((totalBytes.value - sentBytes.value) / speedBps.value));
  return sec >= 60 ? `${Math.floor(sec / 60)} 分 ${sec % 60} 秒` : `${sec} 秒`;
});

function onBeforeUnload(e: BeforeUnloadEvent) {
  if (stage.value === "upload" || stage.value === "check" || stage.value === "restart") {
    e.preventDefault();
    e.returnValue = "";
  }
}
window.addEventListener("beforeunload", onBeforeUnload);

function select(e:Event) {
  file.value = (e.target as HTMLInputElement).files?.[0];
  error.value = "";
}
async function send(action:string, data:object = {}, offset=0) {
  const token = readStoredToken();
  const binary = data instanceof Blob;
  const res = await fetch("/admin/api/restore?action=" + action, {
    method:"POST", credentials:"same-origin", signal:action === "cancel" ? undefined : controller.signal,
    headers:{"Content-Type":binary ? "application/octet-stream" : "application/json",
      "X-Restore-Request":"1","X-Restore-Id":id,"X-Offset":String(offset),
      ...(token ? {Authorization:"Bearer "+token} : {})},
    body:binary ? data : JSON.stringify(data)
  });
  const result = await res.json().catch(() => null);
  if (!res.ok || !result) {
    const err = new Error(result?.error || "恢复请求失败，请检查镜像版本及网络") as Error & { status?: number };
    err.status = res.status;
    throw err;
  }
  return result;
}
function cancel() {
  controller.abort();
  if (id) void send("cancel").catch(() => {});
  id = "";
  confirmed.value = false;
  preview.value = undefined;
  password.value = "";
  sentBytes.value = 0;
  totalBytes.value = 0;
  speedBps.value = 0;
  stage.value = "";
}
onBeforeUnmount(() => {
  window.removeEventListener("beforeunload", onBeforeUnload);
  if (stage.value !== "restart") cancel();
});
async function upload() {
  const f = file.value;
  if (!f || stage.value) return;
  error.value = "";
  progress.value = 0;
  sentBytes.value = 0;
  totalBytes.value = f.size;
  speedBps.value = 0;
  stage.value = "upload";
  controller = new AbortController();
  const signal = controller.signal;
  const startedAt = Date.now();
  try {
    const start = send("start",{size:f.size,password:password.value});
    password.value = "";
    const result = await start;
    if (signal.aborted) return;
    id = result.id;
    const step = 3 * 1024 * 1024;
    for (let pos = 0; pos < f.size; pos += step) {
      if (signal.aborted) return;
      const chunk = f.slice(pos,pos+step);
      let attempt = 0;
      while (true) {
        try {
          await send("chunk", chunk, pos);
          break;
        } catch (err) {
          if (signal.aborted) throw err;
          const status = (err as { status?: number })?.status ?? 0;
          attempt++;
          if (attempt >= 3 || (status >= 400 && status < 500)) throw err;
          await wait(1000 * attempt);
        }
      }
      sentBytes.value = pos + chunk.size;
      const elapsedSec = Math.max(0.2, (Date.now() - startedAt) / 1000);
      speedBps.value = Math.round(sentBytes.value / elapsedSec);
      progress.value = Math.floor(100 * sentBytes.value / f.size);
    }
    if (signal.aborted) return;
    stage.value = "check";
    await send("inspect",{qnap:convert.value});
    while (!signal.aborted) {
      await wait();
      if (signal.aborted) return;
      const data = await send("status");
      if (!data.checking) {
        preview.value = data;
        stage.value = "ready";
        return;
      }
    }
  } catch (e) {
    if (!signal.aborted) { cancel(); error.value = e instanceof Error ? e.message : "上传失败"; }
  }
}
async function apply() {
  if (stage.value !== "ready" || !confirmed.value) return;
  stage.value = "restart";
  try {
    await send("apply",{confirm:true});
    for (let n=0;n<80;n++) {
      await wait();
      try {
        const res = await fetch("/health",{cache:"no-store",headers:{"X-Restore-Id":id},signal:AbortSignal.timeout(3000)});
        if (res.headers.get("X-Restore-Active") === "1") {
          saveStoredToken("");
          window.location.reload();
          return;
        }
      } catch { /* connection closes briefly during restart */ }
    }
    throw new Error("尚未确认新曲库已启动，请检查容器日志后刷新页面。");
  } catch(e) {
    error.value = e instanceof Error ? e.message : "未确认恢复状态，请刷新页面检查";
    cancel();
  }
}
</script>
