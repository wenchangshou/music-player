import { createRouter, createWebHashHistory } from "vue-router";
import OverviewView from "../views/OverviewView.vue";
import LibraryView from "../views/LibraryView.vue";
import SourcesView from "../views/SourcesView.vue";
import DownloadsView from "../views/DownloadsView.vue";
import StreamingView from "../views/StreamingView.vue";
import UsersView from "../views/UsersView.vue";
import SystemView from "../views/SystemView.vue";

const router = createRouter({
  history: createWebHashHistory(),
  routes: [
    { path: "/", redirect: "/overview" },
    { path: "/overview", name: "overview", component: OverviewView, meta: { title: "总览仪表盘" } },
    { path: "/library", name: "library", component: LibraryView, meta: { title: "曲库治理" } },
    { path: "/sources", name: "sources", component: SourcesView, meta: { title: "音源与存储" } },
    { path: "/downloads", name: "downloads", component: DownloadsView, meta: { title: "下载任务中心" } },
    { path: "/streaming", name: "streaming", component: StreamingView, meta: { title: "流媒体与代理" } },
    { path: "/users", name: "users", component: UsersView, meta: { title: "用户与会话" } },
    { path: "/system", name: "system", component: SystemView, meta: { title: "AI · 集成 · 日志" } },
    { path: "/:pathMatch(.*)*", redirect: "/overview" },
  ],
});

export default router;
