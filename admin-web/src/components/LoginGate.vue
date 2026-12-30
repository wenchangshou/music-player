<template>
  <div class="gate-wrap">
    <n-card class="gate-card" :bordered="true" size="large">
      <div class="gate-brand">
        <div class="brand-icon">
          <n-icon size="24"><ShieldCheckmarkOutline /></n-icon>
        </div>
        <div>
          <h2>
            {{
              store.needsSetup
                ? "初始化听音室管理员"
                : mode === "register"
                  ? "注册听音室账号"
                  : "听音室 · 统一无损平台"
            }}
          </h2>
          <div class="brand-sub">Listening Room Unified SSO · 听音室 & 管理台</div>
        </div>
      </div>

      <p class="gate-desc">
        {{
          store.needsSetup
            ? "首次部署请创建首位管理员账号，完成后即可畅听无损曲库并管理音源与流媒体。"
            : mode === "register"
              ? "创建独立听音室账号：填写邀请码可立即激活登录，无邀请码可提交申请等待管理员审核。"
              : "统一单点登录（SSO）：登录后可访问听音室无损播放器，管理员可进入管理控制台治理曲库与设备。"
        }}
      </p>

      <n-tabs
        v-if="!store.needsSetup && canRegister"
        v-model:value="mode"
        type="segment"
        size="small"
        style="margin-bottom: 14px"
        @update:value="onModeChange"
      >
        <n-tab name="login">账号登录</n-tab>
        <n-tab name="register">注册新账号</n-tab>
      </n-tabs>

      <n-alert v-if="okMsg" type="success" style="margin-bottom: 14px" :bordered="false">
        {{ okMsg }}
      </n-alert>

      <n-alert v-if="errMsg || store.authMessage" type="error" style="margin-bottom: 14px" :bordered="false">
        {{ errMsg || store.authMessage }}
      </n-alert>

      <n-form @submit.prevent="handleSubmit">
        <n-form-item label="账号用户名">
          <n-input v-model:value="formUser" placeholder="字母 / 数字 / 下划线（如：alice）" autocomplete="username" autofocus />
        </n-form-item>
        <n-form-item label="密码">
          <n-input
            v-model:value="formPass"
            type="password"
            show-password-on="click"
            :placeholder="mode === 'register' || store.needsSetup ? '至少 8 位密码' : '请输入密码'"
            :autocomplete="mode === 'register' ? 'new-password' : 'current-password'"
            @keyup.enter="mode === 'login' ? handleSubmit() : undefined"
          />
        </n-form-item>
        <template v-if="mode === 'register' && !store.needsSetup">
          <n-form-item label="确认密码">
            <n-input
              v-model:value="formPass2"
              type="password"
              show-password-on="click"
              placeholder="请再次输入密码"
              autocomplete="new-password"
            />
          </n-form-item>
          <n-form-item
            v-if="store.allowInviteRegister"
            :label="store.allowApplyRegister ? '邀请码（选填）' : '邀请码（必填）'"
          >
            <n-input
              v-model:value="formInvite"
              :placeholder="store.allowApplyRegister ? '填邀请码可立即激活；留空则提交审核' : '请输入邀请码（如 LR-XXXX-XXXX）'"
              autocomplete="off"
            />
          </n-form-item>
          <n-form-item v-if="store.allowApplyRegister" label="申请备注（选填）">
            <n-input
              v-model:value="formNote"
              placeholder="如：我是某某，申请听音室账号（方便管理员审核）"
              maxlength="120"
              @keyup.enter="handleSubmit"
            />
          </n-form-item>
        </template>
        <n-button type="primary" attr-type="submit" block size="large" :loading="submitting">
          {{
            store.needsSetup
              ? "创建管理员并进入"
              : mode === "register"
                ? (formInvite.trim() || !store.allowApplyRegister ? "注册并进入听音室" : "提交注册申请")
                : "登录听音室"
          }}
        </n-button>
      </n-form>

      <div class="gate-footer">
        <a href="/">返回听音室播放器 (/) ↗</a>
      </div>
    </n-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { NAlert, NButton, NCard, NForm, NFormItem, NIcon, NInput, NTab, NTabs, useMessage } from "naive-ui";
import { ShieldCheckmarkOutline } from "@vicons/ionicons5";
import { useAdminStore } from "../stores/admin";

const store = useAdminStore();
const message = useMessage();

const mode = ref<"login" | "register">("login");
const formUser = ref("");
const formPass = ref("");
const formPass2 = ref("");
const formInvite = ref("");
const formNote = ref("");
const errMsg = ref("");
const okMsg = ref("");
const submitting = ref(false);

const canRegister = computed(() => store.allowInviteRegister || store.allowApplyRegister);

onMounted(() => {
  try {
    const inv = (new URLSearchParams(location.search).get("invite") || "").trim().toUpperCase();
    if (inv && !store.needsSetup && store.allowInviteRegister) {
      formInvite.value = inv;
      mode.value = "register";
    }
  } catch {
    // ignore
  }
});

function onModeChange() {
  errMsg.value = "";
  okMsg.value = "";
}

async function handleSubmit() {
  if (!formUser.value.trim() || !formPass.value) {
    errMsg.value = "请输入用户名和密码";
    return;
  }
  errMsg.value = "";
  okMsg.value = "";

  if (mode.value === "register" && !store.needsSetup) {
    if (formPass.value.length < 8) {
      errMsg.value = "密码长度至少需要 8 位";
      return;
    }
    if (formPass.value !== formPass2.value) {
      errMsg.value = "两次输入的密码不一致";
      return;
    }
    if (!store.allowApplyRegister && !formInvite.value.trim()) {
      errMsg.value = "当前仅开放邀请码注册，请输入邀请码";
      return;
    }
    submitting.value = true;
    try {
      const res = await store.register(formUser.value.trim(), formPass.value, formInvite.value, formNote.value);
      formPass.value = "";
      formPass2.value = "";
      if (res.pending) {
        formInvite.value = "";
        formNote.value = "";
        mode.value = "login";
        okMsg.value = res.message || "注册申请已提交，请等待管理员审核通过后登录";
        message.success("注册申请已提交，等待审核");
      } else {
        message.success(`欢迎加入听音室，${res.username || formUser.value}`);
      }
    } catch (err) {
      errMsg.value = err instanceof Error ? err.message : "注册失败";
    } finally {
      submitting.value = false;
    }
    return;
  }

  submitting.value = true;
  try {
    const res = await store.login(formUser.value.trim(), formPass.value);
    formPass.value = "";
    if (res.isAdmin) {
      message.success(`欢迎回来，${res.username}`);
    }
  } catch (err) {
    errMsg.value = err instanceof Error ? err.message : "登录失败";
  } finally {
    submitting.value = false;
  }
}
</script>

<style scoped>
.gate-wrap {
  min-height: 100vh;
  display: grid;
  place-items: center;
  padding: 24px;
  background: radial-gradient(circle at top, rgba(229, 184, 105, 0.14), transparent 55%);
}
.gate-card {
  width: 100%;
  max-width: 440px;
  border-radius: 16px;
}
.gate-brand {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 14px;
}
.brand-icon {
  width: 42px;
  height: 42px;
  border-radius: 12px;
  background: rgba(229, 184, 105, 0.16);
  border: 1px solid rgba(229, 184, 105, 0.35);
  color: #e5b869;
  display: grid;
  place-items: center;
}
.gate-brand h2 {
  margin: 0;
  font-size: 19px;
}
.brand-sub {
  font-size: 12px;
  opacity: 0.65;
  margin-top: 2px;
}
.gate-desc {
  font-size: 13px;
  opacity: 0.78;
  line-height: 1.55;
  margin: 0 0 16px;
}
.gate-footer {
  margin-top: 16px;
  text-align: center;
  font-size: 12.5px;
}
.gate-footer a {
  color: inherit;
  opacity: 0.7;
  text-decoration: none;
}
.gate-footer a:hover {
  opacity: 1;
}
</style>
