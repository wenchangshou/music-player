export interface UserPermissions {
  allowDownload: boolean;
  allowTidal: boolean;
  allowQobuz: boolean;
  allowNetease: boolean;
  allowCloudLibrary: boolean;
  allowAi: boolean;
}

export interface BootstrapResponse {
  needsSetup: boolean;
  authenticated: boolean;
  username: string;
  role: string;
  isAdmin: boolean;
  permissions?: UserPermissions;
  registration?: {
    allowInviteRegister: boolean;
    allowApplyRegister: boolean;
  };
}

export interface LoginResponse {
  username: string;
  id: string;
  key: string;
  role: string;
  isAdmin: boolean;
  permissions?: UserPermissions;
  webPlayer?: boolean;
}

export interface ScanStatus {
  active: boolean;
  sourceId: string;
  sourceName: string;
  discovered: number;
  processed: number;
  total: number;
  message: string;
  updatedAt: number;
}

export interface ClassicalStats {
  works: number;
  composers: number;
  performers: number;
  albums: number;
  tracks: number;
}

export interface WebDavRefSource {
  id: string;
  name: string;
  subpath: string;
  libraryType: "standard" | "classical";
  enabled: boolean;
}

export interface WebDavConnectionItem {
  id: string;
  name: string;
  url: string;
  username: string;
  hasPassword: boolean;
  direct302: boolean;
  rateLimited: boolean;
  notes: string;
  createdAt: number;
  updatedAt: number;
  refCount: number;
  refSources: WebDavRefSource[];
}

export interface SourceConfig {
  connectionId?: string;
  connectionName?: string;
  url?: string;
  subpath?: string;
  username?: string;
  password?: string;
  direct302?: boolean;
  hasPassword?: boolean;
  host?: string;
  port?: number;
  share?: string;
  path?: string;
}

export interface SourceHealthItem {
  status: "ok" | "rate_limited" | "error" | string;
  consecutiveFailures: number;
  lastError: string;
  lastErrorAt: number;
  lastOkAt: number;
  cooldownRemaining: number;
}

export interface SourceItem {
  id: string;
  name: string;
  kind: "webdav" | "smb" | "local";
  libraryType: "standard" | "classical";
  rateLimited: boolean;
  enabled: boolean;
  config: SourceConfig;
  lastScanAt: number;
  trackCount: number;
  lastError: string;
  health?: SourceHealthItem;
}

export interface QobuzAccountItem {
  disabled?: boolean;
  subscription?: { state: string; end: string; at: number } | null;
  id: string;
  name: string;
  label: string;
  country: string;
  hires: boolean;
  status: string;
  usedCount: number;
  lastError: string;
  cooldownLeft: number;
}

export interface ProxyScopes {
  tidal: boolean;
  qobuz: boolean;
  netease: boolean;
  lyrics: boolean;
  ai: boolean;
}

export interface StreamingStatus {
  proxy: {
    enabled: boolean;
    url: string;
    scopes?: ProxyScopes;
  };
  tidal: {
    loggedIn: boolean;
    userId?: string;
    country?: string;
    username?: string;
    hiRes?: boolean;
  };
  qobuz: {
    loggedIn: boolean;
    expired?: boolean;
    activeCount: number;
    totalCount: number;
    name?: string;
    label?: string;
    country?: string;
    activeRegions?: string[];
    hiRes?: boolean;
    refreshedAt?: number;
    accounts: QobuzAccountItem[];
  };
  netease: {
    loggedIn: boolean;
    uid?: string;
    nickname?: string;
  };
}

export interface DownloadJob {
  id: string;
  track: number;
  title: string;
  artist: string;
  album: string;
  source: string;
  batch?: string;
  state: "queued" | "waiting" | "preparing" | "transferring" | "complete" | "failed" | "cancelled";
  stage?: "resolving" | "downloading" | "remuxing" | "tagging" | "uploading" | "sidecars" | "database" | "indexing" | "";
  bytes?: number;
  total?: number;
  speedBps?: number;
  resolution?: string;
  quality?: string;
  error?: string;
  savedPath?: string;
  targetLabel?: string;
  attempts?: number;
  priority?: number;
  completedAt?: number;
}

export interface DownloadSettings {
  targetSourceId: string;
  classicalSourceId?: string;
  autoRouteClassical: boolean;
  parallel?: number;
  paused?: boolean;
  qobuzSafeMode: "balanced" | "strict" | "fast";
  sources: Array<{
    id: string;
    name: string;
    kind: string;
    libraryType: string;
  }>;
}

export interface DownloadListResponse {
  jobs: DownloadJob[];
  total: number;
  counts: {
    all: number;
    active: number;
    failed: number;
    complete: number;
  };
  transferring?: number;
  speedBps?: number;
  downloadBps?: number;
  writeBps?: number;
  paused?: boolean;
  qobuzCooldownSec?: number;
  qobuzCooldownReason?: string;
  parallel: number;
  maxParallel: number;
  revision: number;
  settings: DownloadSettings;
}

export interface UserDetailed {
  username: string;
  role: "admin" | "user";
  isAdmin: boolean;
  disabled: boolean;
  pending?: boolean;
  createdAt?: number;
  invitedBy?: string;
  note?: string;
  sessions: number;
  permissions: UserPermissions;
}

export interface RegistrationConfig {
  allowInviteRegister: boolean;
  allowApplyRegister: boolean;
  defaultPermissions: UserPermissions;
}

export interface InviteCodeItem {
  code: string;
  note: string;
  createdBy: string;
  createdAt: number;
  expiresAt: number;
  maxUses: number;
  usedCount: number;
  autoApprove: boolean;
  revoked: boolean;
  expired: boolean;
  exhausted: boolean;
  usable: boolean;
  permissions: UserPermissions;
}

export interface SessionItem {
  id: string;
  username: string;
  role: string;
  platform: string;
  name: string;
  expires: number;
}

export interface ActivePlayerItem {
  sessionKey: string;
  username: string;
  playing: boolean;
  quality: number;
  volume: number;
  queueTotal: number;
  lastActive: number;
  nowPlaying: {
    id: number;
    title: string;
    artist: string;
    album: string;
    audioBadge: string;
  } | null;
}

export interface DirStat {
  files: number;
  bytes: number;
  maxBytes?: number;
  dir?: string;
}

export interface StorageBreakdown {
  audioCache: DirStat;
  extArtCache: DirStat;
  mirrorArt: DirStat;
  dlStaging: DirStat;
  databases: DirStat;
  totalBytes: number;
}

export interface CentralRelayStatus {
  enabled: boolean;
  connected: boolean;
  statusText: string;
  origin: string;
  username: string;
  deviceName: string;
  deviceId: string;
}

export interface AiConfigStatus {
  configured: boolean;
  provider: string;
  endpoint: string;
  model: string;
  hasKey: boolean;
}

export interface McpInfo {
  token: string;
  readonlyToken?: string;
  toolsCount: number;
  resourcesCount?: number;
  appliedBatchesCount?: number;
  tools: Array<{ name: string; description: string }>;
}

export interface McpBatchItem {
  batchId: string;
  kind: string;
  summary: string;
  actor: string;
  status: "applied" | "rolled_back" | string;
  createdAt: number;
  rolledBackAt: number;
}

export interface McpBatchDetail extends McpBatchItem {
  rollbackType: string;
  rollbackTargetCount: number;
  manifest: Record<string, unknown>;
}

export interface AdminOverview {
  currentUser: string;
  server: {
    version: string;
    gitSha?: string;
    startedAt: number;
    uptimeSec: number;
    dataDir: string;
    hostName: string;
  };
  library: {
    tracks: number;
    albums: number;
    classical: ClassicalStats;
    scan: ScanStatus;
  };
  sources: SourceItem[];
  webdavConnections?: WebDavConnectionItem[];
  streaming: StreamingStatus;
  downloads: DownloadListResponse;
  users: UserDetailed[];
  pendingUsersCount?: number;
  invites?: InviteCodeItem[];
  registration?: RegistrationConfig;
  sessions: SessionItem[];
  activePlayers: ActivePlayerItem[];
  cache: DirStat;
  storage: StorageBreakdown;
  centralRelay: CentralRelayStatus | null;
  aiConfig: AiConfigStatus;
  mcp: McpInfo;
}

export interface LosslessCheck {
  verdict: "hires_verified" | "cd_verified" | "upsampled_hires" | "suspect_lossy" | "soft_natural" | "lossy" | "unknown";
  label: string;
  cutoffKhz?: number;
  midDb?: number | null;
  hi16Db?: number | null;
  hi19Db?: number | null;
  ultraDb?: number | null;
  lufs?: number | null;
  lra?: number | null;
  truePeakDb?: number | null;
  dr?: number | null;
  sampleRate?: number;
  bitDepth?: number;
  checkedAt?: number;
}

export interface AdminTrack {
  id: number;
  sourceId: string;
  sourceName: string;
  libraryType: "standard" | "classical";
  relPath: string;
  fileName: string;
  fileSize: number;
  hasLyrics: boolean;
  tagsEnriched: boolean;
  favorite: boolean;
  title: string;
  artist: string;
  album: string;
  albumArtist: string;
  genre: string;
  country: string;
  region: string;
  year: string;
  duration: number;
  audioFormat: string;
  sampleRate: number;
  bitDepth: number;
  composer: string;
  work: string;
  part: string;
  conductor: string;
  ensemble: string;
  lufs?: number | null;
  dr?: number | null;
  rgTrackGain?: number | null;
  losslessCheck?: LosslessCheck | null;
}

export interface LibraryStats {
  totalTracks: number;
  totalBytes: number;
  enrichedCount: number;
  missingLyrics: number;
  tiers: {
    hiRes: number;
    cd: number;
    other: number;
  };
  formats: Array<{ format: string; count: number }>;
  genres?: Array<{ genre: string; count: number }>;
  countries?: Array<{ country: string; count: number }>;
}

export interface LyricsCandidate {
  id: string;
  source: string;
  title: string;
  artist: string;
  album: string;
  duration: number;
  synced: boolean;
}

export interface LogEvent {
  ts: number;
  level: string;
  category: string;
  message: string;
  actor: string;
}
