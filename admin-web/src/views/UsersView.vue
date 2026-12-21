<template>
  <div>
    <div class="page-header">
      <div>
        <h2>用户与权限管理</h2>
        <p>
          支持自助邀请码注册、无邀请码注册审核，以及按账号细化权限：独立控制云端媒体、下载、云端 AI 与可见网络流媒体源（TIDAL / Qobuz / 网易云），修改后实时生效。
        </p>
      </div>
      <n-button secondary :loading="loading" @click="loadUsers">刷新</n-button>
    </div>

    <!-- Pending Approvals Banner Card -->
    <n-card
      v-if="pendingUsers.length > 0"
      size="small"
      class="pending-card"
      style="margin-bottom: 16px"
    >
      <template #header>
        <n-space align="center" :size="8">
          <span>待审核注册申请</span>
          <n-tag size="small" type="warning" round :bordered="false">{{ pendingUsers.length }} 条待处理</n-tag>
        </n-space>
      </template>
      <n-data-table
        :columns="pendingColumns"
        :data="pendingUsers"
        size="small"
        :bordered="false"
        :pagination="false"
      />
    </n-card>

    <!-- Registration Policy & Invite Codes -->
    <n-card title="自助注册策略与邀请码管理" size="small" style="margin-bottom: 16px">
      <template #header-extra>
        <n-space align="center" :size="8">
          <n-tag size="small" :type="regConfig.allowInviteRegister ? 'success' : 'default'" round :bordered="false">
            邀请码：{{ regConfig.allowInviteRegister ? "已开启" : "已关闭" }}
          </n-tag>
          <n-tag size="small" :type="regConfig.allowApplyRegister ? 'warning' : 'default'" round :bordered="false">
            审核申请：{{ regConfig.allowApplyRegister ? "已开启" : "已关闭" }}
          </n-tag>
        </n-space>
      </template>
      <n-space vertical :size="14">
        <div class="reg-policy-row">
          <n-space wrap align="center" :size="18">
            <n-space align="center" :size="8">
              <n-switch v-model:value="regConfig.allowInviteRegister" size="small" />
              <span style="font-size: 13px; font-weight: 500">允许邀请码注册</span>
            </n-space>
            <n-space align="center" :size="8">
              <n-switch v-model:value="regConfig.allowApplyRegister" size="small" />
              <span style="font-size: 13px; font-weight: 500">允许无邀请码提交申请（需管理员审核）</span>
            </n-space>
            <n-button size="small" type="primary" :loading="savingPolicy" @click="savePolicy">保存注册策略</n-button>
          </n-space>

          <div class="perm-preset-bar" style="margin-top: 10px">
            <span style="font-size: 12.5px; opacity: 0.72">新注册用户默认权限：</span>
            <n-checkbox v-model:checked="regConfig.defaultPermissions.allowCloudLibrary">云端媒体</n-checkbox>
            <n-checkbox v-model:checked="regConfig.defaultPermissions.allowDownload">下载云端资源</n-checkbox>
            <n-checkbox v-model:checked="regConfig.defaultPermissions.allowAi">云端 AI</n-checkbox>
            <n-divider vertical />
            <n-checkbox v-model:checked="regConfig.defaultPermissions.allowTidal">TIDAL</n-checkbox>
            <n-checkbox v-model:checked="regConfig.defaultPermissions.allowQobuz">Qobuz</n-checkbox>
            <n-checkbox v-model:checked="regConfig.defaultPermissions.allowNetease">网易云音乐</n-checkbox>
          </div>
        </div>

        <n-divider style="margin: 2px 0" />

        <n-space wrap align="center" :size="10">
          <n-input v-model:value="invNote" placeholder="邀请码备注（如：朋友小王）" style="width: 200px" />
          <n-select
            v-model:value="invMaxUses"
            style="width: 125px"
            :options="[
              { label: '限用 1 次', value: 1 },
              { label: '限用 3 次', value: 3 },
              { label: '限用 5 次', value: 5 },
              { label: '限用 10 次', value: 10 },
              { label: '限用 50 次', value: 50 },
              { label: '不限次数', value: 0 },
            ]"
          />
          <n-select
            v-model:value="invExpiresDays"
            style="width: 120px"
            :options="[
              { label: '1 天有效', value: 1 },
              { label: '7 天有效', value: 7 },
              { label: '30 天有效', value: 30 },
              { label: '90 天有效', value: 90 },
              { label: '永久有效', value: 0 },
            ]"
          />
          <n-checkbox v-model:checked="invAutoApprove">免审核直接激活</n-checkbox>
          <n-button type="primary" secondary :loading="creatingInvite" @click="createInvite">生成邀请码</n-button>
        </n-space>

        <n-data-table
          v-if="invites.length > 0"
          :columns="inviteColumns"
          :data="invites"
          size="small"
          :bordered="false"
          :pagination="{ pageSize: 10 }"
          :scroll-x="820"
        />
        <div v-else style="font-size: 12.5px; opacity: 0.6">
          暂无邀请码，点击「生成邀请码」即可创建并一键复制注册链接发送给好友。
        </div>
      </n-space>
    </n-card>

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
        :scroll-x="980"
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
import { computed, h, onMounted, reactive, ref } from "vue";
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
import type { InviteCodeItem, RegistrationConfig, SessionItem, UserDetailed, UserPermissions } from "../types/api";
import { fmtDateTime } from "../utils/format";

const store = useAdminStore();
const message = useMessage();
const dialog = useDialog();

const loading = ref(false);
const creating = ref(false);
const savingPolicy = ref(false);
const creatingInvite = ref(false);
const users = ref<UserDetailed[]>(store.overview?.users ?? []);
const sessions = ref<SessionItem[]>(store.overview?.sessions ?? []);
const invites = ref<InviteCodeItem[]>(store.overview?.invites ?? []);

const regConfig = reactive<RegistrationConfig>({
  allowInviteRegister: store.overview?.registration?.allowInviteRegister ?? true,
  allowApplyRegister: store.overview?.registration?.allowApplyRegister ?? true,
  defaultPermissions: {
    allowDownload: store.overview?.registration?.defaultPermissions?.allowDownload ?? false,
    allowTidal: store.overview?.registration?.defaultPermissions?.allowTidal ?? false,
    allowQobuz: store.overview?.registration?.defaultPermissions?.allowQobuz ?? false,
    allowNetease: store.overview?.registration?.defaultPermissions?.allowNetease ?? false,
    allowCloudLibrary: store.overview?.registration?.defaultPermissions?.allowCloudLibrary ?? false,
    allowAi: store.overview?.registration?.defaultPermissions?.allowAi ?? false,
  },
});

const invNote = ref("");
const invMaxUses = ref<number>(1);
const invExpiresDays = ref<number>(7);
const invAutoApprove = ref<boolean>(true);

const pendingUsers = computed(() => users.value.filter((u) => Boolean(u.pending)));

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

function applyRegistrationConfig(cfg?: RegistrationConfig) {
  if (!cfg) return;
  regConfig.allowInviteRegister = Boolean(cfg.allowInviteRegister);
  regConfig.allowApplyRegister = Boolean(cfg.allowApplyRegister);
  if (cfg.defaultPermissions) {
    Object.assign(regConfig.defaultPermissions, cfg.defaultPermissions);
  }
}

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

function formatSourceLabel(invitedBy?: string) {
  if (!invitedBy) return "手动创建";
  if (invitedBy === "apply") return "无码申请";
  if (invitedBy.startsWith("invite:")) return `邀请码 ${invitedBy.slice(7)}`;
  return invitedBy;
}

async function copyText(text: string, okMsg: string) {
  try {
    await navigator.clipboard.writeText(text);
    message.success(okMsg);
  } catch {
    const ta = document.createElement("textarea");
    ta.value = text;
    document.body.appendChild(ta);
    ta.select();
    document.execCommand("copy");
    document.body.removeChild(ta);
    message.success(okMsg);
  }
}

const pendingColumns: DataTableColumns<UserDetailed> = [
  {
    title: "申请账号",
    key: "username",
    width: 150,
    render: (row) => h("strong", row.username),
  },
  {
    title: "来源",
    key: "invitedBy",
    width: 165,
    render: (row) =>
      h(
        NTag,
        { size: "small", type: row.invitedBy?.startsWith("invite:") ? "info" : "warning", bordered: false },
        { default: () => formatSourceLabel(row.invitedBy) }
      ),
  },
  {
    title: "申请备注",
    key: "note",
    ellipsis: { tooltip: true },
    render: (row) => h("span", { style: "opacity:0.85" }, row.note || "（未填写备注）"),
  },
  {
    title: "申请时间",
    key: "createdAt",
    width: 165,
    render: (row) => (row.createdAt ? fmtDateTime(row.createdAt) : "—"),
  },
  {
    title: "审核操作",
    key: "actions",
    width: 185,
    render: (row) =>
      h(NSpace, { size: 6 }, () => [
        h(
          NButton,
          { size: "tiny", type: "success", onClick: () => approveUser(row.username) },
          { default: () => "通过并启用" }
        ),
        h(
          NButton,
          { size: "tiny", secondary: true, type: "error", onClick: () => rejectUser(row.username) },
          { default: () => "拒绝" }
        ),
      ]),
  },
];

const inviteColumns: DataTableColumns<InviteCodeItem> = [
  {
    title: "邀请码",
    key: "code",
    width: 155,
    render: (row) =>
      h(
        "code",
        {
          style: "font-weight:700; letter-spacing:0.6px; cursor:pointer;",
          title: "点击复制邀请码",
          onClick: () => copyText(row.code, `已复制邀请码 ${row.code}`),
        },
        row.code
      ),
  },
  {
    title: "状态",
    key: "usable",
    width: 90,
    render: (row) => {
      const label = row.revoked ? "已作废" : row.expired ? "已过期" : row.exhausted ? "已用完" : "可用";
      const type = row.usable ? "success" : row.revoked ? "error" : "default";
      return h(NTag, { size: "small", type, bordered: false, round: true }, { default: () => label });
    },
  },
  {
    title: "已用 / 上限",
    key: "usedCount",
    width: 96,
    render: (row) => `${row.usedCount} / ${row.maxUses === 0 ? "∞" : row.maxUses}`,
  },
  {
    title: "激活方式",
    key: "autoApprove",
    width: 96,
    render: (row) =>
      h(
        NTag,
        { size: "tiny", type: row.autoApprove ? "info" : "warning", bordered: false },
        { default: () => (row.autoApprove ? "直接激活" : "需再审核") }
      ),
  },
  {
    title: "备注",
    key: "note",
    ellipsis: { tooltip: true },
    render: (row) => row.note || "—",
  },
  {
    title: "有效期",
    key: "expiresAt",
    width: 160,
    render: (row) => (row.expiresAt > 0 ? fmtDateTime(row.expiresAt) : "永久有效"),
  },
  {
    title: "操作",
    key: "actions",
    width: 205,
    fixed: "right",
    render: (row) =>
      h(NSpace, { size: 6 }, () => [
        row.usable
          ? h(
              NButton,
              {
                size: "tiny",
                type: "primary",
                secondary: true,
                onClick: () => {
                  const link = `${location.origin}/?invite=${encodeURIComponent(row.code)}`;
                  copyText(link, `已复制邀请链接（${row.code}）`);
                },
              },
              { default: () => "复制链接" }
            )
          : null,
        row.usable
          ? h(
              NButton,
              { size: "tiny", secondary: true, type: "warning", onClick: () => revokeInvite(row.code) },
              { default: () => "作废" }
            )
          : null,
        h(
          NButton,
          { size: "tiny", secondary: true, type: "error", onClick: () => deleteInvite(row.code) },
          { default: () => "删除" }
        ),
      ]),
  },
];

const userColumns: DataTableColumns<UserDetailed> = [
  {
    title: "用户名",
    key: "username",
    width: 195,
    render: (row) =>
      h("div", { style: "display:flex; flex-direction:column; gap:2px;" }, [
        h(NSpace, { align: "center", size: 6 }, () => [
          h("strong", row.username),
          row.username === store.username
            ? h(NTag, { size: "tiny", type: "info", bordered: false }, { default: () => "当前" })
            : null,
          row.pending
            ? h(NTag, { size: "tiny", type: "warning", bordered: false }, { default: () => "待审核" })
            : row.disabled
              ? h(NTag, { size: "tiny", type: "error", bordered: false }, { default: () => "停用" })
              : null,
        ]),
        row.note
          ? h("span", { style: "font-size:11.5px; opacity:0.62;" }, `备注：${row.note}`)
          : null,
      ]),
  },
  {
    title: "角色",
    key: "role",
    width: 96,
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
    width: 112,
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
    width: 112,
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
    width: 106,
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
    width: 240,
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
    width: 68,
    render: (row) =>
      h(NSwitch, {
        value: !row.disabled,
        disabled: row.username === store.username,
        size: "small",
        "onUpdate:value": (enabled: boolean) => toggleDisabled(row.username, !enabled),
      }),
  },
  { title: "会话", key: "sessions", width: 56 },
  {
    title: "操作",
    key: "actions",
    width: 180,
    fixed: "right",
    render: (row) => {
      if (row.username === store.username) {
        return h("span", { style: "font-size:12px; opacity:0.55" }, "上方可改密");
      }
      if (row.pending) {
        return h(NSpace, { size: 6 }, () => [
          h(
            NButton,
            { size: "tiny", type: "success", onClick: () => approveUser(row.username) },
            { default: () => "通过" }
          ),
          h(
            NButton,
            { size: "tiny", secondary: true, type: "error", onClick: () => rejectUser(row.username) },
            { default: () => "拒绝" }
          ),
        ]);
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
    const res = await callAdmin<{
      users: UserDetailed[];
      sessions: SessionItem[];
      invites?: InviteCodeItem[];
      registration?: RegistrationConfig;
    }>("users-list");
    users.value = res.users || [];
    sessions.value = res.sessions || [];
    invites.value = res.invites || [];
    applyRegistrationConfig(res.registration);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "加载用户列表失败");
  } finally {
    loading.value = false;
  }
}

async function savePolicy() {
  savingPolicy.value = true;
  try {
    const res = await callAdmin<{ registration: RegistrationConfig }>("registration-config", {
      allowInviteRegister: regConfig.allowInviteRegister,
      allowApplyRegister: regConfig.allowApplyRegister,
      defaultPermissions: { ...regConfig.defaultPermissions },
    });
    applyRegistrationConfig(res.registration);
    message.success("注册策略已保存并生效");
  } catch (err) {
    message.error(err instanceof Error ? err.message : "保存注册策略失败");
  } finally {
    savingPolicy.value = false;
  }
}

async function createInvite() {
  creatingInvite.value = true;
  try {
    const res = await callAdmin<{ invite: InviteCodeItem; invites: InviteCodeItem[] }>("invite-create", {
      note: invNote.value.trim(),
      maxUses: invMaxUses.value,
      expiresDays: invExpiresDays.value,
      autoApprove: invAutoApprove.value,
      permissions: { ...regConfig.defaultPermissions },
    });
    invites.value = res.invites || invites.value;
    invNote.value = "";
    const code = res.invite?.code;
    if (code) {
      const link = `${location.origin}/?invite=${encodeURIComponent(code)}`;
      await copyText(link, `已生成邀请码 ${code}，并自动复制邀请链接`);
    } else {
      message.success("已生成新邀请码");
    }
  } catch (err) {
    message.error(err instanceof Error ? err.message : "生成邀请码失败");
  } finally {
    creatingInvite.value = false;
  }
}

async function revokeInvite(code: string) {
  try {
    const res = await callAdmin<{ invites: InviteCodeItem[] }>("invite-revoke", { code });
    invites.value = res.invites || invites.value;
    message.success(`已作废邀请码 ${code}`);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "作废失败");
  }
}

async function deleteInvite(code: string) {
  try {
    const res = await callAdmin<{ invites: InviteCodeItem[] }>("invite-delete", { code });
    invites.value = res.invites || invites.value;
    message.success(`已删除邀请码 ${code}`);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "删除失败");
  }
}

async function approveUser(username: string) {
  try {
    const res = await callAdmin<{ users: UserDetailed[] }>("user-approve", { username });
    users.value = res.users || users.value;
    message.success(`已审核通过并启用账号「${username}」`);
  } catch (err) {
    message.error(err instanceof Error ? err.message : "审核失败");
  }
}

function rejectUser(username: string) {
  dialog.warning({
    title: `拒绝注册申请「${username}」`,
    content: "拒绝后将直接删除该待审核注册申请，对方可重新提交申请。",
    positiveText: "确认拒绝",
    negativeText: "取消",
    onPositiveClick: async () => {
      try {
        const res = await callAdmin<{ users: UserDetailed[] }>("user-reject", { username });
        users.value = res.users || users.value;
        message.success(`已拒绝并清除申请「${username}」`);
      } catch (err) {
        message.error(err instanceof Error ? err.message : "操作失败");
      }
    },
  });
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
.pending-card {
  border: 1px solid rgba(240, 160, 32, 0.45);
}
</style>
