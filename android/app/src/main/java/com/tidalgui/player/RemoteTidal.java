package com.tidalgui.player;

import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Commands that let another device of the player account use this device's TIDAL login: browse
 * TIDAL through it ("tidal"), read its 网易云 account ("netease": daily picks, own playlists), download
 * on it ("download") and manage its downloads ("downloads"). The controlling device then needs no
 * login of its own.
 */
@androidx.media3.common.util.UnstableApi
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
final class RemoteTidal {
    /** Replies travel through the relay, which accepts device requests of up to 1 MB. */
    private static final int MAX_REPLY = 900 * 1024;

    private RemoteTidal() {}

    static boolean handles(String operation) {
        return "tidal".equals(operation) || "netease".equals(operation) || "download".equals(operation)
                || "downloads".equals(operation);
    }

    static JSONObject execute(PlaybackService playback, RemoteLibrary.Dispatcher main, JSONObject command) throws Exception {
        String operation = command.getString("op");
        // Pure local mode (LAN remote kept on): downloads list only; nothing that goes online.
        if (PureLocal.on() && !("downloads".equals(operation) && "list".equals(command.optString("action", "list")))) {
            throw new IOException("该设备处于纯本地模式，不使用网络");
        }
        if ("downloads".equals(operation)) {
            String action = command.optString("action", "list");
            // "download" (older web pages: "type" and "id"; AI cards: "add" with "kind") and "preview".
            if ("download".equals(action) || "add".equals(action) || "preview".equals(action)) {
                String type = command.optString("type", command.optString("kind")).toLowerCase(java.util.Locale.ROOT);
                if ("album".equals(type) && command.has("id")) {
                    command.put("album", String.valueOf(command.get("id")));
                } else if ("track".equals(type) && command.has("id")) {
                    command.put("ids", new JSONArray().put(command.getLong("id")));
                }
                return download(playback, main, command, "preview".equals(action));
            }
            return downloads(playback, main, command);
        }
        if ("download".equals(operation)) return download(playback, main, command, false);
        if ("netease".equals(operation)) {
            if (!main.run(() -> playback.lendTidal)) throw new IOException("对方未允许其他设备借用它的登录（在对方的设置 › 播放器账号中开启）");
            NeteaseClient netease = main.run(playback::netease);
            return reply(netease.lend(command.getString("path")), "gzip".equals(command.optString("accept")));
        }
        TidalClient api = main.run(() -> playback.client);
        if (api == null) throw new IOException("此设备尚未登录 TIDAL");
        // Downloads stay on this device; only browsing with its login needs the owner's consent.
        if (!main.run(() -> playback.lendTidal)) throw new IOException("对方未允许其他设备借用它的 TIDAL 登录（在对方的设置 › 播放器账号中开启）");
        String body = api.forward(command.optString("method", "GET"), command.getString("path"),
                command.has("form") ? command.getString("form") : null);
        return reply(body, "gzip".equals(command.optString("accept")));
    }

    /**
     * A forwarded TIDAL reply: large ones go gzip-compressed and base64-encoded ("gz") to devices
     * that accept it, since the relay takes device requests of up to 1 MB.
     */
    static JSONObject reply(String body, boolean gzip) throws Exception {
        if (gzip && body.length() > 64 * 1024) {
            java.io.ByteArrayOutputStream packed = new java.io.ByteArrayOutputStream();
            try (java.util.zip.GZIPOutputStream output = new java.util.zip.GZIPOutputStream(packed)) {
                output.write(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            String text = android.util.Base64.encodeToString(packed.toByteArray(), android.util.Base64.NO_WRAP);
            if (text.length() <= MAX_REPLY) return new JSONObject().put("gz", text);
        }
        if (body.length() > MAX_REPLY) throw new IOException("TIDAL 返回的内容过多，无法通过远程连接传送");
        return new JSONObject().put("body", body);
    }

    /** The body of a reply from {@link #reply}. */
    static String body(JSONObject reply) throws IOException {
        String packed = reply.optString("gz");
        if (packed.isEmpty()) return reply.optString("body");
        byte[] bytes;
        try {
            bytes = android.util.Base64.decode(packed, android.util.Base64.DEFAULT);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("远程回复无法解码");
        }
        try (java.util.zip.GZIPInputStream input = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(bytes))) {
            java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[16384];
            for (int read; (read = input.read(buffer)) > 0; ) body.write(buffer, 0, read);
            return body.toString("UTF-8");
        }
    }

    /** Download quality: a TIDAL API name, or "BEST" for Max falling back to High. */
    static int quality(String name) throws IOException {
        switch (name) {
            case "BEST": return DownloadTasks.HIGHEST;
            case "27": case "7": case "HI_RES_LOSSLESS": return 3;
            case "6": case "LOSSLESS": return 0;
            case "5": return 1;
            case "HIGH": return 1;
            case "LOW": return 2;
            default: throw new IOException("无效的下载音质");
        }
    }

    static String qualityName(int quality) {
        switch (quality) {
            case 3: return "HI_RES_LOSSLESS";
            case 0: return "LOSSLESS";
            case 1: return "HIGH";
            case 2: return "LOW";
            default: return "BEST";
        }
    }

    /**
     * Download on this device: TIDAL songs ("ids"), 网易云 songs with their details ("netease"),
     * an album ("album"), a 网易云 playlist ("playlist") or several albums ("albums"); "source":
     * "netease" for 网易云 albums and playlists. With {@code preview}, only say what it would do.
     * "skipUnavailable" leaves out songs the catalogue marks unavailable.
     */
    private static JSONObject download(PlaybackService playback, RemoteLibrary.Dispatcher main, JSONObject command,
                                       boolean preview) throws Exception {
        int quality = quality(command.optString("quality", "BEST"));
        boolean netease = "netease".equals(command.optString("source"));
        boolean qobuz = "qobuz".equals(command.optString("source"));
        QobuzClient[] qobuzApi = {null};
        DownloadTasks.Resolve[] qobuzAccess = {null};
        Qobuz qobuzLogin = () -> {
            if (qobuzAccess[0] == null) {
                qobuzApi[0] = main.run(playback::qobuz);
                qobuzAccess[0] = DownloadTasks.qobuz(qobuzApi[0]);
            }
            if (qobuzAccess[0] == null) throw new IOException("此设备尚未登录 Qobuz");
            return qobuzApi[0];
        };
        TidalClient[] tidal = {null};
        NeteaseClient[] neteaseApi = {null};
        Tidal login = () -> {
            if (tidal[0] == null) tidal[0] = main.run(playback::tidal);
            if (tidal[0] == null) throw new IOException("此设备尚未登录 TIDAL");
            return tidal[0];
        };
        Netease neteaseLogin = () -> {
            if (neteaseApi[0] == null) neteaseApi[0] = main.run(playback::netease);
            if (neteaseApi[0] == null) throw new IOException("此设备尚未配置网易云接口");
            return neteaseApi[0];
        };
        List<DownloadPreview.Plan> plans = new ArrayList<>();
        String album = command.optString("album");
        String playlist = command.optString("playlist");
        JSONArray albums = command.optJSONArray("albums");
        if (!album.isEmpty() && qobuz) {
            plans.add(DownloadScreens.qobuzPlan(qobuzLogin.get(), qobuzAlbum(album), qobuzAccess[0]));
        } else if (!album.isEmpty()) {
            if (netease) {
                plans.add(neteaseAlbum(neteaseLogin.get(), album, command.optString("title")));
            } else {
                if (!album.matches("[0-9]{1,20}")) throw new IOException("无效的专辑");
                TidalClient api = login.get();
                TidalClient.Collection metadata = api.downloadAlbum(album);
                plans.add(new DownloadPreview.Plan("TIDAL", api.albumTracks(metadata), metadata));
            }
        } else if (!playlist.isEmpty()) {
            long id = catalogueNumber(playlist, "歌单");
            if (!netease || !NeteaseClient.owns(id)) throw new IOException("只能下载网易云歌单");
            TidalClient.Collection item = new TidalClient.Collection(new JSONObject().put("uuid", playlist)
                    .put("title", command.optString("title", "网易云歌单")), TidalClient.Collection.Kind.PLAYLIST);
            plans.add(new DownloadPreview.Plan("网易云", neteaseLogin.get().playlistTracks(item, DownloadScreens.PLAYLIST_LIMIT), null));
        } else if (albums != null) {
            if (albums.length() < 1) {
                throw new IOException("请至少选择 1 张专辑");
            }
            List<TidalClient.Collection> items = new ArrayList<>();
            java.util.Set<String> seenIds = new java.util.HashSet<>();
            java.util.Map<String, Integer> qualities = new java.util.HashMap<>();
            for (int i = 0; i < albums.length(); i++) {
                Object entry = albums.get(i);
                String id = entry instanceof JSONObject ? ((JSONObject) entry).optString("id") : String.valueOf(entry);
                if (id == null || id.trim().isEmpty() || !seenIds.add(id.trim())) continue;
                id = id.trim();
                String token = entry instanceof JSONObject ? ((JSONObject) entry).optString("quality") : "";
                if (!token.isEmpty()) {
                    String key = qobuz ? QobuzClient.PREFIX + QobuzClient.nativeCollection(id) : id;
                    qualities.put(key, quality(token));
                }
                if (qobuz) {
                    items.add(qobuzAlbum(id));
                    continue;
                }
                if (netease) catalogueNumber(id, "专辑");
                else if (!id.matches("[0-9]{1,20}")) throw new IOException("无效的专辑");
                items.add(new TidalClient.Collection(new JSONObject().put("id", id).put("title", "专辑"),
                        TidalClient.Collection.Kind.ALBUM));
            }
            if (items.isEmpty()) throw new IOException("没有找到可下载的专辑");
            plans.addAll(DownloadScreens.albumPlans(items, netease || qobuz ? null : login.get(),
                    netease ? neteaseLogin.get() : null, qobuz ? qobuzLogin.get() : null, qualities));
        } else {
            JSONArray ids = command.optJSONArray("ids");
            JSONArray songs = command.optJSONArray("netease");
            if ((ids == null || ids.length() == 0) && (songs == null || songs.length() == 0)) {
                throw new IOException("请选择要下载的歌曲");
            }
            if (ids != null && ids.length() > 0 && qobuz) {
                if (ids.length() > 100) throw new IOException("每次可下载 1–100 首歌曲");
                QobuzClient api = qobuzLogin.get();
                List<TidalClient.Track> tracks = new ArrayList<>();
                for (int i = 0; i < ids.length(); i++) {
                    long id = ids.getLong(i);
                    if (!QobuzClient.owns(id)) throw new IOException("不是 Qobuz 曲目");
                    tracks.add(api.track(id));
                }
                plans.add(new DownloadPreview.Plan("Qobuz", tracks, null, qobuzAccess[0]));
            } else if (ids != null && ids.length() > 0) {
                TidalClient api = login.get();
                plans.add(new DownloadPreview.Plan("TIDAL", DownloadTasks.withAlbums(api, lookup(api, ids)), null));
            }
            if (songs != null && songs.length() > 0) {
                if (songs.length() > 100) throw new IOException("每次可下载 1–100 首歌曲");
                List<TidalClient.Track> tracks = new ArrayList<>();
                for (int i = 0; i < songs.length(); i++) tracks.add(neteaseSong(songs.getJSONObject(i)));
                neteaseLogin.get();
                plans.add(new DownloadPreview.Plan("网易云", tracks, null));
            }
        }
        List<TidalClient.Track> all = DownloadPreview.all(plans);
        if (all.isEmpty()) throw new IOException("暂无可下载的曲目");
        DownloadTasks tasks = DownloadTasks.get(playback);
        DownloadPreview summary = DownloadPreview.ofPlans(plans, tasks.downloaded(main.run(() -> playback.localRevision)), quality);
        if (preview) return new JSONObject().put("preview", summary.json());
        int[] result = DownloadPreview.queue(tasks, plans, command.optBoolean("skipUnavailable") ? summary : null, quality,
                MusicDownload.directory(playback), tidal[0] == null ? null : DownloadTasks.tidal(tidal[0]),
                DownloadTasks.netease(neteaseApi[0]));
        return list(tasks).put("queued", result[0]).put("skipped", result[1]).put("missing", result[2])
                .put("failedAlbums", summary.failedAlbums.size());
    }

    private interface Tidal { TidalClient get() throws Exception; }

    private interface Netease { NeteaseClient get() throws Exception; }

    private interface Qobuz { QobuzClient get() throws Exception; }

    /** A Qobuz album by id ("qobuz:…" or the bare id); its songs and details are read when queued. */
    private static TidalClient.Collection qobuzAlbum(String id) throws Exception {
        String bare = QobuzClient.nativeCollection(id);
        if (!bare.matches("[A-Za-z0-9-]{1,60}")) throw new IOException("无效的专辑");
        return new TidalClient.Collection(new JSONObject().put("id", QobuzClient.PREFIX + bare).put("title", ""),
                TidalClient.Collection.Kind.ALBUM);
    }

    private static long catalogueNumber(String value, String what) throws IOException {
        long id;
        try { id = Long.parseLong(value); }
        catch (NumberFormatException invalid) { throw new IOException("无效的" + what); }
        if (!NeteaseClient.owns(id)) throw new IOException("无效的网易云" + what);
        return id;
    }

    private static DownloadPreview.Plan neteaseAlbum(NeteaseClient api, String album, String title) throws Exception {
        catalogueNumber(album, "专辑");
        TidalClient.Collection item = new TidalClient.Collection(new JSONObject().put("id", album)
                .put("title", title.isEmpty() ? "网易云专辑" : title), TidalClient.Collection.Kind.ALBUM);
        NeteaseClient.Release release = api.release(item);
        return new DownloadPreview.Plan("网易云", release.tracks, release.album);
    }

    /**
     * A 网易云 song from the details another device sent: 网易云 has no lookup by id here. Takes the
     * app's own shape ("artists", "album" object) or the web page's ("artist" and "album" as text).
     * Only 网易云 cover addresses are kept, since this device downloads the cover.
     */
    static TidalClient.Track neteaseSong(JSONObject sent) throws Exception {
        long id = sent.optLong("id");
        if (!NeteaseClient.owns(id)) throw new IOException("无效的网易云歌曲");
        String title = sent.optString("title").trim();
        if (title.isEmpty() || title.length() > 300) throw new IOException("缺少网易云曲目信息");
        String artist;
        Object by = sent.opt("artist");
        JSONArray artists = sent.optJSONArray("artists");
        if (by instanceof JSONObject) artist = ((JSONObject) by).optString("name");
        else if (artists != null && artists.optJSONObject(0) != null) artist = artists.optJSONObject(0).optString("name");
        else artist = sent.optString("artist");
        JSONArray names = new JSONArray();
        if (artists != null) {
            for (int i = 0; i < artists.length() && i < 10; i++) {
                JSONObject item = artists.optJSONObject(i);
                if (item != null) names.put(new JSONObject().put("name", clip(item.optString("name"))).put("id", item.optLong("id")));
            }
        }
        if (names.length() == 0) names.put(new JSONObject().put("name", clip(artist)));
        Object release = sent.opt("album");
        JSONObject sentAlbum = release instanceof JSONObject ? (JSONObject) release : null;
        String albumTitle = sentAlbum == null ? sent.optString("album") : sentAlbum.optString("title");
        String cover = sentAlbum == null ? sent.optString("cover") : sentAlbum.optString("cover");
        android.net.Uri media = NeteaseClient.httpsMedia(cover);
        String host = media == null || media.getHost() == null ? "" : media.getHost().toLowerCase(java.util.Locale.ROOT);
        if (!host.endsWith(".music.126.net")) cover = "";
        JSONObject album = new JSONObject().put("title", clip(albumTitle)).put("cover", cover);
        long albumId = sentAlbum == null ? 0 : sentAlbum.optLong("id");
        if (NeteaseClient.owns(albumId)) album.put("id", albumId);
        JSONObject data = new JSONObject().put("id", id).put("title", title).put("artists", names).put("album", album)
                .put("duration", Math.max(0, Math.min(36000, sent.optLong("duration"))));
        int number = sent.optInt("trackNumber");
        if (number > 0 && number < 1000) data.put("trackNumber", number);
        int disc = sent.optInt("volumeNumber", sent.optInt("discNumber"));
        if (disc > 0 && disc < 100) data.put("volumeNumber", disc);
        for (String flag : new String[] {"fee", "maxLevel", "noCopyright"}) {
            if (sent.has(flag)) data.put(flag, sent.get(flag));
        }
        return new TidalClient.Track(data);
    }

    private static String clip(String value) {
        String text = value == null ? "" : value.trim();
        return text.length() > 300 ? text.substring(0, 300) : text;
    }

    private static List<TidalClient.Track> lookup(TidalClient api, JSONArray ids) throws Exception {
        if (ids.length() < 1 || ids.length() > 100) throw new IOException("每次可下载 1–100 首歌曲");
        java.util.concurrent.ExecutorService lookups = java.util.concurrent.Executors.newFixedThreadPool(6);
        List<TidalClient.Track> tracks = new ArrayList<>();
        try {
            List<java.util.concurrent.Future<TidalClient.Track>> pending = new ArrayList<>();
            for (int i = 0; i < ids.length(); i++) {
                long id = ids.getLong(i);
                pending.add(lookups.submit(() -> api.track(id)));
            }
            for (java.util.concurrent.Future<TidalClient.Track> track : pending) {
                try {
                    tracks.add(track.get(15, TimeUnit.SECONDS));
                } catch (java.util.concurrent.ExecutionException error) {
                    if (error.getCause() instanceof IOException) throw (IOException) error.getCause();
                    throw new IOException("读取曲目失败");
                }
            }
        } finally {
            lookups.shutdownNow();
        }
        return tracks;
    }

    private static JSONObject downloads(PlaybackService playback, RemoteLibrary.Dispatcher main, JSONObject command)
            throws Exception {
        DownloadTasks tasks = DownloadTasks.get(playback);
        String action = command.optString("action", "list");
        int limit = Math.max(1, Math.min(MAX_LIST, command.optInt("limit", 300)));
        String group = command.optString("group");
        // One task ("id") or, from multi-select, several ("ids").
        List<String> ids = new ArrayList<>();
        JSONArray many = command.optJSONArray("ids");
        if (many != null) {
            if (many.length() > 500) throw new IOException("每次最多处理 500 项");
            for (int i = 0; i < many.length(); i++) ids.add(many.getString(i));
        } else if (!command.optString("id").isEmpty()) ids.add(command.optString("id"));
        int skipped = 0;
        switch (action) {
            case "list":
                break;
            case "marks": {
                long libraryRevision = main.run(() -> playback.localRevision);
                return new JSONObject().put("marks", tasks.downloaded(libraryRevision).toJson());
            }
            case "info":
                if (ids.size() != 1) throw new IOException("请选择一项下载");
                return new JSONObject().put("info", tasks.info(ids.get(0)));
            case "prioritize":
                if (ids.size() != 1 && command.optString("batch").isEmpty()) throw new IOException("请选择歌曲或专辑");
                int prioritized = tasks.prioritize(ids.isEmpty() ? "" : ids.get(0), command.optString("batch"));
                return list(tasks, limit, group).put("prioritized", prioritized);
            case "pause":
                for (String id : ids) tasks.pause(id);
                break;
            case "cancel":
                for (String id : ids) tasks.cancel(id);
                break;
            case "remove":
                for (String id : ids) if (!tasks.remove(id, false)) skipped++;
                break;
            case "clear":
                for (DownloadTasks.Job job : tasks.snapshot()) if (!job.active()) tasks.remove(job.id, false);
                break;
            case "parallel":
                tasks.setParallel(command.getInt("count"));
                break;
            case "retry": {
                java.util.Map<String, DownloadTasks.Job> known = new java.util.HashMap<>();
                for (DownloadTasks.Job job : tasks.snapshot()) known.put(job.id, job);
                DownloadTasks.Resolve tidal = null, netease = null;
                for (String id : ids) {
                    DownloadTasks.Job found = known.get(id);
                    if (found == null) {
                        skipped++;
                        continue;
                    }
                    DownloadTasks.Resolve resolve;
                    if ("网易云".equals(found.source)) {
                        if (netease == null) netease = DownloadTasks.netease(main.run(playback::netease));
                        resolve = netease;
                    } else if ("Qobuz".equals(found.source)) {
                        resolve = DownloadTasks.qobuz(main.run(playback::qobuz));
                    } else {
                        if (tidal == null) {
                            TidalClient api = main.run(playback::tidal);
                            tidal = api == null ? null : DownloadTasks.tidal(api);
                        }
                        resolve = tidal;
                    }
                    if (resolve == null) {
                        if (ids.size() == 1) throw new IOException("此设备尚未登录 " + found.source);
                        skipped++;
                        continue;
                    }
                    tasks.retry(id, found.directory, resolve);
                }
                if (ids.size() == 1 && skipped == 1) throw new IOException("下载记录已不存在");
                break;
            }
            case "lower": {
                // Failed songs again one quality lower (Max → High → Low → Low 96k).
                Sources sources = new Sources(playback, main);
                for (String id : ids) {
                    DownloadTasks.Job job = tasks.job(id);
                    int lower = job == null ? -1 : DownloadTasks.lowerQuality(job.quality);
                    DownloadTasks.Resolve resolve = job == null ? null : sources.of(job.source);
                    if (lower < 0 || resolve == null || !tasks.retryAt(id, lower, resolve)) skipped++;
                }
                break;
            }
            case "fallback": {
                // Failed songs from the other source: TIDAL for 网易云, 网易云 for TIDAL.
                if (ids.isEmpty() || ids.size() > 100) throw new IOException("每次可处理 1–100 首");
                Sources sources = new Sources(playback, main);
                DownloadFallback.Result result = DownloadFallback.replaceAll(tasks, ids, sources.tidal(), sources.netease());
                return list(tasks, limit, group).put("fallback", result.json(
                        ids.size() == 1 && tasks.job(ids.get(0)) != null ? DownloadTasks.otherSource(tasks.job(ids.get(0)).source) : "另一音源"));
            }
            case "pause-all":
                tasks.pauseAll();
                break;
            case "resume-all":
                tasks.resumeAll(new Sources(playback, main));
                break;
            case "album-check": {
                if (command.optBoolean("all")) return new JSONObject().put("albums",tasks.albumInventory());
                String batch = command.optString("batch");
                if (batch.isEmpty()) throw new IOException("请选择专辑");
                return new JSONObject().put("check", tasks.checkAlbum(batch).json());
            }
            case "album-repair": {
                String batch = command.optString("batch");
                if (batch.isEmpty()) throw new IOException("请选择专辑");
                int repaired = tasks.repairAlbum(batch, new Sources(playback, main));
                return list(tasks, limit, group).put("repaired", repaired);
            }
            default:
                throw new IOException("无效的下载操作");
        }
        return list(tasks, limit, group).put("skipped", skipped);
    }

    /** This device's TIDAL and 网易云 download sources, connected on first use. */
    private static final class Sources implements DownloadTasks.Sources {
        private final PlaybackService playback;
        private final RemoteLibrary.Dispatcher main;
        private TidalClient tidal;
        private NeteaseClient netease;
        private boolean tidalRead, neteaseRead;

        Sources(PlaybackService playback, RemoteLibrary.Dispatcher main) {
            this.playback = playback;
            this.main = main;
        }

        TidalClient tidal() {
            if (!tidalRead) {
                tidalRead = true;
                try { tidal = main.run(playback::tidal); } catch (Exception ignored) {}
            }
            return tidal;
        }

        NeteaseClient netease() {
            if (!neteaseRead) {
                neteaseRead = true;
                try { netease = main.run(playback::netease); } catch (Exception ignored) {}
            }
            return netease;
        }

        @Override public DownloadTasks.Resolve of(String source) {
            if ("网易云".equals(source)) return DownloadTasks.netease(netease());
            if ("Qobuz".equals(source)) {
                try { return DownloadTasks.qobuz(main.run(playback::qobuz)); } catch (Exception e) { return null; }
            }
            TidalClient api = tidal();
            return api == null ? null : DownloadTasks.tidal(api);
        }
    }

    /** At most this many rows per list reply, which must stay well under the relay's 1 MB. */
    static final int MAX_LIST = 2000;

    /** The download list as the controlling device shows it, newest first. */
    static JSONObject list(DownloadTasks tasks) throws Exception {
        return list(tasks, 300);
    }

    static JSONObject list(DownloadTasks tasks, int limit) throws Exception {
        return list(tasks, limit, "");
    }

    /**
     * Unfinished downloads first, then the rest newest first; only one tab's jobs when
     * {@code group} is active, complete or failed. "groupCounts" counts every tab over all jobs,
     * so the tabs show true totals even when the list itself is capped.
     */
    static JSONObject list(DownloadTasks tasks, int limit, String group) throws Exception {
        JSONArray jobs = new JSONArray();
        List<DownloadTasks.Job> all = tasks.snapshot();
        int[] counts = new int[4];
        int want = "active".equals(group) ? 1 : "complete".equals(group) ? 2 : "failed".equals(group) ? 3 : 0;
        List<DownloadTasks.Job> matched = new ArrayList<>();
        for (DownloadTasks.Job job : all) {
            int g = DownloadTasks.group(job);
            counts[g]++;
            if (want == 0 || want == g) matched.add(job);
        }
        // Stable: keeps newest first within each part.
        java.util.Collections.sort(matched, (a, b) -> Integer.compare(
                DownloadTasks.group(a) == 1 ? 0 : 1, DownloadTasks.group(b) == 1 ? 0 : 1));
        for (DownloadTasks.Job job : matched) {
            if (jobs.length() >= limit) break;
            jobs.put(new JSONObject().put("id", job.id).put("track", job.track).put("title", job.title)
                    .put("artist", job.artist).put("album", job.albumTitle).put("version", job.version).put("source", job.source)
                    .put("cover", job.cover == null ? "" : job.cover)
                    .put("state", job.state.name().toLowerCase(java.util.Locale.ROOT))
                    .put("bytes", job.bytes).put("total", job.total).put("resolution", job.resolution)
                    .put("error", job.error).put("batch", job.batch).put("order", job.order).put("finished", job.finished)
                    .put("priority", job.priority)
                    .put("failure", job.state == DownloadTasks.State.FAILED ? DownloadTasks.failure(job.error).name().toLowerCase(java.util.Locale.ROOT) : "")
                    .put("canLower", DownloadTasks.lowerQuality(job.quality) >= 0)
                    .put("quality", qualityName(job.quality)));
        }
        return new JSONObject().put("jobs", jobs).put("total", all.size()).put("matched", matched.size())
                .put("group", want == 0 ? "" : group)
                .put("groupCounts", new JSONObject().put("all", all.size()).put("active", counts[1])
                        .put("complete", counts[2]).put("failed", counts[3]))
                .put("parallel", tasks.parallel())
                .put("maxParallel", DownloadTasks.MAX_PARALLEL).put("revision", tasks.revision())
                .put("perTrack", true);
    }

    private static int listedQuality(String name) {
        try { return quality(name); }
        catch (IOException unknown) { return DownloadTasks.HIGHEST; }
    }

    /** Download rows from a "downloads" reply, in the shape the downloads page shows. */
    static List<DownloadTasks.Job> parse(JSONObject reply) {
        List<DownloadTasks.Job> jobs = new ArrayList<>();
        JSONArray items = reply == null ? null : reply.optJSONArray("jobs");
        if (items == null) return jobs;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            DownloadTasks.Job job = new DownloadTasks.Job(item.optString("id"), item.optLong("track"),
                    item.optString("title"), item.optString("artist"), item.optString("source"),
                    listedQuality(item.optString("quality")), (Uri) null);
            try {
                job.state = DownloadTasks.State.valueOf(item.optString("state").toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException unknown) {
                job.state = DownloadTasks.State.QUEUED;
            }
            job.bytes = item.optLong("bytes");
            job.total = item.optLong("total", -1);
            job.albumTitle = item.optString("album");
            job.cover = item.optString("cover");
            job.resolution = item.optString("resolution");
            job.stage = item.optString("stage");
            job.speedBps = item.optLong("speedBps");
            job.targetLabel = item.optString("targetLabel");
            job.error = item.optString("error");
            if (job.state == DownloadTasks.State.FAILED) {
                job.error = item.optString("diagnosis", AlbumInventory.diagnosis(job.error)) + " · ID "
                    + item.optLong("nativeId",job.track) + " · " + job.error;
            }
            job.batch = item.optString("batch");
            job.order = item.optInt("order", Integer.MAX_VALUE);
            job.finished = item.optLong("finished");
            job.priority = item.optLong("priority");
            jobs.add(job);
        }
        return jobs;
    }
}
