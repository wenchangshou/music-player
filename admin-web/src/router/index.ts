import { createRouter, createWebHashHistory } from "vue-router";

const router = createRouter({
  history: createWebHashHistory(),
  routes: [
    { path: "/", redirect: "/overview" },
    { path: "/overview", name: "overview", component: () => import("../views/OverviewView.vue"), meta: { title: "总览仪表盘", adminOnly: true } },
    { path: "/library", name: "library", component: () => import("../views/LibraryView.vue"), meta: { title: "曲库治理", adminOnly: true } },
    { path: "/sources", name: "sources", component: () => import("../views/SourcesView.vue"), meta: { title: "音源与存储", adminOnly: true } },
    { path: "/downloads", name: "downloads", component: () => import("../views/DownloadsView.vue"), meta: { title: "下载与归档", adminOnly: true } },
    { path: "/streaming", name: "streaming", component: () => import("../views/StreamingView.vue"), meta: { title: "流媒体与代理", adminOnly: true } },
    { path: "/users", name: "users", component: () => import("../views/UsersView.vue"), meta: { title: "用户与会话", adminOnly: true } },
    { path: "/devices", name: "devices", component: () => import("../views/listen/DevicesHubView.vue"), meta: { title: "多端设备 & OTA", adminOnly: true } },
    { path: "/performance", name: "performance", component: () => import("../views/PerformanceView.vue"), meta: { title: "系统性能", adminOnly: true } },
    { path: "/system", name: "system", component: () => import("../views/SystemView.vue"), meta: { title: "AI · 集成 · 日志", adminOnly: true } },
    { path: "/:pathMatch(.*)*", redirect: "/overview" },
  ],
});

export default router;
