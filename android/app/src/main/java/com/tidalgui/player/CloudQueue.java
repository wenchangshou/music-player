package com.tidalgui.player;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** One serial worker. Each destination has its own job for a song. */
final class CloudQueue {
    static final int PENDING = 0, FAILED = 1, DONE = 2;
    static final class Job {
        final TidalClient.Track track;
        final boolean export;
        final String playedBy;
        final CloudMusicKind kind;
        final long id;
        volatile int state = PENDING;
        volatile String detail = "等待下载";
        volatile long bytes, total = -1;
        Job(TidalClient.Track track, boolean export) {
            this(track, export, null);
        }
        private Job(TidalClient.Track track, boolean export, String playedBy) {
            this.track = track;
            this.playedBy = playedBy;
            this.kind = CloudMusicKind.of(track);
            this.export = export;
            this.id = track.id;
        }
        String key() { return id + (export ? ":file" : ":offline"); }
        String destination() { return playedBy != null ? "边听边下载" : export ? "导出" : "离线"; }
        boolean fits(OfflineIndex index, long limit, long bytes) {
            return playedBy != null || index.fits(limit, bytes);
        }
        int percent() {
            long length = total;
            return length <= 0 ? -1 : (int) Math.min(100, bytes * 100.0 / length);
        }
    }

    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private int pending;
    volatile Job active;
    volatile boolean paused;
    volatile long revision;

    synchronized List<Job> add(List<TidalClient.Track> tracks, boolean export) {
        List<Job> added = new ArrayList<>();
        for (TidalClient.Track t : tracks) {
            if (t == null) continue;
            Job job = new Job(t, export);
            if (offer(job)) added.add(job);
        }
        if (!added.isEmpty()) revision++;
        return added;
    }

    synchronized Job addPlaying(TidalClient.Track track, String user) {
        if (user == null || user.isEmpty()) return null;
        Job job = new Job(track, false, user);
        if (!offer(job)) return null;
        revision++;
        return job;
    }

    private boolean offer(Job job) {
        Job previous = jobs.get(job.key());
        if (previous != null && previous.state == PENDING) return false;
        jobs.remove(job.key());
        jobs.put(job.key(), job);
        pending++;
        return true;
    }

    synchronized void cancelPlaying(Job job) {
        if (job.playedBy == null || job.state != PENDING || !jobs.remove(job.key(), job)) return;
        if (active == job) active = null;
        if (--pending == 0) paused = false;
        revision++;
    }

    synchronized void finish(Job job, String error) {
        job.detail = error == null ? "完成" : error;
        job.state = error == null ? DONE : FAILED;
        active = null;
        if (--pending == 0) paused = false;
        revision++;
    }

    synchronized boolean busy() { return pending > 0; }
    synchronized int count() { return pending; }
    synchronized Job offline(long id) { return jobs.get(id + ":offline"); }
    synchronized boolean savingForPlayback(long id, String user) {
        Job job = offline(id);
        return job != null && job.state == PENDING && job.playedBy != null && job.playedBy.equals(user);
    }
    synchronized List<Job> snapshot() { return new ArrayList<>(jobs.values()); }
    synchronized void toggle() { if (pending > 0) paused = !paused; }
    synchronized void clearCompleted(List<Job> shown) {
        for (Job j : shown) if (j.state == DONE) jobs.remove(j.key(), j);
        revision++;
    }

    static String reason(Throwable error) {
        if (error instanceof java.net.SocketTimeoutException) return "连接超时，请检查网络";
        if (error instanceof java.net.UnknownHostException) return "无法解析服务器地址";
        if (error instanceof java.net.ConnectException) return "无法连接服务器";
        if (error instanceof SecurityException) return "无写入权限，请重新选择目录";
        String message = error.getMessage();
        if (message == null || message.isEmpty()) return "下载失败 · " + error.getClass().getSimpleName();
        if (message.contains("ENOSPC")) return "设备空间不足";
        if (message.contains("EACCES")) return "目录不可写，请重新选择";
        if (message.contains("HTTP 401")) return "登录已失效，请重新登录";
        if (message.contains("HTTP 403")) return "服务器拒绝下载，请检查授权";
        if (message.contains("HTTP 404")) return "服务器上找不到原文件";
        if (message.contains("HTTP 429")) return "请求过多，请稍后重试";
        return message.replaceAll("https?://\\S+", "服务器").replace('\n', ' ');
    }
}
