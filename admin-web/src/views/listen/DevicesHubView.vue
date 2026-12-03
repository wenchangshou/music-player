<template>
  <div>
    <div class="page-header">
      <div>
        <h2>📡 多端云控中枢 & Android OTA</h2>
        <p>统一单点登录（SSO）下的全部在线设备，可一键远程控制播放、跨端接力续播，并直接下载最新版 Android 安装包。</p>
      </div>
      <n-space>
        <n-button tag="a" href="/" type="primary" size="small">🎧 打开听音室（本浏览器 / 遥控设备）</n-button>
        <n-button secondary size="small" :loading="loading" @click="loadAll">刷新在线设备</n-button>
      </n-space>
    </div>

    <!-- Android OTA Distribution Card -->
    <n-card v-if="ota" title="📱 Android 客户端最新 OTA 发布" size="small" style="margin-bottom: 16px">
      <div style="display: flex; align-items: center; justify-content: space-between; gap: 14px; flex-wrap: wrap">
        <div>
          <n-space align="center" :size="8">
            <strong style="font-size: 15px">听音室 Android v{{ ota.versionName }}</strong>
            <n-tag size="small" type="success" :bordered="false" round>versionCode {{ ota.versionCode }}</n-tag>
            <span v-if="ota.size" style="font-size: 12px; opacity: 0.65">{{ fmtBytes(ota.size) }}</span>
          </n-space>
          <div v-if="ota.notes" style="font-size: 12.5px; opacity: 0.78; margin-top: 6px">{{ ota.notes }}</div>
        </div>
        <n-button
          tag="a"
          :href="`/updates/android/apk?version=${ota.versionCode}&sha256=${ota.sha256}`"
          type="primary"
          size="small"
        >
          ⬇ 下载 APK 安装包
        </n-button>
      </div>
    </n-card>

    <!-- Connected Devices under Unified SSO -->
    <n-card :title="adminStore.username ? `我的终端设备（${adminStore.username}）` : '我的终端设备'" size="small">
      <template #header-extra>
        <n-tag size="small" round :bordered="false">仅显示当前登录账号的设备</n-tag>
      </template>
      <div v-if="!devices.length" style="padding: 20px 0; font-size: 13px; opacity: 0.65">
        当前账号下暂无其他在线播放终端（手机 App 或桌面端登录同一账号后会自动在此出现）。
      </div>
      <div v-else class="dev-grid">
        <div v-for="d in devices" :key="d.id" class="dev-card">
          <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 8px">
            <strong style="font-size: 14px">{{ d.name }}</strong>
            <n-tag size="tiny" :type="d.online ? 'success' : 'default'" round :bordered="false">
              {{ d.online ? "● 在线" : "离线" }}
            </n-tag>
          </div>
          <div style="font-size: 12px; opacity: 0.68; margin-bottom: 10px">
            平台：{{ d.platform }} · {{ d.version ? `v${d.version}` : "已连接" }}
            <span v-if="d.mirror?.tracks"> · 曲库 {{ d.mirror.tracks }} 首</span>
          </div>
          <div v-if="d.nowPlaying?.title" class="dev-np">
            {{ d.nowPlaying.playing ? "▶" : "⏸" }} {{ d.nowPlaying.title }}
            <span v-if="d.nowPlaying.artist"> — {{ d.nowPlaying.artist }}</span>
          </div>
          <n-space v-if="d.online" :size="6" style="margin-top: 10px">
            <n-button size="tiny" secondary @click="sendCmd(d.id, 'previous')">⏮ 上一首</n-button>
            <n-button size="tiny" type="primary" secondary @click="sendCmd(d.id, 'toggle')">⏯ 播放/暂停</n-button>
            <n-button size="tiny" secondary @click="sendCmd(d.id, 'next')">⏭ 下一首</n-button>
          </n-space>
        </div>
      </div>
    </n-card>
  </div>
</template>

<script setup lang="ts">
import { onMounted, ref, watch } from "vue";
import { NButton, NCard, NSpace, NTag, useMessage } from "naive-ui";
import { callDeviceControl, fetchAndroidOtaLatest, fetchRelayDevices } from "../../api/client";
import { useAdminStore } from "../../stores/admin";
import { fmtBytes } from "../../utils/format";

const adminStore = useAdminStore();

interface RelayDeviceItem {
  id: string;
  name: string;
  platform: string;
  online: boolean;
  version?: string;
  nowPlaying?: { title?: string; artist?: string; playing?: boolean } | null;
  mirror?: { tracks?: number; albums?: number };
}

interface OtaManifest {
  versionCode: number;
  versionName: string;
  sha256: string;
  size?: number;
  notes?: string;
}

const message = useMessage();
const loading = ref(false);
const devices = ref<RelayDeviceItem[]>([]);
const ota = ref<OtaManifest | null>(null);

async function loadAll() {
  loading.value = true;
  try {
    const [devRes, otaRes] = await Promise.all([
      fetchRelayDevices<{ devices: RelayDeviceItem[] }>(),
      fetchAndroidOtaLatest<OtaManifest>(),
    ]);
    devices.value = devRes.devices || [];
    ota.value = otaRes;
  } catch (err) {
    message.error(err instanceof Error ? err.message : "加载设备列表失败");
  } finally {
    loading.value = false;
  }
}

async function sendCmd(deviceId: string, op: string) {
  try {
    await callDeviceControl(deviceId, op);
    message.success("已向远程终端发送控制指令");
    setTimeout(loadAll, 800);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "远程控制失败");
  }
}

watch(
  () => adminStore.username,
  (u) => {
    devices.value = [];
    if (u) void loadAll();
  }
);

onMounted(() => {
  void loadAll();
});
</script>

<style scoped>
.dev-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(280px, 1fr));
  gap: 12px;
}
.dev-card {
  padding: 14px;
  border-radius: 12px;
  background: rgba(128, 128, 128, 0.06);
  border: 1px solid rgba(128, 128, 128, 0.14);
}
.dev-np {
  padding: 6px 10px;
  border-radius: 8px;
  background: rgba(229, 184, 105, 0.12);
  font-size: 12.5px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
</style>
