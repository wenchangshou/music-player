<template>
  <div class="gate-wrap">
    <n-card class="gate-card" :bordered="true" size="large">
      <div class="gate-brand">
        <div class="brand-icon">
          <n-icon size="24"><ShieldCheckmarkOutline /></n-icon>
        </div>
        <div>
          <h2>{{ store.needsSetup ? "初始化流媒体管理员" : "听音室 · 管理后台" }}</h2>
          <div class="brand-sub">Listening Room Streaming Admin</div>
        </div>
      </div>

      <template v-if="store.authenticated && !store.isAdmin">
        <n-alert type="error" title="权限不足" style="margin-bottom: 16px">
          当前账号 <strong>{{ store.username }}</strong> 为普通听众角色，无权访问管理后台。请返回纯净听音前台，或退出后使用管理员账号登录。
        </n-alert>
        <n-space justify="space-between">
          <n-button tag="a" href="/" type="primary">返回听音室前台</n-button>
          <n-button type="error" secondary @click="handleLogout">切换账号</n-button>
        </n-space>
      </template>

      <template v-else>
        <p class="gate-desc">
          {{
            store.needsSetup
              ? "首次部署请创建首位管理员账号，完成后即可管理音源、流媒体账号与普通听众。"
              : "请使用管理员账号登录以管理曲库、存储源、流媒体号池、下载队列与用户权限。"
          }}
        </p>

        <n-alert v-if="errMsg || store.authMessage" type="error" style="margin-bottom: 14px" :bordered="false">
          {{ errMsg || store.authMessage }}
        </n-alert>

        <n-form @submit.prevent="handleSubmit">
          <n-form-item label="管理员用户名">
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
            {{ store.needsSetup ? "创建管理员并进入后台" : "登录管理后台" }}
          </n-button>
        </n-form>
      </template>

      <div class="gate-footer">
        <a href="/">← 返回听音室前台</a>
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
