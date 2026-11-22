package com.tidalgui.player;

import java.util.ArrayList;
import java.util.List;

/**
 * Songs one catalogue cannot provide (no copyright, membership, no lossless) looked up in the
 * other: TIDAL for 网易云 and the other way round. A match has the same title and first artist
 * (traditional Chinese read as simplified); the same album and version win among matches.
 */
final class DownloadFallback {
    private DownloadFallback() {}

    static final class Result {
        int replaced;
        final List<String> notFound = new ArrayList<>();
        final List<String> failed = new ArrayList<>();

        String summary(String target) {
            StringBuilder text = new StringBuilder();
            text.append(replaced > 0 ? "已改用 " + target + " 下载 " + replaced + " 首" : "没有改用 " + target + " 下载");
            if (!notFound.isEmpty()) text.append("，").append(notFound.size()).append(" 首在 ").append(target).append(" 找不到");
            if (!failed.isEmpty()) text.append("，").append(failed.size()).append(" 首查询失败");
            return text.toString();
        }

        org.json.JSONObject json(String target) throws org.json.JSONException {
            return new org.json.JSONObject().put("replaced", replaced).put("notFound", notFound.size())
                    .put("failed", failed.size()).put("summary", summary(target));
        }
    }

    /**
     * Replace each failed download with the same song from the other source. Network calls:
     * not on the main thread. {@code tidal} or {@code netease} may be null when not connected.
     */
    static Result replaceAll(DownloadTasks tasks, List<String> ids, TidalClient tidal, NeteaseClient netease) {
        Result result = new Result();
        DownloadTasks.Resolve toTidal = tidal == null ? null : DownloadTasks.tidal(tidal);
        DownloadTasks.Resolve toNetease = DownloadTasks.netease(netease);
        for (String id : ids) {
            DownloadTasks.Job job = tasks.job(id);
            if (job == null || (job.state != DownloadTasks.State.FAILED && job.state != DownloadTasks.State.CANCELLED)) continue;
            String target = DownloadTasks.otherSource(job.source);
            DownloadTasks.Resolve resolve = "TIDAL".equals(target) ? toTidal : toNetease;
            if (resolve == null) {
                result.failed.add(job.title);
                continue;
            }
            try {
                TidalClient.Track found = find(job, target, tidal, netease);
                if (found == null) result.notFound.add(job.title);
                else if (tasks.replace(id, found, target, resolve)) result.replaced++;
            } catch (Exception error) {
                result.failed.add(job.title);
            }
        }
        return result;
    }

    /** The same song in {@code target} ("TIDAL" or "网易云"), or null. */
    static TidalClient.Track find(DownloadTasks.Job job, String target, TidalClient tidal, NeteaseClient netease)
            throws Exception {
        String title = DownloadTasks.fileTitle(job.title);
        String wanted = DownloadTasks.nameKey(title, job.artist);
        if (wanted == null) return null;
        wanted = LyricsFill.simplified(wanted);
        String query = (title + " " + job.artist).trim();
        List<TidalClient.Track> results;
        if ("TIDAL".equals(target)) {
            if (tidal == null) throw new java.io.IOException("未登录 TIDAL");
            results = tidal.search(query, 0);
        } else {
            if (netease == null) throw new java.io.IOException("未配置网易云");
            results = netease.search(query, 0);
        }
        String album = LyricsFill.simplified(DownloadTasks.nameKey(job.albumTitle, "album"));
        String version = normalizedVersion(job.version);
        TidalClient.Track best = null;
        int bestScore = -1;
        int count = 0;
        for (TidalClient.Track result : results) {
            if (count++ >= 10) break;
            boolean named = false;
            for (String key : DownloadTasks.nameKeys(result)) named |= wanted.equals(LyricsFill.simplified(key));
            if (!named) continue;
            int score = 0;
            if (album != null && album.equals(LyricsFill.simplified(DownloadTasks.nameKey(result.album, "album")))) score += 2;
            if (version.equals(normalizedVersion(result.payload.optString("version")))) score += 1;
            if (score > bestScore) {
                best = result;
                bestScore = score;
            }
        }
        return best;
    }

    private static String normalizedVersion(String version) {
        if (version == null || "null".equals(version)) return "";
        return version.trim().toLowerCase(java.util.Locale.ROOT);
    }
}
