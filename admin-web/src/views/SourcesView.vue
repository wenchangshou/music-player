<template>
  <div>
    <div class="page-header">
      <div>
        <h2>音源与存储管理</h2>
        <p>挂载 WebDAV（OpenList / AList / CloudDrive2）、Samba / SMB 共享或本地目录，管理索引扫描与文件浏览。</p>
      </div>
      <n-space>
        <n-button secondary @click="scanSource('')">
          <template #icon><n-icon><RefreshOutline /></n-icon></template>
          扫描全部音源
        </n-button>
        <n-button type="primary" @click="openEditor(null)">
          <template #icon><n-icon><AddOutline /></n-icon></template>
          添加存储源
        </n-button>
      </n-space>
    </div>

    <!-- Sources Grid -->
    <n-card title="已配置存储源" size="small" style="margin-bottom: 16px">
      <template #header-extra>
        <n-tag size="small" round :bordered="false">
          <template v-if="enabledCount < sources.length">
            已启用 {{ enabledCount }} / 共 {{ sources.length }} 个音源
          </template>
          <template v-else>{{ sources.length }} 个音源</template>
        </n-tag>
      </template>

      <n-empty v-if="!sources.length" description="尚未配置任何存储源，点击右上角添加" style="padding: 28px 0" />

      <div v-else class="source-list">
        <div v-for="s in sources" :key="s.id" class="source-row" :class="{ disabled: !s.enabled }">
          <div class="source-info">
            <n-space align="center" :size="6" wrap>
              <strong style="font-size: 14.5px">{{ s.name }}</strong>
              <n-tag v-if="!s.enabled" size="tiny" type="default" :bordered="false">⏸ 已禁用</n-tag>
              <n-tag size="tiny" type="info" :bordered="false">{{ s.kind.toUpperCase() }}</n-tag>
              <n-tag size="tiny" :type="s.libraryType === 'classical' ? 'warning' : 'default'" :bordered="false">
                {{ s.libraryType === "classical" ? "🎻 古典音乐馆" : "🎵 本地曲库" }}
              </n-tag>
              <n-tag v-if="s.kind === 'webdav' && s.config.direct302 !== false" size="tiny" type="success" :bordered="false">
                ⚡ 302 直连
              </n-tag>
              <n-tag v-if="s.rateLimited" size="tiny" type="warning" :bordered="false">🛡️ 防风控</n-tag>
            </n-space>
            <div class="source-path mono">
              {{ formatSourceLocation(s) }} · {{ s.trackCount.toLocaleString() }} 首曲目
              <span v-if="s.lastScanAt"> · 上次扫描 {{ fmtTimeAgo(s.lastScanAt) }}</span>
            </div>
            <div v-if="s.lastError" style="color: #ef4444; font-size: 12px; margin-top: 3px">
              最近错误：{{ s.lastError }}
            </div>
          </div>

          <n-space :size="6" align="center">
            <n-button
              size="small"
              secondary
              :type="s.enabled ? 'warning' : 'success'"
              :loading="togglingId === s.id"
              @click="toggleSourceEnabled(s)"
            >
              {{ s.enabled ? "禁用" : "启用" }}
            </n-button>
            <n-button size="small" secondary :disabled="!s.enabled" @click="scanSource(s.id)">扫描</n-button>
            <n-button size="small" secondary type="info" :disabled="!s.enabled" @click="browseDir(s.id, '')">浏览目录</n-button>
            <n-button size="small" secondary @click="openEditor(s)">编辑</n-button>
            <n-button size="small" secondary type="error" @click="confirmDelete(s)">删除</n-button>
          </n-space>
        </div>
      </div>
    </n-card>

    <!-- Built-in Storage File Explorer -->
    <n-card title="存储目录浏览器" size="small">
      <template #header-extra>
        <n-space>
          <n-button v-if="explorerPath" size="tiny" secondary @click="goUp">↑ 上一级</n-button>
          <n-button size="tiny" quaternary @click="refreshExplorer">刷新</n-button>
        </n-space>
      </template>

      <div class="explorer-layout">
        <div class="explorer-roots">
          <div
            v-for="r in explorerRoots"
            :key="r.id"
            class="root-btn"
            :class="{ active: r.id === explorerRoot }"
            @click="browseDir(r.id, '')"
          >
            📁 {{ r.name }}
          </div>
          <div v-if="!explorerRoots.length" style="opacity: 0.6; font-size: 12.5px; padding: 12px">暂无可用存储目录</div>
        </div>

        <div class="explorer-content">
          <n-breadcrumb style="margin-bottom: 10px">
            <n-breadcrumb-item @click="browseDir(explorerRoot, '')">
              {{ currentRootName }}
            </n-breadcrumb-item>
            <n-breadcrumb-item v-for="c in crumbs" :key="c.path" @click="browseDir(explorerRoot, c.path)">
              {{ c.label }}
            </n-breadcrumb-item>
          </n-breadcrumb>

          <n-spin :show="explorerLoading">
            <n-empty
              v-if="!explorerLoading && !dirFolders.length && !dirAudio.length && !dirAttachments.length"
              description="当前目录为空"
              style="padding: 28px 0"
            />
            <div v-else class="file-list">
              <div
                v-for="d in dirFolders"
                :key="d.id"
                class="file-item clickable"
                @click="browseDir(explorerRoot, d.id)"
              >
                <span>📁 {{ d.name }}</span>
                <span class="file-meta">目录 →</span>
              </div>
              <div v-for="f in dirAudio" :key="f.name" class="file-item">
                <span>🎵 {{ f.name }}</span>
                <span class="file-meta">{{ f.size ? fmtBytes(f.size) : "" }}</span>
              </div>
              <div
                v-for="a in dirAttachments"
                :key="a.name"
                class="file-item clickable"
                @click="previewAttachment(a.name)"
              >
                <span>📄 {{ a.name }}</span>
                <n-button text type="primary" size="tiny">预览</n-button>
              </div>
            </div>
          </n-spin>
        </div>
      </div>
    </n-card>

    <!-- Add / Edit Source Drawer -->
    <n-drawer v-model:show="editorOpen" :width="520" placement="right">
      <n-drawer-content :title="form.id ? `编辑存储源：${form.name}` : '添加存储源'" closable>
        <n-form label-placement="top" size="small">
          <n-grid :cols="2" :x-gap="12">
            <n-form-item-gi label="存储协议">
              <n-select
                v-model:value="form.kind"
                :options="[
                  { label: 'WebDAV (OpenList / AList / CloudDrive2)', value: 'webdav' },
                  { label: 'Samba / SMB 局域网共享', value: 'smb' },
                  { label: '服务器本地目录', value: 'local' },
                ]"
              />
            </n-form-item-gi>
            <n-form-item-gi label="归属音乐馆（严格隔离）">
              <n-select
                v-model:value="form.libraryType"
                :options="[
                  { label: '🎵 本地曲库（标准音乐源）', value: 'standard' },
                  { label: '🎻 古典音乐馆（作品/乐章/版本）', value: 'classical' },
                ]"
              />
            </n-form-item-gi>
            <n-form-item-gi :span="2" label="音源显示名称">
              <n-input v-model:value="form.name" placeholder="例如：115网盘无损库 / 家庭 NAS 古典馆" />
            </n-form-item-gi>
          </n-grid>

          <!-- WebDAV Fields -->
          <template v-if="form.kind === 'webdav'">
            <n-form-item label="WebDAV 服务地址 (URL)">
              <n-input v-model:value="form.davUrl" placeholder="http://127.0.0.1:5244/dav" />
            </n-form-item>
            <n-form-item label="子目录路径（可选）">
              <n-input v-model:value="form.davSubpath" placeholder="/115/音乐下载" />
            </n-form-item>
            <n-grid :cols="2" :x-gap="12">
              <n-form-item-gi label="用户名">
                <n-input v-model:value="form.davUser" autocomplete="off" />
              </n-form-item-gi>
              <n-form-item-gi label="密码（编辑留空则保留原密码）">
                <n-input v-model:value="form.davPass" type="password" show-password-on="click" autocomplete="new-password" />
              </n-form-item-gi>
            </n-grid>
            <n-card size="small" style="margin-bottom: 12px">
              <n-checkbox v-model:checked="form.davDirect302">
                <strong>⚡ 开启 OpenList / WebDAV 302 网盘直连分流（推荐）</strong>
              </n-checkbox>
              <div style="font-size: 12px; opacity: 0.68; margin-top: 4px; padding-left: 24px">
                播放时直接 302 跳转至 115 / 阿里云盘 / OneDrive 等网盘 CDN，不占流媒体服务器带宽；受限网盘自动平滑回退代理。
              </div>
            </n-card>
          </template>

          <!-- SMB Fields -->
          <template v-else-if="form.kind === 'smb'">
            <n-grid :cols="2" :x-gap="12">
              <n-form-item-gi label="NAS / 主机地址">
                <n-input v-model:value="form.smbHost" placeholder="192.168.11.10" />
              </n-form-item-gi>
              <n-form-item-gi label="端口">
                <n-input-number v-model:value="form.smbPort" :min="1" :max="65535" style="width: 100%" />
              </n-form-item-gi>
              <n-form-item-gi label="共享名 (Share)">
                <n-input v-model:value="form.smbShare" placeholder="music" />
              </n-form-item-gi>
              <n-form-item-gi label="子目录路径（可选）">
                <n-input v-model:value="form.smbSubpath" placeholder="FLAC" />
              </n-form-item-gi>
              <n-form-item-gi label="用户名">
                <n-input v-model:value="form.smbUser" autocomplete="off" />
              </n-form-item-gi>
              <n-form-item-gi label="密码">
                <n-input v-model:value="form.smbPass" type="password" show-password-on="click" autocomplete="new-password" />
              </n-form-item-gi>
            </n-grid>
          </template>

          <!-- Local Fields -->
          <template v-else>
            <n-form-item label="服务器本地绝对路径">
              <n-input v-model:value="form.localPath" placeholder="/hdd-data/music" />
            </n-form-item>
          </template>

          <n-card size="small" style="margin-bottom: 12px">
            <n-checkbox v-model:checked="form.enabled">
              <strong>启用此存储源</strong>
            </n-checkbox>
            <div style="font-size: 12px; opacity: 0.68; margin-top: 4px; padding-left: 24px">
              禁用后不会删除配置与已索引记录，但会暂时从曲库展示、全部扫描与下载目标列表中隐藏；随时可一键恢复启用。
            </div>
          </n-card>

          <n-card size="small" style="margin-bottom: 12px">
            <n-checkbox v-model:checked="form.rateLimited">
              <strong>🛡️ 网盘防风控模式（百度网盘 / 115 / 云盘挂载推荐）</strong>
            </n-checkbox>
            <div style="font-size: 12px; opacity: 0.68; margin-top: 4px; padding-left: 24px">
              首次仅通过目录列表秒级建库，避免批量拉文件触发风控；播放或浏览专辑时按需补齐内嵌标签。
            </div>
          </n-card>

          <n-alert v-if="testResult" :type="testResult.ok ? 'success' : 'error'" :bordered="false" style="margin-top: 6px">
            {{ testResult.msg }}
          </n-alert>
        </n-form>

        <template #footer>
          <n-space justify="space-between" style="width: 100%">
            <n-button secondary :loading="testing" @click="testConnection">测试连接</n-button>
            <n-space>
              <n-button @click="editorOpen = false">取消</n-button>
              <n-button type="primary" :loading="saving" @click="saveSource">保存并扫描</n-button>
            </n-space>
          </n-space>
        </template>
      </n-drawer-content>
    </n-drawer>

    <!-- Attachment Preview Modal -->
    <n-modal v-model:show="previewOpen" preset="card" :title="previewTitle" style="width: 680px; max-width: 94vw">
      <img
        v-if="previewImage"
        :src="previewImage"
        alt="Preview"
        style="max-width: 100%; max-height: 68vh; display: block; margin: 0 auto; border-radius: 8px"
      />
      <pre v-else class="preview-pre">{{ previewText }}</pre>
    </n-modal>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from "vue";
import {
  NAlert,
  NBreadcrumb,
  NBreadcrumbItem,
  NButton,
  NCard,
  NCheckbox,
  NDrawer,
  NDrawerContent,
  NEmpty,
  NForm,
  NFormItem,
  NFormItemGi,
  NGrid,
  NIcon,
  NInput,
  NInputNumber,
  NModal,
  NSelect,
  NSpace,
  NSpin,
  NTag,
  useDialog,
  useMessage,
} from "naive-ui";
import { AddOutline, RefreshOutline } from "@vicons/ionicons5";
import { callControl } from "../api/client";
import { useAdminStore } from "../stores/admin";
import type { ScanStatus, SourceItem } from "../types/api";
import { fmtBytes, fmtTimeAgo } from "../utils/format";

const store = useAdminStore();
const message = useMessage();
const dialog = useDialog();

const sources = computed(() => store.overview?.sources ?? []);
const enabledCount = computed(() => sources.value.filter((s) => s.enabled).length);
const togglingId = ref("");

// Editor state
const editorOpen = ref(false);
const testing = ref(false);
const saving = ref(false);
const testResult = ref<{ ok: boolean; msg: string } | null>(null);

const form = reactive({
  id: "",
  name: "",
  kind: "webdav" as "webdav" | "smb" | "local",
  libraryType: "standard" as "standard" | "classical",
  enabled: true,
  rateLimited: true,
  davUrl: "",
  davSubpath: "",
  davUser: "",
  davPass: "",
  davDirect302: true,
  smbHost: "",
  smbPort: 445,
  smbShare: "",
  smbSubpath: "",
  smbUser: "",
  smbPass: "",
  localPath: "",
});

// Explorer state
interface ExplorerRoot {
  id: string;
  name: string;
}
interface DirEntry {
  id: string;
  name: string;
}
interface FileEntry {
  id?: number;
  name: string;
  size?: number;
  attachment?: boolean;
}

const explorerRoots = ref<ExplorerRoot[]>([]);
const explorerRoot = ref("");
const explorerPath = ref("");
const explorerLoading = ref(false);
const dirFolders = ref<DirEntry[]>([]);
const dirAudio = ref<FileEntry[]>([]);
const dirAttachments = ref<FileEntry[]>([]);

// Preview modal
const previewOpen = ref(false);
const previewTitle = ref("");
const previewImage = ref("");
const previewText = ref("");

const currentRootName = computed(() => {
  const found = explorerRoots.value.find((r) => r.id === explorerRoot.value);
  return found?.name || explorerRoot.value || "未选择";
});

const crumbs = computed(() => {
  const parts = (explorerPath.value || "").split("/").filter(Boolean);
  let acc = "";
  return parts.map((p) => {
    acc = acc ? `${acc}/${p}` : p;
    return { label: p, path: acc };
  });
});

function formatSourceLocation(s: SourceItem): string {
  const c = s.config || {};
  if (s.kind === "webdav") return `${c.url || ""}${c.subpath || ""}`;
  if (s.kind === "smb") return `smb://${c.host || ""}:${c.port || 445}/${c.share || ""}${c.subpath ? "/" + c.subpath : ""}`;
  return c.path || "";
}

function openEditor(src: SourceItem | null) {
  testResult.value = null;
  form.id = src?.id || "";
  form.name = src?.name || "";
  form.kind = src?.kind || "webdav";
  form.libraryType = src?.libraryType || "standard";
  form.enabled = src ? Boolean(src.enabled) : true;
  form.rateLimited = src ? Boolean(src.rateLimited) : true;
  const c = src?.config || {};
  form.davUrl = c.url || "";
  form.davSubpath = c.subpath || "";
  form.davUser = c.username || "";
  form.davPass = "";
  form.davDirect302 = c.direct302 !== false;
  form.smbHost = c.host || "";
  form.smbPort = c.port || 445;
  form.smbShare = c.share || "";
  form.smbSubpath = c.subpath || "";
  form.smbUser = c.username || "";
  form.smbPass = "";
  form.localPath = c.path || "";
  editorOpen.value = true;
}

function buildPayload() {
  let config: Record<string, unknown> = {};
  if (form.kind === "webdav") {
    config = {
      url: form.davUrl.trim(),
      subpath: form.davSubpath.trim(),
      username: form.davUser.trim(),
      password: form.davPass,
      direct302: form.davDirect302,
    };
  } else if (form.kind === "smb") {
    config = {
      host: form.smbHost.trim(),
      port: form.smbPort || 445,
      share: form.smbShare.trim(),
      subpath: form.smbSubpath.trim(),
      username: form.smbUser.trim(),
      password: form.smbPass,
    };
  } else {
    config = { path: form.localPath.trim() };
  }
  return {
    id: form.id,
    name: form.name.trim(),
    kind: form.kind,
    libraryType: form.libraryType,
    enabled: form.enabled,
    rateLimited: form.rateLimited,
    keepPassword: true,
    config,
  };
}

async function testConnection() {
  testing.value = true;
  testResult.value = null;
  try {
    const p = buildPayload();
    const res = await callControl<{ directories?: number; audioFiles?: number }>("sources", {
      action: "test",
      id: p.id,
      kind: p.kind,
      config: p.config,
    });
    testResult.value = {
      ok: true,
      msg: `连接成功！根目录下发现 ${res.directories || 0} 个目录、${res.audioFiles || 0} 个音频文件。`,
    };
  } catch (err) {
    testResult.value = {
      ok: false,
      msg: `连接失败：${err instanceof Error ? err.message : "未知错误"}`,
    };
  } finally {
    testing.value = false;
  }
}

async function saveSource() {
  saving.value = true;
  try {
    const p = buildPayload();
    const res = await callControl<{ scan?: ScanStatus }>("sources", { action: "save", ...p, scanNow: true });
    editorOpen.value = false;
    message.success("存储源已保存并开始后台扫描");
    store.watchScan(res.scan);
    await store.refreshOverview();
    await loadExplorerRoots();
  } catch (err) {
    testResult.value = {
      ok: false,
      msg: `保存失败：${err instanceof Error ? err.message : "未知错误"}`,
    };
  } finally {
    saving.value = false;
  }
}

async function toggleSourceEnabled(s: SourceItem) {
  const nextEnabled = !s.enabled;
  togglingId.value = s.id;
  try {
    await callControl("sources", { action: "set-enabled", id: s.id, enabled: nextEnabled });
    message.success(nextEnabled ? `已启用音源「${s.name}」` : `已禁用音源「${s.name}」（配置与索引已保留）`);
    await store.refreshOverview();
    await loadExplorerRoots();
  } catch (err) {
    message.error(err instanceof Error ? err.message : "切换状态失败");
  } finally {
    togglingId.value = "";
  }
}

async function scanSource(id: string) {
  try {
    const res = await callControl<{ scan?: ScanStatus } & ScanStatus>("sources", { action: "scan", id });
    store.watchScan(res.scan || res);
    message.success(id ? "已开始扫描指定音源" : "已开始扫描全部音源");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "启动扫描失败");
  }
}

function confirmDelete(s: SourceItem) {
  dialog.warning({
    title: `删除音源「${s.name}」`,
    content: "这会从曲库索引中移除该音源下的曲目记录，但不会删除网盘或磁盘上的原始文件。",
    positiveText: "确认删除",
    negativeText: "取消",
    onPositiveClick: async () => {
      try {
        await callControl("sources", { action: "delete", id: s.id });
        message.success(`已删除音源「${s.name}」`);
        await store.refreshOverview();
        await loadExplorerRoots();
      } catch (err) {
        message.error(err instanceof Error ? err.message : "删除失败");
      }
    },
  });
}

async function loadExplorerRoots() {
  try {
    const res = await callControl<{ folders?: ExplorerRoot[] }>("files", {});
    explorerRoots.value = res.folders || [];
    if ((!explorerRoot.value || !explorerRoots.value.some((r) => r.id === explorerRoot.value)) && explorerRoots.value[0]) {
      await browseDir(explorerRoots.value[0].id, "");
    }
  } catch {
    explorerRoots.value = [];
  }
}

async function browseDir(rootId: string, path: string) {
  if (!rootId) return;
  explorerRoot.value = rootId;
  explorerPath.value = path || "";
  explorerLoading.value = true;
  try {
    const res = await callControl<{ directories?: DirEntry[]; files?: FileEntry[] }>("file-directory", {
      root: rootId,
      path: explorerPath.value,
    });
    dirFolders.value = res.directories || [];
    const allFiles = res.files || [];
    dirAudio.value = allFiles.filter((f) => !f.attachment);
    dirAttachments.value = allFiles.filter((f) => f.attachment);
  } catch (err) {
    message.error(`读取目录失败：${err instanceof Error ? err.message : "未知错误"}`);
  } finally {
    explorerLoading.value = false;
  }
}

function goUp() {
  const parts = explorerPath.value.split("/").filter(Boolean);
  parts.pop();
  browseDir(explorerRoot.value, parts.join("/"));
}

function refreshExplorer() {
  if (explorerRoot.value) browseDir(explorerRoot.value, explorerPath.value);
  else loadExplorerRoots();
}

async function previewAttachment(name: string) {
  try {
    const res = await callControl<{ image?: string; text?: string }>("file-directory", {
      root: explorerRoot.value,
      path: explorerPath.value,
      preview: "attachment",
      name,
    });
    previewTitle.value = name;
    previewImage.value = res.image ? `data:image/jpeg;base64,${res.image}` : "";
    previewText.value = res.text || "";
    previewOpen.value = true;
  } catch (err) {
    message.error(err instanceof Error ? err.message : "预览失败");
  }
}

onMounted(async () => {
  await store.refreshOverview();
  await loadExplorerRoots();
});
</script>

<style scoped>
.source-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.source-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 12px 14px;
  border-radius: 10px;
  background: rgba(128, 128, 128, 0.06);
  border: 1px solid rgba(128, 128, 128, 0.14);
  transition: opacity 0.15s ease;
}
.source-row.disabled {
  opacity: 0.62;
  border-style: dashed;
}
.source-info {
  min-width: 240px;
  flex: 1;
}
.source-path {
  font-size: 12px;
  opacity: 0.68;
  margin-top: 5px;
  word-break: break-all;
}
.explorer-layout {
  display: grid;
  grid-template-columns: 240px minmax(0, 1fr);
  gap: 16px;
}
.explorer-roots {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.root-btn {
  padding: 9px 11px;
  border-radius: 8px;
  font-size: 13px;
  cursor: pointer;
  border: 1px solid rgba(128, 128, 128, 0.14);
  transition: background 0.15s ease, border-color 0.15s ease;
}
.root-btn:hover {
  background: rgba(128, 128, 128, 0.1);
}
.root-btn.active {
  background: rgba(229, 184, 105, 0.14);
  border-color: rgba(229, 184, 105, 0.4);
  color: #e5b869;
  font-weight: 600;
}
.file-list {
  display: flex;
  flex-direction: column;
}
.file-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 10px;
  border-bottom: 1px solid rgba(128, 128, 128, 0.12);
  font-size: 13px;
}
.file-item.clickable {
  cursor: pointer;
  border-radius: 6px;
}
.file-item.clickable:hover {
  background: rgba(128, 128, 128, 0.08);
}
.file-meta {
  font-size: 12px;
  opacity: 0.65;
  flex-shrink: 0;
}
.preview-pre {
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
@media (max-width: 820px) {
  .explorer-layout {
    grid-template-columns: 1fr;
  }
}
</style>
