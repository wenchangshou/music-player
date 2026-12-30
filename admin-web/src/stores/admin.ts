import { defineStore } from "pinia";
import { ref, computed } from "vue";
import {
  bootstrapAuth,
  callControl,
  fetchOverview,
  loginAdmin,
  logoutAdmin,
  registerAccount,
  saveStoredToken,
  setUnauthorizedHandler,
} from "../api/client";
import type { AdminOverview, ScanStatus, UserPermissions } from "../types/api";

const THEME_KEY = "listening_room_theme";
const LEGACY_THEME_KEY = "listening_room_admin_theme";
const DEFAULT_PERMS: UserPermissions = {
  allowDownload: false,
  allowTidal: false,
  allowQobuz: false,
  allowNetease: false,
  allowCloudLibrary: false,
  allowAi: false,
};

export const useAdminStore = defineStore("admin", () => {
  const initialized = ref(false);
  const authenticated = ref(false);
  const isAdmin = ref(false);
  const needsSetup = ref(false);
  const allowInviteRegister = ref(true);
  const allowApplyRegister = ref(true);
  const username = ref("");
  const permissions = ref<UserPermissions>({ ...DEFAULT_PERMS });
  const authMessage = ref("");
  const loadingOverview = ref(false);
  const overview = ref<AdminOverview | null>(null);

  const darkMode = ref<boolean>((() => {
    try {
      const saved = localStorage.getItem(THEME_KEY) || localStorage.getItem(LEGACY_THEME_KEY) || "dark";
      return saved !== "light";
    } catch {
      return true;
    }
  })());

  let scanTimer: ReturnType<typeof setInterval> | null = null;

  function toggleTheme() {
    darkMode.value = !darkMode.value;
    try {
      localStorage.setItem(THEME_KEY, darkMode.value ? "dark" : "light");
      localStorage.removeItem(LEGACY_THEME_KEY);
    } catch {
      // ignore
    }
  }

  function stopScanPoller() {
    if (scanTimer) {
      clearInterval(scanTimer);
      scanTimer = null;
    }
  }

  function watchScan(scan?: ScanStatus | null) {
    if (scan?.active) {
      if (!scanTimer) {
        scanTimer = setInterval(async () => {
          try {
            const res = await callControl<{ sources: AdminOverview["sources"]; scan: ScanStatus }>("sources", {
              action: "list",
            });
            if (overview.value) {
              overview.value.sources = res.sources || overview.value.sources;
              overview.value.library.scan = res.scan;
            }
            if (!res.scan?.active) {
              stopScanPoller();
              await refreshOverview();
            }
          } catch {
            stopScanPoller();
          }
        }, 2200);
      }
    } else {
      stopScanPoller();
    }
  }

  async function init() {
    setUnauthorizedHandler((setupFlag, msg) => {
      stopScanPoller();
      authenticated.value = false;
      isAdmin.value = false;
      needsSetup.value = setupFlag;
      authMessage.value = msg;
      overview.value = null;
    });
    try {
      const boot = await bootstrapAuth();
      needsSetup.value = boot.needsSetup;
      allowInviteRegister.value = boot.registration?.allowInviteRegister ?? true;
      allowApplyRegister.value = boot.registration?.allowApplyRegister ?? true;
      authenticated.value = boot.authenticated;
      username.value = boot.username || "";
      isAdmin.value = Boolean(boot.isAdmin);
      permissions.value = boot.permissions
        ? { ...DEFAULT_PERMS, ...boot.permissions }
        : boot.isAdmin
          ? { allowDownload: true, allowTidal: true, allowQobuz: true, allowNetease: true, allowCloudLibrary: true, allowAi: true }
          : { ...DEFAULT_PERMS };
      if (boot.authenticated && boot.isAdmin) {
        await refreshOverview();
      }
    } catch (err) {
      authMessage.value = err instanceof Error ? err.message : "无法连接服务器";
    } finally {
      initialized.value = true;
    }
  }

  async function login(user: string, pass: string) {
    authMessage.value = "";
    const res = await loginAdmin(user, pass, needsSetup.value);
    saveStoredToken(res.key);
    username.value = res.username;
    authenticated.value = true;
    isAdmin.value = Boolean(res.isAdmin);
    permissions.value = res.permissions
      ? { ...DEFAULT_PERMS, ...res.permissions }
      : res.isAdmin
        ? { allowDownload: true, allowTidal: true, allowQobuz: true, allowNetease: true, allowCloudLibrary: true, allowAi: true }
        : { ...DEFAULT_PERMS };
    needsSetup.value = false;
    if (res.isAdmin) {
      await refreshOverview();
    }
    return res;
  }

  async function register(user: string, pass: string, inviteCode: string, note: string) {
    authMessage.value = "";
    const res = await registerAccount(user, pass, inviteCode, note);
    if (!res.pending && res.key) {
      saveStoredToken(res.key);
      username.value = res.username || user;
      authenticated.value = true;
      isAdmin.value = Boolean(res.isAdmin);
      permissions.value = res.permissions ? { ...DEFAULT_PERMS, ...res.permissions } : { ...DEFAULT_PERMS };
      needsSetup.value = false;
    }
    return res;
  }

  async function logout() {
    stopScanPoller();
    await logoutAdmin();
    authenticated.value = false;
    isAdmin.value = false;
    username.value = "";
    permissions.value = { ...DEFAULT_PERMS };
    overview.value = null;
  }

  async function refreshOverview() {
    loadingOverview.value = true;
    try {
      const data = await fetchOverview();
      overview.value = data;
      username.value = data.currentUser || username.value;
      watchScan(data.library?.scan);
      return data;
    } finally {
      loadingOverview.value = false;
    }
  }

  const scanActive = computed(() => Boolean(overview.value?.library?.scan?.active));
  const activeDownloads = computed(() => overview.value?.downloads?.counts?.active || 0);
  const sourcesCount = computed(() => overview.value?.sources?.length || 0);

  return {
    initialized,
    authenticated,
    isAdmin,
    needsSetup,
    allowInviteRegister,
    allowApplyRegister,
    username,
    permissions,
    authMessage,
    loadingOverview,
    overview,
    darkMode,
    scanActive,
    activeDownloads,
    sourcesCount,
    toggleTheme,
    init,
    login,
    register,
    logout,
    refreshOverview,
    watchScan,
    stopScanPoller,
  };
});
