<template>
  <n-card title="完整备份与 QNAP 迁移" size="small" style="margin-bottom:16px">
    <n-space vertical>
      <div>在线导出曲库、账号、服务配置和封面。音乐文件另行挂载，恢复后需要重新登录。</div>
      <n-checkbox v-model:checked="qnap" :disabled="busy">将备份中的 WebDAV 音源 /115/… 转为容器本地路径 /music/…</n-checkbox>
      <div>备份含私人数据和服务凭据，请仅在可信设备上保存。云端音源不会改变。</div>
      <n-space align="center">
        <n-input v-model:value="password" :disabled="busy" type="password" placeholder="再次输入管理员密码" autocomplete="current-password" />
        <n-button type="primary" :disabled="!password" :loading="busy" @click="download">下载完整备份</n-button>
        <n-button v-if="busy" @click="controller?.abort()">取消</n-button>
        <span v-if="busy">已接收 {{ fmtBytes(received) }}，请保持页面打开</span>
      </n-space>
    </n-space>
  </n-card>
</template>
<script setup lang="ts">
import { ref, onBeforeUnmount } from "vue";
import { NCard, NCheckbox, NSpace, NButton, NInput, useMessage } from "naive-ui";
import { readStoredToken } from "../api/client";
import { fmtBytes } from "../utils/format";

const password = ref("");
const qnap = ref(false);
const busy = ref(false);
const received = ref(0);
const message = useMessage();
let controller: AbortController | undefined;
onBeforeUnmount(() => controller?.abort());

async function download() {
  if (busy.value || !password.value) return;
  busy.value = true;
  received.value = 0;
  controller = new AbortController();
  const { signal } = controller;
  const name = `listening-room-${qnap.value ? "qnap" : "original"}-${Date.now()}.tar.gz`;
  try {
    const picker = (window as Window & {
      showSaveFilePicker?: (options: { suggestedName: string }) => Promise<FileSystemFileHandle>
    }).showSaveFilePicker;
    const token = readStoredToken();
    const headers: Record<string, string> = {
      "Content-Type": "application/json",
      "X-Backup-Request": "1",
      ...(token ? { Authorization: "Bearer " + token } : {}),
    };
    if (picker) {
      const file = await picker.call(window, { suggestedName: name });
      const body = JSON.stringify({ password: password.value, qnap: qnap.value });
      password.value = "";
      const res = await fetch("/admin/api/full-backup", {
        method: "POST", signal, body, credentials: "same-origin", headers,
      });
      if (!res.ok || !res.body || !res.headers.get("Content-Type")?.includes("application/gzip")) {
        throw new Error((await res.json().catch(() => ({}))).error || "服务暂不支持完整备份");
      }
      const stream = res.body.pipeThrough(new TransformStream<Uint8Array, Uint8Array>({
        transform(chunk, ctl) { received.value += chunk.length; ctl.enqueue(chunk); }
      }));
      await stream.pipeTo(await file.createWritable(), { signal });
      message.success("完整备份已生成");
    } else {
      // LAN HTTP / Firefox / Safari fallback: obtain a short-lived one-time ticket
      // and stream directly to disk via the browser's native download manager (zero RAM Blob).
      const body = JSON.stringify({ password: password.value, qnap: qnap.value, mode: "ticket", filename: name });
      password.value = "";
      const res = await fetch("/admin/api/full-backup", {
        method: "POST", signal, body, credentials: "same-origin", headers,
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok || typeof data.ticket !== "string" || !data.ticket) {
        throw new Error(data.error || "服务暂不支持完整备份");
      }
      const a = document.createElement("a");
      a.href = `/admin/api/full-backup?ticket=${encodeURIComponent(data.ticket)}`;
      a.download = name;
      a.rel = "noreferrer";
      document.body.appendChild(a);
      a.click();
      a.remove();
      message.success("已启动浏览器流式下载，请在下载管理器查看进度");
    }
  } catch (error) {
    if (!(error instanceof DOMException && error.name === "AbortError"))
      message.error(error instanceof Error ? error.message : "备份中断，请重试");
  } finally {
    controller.abort();
    busy.value = false;
    password.value = "";
  }
}
</script>
