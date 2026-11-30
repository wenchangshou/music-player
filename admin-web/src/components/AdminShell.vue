<template>
  <n-layout has-sider class="shell-layout">
    <!-- Desktop Sidebar -->
    <n-layout-sider
      v-if="!isMobile"
      bordered
      collapse-mode="width"
      :collapsed-width="64"
      :width="240"
      :collapsed="collapsed"
      show-trigger
      @collapse="collapsed = true"
      @expand="collapsed = false"
    >
      <div class="sider-inner">
        <div class="sider-brand" :class="{ compact: collapsed }">
          <div class="brand-badge">
            <n-icon size="20"><ShieldCheckmarkOutline /></n-icon>
          </div>
          <div v-if="!collapsed" class="brand-text">
            <strong>听音室后台</strong>
            <small>Streaming Admin</small>
          </div>
        </div>

        <div v-if="!collapsed" class="user-card">
          <n-space align="center" justify="space-between" style="width: 100%">
            <span class="user-name">👤 {{ store.username || "admin" }}</span>
            <n-tag size="small" type="warning" :bordered="false" round>管理员</n-tag>
          </n-space>
        </div>

        <n-menu
          :collapsed="collapsed"
          :collapsed-width="64"
          :collapsed-icon-size="20"
          :options="menuOptions"
          :value="currentRouteName"
          @update:value="handleMenuSelect"
          style="flex: 1"
        />

        <div class="sider-footer">
          <n-button
            tag="a"
            href="/"
            type="primary"
            secondary
            block
            :size="collapsed ? 'small' : 'medium'"
            title="打开前台听音室"
          >
            <template #icon><n-icon><MusicalNotesOutline /></n-icon></template>
            <span v-if="!collapsed">打开前台听音室</span>
          </n-button>
          <n-space v-if="!collapsed" :size="8" style="margin-top: 8px">
            <n-button size="small" secondary style="flex: 1" @click="store.toggleTheme()">
              <template #icon>
                <n-icon><SunnyOutline v-if="store.darkMode" /><MoonOutline v-else /></n-icon>
              </template>
              {{ store.darkMode ? "亮色" : "暗色" }}
            </n-button>
            <n-button size="small" type="error" secondary style="flex: 1" @click="handleLogout">
              <template #icon><n-icon><LogOutOutline /></n-icon></template>
              退出
            </n-button>
          </n-space>
        </div>
      </div>
    </n-layout-sider>

    <!-- Mobile Drawer Menu -->
    <n-drawer v-model:show="mobileDrawer" placement="left" :width="250">
      <n-drawer-content title="听音室 · 管理后台" closable>
        <div class="user-card" style="margin-bottom: 10px">
          <n-space align="center" justify="space-between" style="width: 100%">
            <span class="user-name">👤 {{ store.username || "admin" }}</span>
            <n-tag size="small" type="warning" :bordered="false" round>管理员</n-tag>
          </n-space>
        </div>
        <n-menu
          :options="menuOptions"
          :value="currentRouteName"
          @update:value="(k: string) => { mobileDrawer = false; handleMenuSelect(k); }"
        />
        <template #footer>
          <n-space vertical style="width: 100%">
            <n-button tag="a" href="/" type="primary" secondary block>打开前台听音室 ↗</n-button>
            <n-space justify="space-between">
              <n-button size="small" secondary @click="store.toggleTheme()">
                {{ store.darkMode ? "切换亮色" : "切换暗色" }}
              </n-button>
              <n-button size="small" type="error" secondary @click="handleLogout">退出登录</n-button>
            </n-space>
          </n-space>
        </template>
      </n-drawer-content>
    </n-drawer>

    <!-- Main Workspace -->
    <n-layout>
      <n-layout-header v-if="isMobile" bordered class="mobile-header">
        <n-button quaternary size="small" @click="mobileDrawer = true">
          <template #icon><n-icon size="20"><MenuOutline /></n-icon></template>
        </n-button>
        <strong>听音室 · 管理后台</strong>
        <n-button tag="a" href="/" size="tiny" type="primary" secondary>前台 ↗</n-button>
      </n-layout-header>

      <n-layout-content content-style="padding: 22px clamp(16px, 2.8vw, 34px) 48px; max-width: 1380px; margin: 0 auto;">
        <n-alert
          v-if="store.scanActive"
          type="warning"
          style="margin-bottom: 16px"
          :title="store.overview?.library?.scan?.message || '正在后台扫描音源目录…'"
        >
          后台正在建立曲库索引，完成后页面数据将自动刷新。
        </n-alert>

        <router-view />
      </n-layout-content>
    </n-layout>
  </n-layout>
</template>

<script setup lang="ts">
import { computed, h, onMounted, onUnmounted, ref, type Component } from "vue";
import { useRoute, useRouter } from "vue-router";
import {
  NAlert,
  NBadge,
  NButton,
  NDrawer,
  NDrawerContent,
  NIcon,
  NLayout,
  NLayoutContent,
  NLayoutHeader,
  NLayoutSider,
  NMenu,
  NSpace,
  NTag,
  useMessage,
  type MenuOption,
} from "naive-ui";
import {
  CloudOutline,
  CloudDownloadOutline,
  GlobeOutline,
  GridOutline,
  LibraryOutline,
  LogOutOutline,
  MenuOutline,
  MoonOutline,
  MusicalNotesOutline,
  PeopleOutline,
  SettingsOutline,
  ShieldCheckmarkOutline,
  SunnyOutline,
} from "@vicons/ionicons5";
import { useAdminStore } from "../stores/admin";

const store = useAdminStore();
const router = useRouter();
const route = useRoute();
const message = useMessage();

const collapsed = ref(false);
const mobileDrawer = ref(false);
const isMobile = ref(window.innerWidth < 880);

function onResize() {
  isMobile.value = window.innerWidth < 880;
}

onMounted(() => window.addEventListener("resize", onResize));
onUnmounted(() => window.removeEventListener("resize", onResize));

function renderIcon(icon: Component) {
  return () => h(NIcon, null, { default: () => h(icon) });
}

function renderLabelWithBadge(text: string, count: number) {
  if (!count) return text;
  return () =>
    h("div", { style: "display:flex; align-items:center; justify-content:space-between; width:100%;" }, [
      h("span", text),
      h(NBadge, { value: count, max: 99, type: "warning" }),
    ]);
}

const currentRouteName = computed(() => String(route.name || "overview"));

const menuOptions = computed<MenuOption[]>(() => [
  { label: "总览仪表盘", key: "overview", icon: renderIcon(GridOutline) },
  { label: "曲库治理", key: "library", icon: renderIcon(LibraryOutline) },
  { label: renderLabelWithBadge("音源与存储", store.sourcesCount), key: "sources", icon: renderIcon(CloudOutline) },
  { label: renderLabelWithBadge("下载任务中心", store.activeDownloads), key: "downloads", icon: renderIcon(CloudDownloadOutline) },
  { label: "流媒体与代理", key: "streaming", icon: renderIcon(GlobeOutline) },
  { label: "用户与会话", key: "users", icon: renderIcon(PeopleOutline) },
  { label: "AI · 集成 · 日志", key: "system", icon: renderIcon(SettingsOutline) },
]);

function handleMenuSelect(key: string) {
  router.push({ name: key });
}

async function handleLogout() {
  await store.logout();
  message.info("已退出管理后台");
}
</script>

<style scoped>
.shell-layout {
  min-height: 100vh;
}
.sider-inner {
  display: flex;
  flex-direction: column;
  height: 100vh;
  position: sticky;
  top: 0;
  padding: 14px 10px;
  gap: 10px;
}
.sider-brand {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 4px 6px 6px;
}
.sider-brand.compact {
  justify-content: center;
  padding: 4px 0;
}
.brand-badge {
  width: 34px;
  height: 34px;
  border-radius: 10px;
  background: rgba(229, 184, 105, 0.16);
  border: 1px solid rgba(229, 184, 105, 0.35);
  color: #e5b869;
  display: grid;
  place-items: center;
  flex-shrink: 0;
}
.brand-text strong {
  display: block;
  font-size: 15px;
  line-height: 1.25;
}
.brand-text small {
  font-size: 11px;
  color: #e5b869;
  font-weight: 600;
}
.user-card {
  padding: 8px 10px;
  border-radius: 10px;
  background: rgba(128, 128, 128, 0.08);
  border: 1px solid rgba(128, 128, 128, 0.14);
}
.user-name {
  font-size: 13px;
  font-weight: 600;
}
.sider-footer {
  padding-top: 10px;
  border-top: 1px solid rgba(128, 128, 128, 0.15);
}
.mobile-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 10px 14px;
  position: sticky;
  top: 0;
  z-index: 40;
}
</style>
