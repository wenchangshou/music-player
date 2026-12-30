import type { AdminOverview, BootstrapResponse, LoginResponse } from "../types/api";

export const TOKEN_STORAGE_KEY = "listening_room_web_auth";
const CLIENT_ID_KEY = "listening_room_admin_cid";

function getClientId(): string {
  try {
    let cid = sessionStorage.getItem(CLIENT_ID_KEY) || "";
    if (!cid) {
      cid = `adm_${Math.random().toString(36).slice(2, 10)}`;
      sessionStorage.setItem(CLIENT_ID_KEY, cid);
    }
    return cid;
  } catch {
    return "adm_tab";
  }
}

export class HttpError extends Error {
  status: number;
  data: Record<string, unknown>;
  constructor(status: number, message: string, data: Record<string, unknown> = {}) {
    super(message);
    this.status = status;
    this.data = data;
  }
}

let onUnauthorizedHook: ((needsSetup: boolean, msg: string) => void) | null = null;

export function setUnauthorizedHandler(fn: (needsSetup: boolean, msg: string) => void) {
  onUnauthorizedHook = fn;
}

export function readStoredToken(): string {
  try {
    return localStorage.getItem(TOKEN_STORAGE_KEY) || "";
  } catch {
    return "";
  }
}

export function saveStoredToken(_tok: string): void {
  // Rely on server-issued HttpOnly SameSite=Lax cookie rather than persisting raw
  // 90-day admin tokens in localStorage; clear any legacy stored token on login/logout.
  try {
    localStorage.removeItem(TOKEN_STORAGE_KEY);
  } catch {
    // ignore storage quota errors
  }
}

async function requestJson<T>(url: string, init: RequestInit = {}, skipAuthHook = false): Promise<T> {
  const headers: Record<string, string> = {
    "X-Client-ID": getClientId(),
    ...(init.headers as Record<string, string> | undefined),
  };
  const tok = readStoredToken();
  if (tok && !headers.Authorization) {
    headers.Authorization = `Bearer ${tok}`;
  }
  const res = await fetch(url, {
    ...init,
    headers,
    credentials: "same-origin",
  });
  const data = (await res.json().catch(() => ({}))) as Record<string, unknown>;
  if (res.status === 401) {
    if (!skipAuthHook && onUnauthorizedHook) {
      onUnauthorizedHook(Boolean(data.needsSetup), String(data.error || "登录已失效，请重新登录"));
    }
    throw new HttpError(401, String(data.error || "未登录"), data);
  }
  if (!res.ok) {
    throw new HttpError(res.status, String(data.error || `请求失败 (HTTP ${res.status})`), data);
  }
  return data as T;
}

export async function bootstrapAuth(): Promise<BootstrapResponse> {
  return requestJson<BootstrapResponse>("/account/bootstrap", { headers: { "Cache-Control": "no-store" } }, true);
}

export async function loginAdmin(username: string, password: string, isSetup: boolean): Promise<LoginResponse> {
  const endpoint = isSetup ? "/account/setup" : "/account/login";
  return requestJson<LoginResponse>(
    endpoint,
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ username, password, name: "Admin Console (Vue)" }),
    },
    true
  );
}

export interface RegisterResponse {
  ok?: boolean;
  pending?: boolean;
  message?: string;
  username?: string;
  id?: string;
  key?: string;
  role?: string;
  isAdmin?: boolean;
  permissions?: BootstrapResponse["permissions"];
}

export async function registerAccount(
  username: string,
  password: string,
  inviteCode: string,
  note: string
): Promise<RegisterResponse> {
  return requestJson<RegisterResponse>(
    "/account/register",
    {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        username,
        password,
        inviteCode: inviteCode.trim().toUpperCase(),
        note: note.trim(),
        name: "Listening Room Web (Vue)",
      }),
    },
    true
  );
}

export async function logoutAdmin(): Promise<void> {
  try {
    await requestJson("/account/logout", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: "{}",
    }, true);
  } catch {
    // ignore network errors during logout
  }
  saveStoredToken("");
}

export async function fetchOverview(): Promise<AdminOverview> {
  return requestJson<AdminOverview>("/admin/api/overview");
}

export async function fetchPlayerState<T = Record<string, unknown>>(slim = false, deviceId = ""): Promise<T> {
  const params = new URLSearchParams();
  if (slim) params.set("slim", "1");
  if (deviceId) params.set("device", deviceId);
  const qs = params.toString();
  return requestJson<T>(`/api/state${qs ? `?${qs}` : ""}`);
}

export async function fetchRelayDevices<T = { devices: Array<Record<string, unknown>> }>(): Promise<T> {
  return requestJson<T>("/api/devices");
}

export async function fetchAndroidOtaLatest<T = Record<string, unknown>>(): Promise<T | null> {
  try {
    return await requestJson<T>("/updates/android/latest.json", {}, true);
  } catch {
    return null;
  }
}

export async function callDeviceControl<T = Record<string, unknown>>(
  deviceId: string,
  op: string,
  extra: Record<string, unknown> = {}
): Promise<T> {
  return requestJson<T>(`/api/control?device=${encodeURIComponent(deviceId)}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ op, ...extra }),
  });
}

export async function callControl<T = Record<string, unknown>>(
  op: string,
  extra: Record<string, unknown> = {}
): Promise<T> {
  return requestJson<T>("/api/control", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ op, ...extra }),
  });
}

export async function callAdmin<T = Record<string, unknown>>(
  action: string,
  extra: Record<string, unknown> = {}
): Promise<T> {
  return requestJson<T>("/admin/api/action", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action, ...extra }),
  });
}


export function getPerformance<T>() {
  return requestJson<T>("/admin/api/metrics", { cache: "no-store" });
}

export interface QnapUpdateStatus {
  enabled: boolean;
  currentVersion: string;
  state: "idle" | "unpublished" | "checking" | "downloading" | "verifying" | "ready" | "installing" | "rollback" | "error" | "incompatible";
  version?: string;
  sha256?: string;
  notes?: string;
  size?: number;
  downloaded?: number;
  lastChecked?: number;
  message?: string;
  busy?: boolean;
  busyReason?: string;
}

export type QnapUpdateRequest = { action: "check" } | { action: "upgrade"; version: string; sha256: string };

export function qnapUpdate(signal: AbortSignal, command?: QnapUpdateRequest) {
  return requestJson<QnapUpdateStatus>("/admin/api/qnap-update", {
    cache: "no-store",
    redirect: "error",
    signal,
    ...(command && {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-QNAP-Update": "1" },
      body: JSON.stringify(command),
    }),
  });
}
