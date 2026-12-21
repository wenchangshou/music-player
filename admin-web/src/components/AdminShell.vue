<template>
  <div class="app-shell">
    <div class="shell-body">
      <n-layout
        has-sider
        position="absolute"
        class="shell-layout"
        content-style="height: 100%; overflow: hidden;"
      >
        <!-- Desktop Sidebar (Strictly fixed, never scrolls on mouse wheel) -->
        <n-layout-sider
          v-if="!isMobile"
          bordered
          collapse-mode="width"
          :collapsed-width="64"
          :width="244"
          :collapsed="collapsed"
          show-trigger
          class="shell-sider"
          content-style="height: 100%; overflow: hidden;"
          @collapse="collapsed = true"
          @expand="collapsed = false"
        >
          <div class="sider-inner">
            <div class="sider-brand" :class="{ compact: collapsed }">
              <div class="brand-badge">
                <n-icon size="20">
                  <MusicalNotesOutline v-if="activeWorkspace === 'listen'" />
                  <ShieldCheckmarkOutline v-else />
                </n-icon>
              </div>
              <div v-if="!collapsed" class="brand-text">
                <strong>听音室</strong>
                <small>{{ activeWorkspace === "listen" ? "无损音乐听音室" : "统一管理控制台" }}</small>
              </div>
            </div>

            <!-- Unified Workspace Mode Switcher (Zero-reload: music never stops!) -->
            <div v-if="!collapsed && store.isAdmin" class="ws-switcher">
              <n-button
                size="small"
                :type="activeWorkspace === 'listen' ? 'primary' : 'default'"
                :secondary="activeWorkspace !== 'listen'"
                style="flex: 1"
                @click="switchWorkspace('listen')"
              >
                🎵 听音室
              </n-button>
              <n-button
                size="small"
                :type="activeWorkspace === 'admin' ? 'primary' : 'default'"
                :secondary="activeWorkspace !== 'admin'"
                style="flex: 1"
                @click="switchWorkspace('admin')"
              >
                ⚙️ 管理台
              </n-button>
            </div>

            <div v-if="!collapsed" class="user-card">
              <n-space align="center" justify="space-between" style="width: 100%">
                <span class="user-name">👤 {{ store.username || "user" }}</span>
                <n-tag size="small" :type="store.isAdmin ? 'warning' : 'info'" :bordered="false" round>
                  {{ store.isAdmin ? "管理员" : "听众" }}
                </n-tag>
              </n-space>
            </div>

            <div class="sider-menu-wrap">
              <n-menu
                :collapsed="collapsed"
                :collapsed-width="64"
                :collapsed-icon-size="20"
                :options="menuOptions"
                :value="currentRouteName"
                @update:value="handleMenuSelect"
              />
            </div>

            <div class="sider-footer">
              <n-button
                v-if="!collapsed"
                tag="a"
                href="/classic"
                quaternary
                size="tiny"
                block
                style="margin-bottom: 6px; opacity: 0.7"
              >
                切换经典版听音室 (/classic) ↗
              </n-button>
              <n-space v-if="!collapsed" :size="8">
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
        <n-drawer v-model:show="mobileDrawer" placement="left" :width="256">
          <n-drawer-content title="听音室 · 统一平台" closable>
            <div v-if="store.isAdmin" class="ws-switcher" style="margin-bottom: 10px">
              <n-button
                size="small"
                :type="activeWorkspace === 'listen' ? 'primary' : 'default'"
                :secondary="activeWorkspace !== 'listen'"
                style="flex: 1"
                @click="mobileDrawer = false; switchWorkspace('listen')"
              >
                🎵 听音室
              </n-button>
              <n-button
                size="small"
                :type="activeWorkspace === 'admin' ? 'primary' : 'default'"
                :secondary="activeWorkspace !== 'admin'"
                style="flex: 1"
                @click="mobileDrawer = false; switchWorkspace('admin')"
              >
                ⚙️ 管理台
              </n-button>
            </div>
            <n-menu
              :options="menuOptions"
              :value="currentRouteName"
              @update:value="(k: string) => { mobileDrawer = false; handleMenuSelect(k); }"
            />
            <template #footer>
              <n-space vertical style="width: 100%">
                <n-button tag="a" href="/classic" quaternary size="small" block>经典版听音室 (/classic) ↗</n-button>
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

        <!-- Main Workspace (ONLY .workspace-scroll scrolls!) -->
        <div class="workspace-col">
          <n-layout-header v-if="isMobile" bordered class="mobile-header">
            <n-button quaternary size="small" @click="mobileDrawer = true">
              <template #icon><n-icon size="20"><MenuOutline /></n-icon></template>
            </n-button>
            <strong>{{ activeWorkspace === "listen" ? "听音室 · 无损音乐" : "听音室 · 管理后台" }}</strong>
            <n-button
              v-if="store.isAdmin"
              size="tiny"
              type="primary"
              secondary
              @click="switchWorkspace(activeWorkspace === 'listen' ? 'admin' : 'listen')"
            >
              {{ activeWorkspace === "listen" ? "⚙️ 管理台" : "🎵 听音室" }}
            </n-button>
          </n-layout-header>

          <main ref="scrollPaneRef" class="workspace-scroll">
            <div class="workspace-inner">
              <n-alert
                v-if="store.isAdmin && store.scanActive"
                type="warning"
                style="margin-bottom: 16px"
                :title="store.overview?.library?.scan?.message || '正在后台扫描音源目录…'"
              >
                后台正在建立曲库索引，完成后页面数据将自动刷新。
              </n-alert>

              <router-view />
            </div>
          </main>
        </div>
      </n-layout>
    </div>

    <!-- Mount PlayerBar only in the listen workspace so /admin never fetches queue/PEQ/lyrics -->
    <PlayerBar v-if="activeWorkspace === 'listen'" />
    <PeqModal v-if="activeWorkspace === 'listen'" />
  </div>
</template>

<script setup lang="ts">
import { PulseOutline } from "@vicons/ionicons5";
import { computed, defineAsyncComponent, h, onMounted, onUnmounted, ref, watch, type Component } from "vue";
import { useRoute, useRouter } from "vue-router";
import {
  NAlert,
  NBadge,
  NButton,
  NDrawer,
  NDrawerContent,
  NIcon,
  NLayout,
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
  DiscOutline,
  GlobeOutline,
  GridOutline,
  LibraryOutline,
  LogOutOutline,
  MenuOutline,
  MoonOutline,
  MusicalNotesOutline,
  PeopleOutline,
  RadioOutline,
  SearchOutline,
  SettingsOutline,
  ShieldCheckmarkOutline,
  SunnyOutline,
} from "@vicons/ionicons5";
import { useAdminStore } from "../stores/admin";
import { usePlayerStore } from "../stores/player";

const PlayerBar = defineAsyncComponent(() => import("./PlayerBar.vue"));
const PeqModal = defineAsyncComponent(() => import("./PeqModal.vue"));

const store = useAdminStore();
const player = usePlayerStore();
const router = useRouter();
const route = useRoute();
const message = useMessage();

const collapsed = ref(false);
const mobileDrawer = ref(false);
const isMobile = ref(window.innerWidth < 880);
const scrollPaneRef = ref<HTMLElement | null>(null);
let playerHydrated = false;

function onResize() {
  isMobile.value = window.innerWidth < 880;
}

function ensurePlayerHydrated() {
  if (!playerHydrated && activeWorkspace.value === "listen") {
    playerHydrated = true;
    void player.hydrateFromServer();
  }
}

onMounted(() => {
  window.addEventListener("resize", onResize);
  if (!store.isAdmin && window.location.pathname.startsWith("/admin")) {
    window.location.replace("/");
    return;
  }
  ensurePlayerHydrated();
  // Guard non-admin users away from admin routes
  if (!store.isAdmin && route.meta?.adminOnly) {
    void router.replace({ name: "listen-library" });
  }
});
onUnmounted(() => window.removeEventListener("resize", onResize));

watch(
  () => route.fullPath,
  () => {
    if (!store.isAdmin && route.meta?.adminOnly) {
      void router.replace({ name: "listen-library" });
    }
    ensurePlayerHydrated();
    if (scrollPaneRef.value) {
      scrollPaneRef.value.scrollTop = 0;
    }
  }
);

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

const activeWorkspace = computed<"listen" | "admin">(() => {
  if (!store.isAdmin) return "listen";
  return route.meta?.workspace === "admin" ? "admin" : "listen";
});

const currentRouteName = computed(() => String(route.name || "listen-library"));

const menuOptions = computed<MenuOption[]>(() => {
  if (activeWorkspace.value === "listen") {
    return [
      { label: "正在播放 & 歌词", key: "listen-now", icon: renderIcon(DiscOutline) },
      { label: "标准无损曲库", key: "listen-library", icon: renderIcon(MusicalNotesOutline) },
      { label: "古典音乐馆", key: "listen-classical", icon: renderIcon(LibraryOutline) },
      { label: "全平台无损检索", key: "listen-search", icon: renderIcon(SearchOutline) },
      { label: "多端云控 & OTA", key: "listen-devices", icon: renderIcon(RadioOutline) },
    ];
  }
  return [
    { label: "总览仪表盘", key: "overview", icon: renderIcon(GridOutline) },
    { label: "曲库治理 & 体检", key: "library", icon: renderIcon(LibraryOutline) },
    { label: renderLabelWithBadge("音源与存储", store.sourcesCount), key: "sources", icon: renderIcon(CloudOutline) },
    { label: renderLabelWithBadge("下载与归档", store.activeDownloads), key: "downloads", icon: renderIcon(CloudDownloadOutline) },
    { label: "流媒体与代理", key: "streaming", icon: renderIcon(GlobeOutline) },
    { label: "用户与会话", key: "users", icon: renderIcon(PeopleOutline) },
    { label: "系统性能", key: "performance", icon: renderIcon(PulseOutline) },
    { label: "AI · 集成 · 日志", key: "system", icon: renderIcon(SettingsOutline) },
  ];
});

function switchWorkspace(ws: "listen" | "admin") {
  if (ws === "admin" && !store.isAdmin) return;
  if (ws === "admin") {
    if (!store.overview) void store.refreshOverview();
    void router.push({ name: "overview" });
  } else {
    // Listening lives on the unified page at "/" (browser playback and device remote in one UI).
    window.location.href = "/";
  }
}

function handleMenuSelect(key: string) {
  void router.push({ name: key });
}

async function handleLogout() {
  await store.logout();
  message.info("已退出登录");
}
</script>

<style scoped>
.app-shell {
  position: fixed;
  inset: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.shell-body {
  position: relative;
  flex: 1 1 0%;
  min-height: 0;
  width: 100%;
  overflow: hidden;
}
.shell-layout :deep(> .n-layout-scroll-container) {
  height: 100%;
  overflow: hidden !important;
}
.shell-sider {
  height: 100%;
  flex-shrink: 0;
  overflow: hidden;
}
.shell-sider :deep(.n-layout-sider-scroll-container) {
  height: 100%;
  overflow: hidden !important;
}
.workspace-col {
  flex: 1 1 0%;
  min-width: 0;
  min-height: 0;
  height: 100%;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.workspace-scroll {
  flex: 1 1 0%;
  min-height: 0;
  width: 100%;
  overflow-y: auto;
  overflow-x: hidden;
  overscroll-behavior: contain;
}
.workspace-inner {
  padding: 22px clamp(16px, 2.8vw, 34px) 36px;
  max-width: 1400px;
  margin: 0 auto;
}
.sider-inner {
  display: flex;
  flex-direction: column;
  height: 100%;
  padding: 12px 10px;
  gap: 8px;
  overflow: hidden;
  overscroll-behavior: none;
}
.sider-menu-wrap {
  flex: 1 1 0%;
  min-height: 0;
  overflow-y: auto;
  overflow-x: hidden;
  overscroll-behavior: contain;
  scrollbar-width: thin;
  padding-bottom: 6px;
}
.sider-brand {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 4px 6px 4px;
  flex-shrink: 0;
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
.ws-switcher {
  display: flex;
  gap: 6px;
  padding: 4px;
  border-radius: 10px;
  background: rgba(128, 128, 128, 0.08);
  flex-shrink: 0;
}
.user-card {
  padding: 8px 10px;
  border-radius: 10px;
  background: rgba(128, 128, 128, 0.08);
  font-size: 12.5px;
  flex-shrink: 0;
}
.user-name {
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.sider-footer {
  padding-top: 8px;
  border-top: 1px solid rgba(128, 128, 128, 0.15);
  flex-shrink: 0;
}
.mobile-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 10px 14px;
  flex-shrink: 0;
  z-index: 20;
}
</style>
