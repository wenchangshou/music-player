import type { DownloadJob, DownloadListResponse } from "../types/api";
import { fmtSpeed } from "./format.ts";

// Bytes count only the current transfer. Saving a file and updating the
// catalogue can take time after the last chunk, especially on older servers.
export function transferKind(job: DownloadJob): "download" | "write" | null {
  if (job.state !== "transferring" || (job.total && job.total > 0 && (job.bytes ?? 0) >= job.total)) return null;
  if (job.stage === "uploading") return "write";
  return !job.stage || job.stage === "downloading" ? "download" : null;
}

export function stageLabel(job: DownloadJob): string {
  if (job.state === "preparing") return "准备解析中";
  if (job.state !== "transferring") return job.state;
  switch (job.stage) {
    case "resolving": return "准备解析中";
    case "uploading": return transferKind(job) ? "写入音频" : "正在保存文件";
    case "sidecars": return "处理封面和歌词";
    case "database": return "写入曲库";
    case "indexing": return "更新索引";
    case "tagging": return "写入标签中";
    case "remuxing": return "封装无损中";
    case "downloading": case "": case undefined:
      return transferKind(job) ? "下载中" : "下载收尾中";
    default: return "处理中";
  }
}

export function jobPercent(job: DownloadJob): number | null {
  if (!transferKind(job) || !job.total || job.total <= 0) return null;
  return Math.max(0, Math.floor((job.bytes ?? 0) * 100 / job.total));
}

export function rateSummary(
  jobs: DownloadJob[],
  queue?: Pick<DownloadListResponse, "downloadBps" | "writeBps" | "speedBps"> | null,
  speed = (job: DownloadJob) => job.speedBps ?? 0
): string {
  // Older servers report a mixed speedBps. Fall back to each job's phase.
  let download = 0;
  let write = 0;
  if (queue?.downloadBps == null || queue.writeBps == null) {
    for (const job of jobs) {
      const kind = transferKind(job);
      if (kind === "write") write += speed(job);
      if (kind === "download") download += speed(job);
    }
  }
  download = queue?.downloadBps ?? download;
  write = queue?.writeBps ?? write;
  return [download > 0 ? `下载 ${fmtSpeed(download)}` : "", write > 0 ? `写入 ${fmtSpeed(write)}` : ""]
    .filter(Boolean).join(" · ");
}
