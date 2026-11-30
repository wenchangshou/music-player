<template>
  <div class="gate-wrap">
    <n-card class="gate-card" :bordered="true" size="large">
      <div class="gate-brand">
        <div class="brand-icon">
          <n-icon size="24"><ShieldCheckmarkOutline /></n-icon>
        </div>
        <div>
          <h2>{{ store.needsSetup ? "初始化听音室管理员" : "听音室 · 统一无损平台" }}</h2>
          <div class="brand-sub">Listening Room Unified SSO · 听音室 & 管理台</div>
        </div>
      </div>

      <p class="gate-desc">
        {{
          store.needsSetup
            ? "首次部署请创建首位管理员账号，完成后即可畅听无损曲库并管理音源与流媒体。"
            : "统一单点登录（SSO）：登录后自动进入无损听音室，管理员可一键无缝切至管理后台且不中断播放。"
        }}
      </p>

      <n-alert v-if="errMsg || store.authMessage" type="error" style="margin-bottom: 14px" :bordered="false">
        {{ errMsg || store.authMessage }}
      </n-alert>

      <n-form @submit.prevent="handleSubmit">
        <n-form-item label="账号用户名">
          <n-input v-model:value="formUser" placeholder="例如：wcs" autocomplete="username" autofocus />
        </n-form-item>
        <n-form-item label="密码">
          <n-input
            v-model:value="formPass"
            type="password"
            show-password-on="click"
            placeholder="请输入密码"
            autocomplete="current-password"
            @keyup.enter="handleSubmit"
          />
        </n-form-item>
        <n-button type="primary" attr-type="submit" block size="large" :loading="submitting">
          {{ store.needsSetup ? "创建管理员并进入" : "登录听音室" }}
        </n-button>
      </n-form>

      <div class="gate-footer">
        <a href="/classic">经典版听音室 (/classic) ↗</a>
      </div>
    </n-card>
  </div>
</template>

<script setup lang="ts">
import { ref } from "vue";
import { NAlert, NButton, NCard, NForm, NFormItem, NIcon, NInput, NSpace, useMessage } from "naive-ui";
import { ShieldCheckmarkOutline } from "@vicons/ionicons5";
import { useAdminStore } from "../stores/admin";

const store = useAdminStore();
const message = useMessage();

const formUser = ref("");
const formPass = ref("");
const errMsg = ref("");
const submitting = ref(false);

async function handleSubmit() {
  if (!formUser.value.trim() || !formPass.value) {
    errMsg.value = "请输入用户名和密码";
    return;
  }
  errMsg.value = "";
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

async function handleLogout() {
  await store.logout();
  message.info("已退出当前账号");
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
  max-width: 430px;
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
}
.gate-desc {
  margin: 0 0 16px;
  font-size: 13px;
  opacity: 0.72;
  line-height: 1.55;
}
.gate-footer {
  margin-top: 18px;
  padding-top: 12px;
  border-top: 1px solid rgba(255, 255, 255, 0.08);
  text-align: center;
  font-size: 12.5px;
}
.gate-footer a {
  color: #e5b869;
  text-decoration: none;
}
.gate-footer a:hover {
  text-decoration: underline;
}
</style>
