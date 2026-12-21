package com.tidalgui.player;

import org.json.JSONObject;
import java.util.List;

/** Only transfers have a meaningful byte fraction. The queue owns the terminal state. */
final class DownloadProgress {
    private DownloadProgress() {}

    static boolean downloading(DownloadTasks.Job job) {
        return job.state == DownloadTasks.State.TRANSFERRING
                && (job.stage.isEmpty() || "downloading".equals(job.stage))
                && (job.total <= 0 || job.bytes < job.total);
    }

    static boolean writing(DownloadTasks.Job job) {
        return job.state == DownloadTasks.State.TRANSFERRING && "uploading".equals(job.stage)
                && (job.total <= 0 || job.bytes < job.total);
    }

    static int downloadPercent(DownloadTasks.Job job) {
        if (job.total <= 0 || (!downloading(job) && !writing(job))) return -1;
        return (int) Math.min(99, Math.max(0, job.bytes * 100.0 / job.total));
    }

    static String status(DownloadTasks.Job job, boolean paused) {
        switch (job.state) {
            case QUEUED: return paused ? "已暂停" : "排队中";
            case PREPARING: return "获取下载地址…";
            case WAITING: return "等待系统下载";
            case TRANSFERRING: {
                if ("resolving".equals(job.stage)) return "获取下载地址…";
                if ("tagging".equals(job.stage)) return "写入标签中";
                if ("remuxing".equals(job.stage)) return "封装无损中";
                if ("sidecars".equals(job.stage)) return "处理封面和歌词";
                if ("database".equals(job.stage)) return "写入曲库";
                if ("indexing".equals(job.stage)) return "更新索引";
                if ("uploading".equals(job.stage) && !writing(job)) return "正在保存文件";
                if (!downloading(job) && !writing(job)) {
                    return job.stage.isEmpty() || "downloading".equals(job.stage) ? "下载收尾中" : "处理中";
                }
                String lbl = writing(job) ? "写入音频" : "下载中";
                int percent = downloadPercent(job);
                return percent >= 0 ? lbl + " · " + percent + "%" : lbl;
            }
            case COMPLETE: return "已完成";
            case CANCELLED: return DownloadTasks.paused(job) ? job.error : "已取消";
            default: return "下载失败";
        }
    }

    static final class Rates {
        final long download, write;
        Rates(long download, long write) {
            this.download = Math.max(0, download);
            this.write = Math.max(0, write);
        }
    }

    static Rates rates(JSONObject queue, List<DownloadTasks.Job> jobs, long estimatedDownload) {
        long download = 0, write = 0;
        boolean network = false;
        for (DownloadTasks.Job job : jobs) {
            if (downloading(job)) {
                network = true;
                download += Math.max(0, job.speedBps);
            } else if (writing(job)) {
                write += Math.max(0, job.speedBps);
            }
        }
        if (network && download == 0) download = estimatedDownload;
        // Older servers' speedBps mixes both directions. Only use split totals or individual jobs.
        return queue == null ? new Rates(download, write)
                : new Rates(queue.optLong("downloadBps", download), queue.optLong("writeBps", write));
    }
}
