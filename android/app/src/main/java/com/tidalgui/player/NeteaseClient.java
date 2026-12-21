package com.tidalgui.player;

import android.net.Uri;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class NeteaseClient {
    static String defaultBase() { return ServerProfiles.origin().isEmpty() ? "" : ServerProfiles.origin() + "/netease"; }
    static String sessionKey() { return ServerProfiles.key("netease_session"); }
    static String settingKey() { return ServerProfiles.key("netease_api_url"); }
    static final String[] QUALITY_NAMES = {"无损", "极高", "标准", "Hi-Res"};
    /** 网易云's playback levels, best first, with their official names and what they deliver. */
    static final String[] PLAY_LEVELS = {"jymaster", "sky", "jyeffect", "hires", "lossless", "exhigh", "higher", "standard"};
    static final String[] PLAY_NAMES = {"超清母带", "沉浸环绕声", "高清环绕声", "Hi-Res", "无损", "极高", "较高", "标准"};
    static final String[] PLAY_CHOICES = {"超清母带 · 母带音质，最高 24bit/192kHz", "沉浸环绕声 · 空间音频",
            "高清环绕声 · 环绕声", "Hi-Res · 最高 24bit/192kHz", "无损 · FLAC 16bit/44.1kHz", "极高 · 最高 320kbps",
            "较高 · 192kbps", "标准 · 128kbps"};

    /** Official name of a 网易云 level code such as "jymaster". */
    static String levelName(String level) {
        int at = java.util.Arrays.asList(PLAY_LEVELS).indexOf(level);
        return at >= 0 ? PLAY_NAMES[at] : level;
    }

    static boolean knownLevel(String level) {
        return java.util.Arrays.asList(PLAY_LEVELS).contains(level);
    }
    private static final String[] LEVELS = {"lossless", "exhigh", "standard", "hires"};
    private static final long ID_BASE = 1L << 52;
    private static final String LIKED_PLAYLIST = "netease_liked_playlist";
    private final android.content.Context appContext;
    private final android.content.SharedPreferences preferences;
    private final String base;
    private final String session;
    private final boolean ownSignedIn;
    private final boolean cloudShared;
    private final String cloudAuth;
    /** Another device's login this client borrows for account requests; null for this device's own. */
    private final Lender lender;
    private final String lenderId;

    /** Account requests sent to the device that lends its login; returns the reply body. */
    interface Lender {
        String get(String path) throws Exception;
    }

    NeteaseClient(android.content.Context context) {
        this(context.getApplicationContext(),
                context.getApplicationContext().getSharedPreferences("tidal", android.content.Context.MODE_PRIVATE),
                null, "");
    }

    NeteaseClient(android.content.SharedPreferences settings) {
        this(null, settings, null, "");
    }

    /**
     * With a {@code lender}, account requests (daily picks, own playlists, liked songs) go to the
     * device {@code lenderId} and use its login; everything else is read anonymously from here.
     */
    NeteaseClient(android.content.SharedPreferences settings, Lender lender, String lenderId) {
        this(null, settings, lender, lenderId);
    }

    private NeteaseClient(android.content.Context appCtx, android.content.SharedPreferences settings,
                          Lender lender, String lenderId) {
        appContext = appCtx;
        preferences = settings;
        String custom = settings.getString(settingKey(), "");
        this.lender = lender;
        this.lenderId = lender == null ? "" : lenderId;
        String defaultBase = appCtx != null && MediaServerClient.isLoggedIn(appCtx)
                ? MediaServerClient.origin(appCtx) + "/netease"
                : defaultBase();
        base = custom.isEmpty() ? defaultBase : custom;
        boolean defaultBackend = custom.isEmpty() && !base.isEmpty();
        String localSession = defaultBackend ? settings.getString(sessionKey(), "") : "";
        ownSignedIn = lender == null && !localSession.isEmpty();
        boolean canCloud = lender == null && defaultBackend && !ownSignedIn
                && (appCtx != null ? MediaServerClient.isCloudNeteaseReady(appCtx)
                : MediaServerClient.isCloudNeteaseReadyCached());
        String auth = canCloud ? MediaServerClient.cloudAuthHeader(appCtx) : "";
        cloudShared = canCloud && !auth.isEmpty();
        cloudAuth = cloudShared ? auth : "";
        if (lender != null) {
            session = "borrowed:" + lenderId;
        } else if (ownSignedIn) {
            session = localSession;
        } else if (cloudShared) {
            String user = appCtx != null ? MediaServerClient.username(appCtx) : settings.getString(ServerProfiles.key("player_account"), "");
            session = "cloud:" + base + ":" + user;
        } else {
            session = "";
        }
    }

    boolean usesDefaultBackend() { return preferences.getString(settingKey(), "").isEmpty() && !base.isEmpty(); }
    boolean ownSignedIn() { return ownSignedIn; }
    boolean cloudShared() { return cloudShared; }
    boolean signedIn() { return !session.isEmpty(); }
    String catalogueAccount() { return base + "#" + PageCache.sessionTag(session); }
    /** The device whose login this client borrows; empty for this device's own. */
    String lender() { return lenderId; }

    /** Account reads another device may make with this device's login: never login or audio links. */
    static boolean lendable(String path) {
        if (path == null || path.length() > 512 || path.contains("..") || path.contains("//") || path.contains("#")
                || path.contains("\\")) return false;
        for (int i = 0; i < path.length(); i++) if (path.charAt(i) <= ' ') return false;
        return path.startsWith("recommend/songs") || path.startsWith("user/account") || path.startsWith("user/playlist?")
                || path.startsWith("playlist/track/all?");
    }

    /** A lendable request made for another device with this device's login. */
    String lend(String path) throws Exception {
        if (!lendable(path)) throw new IOException("不允许的网易云请求");
        if (lender != null || !ownSignedIn) throw new IOException("此设备尚未在本机登录网易云");
        return get(path).toString();
    }

    JSONObject startLogin() throws Exception {
        return get("login/qr/start");
    }

    JSONObject pollLogin(String proof) throws Exception {
        return request("login/qr/poll", "X-Netease-QR-Proof", proof);
    }

    static String validateBase(String value) throws IOException {
        try {
            URI uri = new URI(value.trim());
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null) {
                return uri.toASCIIString().replaceFirst("/+$", "");
            }
        } catch (java.net.URISyntaxException ignored) {}
        throw new IOException("请输入 HTTPS 接口地址，可包含路径");
    }

    static boolean owns(long id) { return id > ID_BASE && id < 2 * ID_BASE; }

    static String songLink(long id) { return "https://music.163.com/song?id=" + nativeId(id); }

    private static long nativeId(long id) { return id - ID_BASE; }

    static long catalogueId(long id) throws IOException {
        if (id <= 0 || id >= ID_BASE) throw new IOException("网易云曲目或目录编号无效");
        return ID_BASE + id;
    }

    private JSONObject get(String path) throws Exception {
        boolean authorized = path.startsWith("song/url/v1?") || path.startsWith("recommend/") || path.startsWith("user/")
                || path.startsWith("playlist/track/all?");
        JSONObject body;
        if (authorized && lender != null && lendable(path)) {
            body = new JSONObject(lender.get(path));
        } else if (authorized && cloudShared && !path.startsWith("login/")) {
            body = request(path, "Authorization", cloudAuth);
        } else {
            body = request(path, "X-Netease-Session", authorized && ownSignedIn ? session : "");
        }
        int code = body.optInt("code", 200);
        if (code != 200) throw new IOException("网易云接口错误 " + code);
        return body;
    }

    private JSONObject request(String path, String header, String value) throws Exception {
        if (base.isEmpty()) throw new IOException("请在音源设置中填写网易云接口地址");
        HttpURLConnection connection = (HttpURLConnection) PlayerNetwork.open(new URI(base + "/" + path).toURL());
        try {
            connection.setConnectTimeout(12000);
            connection.setReadTimeout(15000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/json");
            if (!value.isEmpty()) connection.setRequestProperty(header, value);
            int status = connection.getResponseCode();
            if (status == 503) throw new IOException("网易云服务暂不可用，请稍后重试");
            if (status == 404 && defaultBase().equals(base)) throw new IOException("默认后台尚未启用网易云");
            if (status != 200) throw new IOException("网易云接口 HTTP " + status);
            try (InputStream input = connection.getInputStream()) {
                return new JSONObject(TidalClient.readText(input, 8 * 1024 * 1024));
            }
        } finally {
            connection.disconnect();
        }
    }

    private JSONObject search(String query, int type, int offset, int limit) throws Exception {
        JSONObject result = get("cloudsearch?type=" + type + "&offset=" + offset
                + "&limit=" + limit + "&keywords=" + Uri.encode(query)).optJSONObject("result");
        return result == null ? new JSONObject() : result;
    }

    List<TidalClient.Track> search(String query, int offset) throws Exception {
        return tracks(search(query, 1, offset, 50).optJSONArray("songs"));
    }

    List<TidalClient.Collection> collections(String query, TidalClient.Collection.Kind kind, int offset) throws Exception {
        int type = kind == TidalClient.Collection.Kind.ALBUM ? 10
                : kind == TidalClient.Collection.Kind.ARTIST ? 100 : 1000;
        String field = kind == TidalClient.Collection.Kind.ALBUM ? "albums"
                : kind == TidalClient.Collection.Kind.ARTIST ? "artists" : "playlists";
        return collections(search(query, type, offset, 40).optJSONArray(field), kind);
    }

    List<TidalClient.Track> collectionTracks(TidalClient.Collection item, int offset) throws Exception {
        long id = nativeId(Long.parseLong(item.id));
        switch (item.kind) {
            case ALBUM:
                return offset == 0 ? tracks(get("album?id=" + id).optJSONArray("songs")) : new ArrayList<>();
            case ARTIST:
                return offset == 0 ? tracks(get("artists?id=" + id).optJSONArray("hotSongs")) : new ArrayList<>();
            default: {
                JSONObject page = get("playlist/track/all?id=" + id + "&limit=50&offset=" + offset);
                return tracks(page.optJSONArray("songs"), page.optJSONArray("privileges"));
            }
        }
    }

    /** Every song of a playlist, up to {@code limit}, for a download. */
    List<TidalClient.Track> playlistTracks(TidalClient.Collection item, int limit) throws Exception {
        List<TidalClient.Track> all = new ArrayList<>();
        java.util.Set<Long> seen = new java.util.HashSet<>();
        while (all.size() < limit) {
            List<TidalClient.Track> page = collectionTracks(item, all.size());
            int added = 0;
            for (TidalClient.Track track : page) {
                if (all.size() < limit && seen.add(track.id)) {
                    all.add(track);
                    added++;
                }
            }
            if (page.size() < 50 || added == 0) break;
        }
        return all;
    }

    List<TidalClient.Collection> artistAlbums(String id) throws Exception {
        long artistId = nativeId(Long.parseLong(id));
        List<TidalClient.Collection> all = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int offset = 0; offset < 5000 && !Thread.currentThread().isInterrupted(); ) {
            JSONObject body = get("artist/album?limit=100&offset=" + offset + "&id=" + artistId);
            JSONArray rows = body.optJSONArray("hotAlbums");
            int len = rows == null ? 0 : rows.length();
            int added = 0;
            for (int i = 0; i < len; i++) {
                TidalClient.Collection col = collection(rows.getJSONObject(i), TidalClient.Collection.Kind.ALBUM);
                if (seen.add(col.id)) {
                    all.add(col);
                    added++;
                }
            }
            boolean more = body.optBoolean("more");
            if (len == 0 || added == 0 || (!more && len < 100)) break;
            offset += len;
        }
        return AlbumEditions.collapse(all);
    }

    private static List<TidalClient.Track> tracks(JSONArray data) throws Exception {
        return tracks(data, null);
    }

    /** Songs; {@code privileges} is the separate list some replies (playlists) carry instead of each song's own. */
    private static List<TidalClient.Track> tracks(JSONArray data, JSONArray privileges) throws Exception {
        List<TidalClient.Track> result = new ArrayList<>();
        if (data == null) return result;
        java.util.Map<Long, JSONObject> rights = new java.util.HashMap<>();
        for (int i = 0; privileges != null && i < privileges.length(); i++) {
            JSONObject item = privileges.optJSONObject(i);
            if (item != null) rights.put(item.optLong("id"), item);
        }
        for (int i = 0; i < data.length(); i++) {
            JSONObject song = data.getJSONObject(i);
            JSONObject privilege = song.optJSONObject("privilege");
            if (privilege == null) privilege = rights.get(song.optLong("id"));
            JSONObject track = new JSONObject().put("id", catalogueId(song.getLong("id")))
                    .put("title", song.getString("name")).put("duration", song.optLong("dt") / 1000)
                    .put("artists", song.optJSONArray("ar"));
            // Album position, for tags and file names: "no" is the track number, "cd" e.g. "01".
            if (song.optInt("no") > 0) track.put("trackNumber", song.optInt("no"));
            int disc = discNumber(song.optString("cd"));
            if (disc > 0) track.put("volumeNumber", disc);
            availability(track, song, privilege);
            JSONObject album = song.optJSONObject("al");
            if (album != null) {
                long id = album.optLong("id");
                track.put("album", new JSONObject().put("id", id > 0 ? catalogueId(id) : 0)
                        .put("title", album.optString("name")).put("cover", album.optString("picUrl")));
            }
            result.add(new TidalClient.Track(track));
        }
        return result;
    }

    /**
     * What a download can expect, from the catalogue alone: "fee" (1 会员, 4 付费专辑),
     * "noCopyright" and "maxLevel" (e.g. "lossless"). These come without the account, so a
     * member may still get songs marked 会员; no copyright and the best level hold for everyone.
     */
    private static void availability(JSONObject track, JSONObject song, JSONObject privilege) throws Exception {
        int fee = privilege != null && privilege.has("fee") ? privilege.optInt("fee") : song.optInt("fee");
        track.put("fee", fee);
        boolean noCopyright = (privilege != null && privilege.optInt("st") < 0)
                || (song.has("noCopyrightRcmd") && !song.isNull("noCopyrightRcmd"));
        if (noCopyright) track.put("noCopyright", true);
        String level = privilege == null ? "" : privilege.optString("maxBrLevel");
        if (!level.isEmpty() && !"null".equals(level)) track.put("maxLevel", level);
    }

    /** Whether a 网易云 level (from {@link #PLAY_LEVELS}) is lossless; "hires" and better also count. */
    static boolean losslessLevel(String level) {
        return "lossless".equals(level) || "hires".equals(level) || "jymaster".equals(level)
                || "sky".equals(level) || "jyeffect".equals(level);
    }

    /** Disc number from 网易云's "cd" field ("01", "2", "CD1"); 0 when there is none. */
    static int discNumber(String cd) {
        String digits = cd == null ? "" : cd.replaceAll("[^0-9]", "");
        if (digits.isEmpty() || digits.length() > 3) return 0;
        return Integer.parseInt(digits);
    }

    /** An album's details and tracks, read together for a download. */
    static final class Release {
        final TidalClient.Collection album;
        final List<TidalClient.Track> tracks;

        Release(TidalClient.Collection album, List<TidalClient.Track> tracks) {
            this.album = album;
            this.tracks = tracks;
        }
    }

    /**
     * The whole album for a download: album artist, disc count and release date on the album,
     * and the release date on each track so the files are tagged with it.
     */
    Release release(TidalClient.Collection item) throws Exception {
        long catalogue = Long.parseLong(item.id);
        JSONObject data = get("album?id=" + nativeId(catalogue));
        List<TidalClient.Track> tracks = tracks(data.optJSONArray("songs"));
        JSONObject album = data.optJSONObject("album");
        if (album == null) return new Release(item, tracks);
        String date = "";
        long published = album.optLong("publishTime");
        if (published > 0) {
            date = new java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(new java.util.Date(published));
        }
        int volumes = 1;
        for (TidalClient.Track track : tracks) volumes = Math.max(volumes, track.payload.optInt("volumeNumber", 1));
        JSONObject entry = new JSONObject().put("id", item.id)
                .put("title", album.optString("name", item.title))
                .put("cover", album.optString("picUrl", item.cover))
                .put("releaseDate", date).put("numberOfVolumes", volumes);
        JSONObject artist = album.optJSONObject("artist");
        String name = artist == null ? "" : artist.optString("name").trim();
        if (!name.isEmpty()) entry.put("artist", new JSONObject().put("name", name));
        List<TidalClient.Track> dated = new ArrayList<>();
        for (TidalClient.Track track : tracks) {
            JSONObject payload = new JSONObject(track.payload.toString());
            JSONObject release = payload.optJSONObject("album");
            if (release != null && !date.isEmpty()) release.put("releaseDate", date);
            dated.add(new TidalClient.Track(payload));
        }
        return new Release(new TidalClient.Collection(entry, TidalClient.Collection.Kind.ALBUM), dated);
    }

    private static List<TidalClient.Collection> collections(JSONArray data, TidalClient.Collection.Kind kind) throws Exception {
        List<TidalClient.Collection> result = new ArrayList<>();
        if (data == null) return result;
        for (int i = 0; i < data.length(); i++) {
            result.add(collection(data.getJSONObject(i), kind));
        }
        return kind == TidalClient.Collection.Kind.ALBUM ? AlbumEditions.collapse(result) : result;
    }

    private static TidalClient.Collection collection(JSONObject item, TidalClient.Collection.Kind kind)
            throws Exception {
        JSONObject entry = new JSONObject();
        long id = catalogueId(item.getLong("id"));
        String name = item.getString("name");
        switch (kind) {
            case ARTIST:
                entry.put("id", id).put("name", name)
                        .put("picture", item.optString("img1v1Url", item.optString("picUrl")));
                break;
            case PLAYLIST:
                entry.put("uuid", Long.toString(id)).put("title", name)
                        .put("image", item.optString("coverImgUrl", item.optString("picUrl")));
                break;
            default:
                entry.put("id", id).put("title", name).put("cover", item.optString("picUrl"));
        }
        return new TidalClient.Collection(entry, kind);
    }

    static final class Audio {
        final TidalClient.Stream stream;
        final String format;
        final String actualLevel;
        final int bitrate;
        final Uri downloadFallbackUri;
        final String fallbackAuth;

        Audio(Uri uri, JSONObject item) {
            this(uri, item, null, null, null);
        }

        Audio(Uri uri, JSONObject item, Uri playFallbackUri, Uri downloadFallbackUri, String fallbackAuth) {
            format = item.isNull("type") ? "" : item.optString("type").toLowerCase(Locale.ROOT);
            actualLevel = item.isNull("level") ? "" : item.optString("level");
            bitrate = item.optInt("br");
            String quality = knownLevel(actualLevel) ? "网易云 · " + levelName(actualLevel) : "";
            String codec = item.isNull("encodeType") ? "" : item.optString("encodeType");
            this.downloadFallbackUri = downloadFallbackUri;
            this.fallbackAuth = fallbackAuth;
            stream = new TidalClient.Stream(uri, null, codec.isEmpty() ? format : codec, quality,
                    item.optInt("bitDepth"), item.optInt("sr"), bitrate, playFallbackUri, fallbackAuth);
        }
    }

    Audio audio(long trackId, int quality) throws Exception {
        return audio(trackId, LEVELS[quality]);
    }

    /** Audio at one of {@link #PLAY_LEVELS}. */
    Audio audio(long trackId, String requested) throws Exception {
        long id = nativeId(trackId);
        JSONArray items = get("song/url/v1?id=" + id + "&level=" + requested).optJSONArray("data");
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || item.optLong("id") != id) continue;
            if (!item.isNull("freeTrialInfo")) throw new IOException("只提供试听片段，完整音频需要相应权限");
            Uri uri = httpsMedia(item.optString("url"));
            if (uri == null) break;
            if (cloudShared) {
                int qTier = MediaServerClient.qTierForNeteaseLevel(requested);
                Uri playFallback = MediaServerClient.cloudOnlineStreamUri(appContext, trackId, qTier, false);
                Uri dlFallback = MediaServerClient.cloudOnlineStreamUri(appContext, trackId, qTier, true);
                return new Audio(uri, item, playFallback, dlFallback, cloudAuth);
            }
            return new Audio(uri, item);
        }
        throw new DownloadTasks.QualityUnavailable("网易云曲目不可用，可能需要登录、会员或地区授权");
    }

    static void verifyDownloadQuality(Audio audio, int requested) throws IOException {
        if (requested != 0 && requested != 3) return;
        boolean losslessFormat = "flac".equals(audio.format) || "wav".equals(audio.format);
        boolean hiRes = "hires".equals(audio.actualLevel) || "jymaster".equals(audio.actualLevel);
        boolean lossless = hiRes || "lossless".equals(audio.actualLevel) || audio.actualLevel.isEmpty();
        if (!losslessFormat || !lossless || (requested == 3 && !hiRes)) {
            String level = audio.actualLevel.isEmpty() ? "未知音质" : audio.actualLevel;
            throw new DownloadTasks.QualityUnavailable("网易云返回 " + level + " / " + audio.format
                    + "，未满足所选" + (requested == 3 ? " Hi-Res" : "无损") + "音质");
        }
    }

    /** Cover URL capped by 网易云's image CDN, so the phone does not download the original. */
    static Uri sizedMedia(String value, int size) {
        Uri media = httpsMedia(value);
        if (media == null || size <= 0) return media;
        String host = media.getHost();
        String query = media.getEncodedQuery();
        if (host != null && host.toLowerCase(Locale.ROOT).endsWith(".music.126.net")
                && (query == null || !query.contains("param="))) {
            int edge = Math.min(Math.max(size, 64), 1024);
            return media.buildUpon().appendQueryParameter("param", edge + "y" + edge).build();
        }
        return media;
    }

    static Uri httpsMedia(String value) {
        Uri uri = Uri.parse(value);
        String host = uri.getHost();
        if (host == null || host.isEmpty() || uri.getUserInfo() != null) return null;
        if ("https".equals(uri.getScheme())) return uri;
        if ("http".equals(uri.getScheme()) && (host.toLowerCase(Locale.ROOT).endsWith(".music.126.net")
                || PlayerNetwork.isLanHost(host))) {
            return host.toLowerCase(Locale.ROOT).endsWith(".music.126.net")
                    ? uri.buildUpon().scheme("https").build() : uri;
        }
        return null;
    }

    List<TidalClient.Track> dailyTracks() throws Exception {
        JSONObject data = get("recommend/songs").optJSONObject("data");
        return tracks(data == null ? null : data.optJSONArray("dailySongs"));
    }

    /** Songs in the account's「我喜欢的音乐」playlist. */
    List<TidalClient.Track> likedTracks() throws Exception {
        if (!signedIn()) return new ArrayList<>();
        long cached = rememberedLiked();
        if (cached > 0) {
            try {
                List<TidalClient.Track> songs = likedSongs(cached);
                if (!songs.isEmpty()) return songs;
            } catch (Exception ignored) {
                // The saved playlist id is stale; look it up again below.
            }
        }
        JSONObject account = get("user/account").optJSONObject("account");
        long user = account == null ? 0 : account.optLong("id");
        if (user <= 0) return new ArrayList<>();
        JSONArray rows = get("user/playlist?uid=" + user + "&limit=30&offset=0").optJSONArray("playlist");
        long liked = 0;
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                if (row.optInt("specialType") == 5 || "我喜欢的音乐".equals(row.optString("name"))) {
                    liked = row.optLong("id");
                    break;
                }
            }
        }
        if (liked <= 0) return new ArrayList<>();
        rememberLiked(liked);
        return likedSongs(liked);
    }

    private List<TidalClient.Track> likedSongs(long playlist) throws Exception {
        return tracks(get("playlist/track/all?id=" + playlist + "&limit=20&offset=0").optJSONArray("songs"));
    }

    private long rememberedLiked() {
        String saved = preferences.getString(LIKED_PLAYLIST, "");
        int split = saved.indexOf(':');
        if (split <= 0 || !saved.substring(0, split).equals(Integer.toHexString(session.hashCode()))) return 0;
        try {
            return Long.parseLong(saved.substring(split + 1));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private void rememberLiked(long playlist) {
        preferences.edit().putString(LIKED_PLAYLIST,
                Integer.toHexString(session.hashCode()) + ":" + playlist).apply();
    }

    List<TidalClient.Collection> recommendedPlaylists(boolean personal) throws Exception {
        JSONObject body = get(personal ? "recommend/resource" : "personalized?limit=10");
        return collections(body.optJSONArray(personal ? "recommend" : "result"), TidalClient.Collection.Kind.PLAYLIST);
    }

    static final class PlaylistPage {
        final List<TidalClient.Collection> created = new ArrayList<>();
        final List<TidalClient.Collection> collected = new ArrayList<>();
        final boolean more;
        final int nextOffset;
        final long user;

        PlaylistPage(JSONObject body, String key, int offset, long user) throws Exception {
            JSONArray rows = body.optJSONArray(key);
            int length = rows == null ? 0 : rows.length();
            for (int i = 0; i < length; i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null || row.optLong("id") <= 0) continue;
                JSONObject creator = row.optJSONObject("creator");
                long owner = row.optLong("userId", creator == null ? 0 : creator.optLong("userId"));
                boolean saved = row.optBoolean("subscribed", owner > 0 && owner != user);
                List<TidalClient.Collection> target = user > 0 && saved ? collected : created;
                target.add(collection(row, TidalClient.Collection.Kind.PLAYLIST));
            }
            more = length > 0 && body.optBoolean("more");
            nextOffset = offset + length;
            this.user = user;
        }
    }

    PlaylistPage playlistSquare(String category, int offset) throws Exception {
        JSONObject body = get("top/playlist?cat=" + Uri.encode(category) + "&limit=30&offset=" + offset);
        return new PlaylistPage(body, "playlists", offset, 0);
    }

    PlaylistPage myPlaylists(long user, int offset) throws Exception {
        if (!signedIn()) throw new IOException("请先登录网易云");
        if (user <= 0) {
            JSONObject account = get("user/account").optJSONObject("account");
            user = account == null ? 0 : account.optLong("id");
            if (user <= 0) throw new IOException("网易云登录已失效，请重新登录");
        }
        JSONObject body = get("user/playlist?uid=" + user + "&limit=30&offset=" + offset);
        return new PlaylistPage(body, "playlist", offset, user);
    }

    JSONObject comments(long trackId, int offset, long before) throws Exception {
        String cursor = before > 0 ? "&before=" + before : "";
        return get("comment/music?id=" + nativeId(trackId) + "&limit=20&offset=" + offset + cursor);
    }

    JSONObject commentFloor(long trackId, long parentCommentId, long time, int limit) throws Exception {
        String cursor = time > 0 ? "&time=" + time : "";
        int size = Math.min(20, Math.max(1, limit));
        return get("comment/floor?id=" + nativeId(trackId) + "&parentCommentId=" + parentCommentId
                + "&limit=" + size + cursor);
    }

    long likes(long trackId) throws Exception {
        JSONObject data = get("song/red/count?id=" + nativeId(trackId)).optJSONObject("data");
        return data == null ? -1 : data.optLong("count", -1);
    }

    private static final Pattern LYRIC_TIME = Pattern.compile("\\[(\\d{1,4}):(\\d{2})(?:[.:](\\d{1,3}))?]");

    JSONObject lyrics(long trackId) throws Exception {
        JSONObject data = get("lyric?id=" + nativeId(trackId));
        String original = lyricText(data.optJSONObject("lrc"));
        String translated = lyricText(data.optJSONObject("tlyric"));
        return new JSONObject().put("subtitles", withTranslation(original, translated));
    }

    private static String lyricText(JSONObject block) {
        return block == null ? "" : block.optString("lyric");
    }

    /**
     * Original LRC with a translation line on the same timestamps, when 网易云 has one.
     * A translation that repeats the original, or that has no matching time, is left out.
     */
    static String withTranslation(String original, String translated) {
        Map<Long, String> extra = new LinkedHashMap<>();
        for (String raw : (translated == null ? "" : translated).split("\\r?\\n")) {
            LyricLine line = lyricLine(raw);
            if (line == null || line.text.isEmpty()) continue;
            for (long stamp : line.times) extra.putIfAbsent(stamp, line.text);
        }
        if (extra.isEmpty()) return original == null ? "" : original;
        if (original == null || original.isEmpty()) return translated.trim();
        StringBuilder out = new StringBuilder();
        for (String raw : original.split("\\r?\\n", -1)) {
            if (out.length() > 0) out.append('\n');
            out.append(raw);
            LyricLine line = lyricLine(raw);
            if (line == null || line.text.isEmpty()) continue;
            String translation = null;
            for (long stamp : line.times) {
                translation = extra.get(stamp);
                if (translation != null) break;
            }
            if (translation == null || translation.equals(line.text)) continue;
            for (long stamp : line.times) extra.remove(stamp);
            out.append('\n').append(raw.trim().substring(0, line.tags)).append(translation);
        }
        return out.toString();
    }

    private static LyricLine lyricLine(String raw) {
        String row = raw.trim();
        Matcher matcher = LYRIC_TIME.matcher(row);
        List<Long> times = new ArrayList<>();
        int offset = 0;
        while (matcher.find() && matcher.start() == offset) {
            String fraction = matcher.group(3);
            long millis = Long.parseLong(matcher.group(1)) * 60000L + Long.parseLong(matcher.group(2)) * 1000L;
            if (fraction != null) millis += Long.parseLong((fraction + "00").substring(0, 3));
            times.add(millis);
            offset = matcher.end();
        }
        if (times.isEmpty()) return null;
        return new LyricLine(offset, times, row.substring(offset).trim());
    }

    private static final class LyricLine {
        final int tags;
        final List<Long> times;
        final String text;

        LyricLine(int tags, List<Long> times, String text) {
            this.tags = tags;
            this.times = times;
            this.text = text;
        }
    }

    /**
     * Album description, company and publish date, with the artist biography appended.
     * A missing biography leaves the album text in place.
     */
    JSONObject albumNotes(String catalogueId) throws Exception {
        long id = Long.parseLong(catalogueId);
        long albumId = owns(id) ? nativeId(id) : id;
        if (albumId <= 0) return new JSONObject();
        JSONObject album = get("album?id=" + albumId).optJSONObject("album");
        if (album == null) return new JSONObject();
        String description = AudioTags.plain(album.optString("description"));
        if (description.isEmpty()) description = AudioTags.plain(album.optString("briefDesc"));
        JSONObject artist = album.optJSONObject("artist");
        String name = artist == null ? "" : artist.optString("name").trim();
        String bio = "";
        if (artist != null && artist.optLong("id") > 0) {
            try { bio = artistText(artist.optLong("id")); }
            catch (Exception ignored) {}
        }
        if (!bio.isEmpty()) {
            String headed = name.isEmpty() ? bio : name + "：\n" + bio;
            description = description.isEmpty() ? headed : description + "\n\n" + headed;
        }
        String date = "";
        long published = album.optLong("publishTime");
        if (published > 0) {
            date = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT)
                    .format(new java.util.Date(published));
        }
        return new JSONObject()
                .put("description", AudioTags.clip(description, 8000))
                .put("label", album.optString("company").trim())
                .put("date", date);
    }

    private String artistText(long artistId) throws Exception {
        JSONObject desc = get("artist/desc?id=" + artistId);
        String bio = AudioTags.plain(desc.optString("briefDesc"));
        JSONArray sections = desc.optJSONArray("introduction");
        if (sections == null) return bio;
        StringBuilder more = new StringBuilder();
        for (int i = 0; i < sections.length(); i++) {
            JSONObject section = sections.optJSONObject(i);
            if (section == null) continue;
            String text = AudioTags.plain(section.optString("txt"));
            if (text.isEmpty()) continue;
            if (more.length() > 0) more.append("\n\n");
            String title = section.optString("ti").trim();
            if (!title.isEmpty()) more.append(title).append('\n');
            more.append(text);
        }
        if (bio.isEmpty()) return more.toString();
        return more.length() == 0 ? bio : bio + "\n\n" + more;
    }
}
