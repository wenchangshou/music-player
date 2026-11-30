<template>
  <n-modal
    v-model:show="player.peqModalOpen"
    preset="card"
    title="🎛️ 10 段参数均衡器 (PEQ · 云端同步)"
    style="width: 680px; max-width: 95vw"
  >
    <div style="display: flex; align-items: center; justify-content: space-between; margin-bottom: 12px; gap: 10px">
      <span style="font-size: 12.5px; opacity: 0.72">{{ activePresetDesc }}</span>
      <n-space align="center" :size="8">
        <span style="font-size: 12.5px">启用 PEQ</span>
        <n-switch v-model:value="player.peqProfile.enabled" @update:value="player.applyPeqNodes()" />
      </n-space>
    </div>

    <n-space wrap :size="6" style="margin-bottom: 12px">
      <n-button
        v-for="p in allPresets"
        :key="p.id"
        size="tiny"
        :type="player.peqProfile.presetId === p.id ? 'primary' : 'default'"
        :secondary="player.peqProfile.presetId !== p.id"
        @click="applyPreset(p)"
      >
        {{ p.name }}
      </n-button>
    </n-space>

    <div class="preamp-row">
      <span style="min-width: 96px; font-size: 12px; opacity: 0.75">前置增益 Preamp</span>
      <n-slider
        v-model:value="player.peqProfile.preampDb"
        :min="-12"
        :max="6"
        :step="0.5"
        style="flex: 1"
        @update:value="player.applyPeqNodes()"
      />
      <span class="mono" style="min-width: 56px; text-align: right; font-size: 12px">
        {{ player.peqProfile.preampDb > 0 ? "+" : "" }}{{ player.peqProfile.preampDb.toFixed(1) }} dB
      </span>
    </div>

    <div class="peq-grid">
      <div v-for="(band, idx) in player.peqProfile.bands" :key="band.freq" class="peq-col">
        <span class="peq-val mono">{{ band.gainDb > 0 ? "+" : "" }}{{ band.gainDb.toFixed(1) }}</span>
        <input
          type="range"
          min="-12"
          max="12"
          step="0.5"
          :value="band.gainDb"
          class="peq-slider"
          @input="onBandInput(idx, $event)"
        />
        <span class="peq-freq">{{ band.freq >= 1000 ? `${band.freq / 1000}k` : band.freq }}</span>
      </div>
    </div>

    <template #footer>
      <n-space justify="space-between" align="center">
        <n-button size="small" secondary @click="resetFlat">归零直通</n-button>
        <n-button size="small" type="primary" :loading="saving" @click="handleSaveCloud">保存到云端（同步手机 APK）</n-button>
      </n-space>
    </template>
  </n-modal>
</template>

<script setup lang="ts">
import { computed, ref } from "vue";
import { NButton, NModal, NSlider, NSpace, NSwitch, useMessage } from "naive-ui";
import { usePlayerStore, type PeqPreset } from "../stores/player";

const player = usePlayerStore();
const message = useMessage();
const saving = ref(false);

const allPresets = computed(() => [...player.peqPresets, ...(player.peqProfile.customPresets || [])]);
const activePresetDesc = computed(() => {
  const hit = allPresets.value.find((p) => p.id === player.peqProfile.presetId);
  return hit?.desc || "实时 10 段 Web Audio 均衡曲线，支持云端跨端同步";
});

function applyPreset(p: PeqPreset) {
  player.peqProfile.presetId = p.id;
  player.peqProfile.preampDb = Number(p.preampDb || 0);
  player.peqProfile.bands = player.peqProfile.bands.map((b, i) => ({
    ...b,
    gainDb: Number(p.gains[i] || 0),
  }));
  if (p.id !== "flat") player.peqProfile.enabled = true;
  player.applyPeqNodes();
}

function onBandInput(idx: number, e: Event) {
  const val = parseFloat((e.target as HTMLInputElement).value) || 0;
  player.peqProfile.bands[idx].gainDb = val;
  player.peqProfile.presetId = "custom";
  player.peqProfile.enabled = true;
  player.applyPeqNodes();
}

function resetFlat() {
  player.peqProfile.presetId = "flat";
  player.peqProfile.preampDb = 0;
  player.peqProfile.bands.forEach((b) => {
    b.gainDb = 0;
  });
  player.applyPeqNodes();
}

async function handleSaveCloud() {
  saving.value = true;
  try {
    await player.saveCloudPeq();
    message.success("PEQ 均衡配置已同步至云端");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "保存失败");
  } finally {
    saving.value = false;
  }
}
</script>

<style scoped>
.preamp-row {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 12px;
  border-radius: 8px;
  background: rgba(128, 128, 128, 0.08);
  margin-bottom: 12px;
}
.peq-grid {
  display: grid;
  grid-template-columns: repeat(10, minmax(0, 1fr));
  gap: 6px;
  padding: 14px 8px;
  border-radius: 10px;
  background: rgba(128, 128, 128, 0.06);
}
.peq-col {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
}
.peq-val {
  font-size: 11px;
  color: #e5b869;
}
.peq-slider {
  writing-mode: vertical-lr;
  direction: rtl;
  height: 120px;
  width: 24px;
  cursor: pointer;
  accent-color: #e5b869;
}
.peq-freq {
  font-size: 10.5px;
  opacity: 0.65;
}
</style>
