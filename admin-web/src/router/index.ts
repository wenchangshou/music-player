import { createRouter, createWebHashHistory } from "vue-router";

function defaultLandingPath(): string {
  try {
    return window.location.pathname.startsWith("/admin") ? "/overview" : "/listen/library";
  } catch {
    return "/listen/library";
  }
}

const router = createRouter({
  history: createWebHashHistory(),
  routes: [
    { path: "/", redirect: () => defaultLandingPath() },
    // ─── Listening Room Workspace (Lazy-loaded, only fetched outside /admin) ──
    { path: "/listen", redirect: "/listen/library" },
    { path: "/listen/now", name: "listen-now", component: () => import("../views/listen/NowPlayingView.vue"), meta: { title: "正在播放", workspace: "listen" } },
    { path: "/listen/library", name: "listen-library", component: () => import("../views/listen/ListenLibraryView.vue"), meta: { title: "标准曲库", workspace: "listen" } },
    { path: "/listen/classical", name: "listen-classical", component: () => import("../views/listen/ClassicalHallView.vue"), meta: { title: "古典音乐馆", workspace: "listen" } },
    { path: "/listen/search", name: "listen-search", component: () => import("../views/listen/ListenSearchView.vue"), meta: { title: "全平台检索", workspace: "listen" } },
    { path: "/listen/devices", name: "listen-devices", component: () => import("../views/listen/DevicesHubView.vue"), meta: { title: "多端云控 & OTA", workspace: "listen" } },
    // ─── Admin Console Workspace (Admin Only, Lazy-loaded per route) ──────────
    { path: "/overview", name: "overview", component: () => import("../views/OverviewView.vue"), meta: { title: "总览仪表盘", workspace: "admin", adminOnly: true } },
    { path: "/library", name: "library", component: () => import("../views/LibraryView.vue"), meta: { title: "曲库治理", workspace: "admin", adminOnly: true } },
    { path: "/sources", name: "sources", component: () => import("../views/SourcesView.vue"), meta: { title: "音源与存储", workspace: "admin", adminOnly: true } },
    { path: "/downloads", name: "downloads", component: () => import("../views/DownloadsView.vue"), meta: { title: "下载与归档", workspace: "admin", adminOnly: true } },
    { path: "/streaming", name: "streaming", component: () => import("../views/StreamingView.vue"), meta: { title: "流媒体与代理", workspace: "admin", adminOnly: true } },
    { path: "/users", name: "users", component: () => import("../views/UsersView.vue"), meta: { title: "用户与会话", workspace: "admin", adminOnly: true } },
    { path: "/performance", name: "performance", component: () => import("../views/PerformanceView.vue"), meta: { title: "系统性能", workspace: "admin", adminOnly: true } },
    { path: "/system", name: "system", component: () => import("../views/SystemView.vue"), meta: { title: "AI · 集成 · 日志", workspace: "admin", adminOnly: true } },
    { path: "/:pathMatch(.*)*", redirect: () => defaultLandingPath() },
  ],
});

export default router;
