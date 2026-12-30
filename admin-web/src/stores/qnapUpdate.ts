import { computed, ref } from "vue";
import { defineStore } from "pinia";
import { HttpError, qnapUpdate, type QnapUpdateRequest, type QnapUpdateStatus } from "../api/client.ts";

function isNewer(version: string, current: string): boolean {
  const valid = (s: string) => /^\d+\.\d+\.\d+$/.test(s) &&
    s.split(".").every(n => +n <= 65535 && String(+n) === n);
  if (!valid(version) || !valid(current)) return false;
  const next = version.split(".").map(Number);
  const previous = current.split(".").map(Number);
  const index = next.findIndex((part, i) => part !== previous[i]);
  return index >= 0 && next[index] > previous[index];
}

// One poller for the dashboard and the system page. The container owns the
// six-hour check and download schedule, including while the browser is closed.
export const useQnapUpdate = defineStore("qnap-update", () => {
  const info = ref<QnapUpdateStatus | null>(null);
  const error = ref("");
  const installed = ref("");
  const target = ref("");
  const posting = ref("");
  const offline = ref(false);
  const longWait = ref(false);
  let offlineSince = 0;
  let timer: ReturnType<typeof setTimeout> | undefined;
  let active: AbortController | undefined;
  let waitingSince = 0;
  let running = false;

  const installing = computed(() => !!target.value || info.value?.state === "installing");
  const checking = computed(() => ["checking", "downloading", "verifying"].includes(info.value?.state || ""));
  const ready = computed(() => {
    const s = info.value;
    return s?.state === "ready" && !!s.version && isNewer(s.version, s.currentVersion) && /^[a-f0-9]{64}$/.test(s.sha256 || "");
  });
  const canUpgrade = computed(() => ready.value && !info.value?.busy && !posting.value && !installing.value && !offline.value);

  function stop() {
    running = false;
    clearTimeout(timer);
    active?.abort();
    active = undefined;
    info.value = null;
    target.value = installed.value = posting.value = error.value = "";
    offline.value = longWait.value = false;
  }

  function accept(s: QnapUpdateStatus) {
    info.value = s;
    offline.value = longWait.value = false;
    error.value = "";
    if (installed.value !== s.currentVersion || s.state !== "idle") installed.value = "";
    if (s.state === "installing" && !target.value && s.version) {
      target.value = s.version;
      waitingSince = Date.now();
    }
    if (!target.value || s.state === "installing") return;
    if (["error", "rollback", "incompatible"].includes(s.state)) {
      target.value = "";
    } else if (s.currentVersion === target.value) {
      installed.value = target.value;
      target.value = "";
    } else if (Date.now() - waitingSince > 30000) {
      target.value = "";
      error.value = "当前版本尚未变化，请核对升级状态后再试。";
    }
  }

  async function request(command?: QnapUpdateRequest) {
    if (!running || posting.value || (!command && active)) return;
    clearTimeout(timer);
    active?.abort();
    const controller = active = new AbortController();
    const timeout = setTimeout(() => controller.abort(), 15000);
    if (command) {
      posting.value = command.action;
      installed.value = error.value = "";
      if (command.action === "upgrade") {
        target.value = command.version;
        waitingSince = Date.now();
      }
    }
    try {
      const s = await qnapUpdate(controller.signal, command);
      if (active !== controller) return;
      if (!s?.enabled && !installing.value) return stop();
      if (s?.enabled !== true || !s.currentVersion || !s.state) throw new Error("无法读取升级状态");
      accept(s);
    } catch (err) {
      if (active !== controller) return;
      if (err instanceof HttpError && [404, 405].includes(err.status) && !installing.value) return stop();
      if (!offline.value) offlineSince = Date.now();
      offline.value = true;
      longWait.value = installing.value && Date.now() - offlineSince >= 180000;
      if (command && err instanceof HttpError && err.status < 500) {
        target.value = "";
        error.value = err.message;
      } else if (command?.action === "check") {
        // The updater can restart the service before the response arrives.
        // Only read status from here. Never replay a POST automatically.
        error.value = "未能确认检查结果，请稍后再试。";
      }
    } finally {
      clearTimeout(timeout);
      if (active === controller) {
        active = undefined;
        posting.value = "";
        const delay = longWait.value ? 15000 : installing.value || checking.value || command ? 1800
          : offline.value || info.value?.busy ? 5000 : ready.value ? 15000 : 60000;
        timer = setTimeout(refresh, delay);
      }
    }
  }

  function refresh() { return request(); }
  function start() {
    if (running) return;
    running = true;
    return refresh();
  }
  function check() {
    if (info.value && !checking.value && !installing.value) return request({ action: "check" });
  }
  function upgrade() {
    const s = info.value;
    if (canUpgrade.value && s?.version && s.sha256) {
      return request({ action: "upgrade", version: s.version, sha256: s.sha256 });
    }
  }
  return { info, error, offline, longWait, installed, installing, checking, posting, ready, canUpgrade, start, stop, check, upgrade, refresh };
});
