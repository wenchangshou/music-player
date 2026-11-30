<template>
  <n-config-provider
    :theme="store.darkMode ? darkTheme : null"
    :theme-overrides="themeOverrides"
    :locale="zhCN"
    :date-locale="dateZhCN"
  >
    <n-global-style />
    <n-message-provider>
      <n-dialog-provider>
        <div v-if="!store.initialized" class="boot-spin">
          <n-spin size="large" description="正在连接流媒体管理后台…" />
        </div>
        <AdminShell v-else-if="store.authenticated && store.isAdmin" />
        <LoginGate v-else />
      </n-dialog-provider>
    </n-message-provider>
  </n-config-provider>
</template>

<script setup lang="ts">
import { computed, onMounted } from "vue";
import {
  darkTheme,
  dateZhCN,
  NConfigProvider,
  NDialogProvider,
  NGlobalStyle,
  NMessageProvider,
  NSpin,
  zhCN,
  type GlobalThemeOverrides,
} from "naive-ui";
import { useAdminStore } from "./stores/admin";
import AdminShell from "./components/AdminShell.vue";
import LoginGate from "./components/LoginGate.vue";

const store = useAdminStore();

const themeOverrides = computed<GlobalThemeOverrides>(() => {
  if (store.darkMode) {
    return {
      common: {
        primaryColor: "#e5b869",
        primaryColorHover: "#f0c87e",
        primaryColorPressed: "#cf9e4c",
        primaryColorSuppl: "#e5b869",
        bodyColor: "#0c0d10",
        cardColor: "#14161b",
        modalColor: "#171a20",
        popoverColor: "#1b1e25",
        tableColor: "#14161b",
        borderRadius: "10px",
      },
      Layout: {
        siderColor: "#111318",
        headerColor: "#111318",
      },
    };
  }
  return {
    common: {
      primaryColor: "#b88228",
      primaryColorHover: "#cb9334",
      primaryColorPressed: "#996a1d",
      primaryColorSuppl: "#b88228",
      bodyColor: "#f4f5f8",
      cardColor: "#ffffff",
      borderRadius: "10px",
    },
  };
});

onMounted(() => {
  store.init();
});
</script>

<style scoped>
.boot-spin {
  min-height: 100vh;
  display: grid;
  place-items: center;
}
</style>
