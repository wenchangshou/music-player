<template>
  <div>
    <div class="page-header">
      <div>
        <h2>用户与权限管理</h2>
        <p>
          支持按账号细化权限：独立控制云端媒体授权、下载云端资源授权、云端 AI 调用授权（手机端也支持单独自定义自己的 AI 配置），以及可见网络流媒体源（TIDAL / Qobuz / 网易云），修改后实时生效。
        </p>
      </div>
      <n-button secondary :loading="loading" @click="loadUsers">刷新</n-button>
    </div>

    <n-card title="新增账号 / 重置密码" size="small" style="margin-bottom: 16px">
      <n-space vertical :size="10">
        <n-space wrap align="center">
          <n-input v-model:value="newUser" placeholder="用户名 (字母/数字/下划线)" style="width: 210px" />
          <n-input
            v-model:value="newPass"
            type="password"
            show-password-on="click"
            placeholder="密码 (至少 4 位)"
            style="width: 190px"
            @keyup.enter="createUser"
          />
          <n-select
            v-model:value="newRole"
            style="width: 170px"
            :options="[
              { label: '普通听众 (仅前台)', value: 'user' },
              { label: '管理员 (可进后台)', value: 'admin' },
            ]"
            @update:value="onNewRoleChange"
          />
          <n-button type="primary" :loading="creating" @click="createUser">保存账号</n-button>
        </n-space>

        <div class="perm-preset-bar">
          <span style="font-size: 12.5px; opacity: 0.72">初始前台权限：</span>
          <n-checkbox v-model:checked="newPerms.allowCloudLibrary">云端媒体</n-checkbox>
          <n-checkbox v-model:checked="newPerms.allowDownload">下载云端资源</n-checkbox>
          <n-checkbox v-model:checked="newPerms.allowAi">云端 AI</n-checkbox>
          <n-divider vertical />
          <span style="font-size: 12.5px; opacity: 0.72">可见网络源：</span>
          <n-checkbox v-model:checked="newPerms.allowTidal">TIDAL</n-checkbox>
          <n-checkbox v-model:checked="newPerms.allowQobuz">Qobuz</n-checkbox>
          <n-checkbox v-model:checked="newPerms.allowNetease">网易云音乐</n-checkbox>
        </div>
      </n-space>
    </n-card>

    <n-card title="账号与细粒度权限矩阵" size="small" style="margin-bottom: 16px">
      <template #header-extra>
        <n-space align="center" :size="8">
          <span style="font-size: 12px; opacity: 0.65">点击下方网络源标签即可实时开关</span>
          <n-tag size="small" round :bordered="false">{{ users.length }} 个账号</n-tag>
        </n-space>
      </template>
      <n-data-table
        :columns="userColumns"
        :data="users"
        :loading="loading"
        size="small"
        :bordered="false"
        :pagination="false"
        :scroll-x="960"
      />
    </n-card>

    <n-card title="活跃登录会话" size="small">
      <template #header-extra>
        <n-tag size="small" round :bordered="false">{{ sessions.length }} 个会话</n-tag>
      </template>
      <n-data-table
        :columns="sessionColumns"
        :data="sessions"
        :loading="loading"
        size="small"
        :bordered="false"
        :pagination="{ pageSize: 20 }"
      />
    </n-card>
  </div>
</template>

<script setup lang="ts">
import { h, onMounted, reactive, ref } from "vue";
import {
  NButton,
  NCard,
  NCheckbox,
  NDataTable,
  NDivider,
  NInput,
  NSelect,
  NSpace,
  NSwitch,
  NTag,
  useDialog,
  useMessage,
  type DataTableColumns,
} from "naive-ui";
import { callAdmin, callControl } from "../api/client";
import { useAdminStore } from "../stores/admin";
import type { SessionItem, UserDetailed, UserPermissions } from "../types/api";
import { fmtDateTime } from "../utils/format";

const store = useAdminStore();
const message = useMessage();
const dialog = useDialog();

const loading = ref(false);
const creating = ref(false);
const users = ref<UserDetailed[]>(store.overview?.users ?? []);
const sessions = ref<SessionItem[]>(store.overview?.sessions ?? []);

const newUser = ref("");
const newPass = ref("");
const newRole = ref<"user" | "admin">("user");
const newPerms = reactive<UserPermissions>({
  allowDownload: false,
  allowTidal: false,
  allowQobuz: false,
  allowNetease: false,
  allowCloudLibrary: false,
  allowAi: false,
});

function onNewRoleChange(role: "user" | "admin") {
  if (role === "admin") {
    newPerms.allowDownload = true;
    newPerms.allowTidal = true;
    newPerms.allowQobuz = true;
    newPerms.allowNetease = true;
    newPerms.allowCloudLibrary = true;
    newPerms.allowAi = true;
  } else {
    newPerms.allowDownload = false;
    newPerms.allowTidal = false;
    newPerms.allowQobuz = false;
    newPerms.allowNetease = false;
    newPerms.allowCloudLibrary = false;
    newPerms.allowAi = false;
  }
}

function renderSourceChip(row: UserDetailed, key: keyof UserPermissions, label: string) {
  const active = Boolean(row.permissions?.[key]);
  return h(
    NTag,
    {
      size: "small",
      round: true,
      type: active ? "success" : "default",
      bordered: !active,
      style: `cursor:pointer; user-select:none; opacity:${active ? 1 : 0.55};`,
      onClick: () => updatePerm(row.username, { [key]: !active }, `${label}${!active ? "已开启" : "已隐藏"}`),
    },
    { default: () => (active ? `✓ ${label}` : label) }
  );
}

const userColumns: DataTableColumns<UserDetailed> = [
  {
    title: "用户名",
    key: "username",
    width: 170,
    render: (row) =>
      h(NSpace, { align: "center", size: 6 }, () => [
        h("strong", row.username),
        row.username === store.username
          ? h(NTag, { size: "tiny", type: "info", bordered: false }, { default: () => "当前" })
          : null,
        row.disabled ? h(NTag, { size: "tiny", type: "error", bordered: false }, { default: () => "停用" }) : null,
      ]),
  },
  {
    title: "角色",
    key: "role",
    width: 100,
    render: (row) =>
      h(
        NTag,
        { size: "small", type: row.role === "admin" ? "warning" : "default", bordered: false, round: true },
        { default: () => (row.role === "admin" ? "管理员" : "普通听众") }
      ),
  },
  {
    title: "云端媒体授权",
    key: "allowCloudLibrary",
    width: 118,
    render: (row) =>
      h(NSwitch, {
        value: row.role === "admin" || Boolean(row.permissions?.allowCloudLibrary),
        disabled: row.role === "admin",
        size: "small",
        "onUpdate:value": (val: boolean) =>
          updatePerm(row.username, { allowCloudLibrary: val }, val ? "已授权访问云端媒体" : "已收回云端媒体授权"),
      }),
  },
  {
    title: "下载云端资源",
    key: "allowDownload",
    width: 118,
    render: (row) =>
      h(NSwitch, {
        value: row.role === "admin" || Boolean(row.permissions?.allowDownload),
        disabled: row.role === "admin",
        size: "small",
        "onUpdate:value": (val: boolean) =>
          updatePerm(row.username, { allowDownload: val }, val ? "已授权下载云端资源" : "已关闭下载云端资源"),
      }),
  },
  {
    title: "云端 AI 授权",
    key: "allowAi",
    width: 110,
    render: (row) =>
      h(NSwitch, {
        value: row.role === "admin" || Boolean(row.permissions?.allowAi),
        disabled: row.role === "admin",
        size: "small",
        "onUpdate:value": (val: boolean) =>
          updatePerm(row.username, { allowAi: val }, val ? "已授权调用云端 AI" : "已收回云端 AI 授权"),
      }),
  },
  {
    title: "允许显示与访问的网络源",
    key: "networkSources",
    width: 245,
    render: (row) =>
      h(NSpace, { size: 6, wrap: false }, () => [
        renderSourceChip(row, "allowTidal", "TIDAL"),
        renderSourceChip(row, "allowQobuz", "Qobuz"),
        renderSourceChip(row, "allowNetease", "网易云"),
      ]),
  },
  {
    title: "启用",
    key: "disabled",
    width: 72,
    render: (row) =>
      h(NSwitch, {
        value: !row.disabled,
        disabled: row.username === store.username,
        size: "small",
        "onUpdate:value": (enabled: boolean) => toggleDisabled(row.username, !enabled),
      }),
  },
  { title: "会话", key: "sessions", width: 58 },
  {
    title: "操作",
    key: "actions",
    width: 170,
    fixed: "right",
    render: (row) => {
      if (row.username === store.username) {
        return h("span", { style: "font-size:12px; opacity:0.55" }, "上方可改密");
      }
      return h(NSpace, { size: 6 }, () => [
        h(
          NButton,
          { size: "tiny", secondary: true, onClick: () => toggleRole(row) },
          { default: () => (row.role === "admin" ? "降为听众" : "设为管理") }
        ),
        h(
          NButton,
          { size: "tiny", secondary: true, type: "error", onClick: () => confirmDelete(row.username) },
          { default: () => "删除" }
        ),
      ]);
    },
  },
];

const sessionColumns: DataTableColumns<SessionItem> = [
  {
    title: "账号",
    key: "username",
    width: 150,
    render: (row) =>
      h(NSpace, { align: "center", size: 6 }, () => [
        h("strong", row.username),
        h(
          NTag,
          { size: "tiny", type: row.role === "admin" ? "warning" : "default", bordered: false },
          { default: () => (row.role === "admin" ? "管理员" : "听众") }
        ),
      ]),
  },
  { title: "终端 / 浏览器", key: "name", ellipsis: { tooltip: true } },
  { title: "平台", key: "platform", width: 85 },
  { title: "有效期至", key: "expires", width: 170, render: (row) => fmtDateTime(row.expires) },
  {
    title: "操作",
    key: "actions",
    width: 100,
    render: (row) =>
      h(
        NButton,
        { size: "tiny", secondary: true, type: "error", onClick: () => revokeSession(row.id) },
        { default: () => "强制下线" }
      ),
  },
];

async function loadUsers() {
  loading.value = true;
  try {
    const res = await callAdmin<{ users: UserDetailed[]; sessions: SessionItem[] }>("users-list");
    users.value = res.users || [];
    sessions.value = res.sessions || [];
  } catch (err) {
    message.error(err instanceof Error ? err.message : "加载用户列表失败");
  } finally {
    loading.value = false;
  }
}

async function createUser() {
  if (!newUser.value.trim() || newPass.value.length < 4) {
    message.warning("请输入用户名及至少 4 位密码");
    return;
  }
  creating.value = true;
  try {
    const res = await callControl<{ username: string }>("web-users", {
      action: "create",
      username: newUser.value.trim(),
      password: newPass.value,
      role: newRole.value,
      permissions: { ...newPerms },
    });
    newUser.value = "";
    newPass.value = "";
    message.success(`已保存用户「${res.username}」`);
    await loadUsers();
  } catch (err) {
    message.error(err instanceof Error ? err.message : "保存失败");
  } finally {
    creating.value = false;
  }
}

async function updatePerm(username: string, patch: Partial<UserPermissions>, okText: string) {
  try {
    const res = await callAdmin<{ users: UserDetailed[] }>("user-permissions", {
      username,
      permissions: patch,
    });
    users.value = res.users || users.value;
    message.success(`「${username}」${okText}`);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "更新权限失败");
  }
}

async function toggleRole(row: UserDetailed) {
  const next = row.role === "admin" ? "user" : "admin";
  try {
    const res = await callAdmin<{ users: UserDetailed[] }>("user-role", { username: row.username, role: next });
    users.value = res.users || users.value;
    message.success(`已将「${row.username}」设为${next === "admin" ? "管理员" : "普通听众"}`);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "修改角色失败");
  }
}

async function toggleDisabled(username: string, disabled: boolean) {
  try {
    const res = await callAdmin<{ users: UserDetailed[]; sessions: SessionItem[] }>("user-disable", {
      username,
      disabled,
    });
    users.value = res.users || users.value;
    sessions.value = res.sessions || sessions.value;
    message.success(disabled ? `已停用账号「${username}」并踢出其会话` : `已重新启用账号「${username}」`);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "操作失败");
  }
}

function confirmDelete(username: string) {
  dialog.warning({
    title: `删除账号「${username}」`,
    content: "删除后该账号的所有在线会话将立即失效，且无法恢复。",
    positiveText: "确认删除",
    negativeText: "取消",
    onPositiveClick: async () => {
      try {
        await callControl("web-users", { action: "delete", username });
        message.success(`已删除账号「${username}」`);
        await loadUsers();
      } catch (err) {
        message.error(err instanceof Error ? err.message : "删除失败");
      }
    },
  });
}

async function revokeSession(sessionId: string) {
  try {
    const res = await callAdmin<{ users: UserDetailed[]; sessions: SessionItem[] }>("session-revoke", { sessionId });
    users.value = res.users || users.value;
    sessions.value = res.sessions || sessions.value;
    message.success("已强制下线该会话");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "操作失败");
  }
}

onMounted(() => loadUsers());
</script>

<style scoped>
.perm-preset-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  padding: 8px 12px;
  border-radius: 8px;
  background: rgba(128, 128, 128, 0.06);
  border: 1px solid rgba(128, 128, 128, 0.14);
}
</style>
