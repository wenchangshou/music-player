package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * What an album, playlist or artist download is about to do, from the catalogue alone: songs
 * already saved (skipped), songs that will likely fail (no copyright, not streamable), songs that
 * likely need a 网易云 membership, and songs with no lossless version when lossless was asked for.
 */
final class DownloadPreview {
    static final int MAX_NAMES = 8;

    int total;
    final List<String> saved = new ArrayList<>();
    final List<String> unavailable = new ArrayList<>();
    final List<String> member = new ArrayList<>();
    final List<String> lossy = new ArrayList<>();
    final List<String> failedAlbums = new ArrayList<>();
    /** Ids of the songs flagged unavailable, so "只下载可用的" can leave them out. */
    final java.util.Set<Long> unavailableIds = new java.util.HashSet<>();

    enum Issue { UNAVAILABLE, MEMBER, LOSSY }

    /** The likely problem downloading this song at {@code quality}; null when none is expected. */
    static Issue issue(TidalClient.Track track, int quality) {
        JSONObject data = track.payload;
        boolean lossless = quality == 0 || quality == 3 || quality == DownloadTasks.HIGHEST;
        if (track.isNetease()) {
            if (data.optBoolean("noCopyright")) return Issue.UNAVAILABLE;
            int fee = data.optInt("fee");
            if (fee == 1 || fee == 4) return Issue.MEMBER;
            String level = data.optString("maxLevel");
            if (lossless && !level.isEmpty() && !NeteaseClient.losslessLevel(level)) return Issue.LOSSY;
            return null;
        }
        if (data.has("streamReady") && !data.optBoolean("streamReady")) return Issue.UNAVAILABLE;
        if (data.has("allowStreaming") && !data.optBoolean("allowStreaming")) return Issue.UNAVAILABLE;
        String audio = data.optString("audioQuality");
        if (lossless && ("HIGH".equals(audio) || "LOW".equals(audio))) return Issue.LOSSY;
        return null;
    }

    static DownloadPreview of(List<TidalClient.Track> tracks, DownloadTasks.Downloaded downloaded, int quality) {
        DownloadPreview preview = new DownloadPreview();
        preview.add(tracks, downloaded, quality);
        return preview;
    }

    static DownloadPreview ofPlans(List<Plan> plans, DownloadTasks.Downloaded downloaded, int quality) {
        DownloadPreview preview = new DownloadPreview();
        for (Plan plan : plans) {
            if (plan.tracks.isEmpty() && plan.album != null) preview.failedAlbums.add(plan.album.title);
            preview.add(plan.tracks, downloaded, plan.quality(quality));
        }
        return preview;
    }

    private void add(List<TidalClient.Track> tracks, DownloadTasks.Downloaded downloaded, int quality) {
        total += tracks.size();
        for (TidalClient.Track track : tracks) {
            String name = track.title;
            if (downloaded != null && downloaded.label(track) != null) {
                saved.add(name);
                continue;
            }
            Issue issue = issue(track, quality);
            if (issue == null) continue;
            switch (issue) {
                case UNAVAILABLE:
                    unavailable.add(name);
                    unavailableIds.add(track.id);
                    break;
                case MEMBER: member.add(name); break;
                default: lossy.add(name);
            }
        }
    }

    /** Songs that would be added to the queue (not yet saved). */
    int toQueue() {
        return total - saved.size();
    }

    boolean worthShowing() {
        return !failedAlbums.isEmpty() || !saved.isEmpty() || !unavailable.isEmpty() || !member.isEmpty() || !lossy.isEmpty();
    }

    /** The tracks without the ones flagged unavailable. */
    List<TidalClient.Track> available(List<TidalClient.Track> tracks) {
        List<TidalClient.Track> result = new ArrayList<>();
        for (TidalClient.Track track : tracks) if (!unavailableIds.contains(track.id)) result.add(track);
        return result;
    }

    String summary() {
        StringBuilder text = new StringBuilder();
        text.append("共 ").append(total).append(" 首，将加入下载 ").append(toQueue()).append(" 首");
        if (!failedAlbums.isEmpty()) {
            text.append("\n\n无法读取 ").append(failedAlbums.size()).append(" 张专辑，这次将跳过\n")
                    .append(String.join("、", failedAlbums.subList(0, Math.min(MAX_NAMES, failedAlbums.size()))));
        }
        line(text, "已下载（会跳过并检查文件）", saved);
        line(text, "可能无版权或已下架，大概率下载失败", unavailable);
        line(text, "可能需要网易云会员或购买专辑", member);
        line(text, "没有无损版本，所选音质下会失败（可在失败后降低音质重试）", lossy);
        return text.toString();
    }

    private static void line(StringBuilder text, String label, List<String> names) {
        if (names.isEmpty()) return;
        text.append("\n\n").append(label).append("：").append(names.size()).append(" 首\n");
        int shown = Math.min(MAX_NAMES, names.size());
        for (int i = 0; i < shown; i++) text.append(i == 0 ? "" : "、").append(names.get(i));
        if (names.size() > shown) text.append(" 等");
    }

    /** Songs to download from one source, with their album when they are a whole album. */
    static final class Plan {
        final String source;
        final List<TidalClient.Track> tracks;
        final TidalClient.Collection album;
        /** Its own source's download access (Qobuz); null for TIDAL and 网易云, which {@link #queue} is given. */
        final DownloadTasks.Resolve resolve;
        int selectedQuality = -1;

        int quality(int fallback) { return selectedQuality < 0 ? fallback : selectedQuality; }

        Plan(String source, List<TidalClient.Track> tracks, TidalClient.Collection album) {
            this(source, tracks, album, null);
        }

        Plan(String source, List<TidalClient.Track> tracks, TidalClient.Collection album, DownloadTasks.Resolve resolve) {
            this.source = source;
            this.tracks = tracks;
            this.album = album;
            this.resolve = resolve;
        }
    }

    static List<TidalClient.Track> all(List<Plan> plans) {
        List<TidalClient.Track> result = new ArrayList<>();
        for (Plan plan : plans) result.addAll(plan.tracks);
        return result;
    }

    /** Queue the plans; {@code skip}, when given, leaves out its unavailable songs. Returns {queued, skipped, not connected}. */
    static int[] queue(DownloadTasks tasks, List<Plan> plans, DownloadPreview skip, int quality, android.net.Uri directory,
                       DownloadTasks.Resolve tidal, DownloadTasks.Resolve netease) {
        int queued = 0, skipped = 0, missing = 0;
        for (Plan plan : plans) {
            DownloadTasks.Resolve resolve = plan.resolve != null ? plan.resolve : "网易云".equals(plan.source) ? netease
                    : "Qobuz".equals(plan.source) ? null : tidal;
            List<TidalClient.Track> tracks = skip == null ? plan.tracks : skip.available(plan.tracks);
            if (tracks.isEmpty()) continue;
            if (resolve == null) {
                missing += tracks.size();
                continue;
            }
            int already = tasks.add(tracks, plan.source, plan.quality(quality), directory, resolve, plan.album);
            skipped += already;
            queued += tracks.size() - already;
        }
        return new int[] {queued, skipped, missing};
    }

    JSONObject json() throws Exception {
        return new JSONObject().put("total", total).put("queue", toQueue())
                .put("saved", names(saved)).put("unavailable", names(unavailable))
                .put("member", names(member)).put("lossy", names(lossy)).put("summary", summary());
    }

    private static JSONArray names(List<String> list) {
        JSONArray result = new JSONArray();
        for (String name : list) result.put(name);
        return result;
    }
}
