<template>
  <n-card size="small" style="margin-bottom: 14px" id="artistMergeCard">
    <template #header>
      <n-space align="center" :size="8" wrap>
        <span>👥 歌手合并与归并中心</span>
        <n-tag v-if="loaded" size="tiny" round :bordered="false">
          {{ artists.length }} 位歌手
        </n-tag>
        <n-tag v-if="merges.length > 0" size="tiny" type="success" round :bordered="false">
          已合并 {{ merges.length }} 组（{{ totalMergedAliases }} 个别名）
        </n-tag>
        <n-tag v-if="allSuggestions.length > 0" size="tiny" type="warning" round :bordered="false">
          疑似重复 {{ allSuggestions.length }} 组
        </n-tag>
        <n-tag v-if="aiSuggestions.length > 0" size="tiny" type="info" round :bordered="false">
          ✦ AI 新增 {{ aiSuggestions.length }} 组
        </n-tag>
      </n-space>
    </template>
    <template #header-extra>
      <n-space :size="6" align="center">
        <n-button size="tiny" type="info" secondary :loading="aiScanning" @click="runAiSuggest">
          ✨ AI 识别同人异名
        </n-button>
        <n-button size="tiny" secondary :loading="loading" @click="loadOverview">刷新</n-button>
        <n-button size="tiny" :type="expanded ? 'default' : 'primary'" secondary @click="toggleExpand">
          {{ expanded ? "收起" : "展开管理" }}
        </n-button>
      </n-space>
    </template>

    <div v-if="!expanded" style="font-size: 12.5px; opacity: 0.72">
      将同一歌手因中英译名、繁简、括注或大小写被拆分出的多个条目合并为统一主歌手（不修改原音频文件，随时可无损拆分还原，且搜索原名仍可命中）。支持规则检测 + AI 跨语种同人识别与批量合并。
    </div>

    <div v-else>
      <n-tabs v-model:value="activeTab" type="line" size="small" animated>
        <!-- Tab 1: Manual Multi-Select Merge -->
        <n-tab-pane name="manual" :tab="`手动选择合并 (${artists.length})`">
          <n-space vertical :size="10">
            <n-space align="center" justify="space-between" wrap :size="10">
              <n-input
                v-model:value="searchQuery"
                clearable
                size="small"
                placeholder="搜索要合并的歌手名（支持中英子串）…"
                style="width: 300px"
              />
              <span style="font-size: 12px; opacity: 0.65">
                勾选 2 位及以上歌手，指定合并后的主歌手名即可一键合并
              </span>
            </n-space>

            <!-- Action bar when artists selected -->
            <div v-if="selectedNames.length > 0" class="merge-bar">
              <n-space vertical :size="8" style="width: 100%">
                <n-space align="center" wrap :size="6">
                  <span style="font-size: 12.5px; font-weight: 600">
                    已选 {{ selectedNames.length }} 位（点击标签设为主歌手）：
                  </span>
                  <n-tag
                    v-for="name in selectedNames"
                    :key="name"
                    size="small"
                    round
                    closable
                    :type="canonicalInput === name ? 'warning' : 'info'"
                    style="cursor: pointer"
                    @click="canonicalInput = name"
                    @close="toggleSelect(name)"
                  >
                    {{ canonicalInput === name ? `★ ${name}` : name }}
                  </n-tag>
                  <n-button text size="tiny" @click="clearSelection">清空选择</n-button>
                </n-space>

                <n-space align="center" wrap :size="10">
                  <span style="font-size: 12.5px; opacity: 0.8">合并后的主歌手名：</span>
                  <n-input
                    v-model:value="canonicalInput"
                    size="small"
                    placeholder="输入或点击上方标签选择主歌手名"
                    style="width: 240px"
                  />
                  <n-button
                    size="small"
                    type="primary"
                    :disabled="selectedNames.length < 2 || !canonicalInput.trim()"
                    :loading="submitting"
                    @click="doManualMerge"
                  >
                    合并所选 {{ selectedNames.length }} 位歌手
                  </n-button>
                </n-space>
              </n-space>
            </div>

            <!-- Artist grid -->
            <div class="artist-pick-grid">
              <div
                v-for="a in filteredArtists"
                :key="a.key"
                class="artist-pick-item"
                :class="{ selected: selectedSet.has(a.name) }"
                @click="toggleSelect(a.name)"
              >
                <n-checkbox :checked="selectedSet.has(a.name)" @click.stop="toggleSelect(a.name)" />
                <div class="artist-pick-info">
                  <div class="artist-pick-name" :title="a.name">{{ a.name }}</div>
                  <div class="artist-pick-meta">{{ a.trackCount }} 首 · {{ a.albumCount }} 张专辑</div>
                </div>
              </div>
            </div>
            <div v-if="filteredArtists.length === 0" style="font-size: 12.5px; opacity: 0.6; padding: 8px 0">
              未找到匹配的歌手。
            </div>
            <div v-else-if="totalFilteredCount > filteredArtists.length" style="font-size: 12px; opacity: 0.6">
              已显示前 {{ filteredArtists.length }} / {{ totalFilteredCount }} 位匹配歌手，请输入关键词缩小范围。
            </div>
          </n-space>
        </n-tab-pane>

        <!-- Tab 2: Smart Duplicate Suggestions (Rules + AI + Batch Operations) -->
        <n-tab-pane name="suggestions" :tab="`智能疑似重复 (${allSuggestions.length})`">
          <n-space vertical :size="10">
            <!-- Toolbar: AI Detect + Batch Actions -->
            <div class="sugg-toolbar">
              <n-space align="center" wrap :size="8">
                <n-checkbox
                  v-if="allSuggestions.length > 0"
                  :checked="allSuggSelected"
                  :indeterminate="someSuggSelected && !allSuggSelected"
                  @update:checked="toggleSelectAllSugg"
                >
                  全选 ({{ selectedSuggSigs.length }}/{{ allSuggestions.length }})
                </n-checkbox>
                <n-button
                  v-if="allSuggestions.length > 0"
                  size="tiny"
                  quaternary
                  @click="selectHighConfidenceSugg"
                >
                  仅选高置信
                </n-button>
                <n-button
                  v-if="aiSuggestions.length > 0"
                  size="tiny"
                  quaternary
                  @click="selectAiOnlySugg"
                >
                  仅选 AI 识别 ({{ aiSuggestions.length }})
                </n-button>
                <n-button
                  v-if="selectedSuggSigs.length > 0"
                  size="tiny"
                  quaternary
                  @click="selectedSuggSigs = []"
                >
                  取消勾选
                </n-button>
              </n-space>

              <n-space align="center" wrap :size="8">
                <n-button
                  v-if="selectedSuggSigs.length > 0"
                  size="tiny"
                  type="primary"
                  :loading="submitting"
                  @click="batchMergeSelected"
                >
                  批量合并已选 ({{ selectedSuggSigs.length }} 组)
                </n-button>
                <n-button
                  v-if="selectedSuggSigs.length > 0"
                  size="tiny"
                  secondary
                  :loading="submitting"
                  @click="batchIgnoreSelected"
                >
                  批量忽略 ({{ selectedSuggSigs.length }})
                </n-button>
                <n-button
                  size="tiny"
                  type="info"
                  secondary
                  :loading="aiScanning"
                  @click="runAiSuggest"
                >
                  ✨ AI 深度识别同人异名
                </n-button>
                <n-button
                  v-if="ignoredCount > 0"
                  size="tiny"
                  text
                  type="warning"
                  :disabled="submitting"
                  @click="restoreIgnoredSuggestions"
                >
                  恢复已忽略 ({{ ignoredCount }})
                </n-button>
              </n-space>
            </div>

            <div v-if="aiScanNotice" style="font-size: 12px; opacity: 0.78">
              {{ aiScanNotice }}
            </div>

            <div v-if="allSuggestions.length === 0" style="font-size: 13px; opacity: 0.65; padding: 10px 0">
              规则引擎暂未检测到明显重复拆分的歌手。点击上方「✨ AI 深度识别同人异名」可智能发现中英文译名（如周杰伦 / Jay Chou、卡拉扬 / Karajan）与乐团简称变体。
            </div>

            <div v-else class="sugg-list">
              <div
                v-for="grp in allSuggestions"
                :key="grp.sig"
                class="sugg-card"
                :class="{ 'sugg-selected': selectedSuggSet.has(grp.sig), 'sugg-ai': grp.source === 'ai' }"
              >
                <div class="sugg-head">
                  <n-space align="center" :size="8" wrap>
                    <n-checkbox
                      :checked="selectedSuggSet.has(grp.sig)"
                      @update:checked="(v: boolean) => toggleSuggSelect(grp.sig, v)"
                    />
                    <n-tag
                      v-if="grp.source === 'ai'"
                      size="tiny"
                      type="info"
                      :bordered="false"
                    >
                      ✦ AI 识别
                    </n-tag>
                    <n-tag
                      size="tiny"
                      :type="grp.confidence === 'medium' ? 'default' : 'warning'"
                      :bordered="false"
                    >
                      {{ grp.reason }}
                    </n-tag>
                    <n-tag
                      v-if="grp.source === 'ai'"
                      size="tiny"
                      :type="grp.confidence === 'high' ? 'success' : 'default'"
                      round
                      :bordered="false"
                    >
                      {{ grp.confidence === "high" ? "高置信" : "中置信" }}
                    </n-tag>
                    <span style="font-size: 12.5px; opacity: 0.78">
                      共 {{ grp.members.length }} 个条目 · 合计 {{ grp.totalTracks }} 首
                    </span>
                  </n-space>
                  <n-space align="center" :size="6">
                    <n-input
                      v-model:value="suggCanonicals[grp.sig]"
                      size="tiny"
                      placeholder="目标主歌手名"
                      style="width: 185px"
                    />
                    <n-button
                      size="tiny"
                      type="primary"
                      :loading="submitting"
                      @click="mergeSuggestion(grp)"
                    >
                      合并
                    </n-button>
                    <n-button
                      size="tiny"
                      quaternary
                      :disabled="submitting"
                      @click="ignoreSuggestion(grp)"
                    >
                      忽略
                    </n-button>
                  </n-space>
                </div>
                <n-space wrap :size="8" style="margin-top: 8px; padding-left: 24px">
                  <n-tag
                    v-for="m in grp.members"
                    :key="m.key"
                    size="small"
                    round
                    :type="suggCanonicals[grp.sig] === m.name ? 'success' : 'default'"
                    style="cursor: pointer"
                    @click="suggCanonicals[grp.sig] = m.name"
                  >
                    {{ suggCanonicals[grp.sig] === m.name ? `★ ${m.name}` : m.name }}
                    <span style="opacity: 0.65; margin-left: 4px">({{ m.trackCount }}首/{{ m.albumCount }}专)</span>
                  </n-tag>
                </n-space>
              </div>
            </div>
          </n-space>
        </n-tab-pane>

        <!-- Tab 3: Active Merge Rules (Unmerge / Split anytime) -->
        <n-tab-pane name="active" :tab="`已生效规则 (${merges.length})`">
          <div v-if="merges.length === 0" style="font-size: 13px; opacity: 0.65; padding: 10px 0">
            当前尚未配置歌手合并规则。
          </div>
          <div v-else class="sugg-list">
            <div v-for="m in merges" :key="m.canonicalName" class="sugg-card">
              <div class="sugg-head">
                <n-space align="center" :size="8">
                  <strong style="font-size: 14px">{{ m.canonicalName }}</strong>
                  <n-tag size="tiny" type="success" :bordered="false">
                    {{ m.trackCount }} 首曲目
                  </n-tag>
                </n-space>
                <n-button
                  size="tiny"
                  secondary
                  type="error"
                  :loading="submitting"
                  @click="unmergeCanonical(m.canonicalName)"
                >
                  全部拆分还原
                </n-button>
              </div>
              <n-space wrap :size="6" align="center" style="margin-top: 8px">
                <span style="font-size: 12px; opacity: 0.65">已并入别名（点 × 可单独拆出）：</span>
                <n-tag
                  v-for="al in m.aliases"
                  :key="al.aliasKey"
                  size="small"
                  round
                  closable
                  @close="unmergeAlias(al.aliasKey, al.aliasName)"
                >
                  {{ al.aliasName }}
                </n-tag>
              </n-space>
            </div>
          </div>
        </n-tab-pane>
      </n-tabs>
    </div>
  </n-card>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from "vue";
import {
  NButton,
  NCard,
  NCheckbox,
  NInput,
  NSpace,
  NTabPane,
  NTabs,
  NTag,
  useDialog,
  useMessage,
} from "naive-ui";
import { callAdmin } from "../api/client";

interface ArtistItem {
  key: string;
  name: string;
  trackCount: number;
  albumCount: number;
  cover: string;
}

interface MergeRuleGroup {
  canonicalName: string;
  trackCount: number;
  aliases: Array<{ aliasKey: string; aliasName: string; createdAt: number }>;
}

interface MergeSuggestion {
  sig: string;
  source?: "rule" | "ai";
  confidence?: "high" | "medium";
  reason: string;
  recommendedCanonical: string;
  totalTracks: number;
  members: ArtistItem[];
}

interface OverviewResp {
  artists: ArtistItem[];
  merges: MergeRuleGroup[];
  suggestions: MergeSuggestion[];
  ignoredCount?: number;
  mergedGroups?: number;
  mergedAliases?: number;
}

interface AiSuggestResp {
  ok: boolean;
  scannedArtists: number;
  aiSuggestions: MergeSuggestion[];
}

const emit = defineEmits<{ (e: "changed"): void }>();
const message = useMessage();
const dialog = useDialog();

const expanded = ref(false);
const loaded = ref(false);
const loading = ref(false);
const submitting = ref(false);
const aiScanning = ref(false);
const aiScanNotice = ref("");
const activeTab = ref<"manual" | "suggestions" | "active">("manual");

const artists = ref<ArtistItem[]>([]);
const merges = ref<MergeRuleGroup[]>([]);
const suggestions = ref<MergeSuggestion[]>([]);
const aiSuggestions = ref<MergeSuggestion[]>([]);
const ignoredCount = ref(0);
const suggCanonicals = reactive<Record<string, string>>({});
const selectedSuggSigs = ref<string[]>([]);

const searchQuery = ref("");
const selectedNames = ref<string[]>([]);
const canonicalInput = ref("");

const selectedSet = computed(() => new Set(selectedNames.value));
const selectedSuggSet = computed(() => new Set(selectedSuggSigs.value));
const totalMergedAliases = computed(() => merges.value.reduce((acc, g) => acc + g.aliases.length, 0));

const allSuggestions = computed<MergeSuggestion[]>(() => {
  const seen = new Set<string>();
  const out: MergeSuggestion[] = [];
  for (const g of suggestions.value) {
    if (g.sig && !seen.has(g.sig)) {
      seen.add(g.sig);
      out.push(g);
    }
  }
  for (const g of aiSuggestions.value) {
    if (g.sig && !seen.has(g.sig)) {
      seen.add(g.sig);
      out.push(g);
    }
  }
  return out;
});

const allSuggSelected = computed(
  () => allSuggestions.value.length > 0 && selectedSuggSigs.value.length === allSuggestions.value.length,
);
const someSuggSelected = computed(() => selectedSuggSigs.value.length > 0);

const matchedArtists = computed(() => {
  const q = searchQuery.value.trim().toLowerCase();
  if (!q) return artists.value;
  return artists.value.filter((a) => a.name.toLowerCase().includes(q) || a.key.includes(q));
});

const totalFilteredCount = computed(() => matchedArtists.value.length);
const filteredArtists = computed(() => matchedArtists.value.slice(0, 120));

function ensureSig(g: MergeSuggestion): MergeSuggestion {
  if (g.sig) return g;
  const sig = [...g.members.map((m) => m.key)].sort().join("|");
  return { ...g, sig };
}

function syncCanonicalDefaults() {
  const validSigs = new Set<string>();
  for (const g of allSuggestions.value) {
    validSigs.add(g.sig);
    if (!suggCanonicals[g.sig]) {
      suggCanonicals[g.sig] = g.recommendedCanonical || g.members[0]?.name || "";
    }
  }
  selectedSuggSigs.value = selectedSuggSigs.value.filter((s) => validSigs.has(s));
}

function applyOverview(res: OverviewResp) {
  artists.value = res.artists || [];
  merges.value = res.merges || [];
  suggestions.value = (res.suggestions || []).map(ensureSig);
  ignoredCount.value = res.ignoredCount ?? 0;
  loaded.value = true;

  // Prune AI suggestions whose members no longer have >=2 active artists
  const activeKeys = new Set(artists.value.map((a) => a.key));
  aiSuggestions.value = aiSuggestions.value
    .map((g) => ({
      ...g,
      members: g.members.filter((m) => activeKeys.has(m.key)),
    }))
    .filter((g) => g.members.length >= 2);

  syncCanonicalDefaults();
}

async function loadOverview() {
  loading.value = true;
  try {
    const res = await callAdmin<OverviewResp>("artist-merges-overview");
    applyOverview(res);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "加载歌手合并列表失败");
  } finally {
    loading.value = false;
  }
}

async function runAiSuggest() {
  expanded.value = true;
  activeTab.value = "suggestions";
  aiScanning.value = true;
  aiScanNotice.value = "正在调用 AI 深度分析歌手列表中的跨语种译名、乐团简称与同人变体…";
  try {
    const res = await callAdmin<AiSuggestResp>("artist-ai-suggest");
    const list = (res.aiSuggestions || []).map(ensureSig);
    aiSuggestions.value = list;
    syncCanonicalDefaults();
    aiScanNotice.value = `AI 已扫描 ${res.scannedArtists} 位歌手，新发现 ${list.length} 组跨语种/别名疑似重复。`;
    if (list.length > 0) {
      message.success(`AI 新发现 ${list.length} 组疑似同人歌手，可勾选批量合并`);
    } else {
      message.info(`AI 扫描了 ${res.scannedArtists} 位歌手，未发现额外同人异名`);
    }
  } catch (err) {
    aiScanNotice.value = "";
    message.error(err instanceof Error ? err.message : "AI 识别失败，请检查管理后台 AI 配置");
  } finally {
    aiScanning.value = false;
  }
}

function toggleExpand() {
  expanded.value = !expanded.value;
  if (expanded.value && !loaded.value) {
    loadOverview();
  }
}

function openPanel(tab?: "manual" | "suggestions" | "active") {
  expanded.value = true;
  if (tab) activeTab.value = tab;
  else if (allSuggestions.value.length > 0) activeTab.value = "suggestions";
  if (!loaded.value) loadOverview();
}

function toggleSelect(name: string) {
  const idx = selectedNames.value.indexOf(name);
  if (idx >= 0) {
    selectedNames.value.splice(idx, 1);
    if (canonicalInput.value === name) {
      canonicalInput.value = selectedNames.value[0] || "";
    }
  } else {
    selectedNames.value.push(name);
    if (!canonicalInput.value.trim()) {
      canonicalInput.value = name;
    }
  }
}

function clearSelection() {
  selectedNames.value = [];
  canonicalInput.value = "";
}

function toggleSuggSelect(sig: string, checked: boolean) {
  if (checked) {
    if (!selectedSuggSet.value.has(sig)) selectedSuggSigs.value = [...selectedSuggSigs.value, sig];
  } else {
    selectedSuggSigs.value = selectedSuggSigs.value.filter((s) => s !== sig);
  }
}

function toggleSelectAllSugg(checked: boolean) {
  selectedSuggSigs.value = checked ? allSuggestions.value.map((g) => g.sig) : [];
}

function selectHighConfidenceSugg() {
  selectedSuggSigs.value = allSuggestions.value
    .filter((g) => g.confidence !== "medium")
    .map((g) => g.sig);
}

function selectAiOnlySugg() {
  selectedSuggSigs.value = allSuggestions.value
    .filter((g) => g.source === "ai")
    .map((g) => g.sig);
}

async function doManualMerge() {
  const canon = canonicalInput.value.trim();
  const aliases = selectedNames.value.filter((n) => n !== canon);
  if (!canon || aliases.length === 0) {
    message.warning("请至少选择 2 位歌手并确认合并后的主歌手名");
    return;
  }
  submitting.value = true;
  try {
    const res = await callAdmin<OverviewResp>("artist-merge", {
      canonicalName: canon,
      aliases,
    });
    applyOverview(res);
    clearSelection();
    message.success(`已将 ${aliases.length} 个歌手合并至「${canon}」`);
    emit("changed");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "合并失败");
  } finally {
    submitting.value = false;
  }
}

async function mergeSuggestion(grp: MergeSuggestion) {
  const canon = (suggCanonicals[grp.sig] || grp.recommendedCanonical || "").trim();
  const aliases = grp.members.map((m) => m.name).filter((n) => n !== canon);
  if (!canon || aliases.length === 0) {
    message.warning("目标主歌手名无效");
    return;
  }
  submitting.value = true;
  try {
    const res = await callAdmin<OverviewResp>("artist-merge", {
      canonicalName: canon,
      aliases,
    });
    aiSuggestions.value = aiSuggestions.value.filter((g) => g.sig !== grp.sig);
    selectedSuggSigs.value = selectedSuggSigs.value.filter((s) => s !== grp.sig);
    applyOverview(res);
    message.success(`已一键合并 ${aliases.length} 个变体至「${canon}」`);
    emit("changed");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "合并失败");
  } finally {
    submitting.value = false;
  }
}

function batchMergeSelected() {
  const picked = allSuggestions.value.filter((g) => selectedSuggSet.value.has(g.sig));
  if (picked.length === 0) return;

  const groups = picked
    .map((grp) => {
      const canon = (suggCanonicals[grp.sig] || grp.recommendedCanonical || "").trim();
      const aliases = grp.members.map((m) => m.name).filter((n) => n !== canon);
      return { sig: grp.sig, canonicalName: canon, aliases };
    })
    .filter((g) => g.canonicalName && g.aliases.length > 0);

  if (groups.length === 0) {
    message.warning("所选分组缺少有效目标主歌手名");
    return;
  }

  const totalAliases = groups.reduce((acc, g) => acc + g.aliases.length, 0);
  dialog.warning({
    title: `确认批量合并 ${groups.length} 组歌手？`,
    content: `将把 ${totalAliases} 个歌手别名分别归并至各自选定的主歌手名（不修改底层音频文件，随时可在「已生效规则」中无损拆分还原）。`,
    positiveText: "确认批量合并",
    negativeText: "取消",
    async onPositiveClick() {
      submitting.value = true;
      try {
        const res = await callAdmin<OverviewResp>("artist-merge-batch", {
          groups: groups.map(({ canonicalName, aliases }) => ({ canonicalName, aliases })),
        });
        const doneSigs = new Set(groups.map((g) => g.sig));
        aiSuggestions.value = aiSuggestions.value.filter((g) => !doneSigs.has(g.sig));
        selectedSuggSigs.value = [];
        applyOverview(res);
        message.success(
          `批量合并完成：共合并 ${res.mergedGroups ?? groups.length} 组（${res.mergedAliases ?? totalAliases} 个别名）`,
        );
        emit("changed");
      } catch (err) {
        message.error(err instanceof Error ? err.message : "批量合并失败");
      } finally {
        submitting.value = false;
      }
    },
  });
}

async function ignoreSuggestion(grp: MergeSuggestion) {
  submitting.value = true;
  try {
    const res = await callAdmin<OverviewResp>("artist-merge-ignore", { sigs: [grp.sig] });
    aiSuggestions.value = aiSuggestions.value.filter((g) => g.sig !== grp.sig);
    selectedSuggSigs.value = selectedSuggSigs.value.filter((s) => s !== grp.sig);
    applyOverview(res);
    message.info("已忽略此组疑似重复");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "忽略失败");
  } finally {
    submitting.value = false;
  }
}

async function batchIgnoreSelected() {
  const sigs = [...selectedSuggSigs.value];
  if (!sigs.length) return;
  submitting.value = true;
  try {
    const res = await callAdmin<OverviewResp>("artist-merge-ignore", { sigs });
    const dropped = new Set(sigs);
    aiSuggestions.value = aiSuggestions.value.filter((g) => !dropped.has(g.sig));
    selectedSuggSigs.value = [];
    applyOverview(res);
    message.success(`已批量忽略 ${sigs.length} 组疑似重复`);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "批量忽略失败");
  } finally {
    submitting.value = false;
  }
}

async function restoreIgnoredSuggestions() {
  submitting.value = true;
  try {
    const res = await callAdmin<OverviewResp>("artist-merge-ignore", { restoreAll: true });
    applyOverview(res);
    message.success("已恢复全部被忽略的疑似重复分组");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "恢复失败");
  } finally {
    submitting.value = false;
  }
}

async function unmergeAlias(aliasKey: string, aliasName: string) {
  submitting.value = true;
  try {
    const res = await callAdmin<OverviewResp>("artist-unmerge", { aliasKey });
    applyOverview(res);
    message.success(`已拆出歌手「${aliasName}」`);
    emit("changed");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "拆分失败");
  } finally {
    submitting.value = false;
  }
}

async function unmergeCanonical(canonicalName: string) {
  submitting.value = true;
  try {
    const res = await callAdmin<OverviewResp>("artist-unmerge", { canonicalName });
    applyOverview(res);
    message.success(`已还原「${canonicalName}」的所有合并规则`);
    emit("changed");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "撤销失败");
  } finally {
    submitting.value = false;
  }
}

defineExpose({ openPanel, loadOverview, runAiSuggest });
onMounted(() => loadOverview());
</script>

<style scoped>
.merge-bar {
  padding: 10px 12px;
  border-radius: 8px;
  background: rgba(229, 184, 105, 0.08);
  border: 1px solid rgba(229, 184, 105, 0.35);
}
.artist-pick-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(210px, 1fr));
  gap: 8px;
  max-height: 340px;
  overflow-y: auto;
  padding-right: 4px;
}
.artist-pick-item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 7px 10px;
  border-radius: 8px;
  border: 1px solid rgba(128, 128, 128, 0.18);
  background: rgba(128, 128, 128, 0.04);
  cursor: pointer;
  transition: border-color 0.15s ease, background 0.15s ease;
}
.artist-pick-item:hover {
  border-color: rgba(229, 184, 105, 0.45);
}
.artist-pick-item.selected {
  border-color: rgba(229, 184, 105, 0.75);
  background: rgba(229, 184, 105, 0.12);
}
.artist-pick-info {
  min-width: 0;
  flex: 1;
}
.artist-pick-name {
  font-size: 13px;
  font-weight: 600;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.artist-pick-meta {
  font-size: 11.5px;
  opacity: 0.65;
}
.sugg-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  padding: 8px 10px;
  border-radius: 8px;
  background: rgba(128, 128, 128, 0.06);
  border: 1px solid rgba(128, 128, 128, 0.16);
}
.sugg-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-height: 420px;
  overflow-y: auto;
  padding-right: 4px;
}
.sugg-card {
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid rgba(128, 128, 128, 0.18);
  background: rgba(128, 128, 128, 0.04);
  transition: border-color 0.15s ease, background 0.15s ease;
}
.sugg-card.sugg-ai {
  border-color: rgba(112, 192, 232, 0.35);
}
.sugg-card.sugg-selected {
  border-color: rgba(229, 184, 105, 0.78);
  background: rgba(229, 184, 105, 0.09);
}
.sugg-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
</style>
