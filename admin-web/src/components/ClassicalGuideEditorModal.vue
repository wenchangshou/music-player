<template>
  <n-modal v-model:show="open" preset="card" style="width: min(860px, 94vw)" title="📖 古典导览作品介绍在线编辑">
    <template #header-extra>
      <n-tag size="small" round :bordered="false" type="info">全局版本 r{{ globalRev }}</n-tag>
    </template>
    <n-space style="margin-bottom: 12px" align="center">
      <n-input
        v-model:value="query"
        clearable
        size="small"
        style="width: 320px"
        placeholder="搜索作曲家、作品编号（如 BWV 988 / Op. 67）或标题…"
        @keyup.enter="loadList"
      />
      <n-button size="small" type="primary" secondary :loading="loading" @click="loadList">搜索</n-button>
    </n-space>

    <div v-if="editing" style="margin-bottom: 14px; padding: 12px; border-radius: 10px; background: rgba(229, 184, 105, 0.08); border: 1px solid rgba(229, 184, 105, 0.25)">
      <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px; gap: 8px">
        <strong>{{ editing.composerKey }} · {{ editing.code }} — {{ editing.title }}</strong>
        <n-tag size="tiny" round>r{{ editing.revision }}</n-tag>
      </div>
      <div v-if="editing.note" style="font-size: 12px; opacity: 0.72; margin-bottom: 8px">
        原有聆听提示（自动保留不覆盖）：{{ editing.note }}
      </div>
      <n-input
        v-model:value="editText"
        type="textarea"
        :autosize="{ minRows: 4, maxRows: 10 }"
        placeholder="输入精准、凝练的中文作品介绍（仅修订导览介绍，不改动音频元数据）…"
      />
      <n-space style="margin-top: 10px" justify="end">
        <n-button size="small" quaternary @click="editing = null">取消</n-button>
        <n-button size="small" type="primary" :loading="saving" @click="saveIntro">保存并写入审计批次</n-button>
      </n-space>
    </div>

    <div style="max-height: 52vh; overflow-y: auto; display: flex; flex-direction: column; gap: 8px">
      <div v-if="!loading && !items.length" style="padding: 20px 0; text-align: center; opacity: 0.65; font-size: 13px">
        未找到匹配的古典导览词条
      </div>
      <div
        v-for="item in items"
        :key="`${item.composerKey}:${item.code}`"
        style="padding: 10px 12px; border-radius: 8px; border: 1px solid rgba(128,128,128,0.18); display: flex; justify-content: space-between; gap: 12px; align-items: flex-start"
      >
        <div style="min-width: 0; flex: 1">
          <div style="font-size: 13px; font-weight: 600">
            <span>{{ item.composerKey }} · {{ item.code }}</span>
            <span style="margin-left: 6px; font-weight: 500">{{ item.title }}</span>
            <n-tag v-if="item.persisted" size="tiny" type="success" :bordered="false" style="margin-left: 6px">已自定义 r{{ item.revision }}</n-tag>
          </div>
          <div style="font-size: 12px; opacity: 0.78; margin-top: 4px; line-height: 1.55">
            {{ item.introduction || "（暂无作品介绍）" }}
          </div>
        </div>
        <n-button size="tiny" secondary @click="startEdit(item)">编辑</n-button>
      </div>
    </div>
  </n-modal>
</template>

<script setup lang="ts">
import { ref } from "vue";
import { NButton, NInput, NModal, NSpace, NTag, useMessage } from "naive-ui";
import { callAdmin } from "../api/client";

interface GuideEntryItem {
  composerKey: string;
  code: string;
  title: string;
  note?: string;
  introduction?: string;
  persisted?: boolean;
  revision: number;
}

const message = useMessage();
const open = ref(false);
const loading = ref(false);
const saving = ref(false);
const query = ref("");
const globalRev = ref(0);
const items = ref<GuideEntryItem[]>([]);
const editing = ref<GuideEntryItem | null>(null);
const editText = ref("");

async function show() {
  open.value = true;
  editing.value = null;
  await loadList();
}

async function loadList() {
  loading.value = true;
  try {
    const res = await callAdmin<{ guideRevision?: number; items?: GuideEntryItem[] }>("classical-guide-list", {
      query: query.value.trim(),
      limit: 160,
    });
    globalRev.value = Number(res.guideRevision || 0);
    items.value = res.items || [];
  } catch (err) {
    message.error(err instanceof Error ? err.message : "加载古典导览列表失败");
  } finally {
    loading.value = false;
  }
}

function startEdit(item: GuideEntryItem) {
  editing.value = item;
  editText.value = item.introduction || "";
}

async function saveIntro() {
  if (!editing.value) return;
  const intro = editText.value.trim();
  if (!intro) {
    message.warning("作品介绍不能为空");
    return;
  }
  saving.value = true;
  try {
    const res = await callAdmin<{ batchId?: string; guideRevision?: number }>("classical-guide-save", {
      composerKey: editing.value.composerKey,
      code: editing.value.code,
      introduction: intro,
      expectedRevision: editing.value.revision,
    });
    message.success(`已保存并生效（批次 ${res.batchId || ""}）`);
    editing.value = null;
    await loadList();
  } catch (err) {
    message.error(err instanceof Error ? err.message : "保存失败");
  } finally {
    saving.value = false;
  }
}

defineExpose({ show });
</script>
