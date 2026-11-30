export function fmtBytes(bytes: number | undefined | null): string {
  const b = Number(bytes || 0);
  if (b <= 0) return "0 B";
  const units = ["B", "KB", "MB", "GB", "TB"];
  let i = 0;
  let v = b;
  while (v >= 1024 && i < units.length - 1) {
    v /= 1024;
    i++;
  }
  return `${v >= 100 ? v.toFixed(0) : v >= 10 ? v.toFixed(1) : v.toFixed(2)} ${units[i]}`;
}

export function fmtSpeed(bps: number | undefined | null): string {
  const b = Number(bps || 0);
  if (b <= 0) return "0 KB/s";
  if (b >= 1048576) {
    const mb = b / 1048576;
    return `${mb >= 100 ? mb.toFixed(0) : mb >= 10 ? mb.toFixed(1) : mb.toFixed(2)} MB/s`;
  }
  if (b >= 1024) {
    return `${Math.round(b / 1024)} KB/s`;
  }
  return `${Math.round(b)} B/s`;
}

export function fmtEta(seconds: number | undefined | null): string {
  const s = Math.max(0, Math.round(Number(seconds || 0)));
  if (s <= 0 || !Number.isFinite(s)) return "";
  if (s >= 3600) {
    const h = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    return `${h}:${String(m).padStart(2, "0")}:${String(s % 60).padStart(2, "0")}`;
  }
  const m = Math.floor(s / 60);
  return `${m}:${String(s % 60).padStart(2, "0")}`;
}

export function fmtDuration(sec: number | undefined | null): string {
  const s = Math.max(0, Math.floor(Number(sec || 0)));
  const d = Math.floor(s / 86400);
  const h = Math.floor((s % 86400) / 3600);
  const m = Math.floor((s % 3600) / 60);
  if (d > 0) return `${d}天 ${h}小时 ${m}分`;
  if (h > 0) return `${h}小时 ${m}分`;
  return `${m}分 ${s % 60}秒`;
}

export function fmtTrackTime(sec: number | undefined | null): string {
  const s = Math.max(0, Math.floor(Number(sec || 0)));
  const m = Math.floor(s / 60);
  const rem = s % 60;
  return `${m}:${String(rem).padStart(2, "0")}`;
}

export function fmtTimeAgo(ts: number | undefined | null): string {
  if (!ts) return "-";
  const diff = Math.max(0, Math.floor(Date.now() / 1000 - Number(ts)));
  if (diff < 10) return "刚刚";
  if (diff < 60) return `${diff}秒前`;
  if (diff < 3600) return `${Math.floor(diff / 60)}分钟前`;
  if (diff < 86400) return `${Math.floor(diff / 3600)}小时前`;
  return `${Math.floor(diff / 86400)}天前`;
}

export function fmtDateTime(ts: number | undefined | null): string {
  if (!ts) return "-";
  const d = new Date(Number(ts) * 1000);
  return `${d.toLocaleDateString("zh-CN")} ${d.toLocaleTimeString("zh-CN", {
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
  })}`;
}

export function fmtAudioSpec(format?: string, bitDepth?: number, sampleRate?: number): string {
  const parts: string[] = [];
  if (format) parts.push(format.toUpperCase());
  if (bitDepth && bitDepth > 0) parts.push(`${bitDepth}bit`);
  if (sampleRate && sampleRate > 0) {
    const khz = sampleRate >= 1000 ? `${(sampleRate / 1000).toFixed(sampleRate % 1000 === 0 ? 0 : 1)}kHz` : `${sampleRate}Hz`;
    parts.push(khz);
  }
  return parts.join(" · ") || "-";
}

export function qualityLabel(q: number): string {
  if (q === 3) return "原盘 302 直通";
  if (q === 0) return "48k 无损 FLAC";
  if (q === 1) return "320k AAC";
  if (q === 2) return "128k AAC";
  return `档位 ${q}`;
}
