import { createRouter, createWebHashHistory } from "vue-router";
import OverviewView from "../views/OverviewView.vue";
import LibraryView from "../views/LibraryView.vue";
import SourcesView from "../views/SourcesView.vue";
import DownloadsView from "../views/DownloadsView.vue";
import StreamingView from "../views/StreamingView.vue";
import UsersView from "../views/UsersView.vue";
import SystemView from "../views/SystemView.vue";
import NowPlayingView from "../views/listen/NowPlayingView.vue";
import ListenLibraryView from "../views/listen/ListenLibraryView.vue";
import ClassicalHallView from "../views/listen/ClassicalHallView.vue";
import ListenSearchView from "../views/listen/ListenSearchView.vue";
import DevicesHubView from "../views/listen/DevicesHubView.vue";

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
    // ─── Listening Room Workspace (All Authenticated Users) ─────────────
    { path: "/listen", redirect: "/listen/library" },
    { path: "/listen/now", name: "listen-now", component: NowPlayingView, meta: { title: "正在播放", workspace: "listen" } },
    { path: "/listen/library", name: "listen-library", component: ListenLibraryView, meta: { title: "标准曲库", workspace: "listen" } },
    { path: "/listen/classical", name: "listen-classical", component: ClassicalHallView, meta: { title: "古典音乐馆", workspace: "listen" } },
    { path: "/listen/search", name: "listen-search", component: ListenSearchView, meta: { title: "全平台检索", workspace: "listen" } },
    { path: "/listen/devices", name: "listen-devices", component: DevicesHubView, meta: { title: "多端云控 & OTA", workspace: "listen" } },
    // ─── Admin Console Workspace (Admin Only) ───────────────────────────
    { path: "/overview", name: "overview", component: OverviewView, meta: { title: "总览仪表盘", workspace: "admin", adminOnly: true } },
    { path: "/library", name: "library", component: LibraryView, meta: { title: "曲库治理", workspace: "admin", adminOnly: true } },
    { path: "/sources", name: "sources", component: SourcesView, meta: { title: "音源与存储", workspace: "admin", adminOnly: true } },
    { path: "/downloads", name: "downloads", component: DownloadsView, meta: { title: "下载与归档", workspace: "admin", adminOnly: true } },
    { path: "/streaming", name: "streaming", component: StreamingView, meta: { title: "流媒体与代理", workspace: "admin", adminOnly: true } },
    { path: "/users", name: "users", component: UsersView, meta: { title: "用户与会话", workspace: "admin", adminOnly: true } },
    { path: "/system", name: "system", component: SystemView, meta: { title: "AI · 集成 · 日志", workspace: "admin", adminOnly: true } },
    { path: "/:pathMatch(.*)*", redirect: () => defaultLandingPath() },
  ],
});

export default router;
