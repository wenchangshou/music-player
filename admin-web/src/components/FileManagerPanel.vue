<template>
  <div class="fm-shell">
    <!-- Left Sidebar: Sources + Quick Folder Tree -->
    <aside class="fm-sidebar">
      <div class="fm-sidebar-head">
        <span class="fm-sidebar-title">存储源</span>
        <n-button size="tiny" quaternary @click="reloadRoots()" :loading="rootsLoading">
          <template #icon><n-icon><RefreshOutline /></n-icon></template>
        </n-button>
      </div>

      <n-empty v-if="!roots.length && !rootsLoading" size="small" description="暂无已启用存储源" style="padding: 20px 8px" />

      <div v-else class="fm-root-list">
        <div
          v-for="r in roots"
          :key="r.id"
          class="fm-root-item"
          :class="{ active: r.id === activeRoot }"
          @click="selectRoot(r.id)"
        >
          <div class="fm-root-top">
            <span class="fm-root-icon">{{ r.classical ? "🎻" : "💿" }}</span>
            <span class="fm-root-name" :title="r.rawName || r.name">{{ r.rawName || r.name }}</span>
          </div>
          <div class="fm-root-meta">
            <n-tag size="tiny" :bordered="false" :type="r.kind === 'webdav' ? 'info' : r.kind === 'smb' ? 'warning' : 'success'">
              {{ (r.kind || "local").toUpperCase() }}
            </n-tag>
            <n-tag size="tiny" :bordered="false" :type="r.classical ? 'warning' : 'default'">
              {{ r.classical ? "古典馆" : "标准库" }}
            </n-tag>
            <span v-if="typeof r.trackCount === 'number'" class="fm-root-count">{{ r.trackCount.toLocaleString() }} 首</span>
          </div>
        </div>
      </div>

      <!-- Current Source Subfolder Quick Jump -->
      <div v-if="activeRoot && treeNodes.length" class="fm-tree-section">
        <div class="fm-sidebar-head" style="margin-top: 10px">
          <span class="fm-sidebar-title">当前目录子文件夹</span>
          <span class="fm-muted-num">{{ treeNodes.length }}</span>
        </div>
        <div class="fm-tree-list">
          <button
            v-for="d in treeNodes.slice(0, 60)"
            :key="d.relPath"
            type="button"
            class="fm-tree-btn"
            :class="{ active: d.relPath === currentPath }"
            @click="navigateTo(activeRoot, d.relPath)"
          >
            <span>📁</span>
            <span class="fm-tree-label">{{ d.name }}</span>
          </button>
        </div>
      </div>
    </aside>

    <!-- Right Main File Manager Workspace -->
    <section class="fm-main">
      <!-- Toolbar Row 1: Navigation + Path / Breadcrumbs + Primary Actions -->
      <div class="fm-toolbar">
        <div class="fm-nav-group">
          <n-button size="small" secondary :disabled="!canGoBack" title="后退" @click="goBack">
            <template #icon><n-icon><ArrowBackOutline /></n-icon></template>
          </n-button>
          <n-button size="small" secondary :disabled="!canGoForward" title="前进" @click="goForward">
            <template #icon><n-icon><ArrowForwardOutline /></n-icon></template>
          </n-button>
          <n-button size="small" secondary :disabled="!currentPath" title="上一级目录" @click="goUp">
            <template #icon><n-icon><ArrowUpOutline /></n-icon></template>
          </n-button>
          <n-button size="small" secondary :loading="loading" title="刷新当前目录" @click="refreshCurrent">
            <template #icon><n-icon><RefreshOutline /></n-icon></template>
          </n-button>
        </div>

        <div class="fm-path-bar" @dblclick="startEditPath">
          <template v-if="editingPath">
            <n-input
              v-model:value="pathDraft"
              size="small"
              placeholder="输入相对路径，留空返回根目录，回车确认"
              @keyup.enter="commitEditPath"
              @keyup.esc="editingPath = false"
              @blur="editingPath = false"
            />
          </template>
          <template v-else>
            <n-breadcrumb separator="/">
              <n-breadcrumb-item @click="navigateTo(activeRoot, '')">
                {{ currentRootLabel }}
              </n-breadcrumb-item>
              <n-breadcrumb-item v-for="c in crumbs" :key="c.path" @click="navigateTo(activeRoot, c.path)">
                {{ c.label }}
              </n-breadcrumb-item>
            </n-breadcrumb>
            <n-button size="tiny" quaternary title="手动输入路径" @click="startEditPath" style="margin-left: auto">
              <template #icon><n-icon><CreateOutline /></n-icon></template>
            </n-button>
          </template>
        </div>

        <n-space :size="6" align="center" :wrap="false">
          <n-button v-if="capabilities.canMkdir" size="small" type="primary" secondary @click="openMkdirModal">
            <template #icon><n-icon><FolderOpenOutline /></n-icon></template>
            新建目录
          </n-button>
          <n-button size="small" secondary :disabled="!activeRoot" @click="$emit('scan-source', activeRoot)">
            扫描此源
          </n-button>
          <n-button-group size="small">
            <n-button :type="viewMode === 'list' ? 'primary' : 'default'" secondary title="列表视图" @click="viewMode = 'list'">
              <template #icon><n-icon><ListOutline /></n-icon></template>
            </n-button>
            <n-button :type="viewMode === 'grid' ? 'primary' : 'default'" secondary title="网格视图" @click="viewMode = 'grid'">
              <template #icon><n-icon><GridOutline /></n-icon></template>
            </n-button>
          </n-button-group>
        </n-space>
      </div>

      <!-- Toolbar Row 2: Search, Type Filter Pills, Sort -->
      <div class="fm-subbar">
        <n-input
          v-model:value="searchText"
          size="small"
          clearable
          placeholder="筛选当前目录（文件名 / 曲名 / 艺人 / 专辑）…"
          style="max-width: 280px"
        >
          <template #prefix><n-icon><SearchOutline /></n-icon></template>
        </n-input>

        <div class="fm-filter-pills">
          <button
            v-for="pill in filterPills"
            :key="pill.key"
            type="button"
            class="fm-pill"
            :class="{ active: typeFilter === pill.key }"
            @click="typeFilter = pill.key"
          >
            <span>{{ pill.label }}</span>
            <span class="fm-pill-num">{{ pill.count }}</span>
          </button>
        </div>

        <div class="fm-sort-group">
          <n-select
            v-model:value="sortBy"
            size="small"
            style="width: 112px"
            :options="[
              { label: '按名称', value: 'name' },
              { label: '按大小', value: 'size' },
              { label: '按类型', value: 'kind' },
              { label: '按时间', value: 'mtime' },
            ]"
          />
          <n-button size="small" secondary @click="sortDesc = !sortDesc" :title="sortDesc ? '降序' : '升序'">
            {{ sortDesc ? "↓" : "↑" }}
          </n-button>
        </div>
      </div>

      <!-- Folder Summary Banner (with optional album cover thumbnail) -->
      <div v-if="activeRoot && !loading" class="fm-summary-bar">
        <div class="fm-summary-left">
          <img v-if="folderCoverUrl" :src="folderCoverUrl" alt="cover" class="fm-folder-cover" @click="previewFolderCover" />
          <div class="fm-summary-text">
            <span>{{ summary.dirCount }} 个目录</span>
            <span>·</span>
            <span>{{ summary.audioCount }} 首音频</span>
            <span v-if="summary.audioCount > 0" class="fm-summary-indexed">
              （{{ summary.indexedCount }} 已入库{{ summary.audioCount > summary.indexedCount ? ` / ${summary.audioCount - summary.indexedCount} 未入库` : "" }}）
            </span>
            <span v-if="summary.attachmentCount > 0">· {{ summary.attachmentCount }} 个附件</span>
            <span v-if="summary.totalBytes > 0">· 共 {{ fmtBytes(summary.totalBytes) }}</span>
          </div>
        </div>
        <div v-if="!capabilities.canWrite" class="fm-readonly-hint">
          当前后端为只读兼容模式（升级至 Rust 服务端即可启用新建 / 重命名 / 移动 / 删除 / 在线编辑）
        </div>
      </div>

      <!-- Batch Selection Bar -->
      <div v-if="selectedKeys.size > 0" class="fm-batch-bar">
        <n-space align="center" :size="10">
          <n-tag type="warning" size="small" round>已选 {{ selectedKeys.size }} 项</n-tag>
          <n-button size="tiny" quaternary @click="selectAllVisible">全选当前 ({{ visibleItems.length }})</n-button>
          <n-button size="tiny" quaternary @click="clearSelection">取消选择</n-button>
        </n-space>
        <n-space :size="8">
          <n-button v-if="capabilities.canMove" size="small" secondary type="info" @click="openMoveModal(selectedItems)">
            <template #icon><n-icon><SwapHorizontalOutline /></n-icon></template>
            移动到…
          </n-button>
          <n-button v-if="capabilities.canDelete" size="small" secondary type="error" @click="confirmBatchDelete(selectedItems)">
            <template #icon><n-icon><TrashOutline /></n-icon></template>
            删除所选
          </n-button>
        </n-space>
      </div>

      <!-- Main Directory Entries -->
      <n-spin :show="loading" style="min-height: 240px">
        <n-empty
          v-if="!loading && !visibleItems.length"
          :description="searchText || typeFilter !== 'all' ? '当前筛选条件下无匹配文件' : '当前目录为空'"
          style="padding: 48px 0"
        />

        <!-- List View -->
        <div v-else-if="viewMode === 'list'" class="fm-table">
          <div class="fm-row fm-row-head">
            <div class="fm-col-check">
              <n-checkbox :checked="allVisibleSelected" :indeterminate="someVisibleSelected" @update:checked="toggleSelectAll" />
            </div>
            <div class="fm-col-name">名称 / 元数据</div>
            <div class="fm-col-kind">类型 / 状态</div>
            <div class="fm-col-size">大小</div>
            <div class="fm-col-actions">操作</div>
          </div>

          <div
            v-for="item in visibleItems"
            :key="item.key"
            class="fm-row"
            :class="{ selected: selectedKeys.has(item.key), playing: previewAudio && item.id && previewAudio.id === item.id }"
            @dblclick="onRowDoubleClick(item)"
          >
            <div class="fm-col-check" @click.stop>
              <n-checkbox :checked="selectedKeys.has(item.key)" @update:checked="(v: boolean) => toggleSelect(item.key, v)" />
            </div>

            <div class="fm-col-name" @click="item.isDir ? navigateTo(activeRoot, item.relPath) : null" :class="{ clickable: item.isDir }">
              <span class="fm-entry-icon">{{ entryIcon(item) }}</span>
              <div class="fm-entry-text">
                <div class="fm-entry-title">{{ item.name }}</div>
                <div v-if="!item.isDir && item.kind === 'audio' && item.indexed && (item.title || item.artist)" class="fm-entry-sub">
                  <span>{{ item.title || item.name }}</span>
                  <span v-if="item.artist"> · {{ item.artist }}</span>
                  <span v-if="item.album"> · {{ item.album }}</span>
                  <span v-if="item.duration"> · {{ fmtDuration(item.duration) }}</span>
                </div>
              </div>
            </div>

            <div class="fm-col-kind">
              <template v-if="item.isDir">
                <n-tag size="tiny" :bordered="false">目录</n-tag>
              </template>
              <template v-else-if="item.kind === 'audio'">
                <n-space :size="4" align="center" :wrap="false">
                  <n-tag size="tiny" :bordered="false" :type="item.indexed ? 'success' : 'warning'">
                    {{ item.indexed ? "已入库" : "未入库" }}
                  </n-tag>
                  <n-tag v-if="item.audioBadge" size="tiny" :bordered="false" type="info">{{ item.audioBadge }}</n-tag>
                  <n-tag v-else-if="item.ext" size="tiny" :bordered="false">{{ item.ext.replace(".", "").toUpperCase() }}</n-tag>
                </n-space>
              </template>
              <template v-else>
                <n-tag size="tiny" :bordered="false" :type="item.kind === 'image' ? 'info' : item.kind === 'lyrics' ? 'success' : 'default'">
                  {{ kindLabel(item.kind) }}
                </n-tag>
              </template>
            </div>

            <div class="fm-col-size mono">
              {{ item.isDir ? "—" : (item.size ? fmtBytes(item.size) : "—") }}
            </div>

            <div class="fm-col-actions" @click.stop>
              <n-space :size="4" justify="end" :wrap="false">
                <n-button
                  v-if="!item.isDir && item.kind === 'audio' && item.id"
                  size="tiny"
                  secondary
                  type="primary"
                  title="在线试听此音频文件"
                  @click="startAudioPreview(item)"
                >
                  <template #icon><n-icon><PlayOutline /></n-icon></template>
                </n-button>
                <n-button
                  v-if="!item.isDir && item.attachment && (item.kind === 'image' || item.kind === 'lyrics' || item.kind === 'text' || item.kind === 'cue')"
                  size="tiny"
                  secondary
                  type="info"
                  @click="openPreview(item)"
                >
                  {{ item.editable && capabilities.canEditText ? "编辑" : "预览" }}
                </n-button>
                <n-button v-if="capabilities.canRename" size="tiny" quaternary title="重命名" @click="openRenameModal(item)">
                  <template #icon><n-icon><CreateOutline /></n-icon></template>
                </n-button>
                <n-button v-if="capabilities.canMove" size="tiny" quaternary title="移动到…" @click="openMoveModal([item])">
                  <template #icon><n-icon><SwapHorizontalOutline /></n-icon></template>
                </n-button>
                <n-button v-if="capabilities.canDelete" size="tiny" quaternary type="error" title="删除" @click="confirmBatchDelete([item])">
                  <template #icon><n-icon><TrashOutline /></n-icon></template>
                </n-button>
              </n-space>
            </div>
          </div>
        </div>

        <!-- Grid View -->
        <div v-else class="fm-grid">
          <div
            v-for="item in visibleItems"
            :key="item.key"
            class="fm-grid-card"
            :class="{ selected: selectedKeys.has(item.key) }"
            @click="item.isDir ? navigateTo(activeRoot, item.relPath) : (item.kind === 'audio' ? startAudioPreview(item) : openPreview(item))"
          >
            <div class="fm-grid-check" @click.stop>
              <n-checkbox :checked="selectedKeys.has(item.key)" @update:checked="(v: boolean) => toggleSelect(item.key, v)" />
            </div>
            <div class="fm-grid-icon">{{ entryIcon(item) }}</div>
            <div class="fm-grid-name" :title="item.name">{{ item.name }}</div>
            <div class="fm-grid-meta">
              <span v-if="item.isDir">文件夹</span>
              <span v-else>{{ item.size ? fmtBytes(item.size) : kindLabel(item.kind) }}</span>
              <span v-if="item.kind === 'audio'" :style="{ color: item.indexed ? '#22c55e' : '#f59e0b' }">
                {{ item.indexed ? " · 已入库" : " · 未入库" }}
              </span>
            </div>
            <div class="fm-grid-actions" @click.stop>
              <n-button v-if="capabilities.canRename" size="tiny" quaternary @click="openRenameModal(item)">重命名</n-button>
              <n-button v-if="capabilities.canMove" size="tiny" quaternary @click="openMoveModal([item])">移动</n-button>
              <n-button v-if="capabilities.canDelete" size="tiny" quaternary type="error" @click="confirmBatchDelete([item])">删除</n-button>
            </div>
          </div>
        </div>
      </n-spin>

      <!-- Built-in Mini Audio Preview Bar -->
      <div v-if="previewAudio" class="fm-audio-bar">
        <div class="fm-audio-info">
          <span class="fm-audio-badge">🎵 试听</span>
          <strong class="fm-audio-title">{{ previewAudio.title || previewAudio.name }}</strong>
          <span v-if="previewAudio.artist" class="fm-audio-sub"> · {{ previewAudio.artist }}</span>
          <span v-if="previewAudio.size" class="fm-audio-sub mono"> ({{ fmtBytes(previewAudio.size) }})</span>
        </div>
        <audio
          ref="audioEl"
          controls
          autoplay
          :src="`/api/stream/${previewAudio.id}`"
          class="fm-audio-el"
        />
        <n-button size="tiny" quaternary @click="previewAudio = null">
          <template #icon><n-icon><CloseOutline /></n-icon></template>
        </n-button>
      </div>
    </section>

    <!-- Create Folder Modal -->
    <n-modal v-model:show="mkdirOpen" preset="card" title="新建文件夹" style="width: 420px; max-width: 92vw">
      <n-form label-placement="top" size="small">
        <n-form-item label="当前位置">
          <div class="mono" style="font-size: 12px; opacity: 0.72">{{ currentRootLabel }}/{{ currentPath }}</div>
        </n-form-item>
        <n-form-item label="文件夹名称">
          <n-input v-model:value="mkdirName" placeholder="例如：Beethoven - Complete Symphonies" @keyup.enter="submitMkdir" />
        </n-form-item>
      </n-form>
      <template #footer>
        <n-space justify="end">
          <n-button @click="mkdirOpen = false">取消</n-button>
          <n-button type="primary" :loading="opLoading" @click="submitMkdir">创建</n-button>
        </n-space>
      </template>
    </n-modal>

    <!-- Rename Modal -->
    <n-modal v-model:show="renameOpen" preset="card" title="重命名" style="width: 460px; max-width: 92vw">
      <n-form label-placement="top" size="small">
        <n-form-item label="原名称">
          <div class="mono" style="font-size: 12px; opacity: 0.72">{{ renameTarget?.name }}</div>
        </n-form-item>
        <n-form-item label="新名称（将自动同步更新曲库索引路径）">
          <n-input v-model:value="renameDraft" @keyup.enter="submitRename" />
        </n-form-item>
      </n-form>
      <template #footer>
        <n-space justify="end">
          <n-button @click="renameOpen = false">取消</n-button>
          <n-button type="primary" :loading="opLoading" @click="submitRename">保存重命名</n-button>
        </n-space>
      </template>
    </n-modal>

    <!-- Move To Folder Picker Modal -->
    <n-modal v-model:show="moveOpen" preset="card" :title="`移动 ${moveTargets.length} 项到目标目录`" style="width: 520px; max-width: 94vw">
      <div class="fm-move-picker">
        <div class="fm-move-head">
          <n-space align="center" :size="6">
            <n-button size="tiny" secondary :disabled="!moveBrowsePath" @click="moveGoUp">↑ 上一级</n-button>
            <span class="mono" style="font-size: 12px">/{{ moveBrowsePath }}</span>
          </n-space>
          <n-button size="tiny" quaternary @click="loadMoveDirs(moveBrowsePath)">刷新</n-button>
        </div>
        <n-spin :show="moveLoading">
          <div class="fm-move-list">
            <n-empty v-if="!moveLoading && !moveDirs.length" size="small" description="此目录下无子文件夹" style="padding: 20px 0" />
            <div
              v-for="d in moveDirs"
              :key="d.relPath"
              class="fm-move-dir-row"
              @click="loadMoveDirs(d.relPath)"
            >
              <span>📁 {{ d.name }}</span>
              <span style="font-size: 11.5px; opacity: 0.6">进入 →</span>
            </div>
          </div>
        </n-spin>
      </div>
      <template #footer>
        <n-space justify="space-between" style="width: 100%">
          <span style="font-size: 12px; opacity: 0.7">目标：{{ currentRootLabel }}/{{ moveBrowsePath || "(根目录)" }}</span>
          <n-space>
            <n-button @click="moveOpen = false">取消</n-button>
            <n-button type="primary" :loading="opLoading" @click="submitMove">确认移动到此目录</n-button>
          </n-space>
        </n-space>
      </template>
    </n-modal>

    <!-- Attachment Preview / Online Text & Lyrics Editor Modal -->
    <n-modal v-model:show="previewOpen" preset="card" :title="previewTitle" style="width: 720px; max-width: 94vw">
      <img
        v-if="previewImage"
        :src="previewImage"
        alt="Preview"
        style="max-width: 100%; max-height: 68vh; display: block; margin: 0 auto; border-radius: 8px"
      />
      <template v-else>
        <n-input
          v-if="previewEditable && capabilities.canEditText"
          v-model:value="previewText"
          type="textarea"
          :autosize="{ minRows: 12, maxRows: 24 }"
          class="mono"
        />
        <pre v-else class="fm-preview-pre">{{ previewText }}</pre>
      </template>
      <template v-if="previewEditable && capabilities.canEditText && !previewImage" #footer>
        <n-space justify="end">
          <n-button @click="previewOpen = false">关闭</n-button>
          <n-button type="primary" :loading="opLoading" @click="saveEditedText">保存修改</n-button>
        </n-space>
      </template>
    </n-modal>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from "vue";
import {
  NBreadcrumb,
  NBreadcrumbItem,
  NButton,
  NButtonGroup,
  NCheckbox,
  NEmpty,
  NForm,
  NFormItem,
  NIcon,
  NInput,
  NModal,
  NSelect,
  NSpace,
  NSpin,
  NTag,
  useDialog,
  useMessage,
} from "naive-ui";
import {
  ArrowBackOutline,
  ArrowForwardOutline,
  ArrowUpOutline,
  CloseOutline,
  CreateOutline,
  FolderOpenOutline,
  GridOutline,
  ListOutline,
  PlayOutline,
  RefreshOutline,
  SearchOutline,
  SwapHorizontalOutline,
  TrashOutline,
} from "@vicons/ionicons5";
import { callControl } from "../api/client";
import { fmtBytes } from "../utils/format";

const props = defineProps<{
  initialRoot?: string;
}>();

defineEmits<{
  (e: "scan-source", sourceId: string): void;
}>();

const message = useMessage();
const dialog = useDialog();

interface ExplorerRoot {
  id: string;
  name: string;
  rawName?: string;
  classical?: boolean;
  kind?: string;
  trackCount?: number;
}
interface DirEntry {
  id: string;
  name: string;
  relPath?: string;
  mtime?: number;
}
interface FileEntry {
  id?: number;
  name: string;
  relPath?: string;
  size?: number;
  mtime?: number;
  ext?: string;
  kind?: string;
  attachment?: boolean;
  editable?: boolean;
  indexed?: boolean;
  title?: string;
  artist?: string;
  album?: string;
  audioBadge?: string;
  duration?: number;
}
interface UnifiedItem {
  key: string;
  isDir: boolean;
  name: string;
  relPath: string;
  size: number;
  mtime: number;
  kind: string;
  ext: string;
  id?: number;
  attachment?: boolean;
  editable?: boolean;
  indexed?: boolean;
  title?: string;
  artist?: string;
  album?: string;
  audioBadge?: string;
  duration?: number;
}

const roots = ref<ExplorerRoot[]>([]);
const rootsLoading = ref(false);
const activeRoot = ref("");
const currentPath = ref("");
const loading = ref(false);
const opLoading = ref(false);

const rawDirs = ref<DirEntry[]>([]);
const rawFiles = ref<FileEntry[]>([]);
const treeNodes = ref<{ name: string; relPath: string }[]>([]);
const folderCoverUrl = ref("");
const summary = reactive({
  dirCount: 0,
  audioCount: 0,
  imageCount: 0,
  attachmentCount: 0,
  indexedCount: 0,
  totalBytes: 0,
  coverFile: "",
});
const capabilities = reactive({
  canWrite: false,
  canMkdir: false,
  canRename: false,
  canMove: false,
  canDelete: false,
  canEditText: false,
});

// History stack
const history = ref<{ root: string; path: string }[]>([]);
const historyIdx = ref(-1);
const canGoBack = computed(() => historyIdx.value > 0);
const canGoForward = computed(() => historyIdx.value >= 0 && historyIdx.value < history.value.length - 1);

// View / filter / sort
const viewMode = ref<"list" | "grid">("list");
const searchText = ref("");
const typeFilter = ref<"all" | "dir" | "audio" | "image" | "text" | "unindexed">("all");
const sortBy = ref<"name" | "size" | "kind" | "mtime">("name");
const sortDesc = ref(false);

// Path direct edit
const editingPath = ref(false);
const pathDraft = ref("");

// Selection
const selectedKeys = ref<Set<string>>(new Set());

// Audio audition
const previewAudio = ref<UnifiedItem | null>(null);
const audioEl = ref<HTMLAudioElement | null>(null);

// Modals
const mkdirOpen = ref(false);
const mkdirName = ref("");
const renameOpen = ref(false);
const renameTarget = ref<UnifiedItem | null>(null);
const renameDraft = ref("");
const moveOpen = ref(false);
const moveTargets = ref<UnifiedItem[]>([]);
const moveBrowsePath = ref("");
const moveDirs = ref<{ name: string; relPath: string }[]>([]);
const moveLoading = ref(false);

const previewOpen = ref(false);
const previewTitle = ref("");
const previewRelPath = ref("");
const previewImage = ref("");
const previewText = ref("");
const previewEditable = ref(false);

const currentRootLabel = computed(() => {
  const f = roots.value.find((r) => r.id === activeRoot.value);
  return f?.rawName || f?.name || activeRoot.value || "未选择存储源";
});

const crumbs = computed(() => {
  const parts = (currentPath.value || "").split("/").filter(Boolean);
  let acc = "";
  return parts.map((p) => {
    acc = acc ? `${acc}/${p}` : p;
    return { label: p, path: acc };
  });
});

const allItems = computed<UnifiedItem[]>(() => {
  const dirs: UnifiedItem[] = rawDirs.value.map((d) => {
    const rel = d.relPath || d.id || (currentPath.value ? `${currentPath.value}/${d.name}` : d.name);
    return {
      key: `dir:${rel}`,
      isDir: true,
      name: d.name,
      relPath: rel,
      size: 0,
      mtime: Number(d.mtime || 0),
      kind: "dir",
      ext: "",
    };
  });
  const files: UnifiedItem[] = rawFiles.value.map((f) => {
    const rel = f.relPath || (currentPath.value ? `${currentPath.value}/${f.name}` : f.name);
    const ext = f.ext || (f.name.includes(".") ? `.${f.name.split(".").pop()!.toLowerCase()}` : "");
    const kind = f.kind || (f.attachment ? ([".jpg", ".jpeg", ".png", ".webp"].includes(ext) ? "image" : "text") : "audio");
    return {
      key: `file:${rel}`,
      isDir: false,
      name: f.name,
      relPath: rel,
      size: Number(f.size || 0),
      mtime: Number(f.mtime || 0),
      kind,
      ext,
      id: f.id,
      attachment: Boolean(f.attachment),
      editable: Boolean(f.editable),
      indexed: f.indexed,
      title: f.title,
      artist: f.artist,
      album: f.album,
      audioBadge: f.audioBadge,
      duration: f.duration,
    };
  });
  return [...dirs, ...files];
});

const filterPills = computed(() => {
  const items = allItems.value;
  const dirN = items.filter((i) => i.isDir).length;
  const audioN = items.filter((i) => !i.isDir && i.kind === "audio").length;
  const imgN = items.filter((i) => !i.isDir && i.kind === "image").length;
  const txtN = items.filter((i) => !i.isDir && (i.kind === "lyrics" || i.kind === "text" || i.kind === "cue")).length;
  const unindexedN = items.filter((i) => !i.isDir && i.kind === "audio" && i.indexed === false).length;
  const pills: { key: typeof typeFilter.value; label: string; count: number }[] = [
    { key: "all", label: "全部", count: items.length },
  ];
  if (dirN > 0) pills.push({ key: "dir", label: "目录", count: dirN });
  if (audioN > 0) pills.push({ key: "audio", label: "音频", count: audioN });
  if (imgN > 0) pills.push({ key: "image", label: "图片", count: imgN });
  if (txtN > 0) pills.push({ key: "text", label: "歌词/文本", count: txtN });
  if (unindexedN > 0) pills.push({ key: "unindexed", label: "未入库", count: unindexedN });
  return pills;
});

const visibleItems = computed(() => {
  const q = searchText.value.trim().toLowerCase();
  const filtered = allItems.value.filter((item) => {
    if (typeFilter.value === "dir" && !item.isDir) return false;
    if (typeFilter.value === "audio" && (item.isDir || item.kind !== "audio")) return false;
    if (typeFilter.value === "image" && (item.isDir || item.kind !== "image")) return false;
    if (typeFilter.value === "text" && (item.isDir || !["lyrics", "text", "cue"].includes(item.kind))) return false;
    if (typeFilter.value === "unindexed" && (item.isDir || item.kind !== "audio" || item.indexed !== false)) return false;
    if (!q) return true;
    const hay = `${item.name} ${item.title || ""} ${item.artist || ""} ${item.album || ""}`.toLowerCase();
    return hay.includes(q);
  });

  const mult = sortDesc.value ? -1 : 1;
  return [...filtered].sort((a, b) => {
    if (a.isDir !== b.isDir) return a.isDir ? -1 : 1;
    if (sortBy.value === "size") return (a.size - b.size) * mult || a.name.localeCompare(b.name, "zh-CN", { numeric: true });
    if (sortBy.value === "mtime") return (a.mtime - b.mtime) * mult || a.name.localeCompare(b.name, "zh-CN", { numeric: true });
    if (sortBy.value === "kind") return a.kind.localeCompare(b.kind) * mult || a.name.localeCompare(b.name, "zh-CN", { numeric: true });
    return a.name.localeCompare(b.name, "zh-CN", { numeric: true }) * mult;
  });
});

const selectedItems = computed(() => allItems.value.filter((i) => selectedKeys.value.has(i.key)));
const allVisibleSelected = computed(() => visibleItems.value.length > 0 && visibleItems.value.every((i) => selectedKeys.value.has(i.key)));
const someVisibleSelected = computed(() => !allVisibleSelected.value && visibleItems.value.some((i) => selectedKeys.value.has(i.key)));

function entryIcon(item: UnifiedItem): string {
  if (item.isDir) return "📁";
  if (item.kind === "audio") return "🎵";
  if (item.kind === "image") return "🖼️";
  if (item.kind === "lyrics") return "📝";
  if (item.kind === "cue") return "💿";
  return "📄";
}

function kindLabel(kind: string): string {
  if (kind === "image") return "图片";
  if (kind === "lyrics") return "歌词";
  if (kind === "cue") return "CUE";
  if (kind === "text") return "文本";
  return "文件";
}

function fmtDuration(sec?: number): string {
  if (!sec || sec <= 0) return "";
  const m = Math.floor(sec / 60);
  const s = sec % 60;
  return `${m}:${String(s).padStart(2, "0")}`;
}

function toggleSelect(key: string, checked: boolean) {
  const next = new Set(selectedKeys.value);
  if (checked) next.add(key);
  else next.delete(key);
  selectedKeys.value = next;
}

function toggleSelectAll(checked: boolean) {
  if (checked) selectAllVisible();
  else clearSelection();
}

function selectAllVisible() {
  selectedKeys.value = new Set(visibleItems.value.map((i) => i.key));
}

function clearSelection() {
  selectedKeys.value = new Set();
}

async function reloadRoots(preferRoot?: string) {
  rootsLoading.value = true;
  try {
    const res = await callControl<{ folders?: ExplorerRoot[] }>("files", {});
    roots.value = res.folders || [];
    const target = preferRoot || activeRoot.value || props.initialRoot || roots.value[0]?.id || "";
    if (target && roots.value.some((r) => r.id === target)) {
      await navigateTo(target, target === activeRoot.value ? currentPath.value : "", false);
    } else if (roots.value[0]) {
      await navigateTo(roots.value[0].id, "", false);
    }
  } catch {
    roots.value = [];
  } finally {
    rootsLoading.value = false;
  }
}

async function selectRoot(rootId: string) {
  if (rootId === activeRoot.value && currentPath.value === "") return;
  await navigateTo(rootId, "");
}

async function navigateTo(rootId: string, path: string, pushHistory = true) {
  if (!rootId) return;
  const cleanPath = (path || "").replace(/^\/+|\/+$/g, "");
  activeRoot.value = rootId;
  currentPath.value = cleanPath;
  searchText.value = "";
  typeFilter.value = "all";
  clearSelection();
  folderCoverUrl.value = "";

  if (pushHistory) {
    const sliced = history.value.slice(0, historyIdx.value + 1);
    const prev = sliced[sliced.length - 1];
    if (!prev || prev.root !== rootId || prev.path !== cleanPath) {
      sliced.push({ root: rootId, path: cleanPath });
      history.value = sliced.slice(-40);
      historyIdx.value = history.value.length - 1;
    }
  }

  loading.value = true;
  try {
    const res = await callControl<{
      directories?: DirEntry[];
      files?: FileEntry[];
      summary?: Partial<typeof summary>;
      capabilities?: Partial<typeof capabilities>;
    }>("file-directory", { root: rootId, path: cleanPath });

    rawDirs.value = res.directories || [];
    rawFiles.value = res.files || [];
    treeNodes.value = rawDirs.value.map((d) => ({
      name: d.name,
      relPath: d.relPath || d.id || (cleanPath ? `${cleanPath}/${d.name}` : d.name),
    }));

    const s = res.summary;
    if (s) {
      summary.dirCount = Number(s.dirCount || 0);
      summary.audioCount = Number(s.audioCount || 0);
      summary.imageCount = Number(s.imageCount || 0);
      summary.attachmentCount = Number(s.attachmentCount || 0);
      summary.indexedCount = Number(s.indexedCount || 0);
      summary.totalBytes = Number(s.totalBytes || 0);
      summary.coverFile = String(s.coverFile || "");
    } else {
      summary.dirCount = rawDirs.value.length;
      summary.audioCount = rawFiles.value.filter((f) => !f.attachment).length;
      summary.attachmentCount = rawFiles.value.filter((f) => f.attachment).length;
      summary.indexedCount = summary.audioCount;
      summary.totalBytes = rawFiles.value.reduce((acc, f) => acc + Number(f.size || 0), 0);
      summary.coverFile = "";
    }

    const cap = res.capabilities;
    capabilities.canWrite = Boolean(cap?.canWrite);
    capabilities.canMkdir = Boolean(cap?.canMkdir);
    capabilities.canRename = Boolean(cap?.canRename);
    capabilities.canMove = Boolean(cap?.canMove);
    capabilities.canDelete = Boolean(cap?.canDelete);
    capabilities.canEditText = Boolean(cap?.canEditText);

    if (summary.coverFile) {
      void loadFolderCoverThumb(rootId, cleanPath, summary.coverFile);
    }
  } catch (err) {
    message.error(`读取目录失败：${err instanceof Error ? err.message : "未知错误"}`);
  } finally {
    loading.value = false;
  }
}

async function loadFolderCoverThumb(rootId: string, path: string, fileName: string) {
  try {
    const res = await callControl<{ image?: string }>("file-directory", {
      root: rootId,
      path,
      preview: "attachment",
      name: fileName,
    });
    if (rootId === activeRoot.value && path === currentPath.value && res.image) {
      folderCoverUrl.value = `data:image/jpeg;base64,${res.image}`;
    }
  } catch {
    // ignore cover thumbnail failure
  }
}

function goBack() {
  if (!canGoBack.value) return;
  historyIdx.value -= 1;
  const h = history.value[historyIdx.value];
  void navigateTo(h.root, h.path, false);
}

function goForward() {
  if (!canGoForward.value) return;
  historyIdx.value += 1;
  const h = history.value[historyIdx.value];
  void navigateTo(h.root, h.path, false);
}

function goUp() {
  const parts = currentPath.value.split("/").filter(Boolean);
  parts.pop();
  void navigateTo(activeRoot.value, parts.join("/"));
}

function refreshCurrent() {
  if (activeRoot.value) void navigateTo(activeRoot.value, currentPath.value, false);
  else void reloadRoots();
}

function startEditPath() {
  pathDraft.value = currentPath.value;
  editingPath.value = true;
}

function commitEditPath() {
  editingPath.value = false;
  void navigateTo(activeRoot.value, pathDraft.value.trim());
}

function onRowDoubleClick(item: UnifiedItem) {
  if (item.isDir) void navigateTo(activeRoot.value, item.relPath);
  else if (item.kind === "audio" && item.id) startAudioPreview(item);
  else if (item.attachment) void openPreview(item);
}

function startAudioPreview(item: UnifiedItem) {
  if (!item.id) return;
  previewAudio.value = item;
}

function previewFolderCover() {
  if (!folderCoverUrl.value) return;
  previewTitle.value = summary.coverFile || "专辑封面";
  previewRelPath.value = "";
  previewImage.value = folderCoverUrl.value;
  previewText.value = "";
  previewEditable.value = false;
  previewOpen.value = true;
}

async function openPreview(item: UnifiedItem) {
  try {
    const res = await callControl<{ image?: string; text?: string }>("file-directory", {
      root: activeRoot.value,
      path: currentPath.value,
      preview: "attachment",
      name: item.name,
    });
    previewTitle.value = item.name;
    previewRelPath.value = item.relPath;
    previewImage.value = res.image ? `data:image/jpeg;base64,${res.image}` : "";
    previewText.value = res.text || "";
    previewEditable.value = !res.image && Boolean(item.editable || ["lyrics", "text", "cue"].includes(item.kind));
    previewOpen.value = true;
  } catch (err) {
    message.error(err instanceof Error ? err.message : "预览失败");
  }
}

async function saveEditedText() {
  if (!previewRelPath.value) return;
  opLoading.value = true;
  try {
    await callControl("file-ops", {
      root: activeRoot.value,
      action: "write-text",
      relPath: previewRelPath.value,
      text: previewText.value,
    });
    message.success(`已保存：${previewTitle.value}`);
    previewOpen.value = false;
    await refreshCurrent();
  } catch (err) {
    message.error(err instanceof Error ? err.message : "保存失败");
  } finally {
    opLoading.value = false;
  }
}

function openMkdirModal() {
  mkdirName.value = "";
  mkdirOpen.value = true;
}

async function submitMkdir() {
  const name = mkdirName.value.trim();
  if (!name) return;
  opLoading.value = true;
  try {
    await callControl("file-ops", {
      root: activeRoot.value,
      action: "mkdir",
      path: currentPath.value,
      name,
    });
    message.success(`已创建目录：${name}`);
    mkdirOpen.value = false;
    await refreshCurrent();
  } catch (err) {
    message.error(err instanceof Error ? err.message : "创建目录失败");
  } finally {
    opLoading.value = false;
  }
}

function openRenameModal(item: UnifiedItem) {
  renameTarget.value = item;
  renameDraft.value = item.name;
  renameOpen.value = true;
}

async function submitRename() {
  if (!renameTarget.value) return;
  const newName = renameDraft.value.trim();
  if (!newName || newName === renameTarget.value.name) {
    renameOpen.value = false;
    return;
  }
  opLoading.value = true;
  try {
    const res = await callControl<{ indexedUpdated?: number }>("file-ops", {
      root: activeRoot.value,
      action: "rename",
      from: renameTarget.value.relPath,
      newName,
      isDir: renameTarget.value.isDir,
    });
    const extra = res.indexedUpdated ? `（已同步更新 ${res.indexedUpdated} 条曲库索引）` : "";
    message.success(`已重命名为「${newName}」${extra}`);
    renameOpen.value = false;
    await refreshCurrent();
  } catch (err) {
    message.error(err instanceof Error ? err.message : "重命名失败");
  } finally {
    opLoading.value = false;
  }
}

async function openMoveModal(items: UnifiedItem[]) {
  if (!items.length) return;
  moveTargets.value = items;
  moveOpen.value = true;
  await loadMoveDirs(currentPath.value);
}

async function loadMoveDirs(path: string) {
  moveBrowsePath.value = (path || "").replace(/^\/+|\/+$/g, "");
  moveLoading.value = true;
  try {
    const res = await callControl<{ directories?: DirEntry[] }>("file-ops", {
      root: activeRoot.value,
      action: "list-dirs",
      path: moveBrowsePath.value,
    });
    moveDirs.value = (res.directories || []).map((d) => ({
      name: d.name,
      relPath: d.relPath || d.id || (moveBrowsePath.value ? `${moveBrowsePath.value}/${d.name}` : d.name),
    }));
  } catch (err) {
    message.error(err instanceof Error ? err.message : "读取目标目录失败");
  } finally {
    moveLoading.value = false;
  }
}

function moveGoUp() {
  const parts = moveBrowsePath.value.split("/").filter(Boolean);
  parts.pop();
  void loadMoveDirs(parts.join("/"));
}

async function submitMove() {
  opLoading.value = true;
  try {
    const res = await callControl<{ moved?: number; indexedUpdated?: number; errors?: string[] }>("file-ops", {
      root: activeRoot.value,
      action: "move",
      targetDir: moveBrowsePath.value,
      items: moveTargets.value.map((i) => ({ relPath: i.relPath, isDir: i.isDir })),
    });
    const extra = res.indexedUpdated ? `，同步更新 ${res.indexedUpdated} 条索引` : "";
    if (res.errors?.length) {
      message.warning(`已移动 ${res.moved || 0} 项${extra}；部分失败：${res.errors[0]}`);
    } else {
      message.success(`已移动 ${res.moved || 0} 项${extra}`);
    }
    moveOpen.value = false;
    clearSelection();
    await refreshCurrent();
  } catch (err) {
    message.error(err instanceof Error ? err.message : "移动失败");
  } finally {
    opLoading.value = false;
  }
}

function confirmBatchDelete(items: UnifiedItem[]) {
  if (!items.length) return;
  const dirCount = items.filter((i) => i.isDir).length;
  const previewNames = items.slice(0, 3).map((i) => i.name).join("、") + (items.length > 3 ? ` 等共 ${items.length} 项` : "");
  dialog.error({
    title: `永久删除 ${items.length} 项文件？`,
    content: `将从存储源物理删除：${previewNames}${dirCount > 0 ? "（包含目录及其内全部文件）" : ""}，并同步移除对应曲库索引。此操作不可撤销！`,
    positiveText: "确认永久删除",
    negativeText: "取消",
    onPositiveClick: async () => {
      opLoading.value = true;
      try {
        const res = await callControl<{ deleted?: number; indexedRemoved?: number; errors?: string[] }>("file-ops", {
          root: activeRoot.value,
          action: "delete",
          items: items.map((i) => ({ relPath: i.relPath, isDir: i.isDir })),
        });
        const extra = res.indexedRemoved ? `，已移除 ${res.indexedRemoved} 条曲库索引` : "";
        if (res.errors?.length) {
          message.warning(`已删除 ${res.deleted || 0} 项${extra}；失败：${res.errors[0]}`);
        } else {
          message.success(`已删除 ${res.deleted || 0} 项${extra}`);
        }
        clearSelection();
        await refreshCurrent();
      } catch (err) {
        message.error(err instanceof Error ? err.message : "删除失败");
      } finally {
        opLoading.value = false;
      }
    },
  });
}

watch(
  () => props.initialRoot,
  (next) => {
    if (next && next !== activeRoot.value) {
      void navigateTo(next, "");
    }
  },
);

defineExpose({
  openSource(rootId: string, path = "") {
    void navigateTo(rootId, path);
  },
  reloadRoots,
});

onMounted(() => {
  void reloadRoots(props.initialRoot);
});
</script>

<style scoped>
.fm-shell {
  display: grid;
  grid-template-columns: 256px minmax(0, 1fr);
  gap: 16px;
  min-height: 540px;
}
.fm-sidebar {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 12px;
  border-radius: 12px;
  background: rgba(128, 128, 128, 0.05);
  border: 1px solid rgba(128, 128, 128, 0.14);
}
.fm-sidebar-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 2px 4px;
}
.fm-sidebar-title {
  font-size: 12px;
  font-weight: 700;
  opacity: 0.72;
  letter-spacing: 0.03em;
}
.fm-muted-num {
  font-size: 11px;
  opacity: 0.55;
}
.fm-root-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.fm-root-item {
  padding: 9px 10px;
  border-radius: 9px;
  border: 1px solid rgba(128, 128, 128, 0.14);
  cursor: pointer;
  transition: background 0.15s ease, border-color 0.15s ease;
}
.fm-root-item:hover {
  background: rgba(128, 128, 128, 0.08);
}
.fm-root-item.active {
  background: rgba(229, 184, 105, 0.14);
  border-color: rgba(229, 184, 105, 0.45);
}
.fm-root-top {
  display: flex;
  align-items: center;
  gap: 6px;
}
.fm-root-name {
  font-size: 13px;
  font-weight: 650;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.fm-root-meta {
  display: flex;
  align-items: center;
  gap: 5px;
  margin-top: 5px;
  flex-wrap: wrap;
}
.fm-root-count {
  font-size: 11px;
  opacity: 0.65;
  margin-left: auto;
}
.fm-tree-section {
  border-top: 1px solid rgba(128, 128, 128, 0.12);
  padding-top: 6px;
}
.fm-tree-list {
  display: flex;
  flex-direction: column;
  gap: 2px;
  max-height: 280px;
  overflow-y: auto;
  margin-top: 4px;
}
.fm-tree-btn {
  display: flex;
  align-items: center;
  gap: 6px;
  width: 100%;
  padding: 5px 8px;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: inherit;
  font-size: 12.5px;
  text-align: left;
  cursor: pointer;
}
.fm-tree-btn:hover {
  background: rgba(128, 128, 128, 0.1);
}
.fm-tree-btn.active {
  background: rgba(229, 184, 105, 0.16);
  color: #e5b869;
  font-weight: 650;
}
.fm-tree-label {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.fm-main {
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-width: 0;
}
.fm-toolbar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.fm-nav-group {
  display: flex;
  align-items: center;
  gap: 4px;
}
.fm-path-bar {
  flex: 1;
  min-width: 200px;
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 4px 10px;
  border-radius: 8px;
  background: rgba(128, 128, 128, 0.06);
  border: 1px solid rgba(128, 128, 128, 0.14);
  overflow-x: auto;
}
.fm-subbar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.fm-filter-pills {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  flex: 1;
}
.fm-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 27px;
  padding: 0 10px;
  border-radius: 999px;
  border: 1px solid rgba(128, 128, 128, 0.18);
  background: transparent;
  color: inherit;
  font-size: 12px;
  cursor: pointer;
  opacity: 0.78;
}
.fm-pill:hover {
  opacity: 1;
  border-color: rgba(229, 184, 105, 0.5);
}
.fm-pill.active {
  opacity: 1;
  background: rgba(229, 184, 105, 0.16);
  border-color: rgba(229, 184, 105, 0.55);
  color: #e5b869;
  font-weight: 650;
}
.fm-pill-num {
  font-size: 11px;
  opacity: 0.72;
}
.fm-sort-group {
  display: flex;
  align-items: center;
  gap: 4px;
}
.fm-summary-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 8px 12px;
  border-radius: 9px;
  background: rgba(128, 128, 128, 0.05);
  border: 1px solid rgba(128, 128, 128, 0.12);
  font-size: 12.5px;
}
.fm-summary-left {
  display: flex;
  align-items: center;
  gap: 10px;
}
.fm-folder-cover {
  width: 36px;
  height: 36px;
  border-radius: 6px;
  object-fit: cover;
  cursor: pointer;
  border: 1px solid rgba(128, 128, 128, 0.2);
}
.fm-summary-text {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  opacity: 0.85;
}
.fm-summary-indexed {
  opacity: 0.72;
  font-size: 12px;
}
.fm-readonly-hint {
  font-size: 11.5px;
  color: #f59e0b;
}
.fm-batch-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  padding: 8px 12px;
  border-radius: 9px;
  background: rgba(229, 184, 105, 0.12);
  border: 1px solid rgba(229, 184, 105, 0.35);
}
.fm-table {
  display: flex;
  flex-direction: column;
  border: 1px solid rgba(128, 128, 128, 0.14);
  border-radius: 10px;
  overflow: hidden;
}
.fm-row {
  display: grid;
  grid-template-columns: 34px minmax(0, 1fr) 150px 88px 144px;
  gap: 10px;
  align-items: center;
  padding: 8px 12px;
  border-bottom: 1px solid rgba(128, 128, 128, 0.1);
  font-size: 13px;
  transition: background 0.12s ease;
}
.fm-row:last-child {
  border-bottom: none;
}
.fm-row:hover:not(.fm-row-head) {
  background: rgba(128, 128, 128, 0.06);
}
.fm-row.selected {
  background: rgba(229, 184, 105, 0.1);
}
.fm-row.playing {
  background: rgba(34, 197, 94, 0.08);
}
.fm-row-head {
  font-size: 11.5px;
  font-weight: 700;
  opacity: 0.65;
  background: rgba(128, 128, 128, 0.05);
}
.fm-col-name {
  display: flex;
  align-items: center;
  gap: 9px;
  min-width: 0;
}
.fm-col-name.clickable {
  cursor: pointer;
}
.fm-col-name.clickable:hover .fm-entry-title {
  color: #e5b869;
}
.fm-entry-icon {
  font-size: 16px;
  flex-shrink: 0;
}
.fm-entry-text {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.fm-entry-title {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 560;
}
.fm-entry-sub {
  font-size: 11.5px;
  opacity: 0.64;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.fm-col-size {
  text-align: right;
  font-size: 12px;
  opacity: 0.72;
}
.fm-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(172px, 1fr));
  gap: 10px;
}
.fm-grid-card {
  position: relative;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 6px;
  padding: 14px 10px 10px;
  border-radius: 10px;
  border: 1px solid rgba(128, 128, 128, 0.15);
  background: rgba(128, 128, 128, 0.04);
  cursor: pointer;
  text-align: center;
  transition: border-color 0.14s ease, background 0.14s ease;
}
.fm-grid-card:hover {
  border-color: rgba(229, 184, 105, 0.45);
  background: rgba(128, 128, 128, 0.08);
}
.fm-grid-card.selected {
  border-color: rgba(229, 184, 105, 0.65);
  background: rgba(229, 184, 105, 0.12);
}
.fm-grid-check {
  position: absolute;
  top: 8px;
  left: 8px;
}
.fm-grid-icon {
  font-size: 28px;
  margin-top: 6px;
}
.fm-grid-name {
  font-size: 12.5px;
  font-weight: 600;
  width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.fm-grid-meta {
  font-size: 11px;
  opacity: 0.65;
}
.fm-grid-actions {
  display: flex;
  gap: 2px;
  margin-top: 2px;
}
.fm-audio-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  padding: 10px 14px;
  border-radius: 10px;
  background: rgba(229, 184, 105, 0.12);
  border: 1px solid rgba(229, 184, 105, 0.35);
}
.fm-audio-info {
  flex: 1;
  min-width: 180px;
  font-size: 12.5px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.fm-audio-badge {
  color: #e5b869;
  font-weight: 700;
  margin-right: 6px;
}
.fm-audio-sub {
  opacity: 0.72;
}
.fm-audio-el {
  height: 32px;
  max-width: 320px;
}
.fm-move-picker {
  border: 1px solid rgba(128, 128, 128, 0.16);
  border-radius: 10px;
  overflow: hidden;
}
.fm-move-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 10px;
  background: rgba(128, 128, 128, 0.06);
  border-bottom: 1px solid rgba(128, 128, 128, 0.12);
}
.fm-move-list {
  max-height: 280px;
  overflow-y: auto;
}
.fm-move-dir-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 9px 12px;
  border-bottom: 1px solid rgba(128, 128, 128, 0.1);
  cursor: pointer;
  font-size: 13px;
}
.fm-move-dir-row:hover {
  background: rgba(128, 128, 128, 0.08);
}
.fm-preview-pre {
  margin: 0;
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 65vh;
  overflow: auto;
  font-size: 12.5px;
  line-height: 1.6;
  padding: 12px;
  border-radius: 8px;
  background: rgba(0, 0, 0, 0.25);
}
@media (max-width: 960px) {
  .fm-shell {
    grid-template-columns: 1fr;
  }
  .fm-row {
    grid-template-columns: 30px minmax(0, 1fr) 86px 120px;
  }
  .fm-col-kind {
    display: none;
  }
}
</style>
