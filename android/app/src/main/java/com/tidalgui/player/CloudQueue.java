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
        final CloudMusicKind kind;
        final long id;
        volatile int state = PENDING;
        volatile String detail = "等待下载";
        volatile long bytes, total = -1;
        Job(TidalClient.Track track, boolean export) {
            this.track = track;
            this.kind = CloudMusicKind.of(track);
            this.export = export;
            this.id = track.id;
        }
        String key() { return id + (export ? ":file" : ":offline"); }
        String destination() { return export ? "导出" : "离线"; }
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
            Job previous = jobs.get(job.key());
            if (previous != null && previous.state == PENDING) continue;
            jobs.remove(job.key());
            jobs.put(job.key(), job);
            added.add(job);
            pending++;
        }
        if (!added.isEmpty()) revision++;
        return added;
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
