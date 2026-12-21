package com.tidalgui.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Qobuz 音源：用网页播放器公开 JS 里的 app_id / secret 调用 Qobuz 接口（与 streamrip、qobuz-dl 相同的做法）。
 * 只保存登录得到的 user_auth_token，不保存密码。曲目编号加 {@link #ID_BASE} 偏移，专辑等目录编号加「qobuz:」前缀，
 * 与 TIDAL、网易云区分。音频是可直接读取的 FLAC / MP3，没有 DRM。
 */
final class QobuzClient {
    static final String PREFS = "qobuz";
    static final String API = "https://www.qobuz.com/api.json/0.2/";
    static final String PLAY = "https://play.qobuz.com";
    static final String PREFIX = "qobuz:";
    /**
     * 网易云占用 (2^52, 2^53)，Qobuz 用 (2^51, 2^52)：都不超过 JavaScript 能精确表示的 2^53，网页遥控才能原样传回。
     * 早期版本用过 (2^53, 2^53 + 2^52)，已保存的队列和下载仍按 {@link #LEGACY_BASE} 识别。
     */
    private static final long ID_BASE = 1L << 51;
    private static final long ID_END = 1L << 52;
    private static final long LEGACY_BASE = 1L << 53;
    private static final long LEGACY_END = LEGACY_BASE + (1L << 52);
    static final String UA = "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Mobile Safari/537.36";
    private static final long SCRAPE_TTL_MS = 3L * 24 * 3600 * 1000;

    /** format_id: 27 = 24bit ≤192kHz, 7 = 24bit ≤96kHz, 6 = 16bit/44.1kHz FLAC, 5 = MP3 320. */
    static final int[] FORMATS = {27, 7, 6, 5};
    static final String[] FORMAT_NAMES = {"Hi-Res 24/192", "Hi-Res 24/96", "CD 16/44.1", "MP3 320"};

    private static final Pattern BUNDLE = Pattern.compile("<script src=\"(/resources/[\\d.]+-[a-z]\\d{3}/bundle\\.js)\"></script>");
    private static final Pattern APP_ID = Pattern.compile("production:\\{api:\\{appId:\"(\\d{9})\",appSecret:\"(\\w{32})\"");
    private static final Pattern PRIVATE_KEY = Pattern.compile("authenticate\\(\\{privateKey:\"(\\w+)\"");
    /** The web player's OAuth key (bundle.js › authenticate({privateKey})); refreshed by {@link #scrape}. */
    static final String DEFAULT_PRIVATE_KEY = "6lz8C03UDIC7";
    /** Where Qobuz's sign-in page sends the browser back, with ?code_autorisation=…; must be the web player's origin. */
    static final String OAUTH_REDIRECT = PLAY + "/discover";
    private static final Pattern SEED = Pattern.compile("[a-z]\\.initialSeed\\(\"([\\w=]+)\",window\\.utimezone\\.([a-z]+)\\)");

    private final Context appContext;
    private final SharedPreferences prefs;

    QobuzClient(Context context) {
        appContext = context.getApplicationContext();
        prefs = appContext.getSharedPreferences(ServerProfiles.key(PREFS), Context.MODE_PRIVATE);
    }

    // --- 编号 ---

    static boolean owns(long id) { return id > ID_BASE && id < ID_END || id > LEGACY_BASE && id < LEGACY_END; }

    static long nativeId(long id) { return id > LEGACY_BASE ? id - LEGACY_BASE : id - ID_BASE; }

    static long catalogueId(long id) throws IOException {
        if (id <= 0 || id >= ID_BASE) throw new IOException("Qobuz 曲目编号无效");
        return ID_BASE + id;
    }

    static boolean ownsCollection(String id) { return id != null && id.startsWith(PREFIX); }

    static String nativeCollection(String id) { return ownsCollection(id) ? id.substring(PREFIX.length()) : id; }

    static String trackLink(long id) { return "https://open.qobuz.com/track/" + nativeId(id); }

    // --- 账号 ---

    boolean ownSignedIn() { return !prefs.getString("token", "").isEmpty(); }

    boolean cloudShared() { return !ownSignedIn() && MediaServerClient.isCloudQobuzReady(appContext); }

    boolean signedIn() { return ownSignedIn() || cloudShared(); }

    String catalogueAccount() {
        if (ownSignedIn()) return PageCache.sessionTag(prefs.getString("token", ""));
        if (cloudShared()) return "cloud:" + MediaServerClient.origin(appContext) + ":" + MediaServerClient.username(appContext);
        return "";
    }

    String accountLabel() {
        if (!ownSignedIn() && cloudShared()) return MediaServerClient.cloudQobuzLabel(appContext);
        String label = prefs.getString("label", "");
        String country = prefs.getString("country", "");
        return prefs.getString("name", "") + (label.isEmpty() ? "" : " · " + label) + (country.isEmpty() ? "" : " · " + country);
    }

    void signOut() {
        prefs.edit().remove("token").remove("user_id").remove("name").remove("label").remove("country").remove("hires").apply();
    }

    /** Email + password (plain or 32-hex MD5); keeps only the token. */
    void login(String email, String password) throws Exception {
        String hash = password.matches("[0-9a-f]{32}") ? password : md5(password);
        JSONObject res = call("user/login", false, "email", email.trim(), "password", hash);
        saveUser(res.optString("user_auth_token"), res.optJSONObject("user"));
    }

    /** A token copied from play.qobuz.com (localStorage › localuser › token). */
    /** Qobuz's own sign-in page; after signing in it redirects to {@link #OAUTH_REDIRECT} with code_autorisation. */
    String oauthUrl() throws Exception {
        return "https://www.qobuz.com/signin/oauth?ext_app_id=" + appId() + "&redirect_url=" + Uri.encode(OAUTH_REDIRECT);
    }

    /** The code from a redirect to the web player, or null when the URL is not that redirect. */
    static String oauthCode(String url) {
        if (url == null || !url.startsWith(PLAY + "/")) return null;
        Matcher code = Pattern.compile("[?&]code_autorisation=([^&#]+)").matcher(url);
        if (!code.find()) return null;
        try {
            return java.net.URLDecoder.decode(code.group(1), "UTF-8");
        } catch (java.io.UnsupportedEncodingException impossible) {
            return code.group(1);
        }
    }

    /** Exchanges the sign-in code for a token, as the web player does (oauth/callback), then loads the account. */
    void loginWithCode(String code) throws Exception {
        JSONObject res = call("oauth/callback", false, "code", code,
                "private_key", prefs.getString("private_key", DEFAULT_PRIVATE_KEY));
        String token = res.optString("token", res.optString("user_auth_token"));
        String userId = res.optString("user_id", res.optString("userId"));
        if (token.isEmpty()) throw new IOException("Qobuz 没有返回登录令牌");
        loginWithToken(userId, token);
    }

    void loginWithToken(String userId, String token) throws Exception {
        prefs.edit().putString("token", token.trim()).apply();
        try {
            JSONObject user;
            try {
                user = call("user/get", true, "user_id", userId.trim());
            } catch (ApiError first) {
                // The web player loads the account this way right after OAuth.
                JSONObject res = request("user/login", true, true, "extra", "partner");
                user = res.optJSONObject("user");
                if (user == null) throw first;
            }
            saveUser(token.trim(), user);
        } catch (Exception problem) {
            signOut();
            throw problem;
        }
    }

    private void saveUser(String token, JSONObject user) throws IOException {
        if (token == null || token.isEmpty() || user == null) throw new IOException("Qobuz 登录失败");
        JSONObject credential = user.optJSONObject("credential");
        JSONObject params = credential == null ? null : credential.optJSONObject("parameters");
        String label = credential == null ? "" : credential.optString("label", credential.optString("description"));
        if (credential == null || credential.isNull("id") && (params == null || !params.optBoolean("lossless_streaming"))) {
            label = "免费账号（无法播放完整曲目）";
        }
        prefs.edit().putString("token", token).putString("user_id", user.optString("id"))
                .putString("name", user.optString("display_name", user.optString("login")))
                .putString("label", label).putString("country", user.optString("country_code"))
                .putBoolean("hires", params != null && params.optBoolean("hires_streaming")).apply();
    }

    // --- app_id / secret ---

    private String appId() throws Exception {
        String id = prefs.getString("app_id", "");
        if (id.isEmpty() || System.currentTimeMillis() - prefs.getLong("scraped_at", 0) > SCRAPE_TTL_MS) {
            try {
                scrape();
            } catch (Exception problem) {
                if (id.isEmpty()) throw problem;
            }
            id = prefs.getString("app_id", "");
        }
        return id;
    }

    /** Reads app_id and candidate secrets from the web player's bundle.js. Returns a summary. */
    String scrape() throws Exception {
        String login = fetch(PLAY + "/login", null);
        Matcher bundle = BUNDLE.matcher(login);
        if (!bundle.find()) throw new IOException("找不到 Qobuz 网页播放器脚本，抓取规则可能已失效");
        String js = fetch(PLAY + bundle.group(1), null);
        Matcher app = APP_ID.matcher(js);
        if (!app.find()) throw new IOException("Qobuz 脚本中找不到 appId，抓取规则可能已失效");
        List<String> secrets = secrets(js);
        if (secrets.isEmpty()) throw new IOException("Qobuz 脚本中找不到密钥，抓取规则可能已失效");
        String old = prefs.getString("secret", "");
        SharedPreferences.Editor edit = prefs.edit().putString("app_id", app.group(1))
                .putString("secrets", new JSONArray(secrets).toString())
                .putLong("scraped_at", System.currentTimeMillis()).putString("bundle", bundle.group(1));
        Matcher key = PRIVATE_KEY.matcher(js);
        if (key.find()) edit.putString("private_key", key.group(1));
        if (!secrets.contains(old)) edit.remove("secret");
        edit.apply();
        return bundle.group(1) + " · app_id " + app.group(1) + " · " + secrets.size() + " 个候选密钥";
    }

    /** Secrets from seed + info + extras per timezone, second timezone first (the one that usually works). */
    static List<String> secrets(String js) {
        Map<String, StringBuilder> seeds = new LinkedHashMap<>();
        Matcher seed = SEED.matcher(js);
        while (seed.find()) seeds.put(seed.group(2), new StringBuilder(seed.group(1)));
        List<String> zones = new ArrayList<>(seeds.keySet());
        if (zones.size() >= 2) {
            String second = zones.remove(1);
            zones.add(0, second);
        }
        StringBuilder names = new StringBuilder();
        for (String zone : zones) {
            if (names.length() > 0) names.append('|');
            names.append(Character.toUpperCase(zone.charAt(0))).append(zone.substring(1));
        }
        List<String> result = new ArrayList<>();
        if (names.length() == 0) return result;
        Matcher info = Pattern.compile("name:\"\\w+/(" + names + ")\",info:\"([\\w=]+)\",extras:\"([\\w=]+)\"").matcher(js);
        while (info.find()) {
            StringBuilder parts = seeds.get(info.group(1).toLowerCase(Locale.ROOT));
            if (parts != null) parts.append(info.group(2)).append(info.group(3));
        }
        for (String zone : zones) {
            String joined = seeds.get(zone).toString();
            if (joined.length() <= 44) continue;
            try {
                String secret = new String(android.util.Base64.decode(joined.substring(0, joined.length() - 44), android.util.Base64.DEFAULT),
                        StandardCharsets.UTF_8);
                if (secret.matches("\\w{16,64}")) result.add(secret);
            } catch (IllegalArgumentException ignored) {}
        }
        return result;
    }

    private List<String> candidateSecrets() throws Exception {
        appId();
        List<String> list = new ArrayList<>();
        String known = prefs.getString("secret", "");
        if (!known.isEmpty()) list.add(known);
        JSONArray all = new JSONArray(prefs.getString("secrets", "[]"));
        for (int i = 0; i < all.length(); i++) if (!list.contains(all.getString(i))) list.add(all.getString(i));
        return list;
    }

    // --- 目录 ---

    /** One track with its album, for downloads requested by id (web remote). */
    TidalClient.Track track(long id) throws Exception {
        JSONObject t = call("track/get", true, "track_id", String.valueOf(nativeId(id)));
        List<TidalClient.Track> list = tracks(new JSONArray().put(t), null);
        if (list.isEmpty()) throw new IOException("Qobuz 曲目不存在");
        return list.get(0);
    }

    List<TidalClient.Track> search(String query, int offset) throws Exception {
        JSONObject res = call("catalog/search", true, "query", query, "type", "tracks", "limit", "50", "offset", String.valueOf(offset));
        JSONObject tracks = res.optJSONObject("tracks");
        return tracks(tracks == null ? null : tracks.optJSONArray("items"), null);
    }

    List<TidalClient.Collection> collections(String query, TidalClient.Collection.Kind kind, int offset) throws Exception {
        String type = kind == TidalClient.Collection.Kind.ALBUM ? "albums"
                : kind == TidalClient.Collection.Kind.ARTIST ? "artists" : "playlists";
        JSONObject res = call("catalog/search", true, "query", query, "type", type, "limit", "40", "offset", String.valueOf(offset));
        JSONObject list = res.optJSONObject(type);
        return collections(list == null ? null : list.optJSONArray("items"), kind);
    }

    List<TidalClient.Track> collectionTracks(TidalClient.Collection item, int offset) throws Exception {
        String id = nativeCollection(item.id);
        switch (item.kind) {
            case ALBUM: {
                if (offset > 0) return new ArrayList<>();
                JSONObject album = call("album/get", true, "album_id", id, "limit", "500");
                JSONObject tracks = album.optJSONObject("tracks");
                return tracks(tracks == null ? null : tracks.optJSONArray("items"), album);
            }
            case ARTIST: {
                if (offset > 0) return new ArrayList<>();
                JSONObject artist = call("artist/get", true, "artist_id", id, "extra", "tracks", "limit", "50");
                JSONObject tracks = artist.optJSONObject("tracks");
                return tracks(tracks == null ? null : tracks.optJSONArray("items"), null);
            }
            default: {
                JSONObject playlist = call("playlist/get", true, "playlist_id", id, "extra", "tracks",
                        "limit", "50", "offset", String.valueOf(offset));
                JSONObject tracks = playlist.optJSONObject("tracks");
                return tracks(tracks == null ? null : tracks.optJSONArray("items"), null);
            }
        }
    }

    List<TidalClient.Collection> artistAlbums(String id) throws Exception {
        String nativeId = nativeCollection(id);
        List<TidalClient.Collection> all = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int offset = 0; offset < 5000 && !Thread.currentThread().isInterrupted(); offset += 100) {
            JSONObject artist = call("artist/get", true, "artist_id", nativeId,
                    "extra", "albums", "limit", "100", "offset", String.valueOf(offset));
            JSONObject albums = artist.optJSONObject("albums");
            JSONArray rawItems = albums == null ? null : albums.optJSONArray("items");
            int rawLen = rawItems == null ? 0 : rawItems.length();
            int total = albums == null ? 0 : albums.optInt("total", 0);
            int added = 0;
            for (TidalClient.Collection col : rawCollections(rawItems, TidalClient.Collection.Kind.ALBUM)) {
                if (seen.add(col.id)) {
                    all.add(col);
                    added++;
                }
            }
            if (rawLen < 100 || added == 0 || (total > 0 && offset + rawLen >= total)) break;
        }
        return AlbumEditions.collapse(all);
    }

    List<TidalClient.Collection> favoriteAlbums() throws Exception {
        JSONObject res = call("favorite/getUserFavorites", true, "type", "albums", "limit", "100");
        JSONObject albums = res.optJSONObject("albums");
        return collections(albums == null ? null : albums.optJSONArray("items"), TidalClient.Collection.Kind.ALBUM);
    }

    List<TidalClient.Collection> newReleases() throws Exception {
        JSONObject res = call("album/getFeatured", true, "type", "new-releases-full", "limit", "40");
        JSONObject albums = res.optJSONObject("albums");
        return collections(albums == null ? null : albums.optJSONArray("items"), TidalClient.Collection.Kind.ALBUM);
    }

    static String image(JSONObject image) {
        if (image == null) return "";
        String large = image.optString("large", image.optString("small", image.optString("thumbnail")));
        return large.replace("_230.", "_600.");
    }

    static List<TidalClient.Track> tracks(JSONArray items, JSONObject albumContext) throws Exception {
        List<TidalClient.Track> result = new ArrayList<>();
        if (items == null) return result;
        for (int i = 0; i < items.length(); i++) {
            JSONObject t = items.optJSONObject(i);
            if (t == null || t.optLong("id") <= 0) continue;
            JSONObject album = t.optJSONObject("album");
            if (album == null) album = albumContext;
            String title = t.optString("title");
            String version = t.optString("version").trim();
            if (!version.isEmpty() && !"null".equals(version) && !title.contains(version)) title += " (" + version + ")";
            String work = t.isNull("work") ? "" : t.optString("work").trim();
            String part = "";
            if (!work.isEmpty() && !title.toLowerCase(Locale.ROOT).startsWith(work.toLowerCase(Locale.ROOT))) {
                part = title;
                title = work + ": " + title;
            }
            JSONObject performer = t.optJSONObject("performer");
            if (performer == null && album != null) performer = album.optJSONObject("artist");
            int depth = t.optInt("maximum_bit_depth");
            int rate = (int) Math.round(t.optDouble("maximum_sampling_rate", 0) * 1000);
            JSONObject track = new JSONObject().put("id", catalogueId(t.getLong("id"))).put("title", title)
                    .put("duration", t.optLong("duration"))
                    .put("trackNumber", t.optInt("track_number")).put("volumeNumber", t.optInt("media_number"))
                    .put("isrc", t.optString("isrc"))
                    .put("streamable", t.optBoolean("streamable", true))
                    .put("bitDepth", depth).put("sampleRate", rate);
            if (!work.isEmpty()) track.put("work", work);
            if (!part.isEmpty()) track.put("part", part);
            JSONObject composer = t.optJSONObject("composer");
            if (composer == null && album != null) composer = album.optJSONObject("composer");
            if (composer != null && !composer.optString("name").isEmpty()) {
                track.put("composer", composer.optString("name").trim());
            }
            String performers = t.optString("performers", "");
            if (!performers.isEmpty() && !"null".equals(performers)) {
                extractQobuzRoles(performers, track);
            }
            if (t.optBoolean("hires") || depth > 16 || rate > 48000) track.put("audioQuality", "HI_RES_LOSSLESS");
            else if (depth >= 16 && rate >= 44100) track.put("audioQuality", "LOSSLESS");
            if (performer != null) track.put("artist", new JSONObject().put("name", performer.optString("name")));
            if (album != null) {
                track.put("album", new JSONObject().put("id", 0).put("title", album.optString("title"))
                        .put("cover", image(album.optJSONObject("image"))));
                track.put("qobuz_album", album.optString("id"));
                JSONObject albumArtist = album.optJSONObject("artist");
                if (albumArtist != null) track.put("album_artist", albumArtist.optString("name"));
                String date = album.optString("release_date_original");
                if (date.length() >= 4) track.put("year", date.substring(0, 4));
                JSONObject genre = album.optJSONObject("genre");
                if (genre != null) track.put("genre", genre.optString("name"));
                JSONObject label = album.optJSONObject("label");
                if (label != null && !label.optString("name").isEmpty()) {
                    track.put("label", label.optString("name").trim());
                }
            }
            result.add(new TidalClient.Track(track));
        }
        return result;
    }

    /** Qobuz lists credits as "Name, Role - Name, Role"; extract Conductor, Orchestra/Ensemble and Composer. */
    static void extractQobuzRoles(String performers, JSONObject track) throws JSONException {
        StringBuilder conductors = new StringBuilder();
        StringBuilder ensembles = new StringBuilder();
        for (String entry : performers.split("\\s+-\\s+")) {
            int comma = entry.indexOf(',');
            if (comma <= 0) continue;
            String person = entry.substring(0, comma).trim();
            String role = entry.substring(comma + 1).trim().toLowerCase(Locale.ROOT);
            if (person.isEmpty()) continue;
            if (role.contains("conductor") || role.contains("direction")) {
                if (conductors.length() > 0) conductors.append(" / ");
                conductors.append(person);
            } else if (role.contains("orchestra") || role.contains("ensemble") || role.contains("choir") || role.contains("quartet")) {
                if (ensembles.length() > 0) ensembles.append(" / ");
                ensembles.append(person);
            } else if (role.contains("composer") && track.optString("composer").isEmpty()) {
                track.put("composer", person);
            }
        }
        if (conductors.length() > 0) track.put("conductor", conductors.toString());
        if (ensembles.length() > 0) track.put("ensemble", ensembles.toString());
    }

    static List<TidalClient.Collection> collections(JSONArray items, TidalClient.Collection.Kind kind) throws Exception {
        List<TidalClient.Collection> result = rawCollections(items, kind);
        return kind == TidalClient.Collection.Kind.ALBUM ? AlbumEditions.collapse(result) : result;
    }

    private static List<TidalClient.Collection> rawCollections(JSONArray items, TidalClient.Collection.Kind kind) throws Exception {
        List<TidalClient.Collection> result = new ArrayList<>();
        if (items == null) return result;
        for (int i = 0; i < items.length(); i++) {
            JSONObject c = items.optJSONObject(i);
            if (c == null) continue;
            JSONObject data = new JSONObject();
            String id = PREFIX + c.optString("id");
            switch (kind) {
                case ARTIST:
                    data.put("id", id).put("name", c.optString("name")).put("picture", image(c.optJSONObject("image")));
                    break;
                case PLAYLIST: {
                    JSONArray images = c.optJSONArray("images300");
                    data.put("uuid", id).put("title", c.optString("name"))
                            .put("squareImage", images != null && images.length() > 0 ? images.optString(0) : "");
                    JSONObject owner = c.optJSONObject("owner");
                    if (owner != null) data.put("artist", new JSONObject().put("name", owner.optString("name")));
                    break;
                }
                default: {
                    String title = c.optString("title");
                    String version = c.isNull("version") ? "" : c.optString("version").trim();
                    if (!version.isEmpty() && !"null".equalsIgnoreCase(version)
                            && !AlbumEditions.isPureAudioSpecTag(version)
                            && !title.toLowerCase(Locale.ROOT).contains(version.toLowerCase(Locale.ROOT))) {
                        title += " (" + version + ")";
                    }
                    data.put("id", id).put("title", title).put("cover", image(c.optJSONObject("image")))
                            .put("releaseDate", c.optString("release_date_original"))
                            .put("numberOfVolumes", Math.max(1, c.optInt("media_count", 1)))
                            .put("maximum_bit_depth", c.optInt("maximum_bit_depth", 0))
                            .put("maximum_sampling_rate", c.optDouble("maximum_sampling_rate", 0))
                            .put("hires", c.optBoolean("hires") || c.optBoolean("hires_streamable"))
                            .put("streamable", c.optBoolean("streamable", true))
                            .put("tracks_count", c.optInt("tracks_count", 0))
                            .put("parental_warning", c.optBoolean("parental_warning"));
                    JSONObject artist = c.optJSONObject("artist");
                    if (artist != null) data.put("artist", new JSONObject().put("name", artist.optString("name")));
                }
            }
            result.add(new TidalClient.Collection(data, kind));
        }
        return result;
    }

    // --- 音频 ---

    /** format_id for a download quality (DownloadTasks: HIGHEST/3 Hi-Res, 0 lossless, 1/2 lossy). */
    static int formatFor(int quality) {
        switch (quality) {
            case 0: return 6;
            case 1:
            case 2: return 5;
            default: return 27;
        }
    }

    static final class Audio {
        final TidalClient.Stream stream;
        final String format;
        final int bitDepth;
        final int sampleRate;
        final boolean downgraded;
        final Uri downloadFallbackUri;
        final String fallbackAuth;

        Audio(Uri uri, JSONObject reply, int requestedFormat) {
            this(uri, reply, requestedFormat, null, null, null);
        }

        Audio(Uri uri, JSONObject reply, int requestedFormat, Uri playFallbackUri, Uri downloadFallbackUri, String fallbackAuth) {
            String mime = reply.isNull("mime_type") ? "" : reply.optString("mime_type").toLowerCase(Locale.ROOT);
            format = mime.contains("flac") ? "flac" : mime.contains("mpeg") ? "mp3" : mime.replaceFirst(".*/", "");
            bitDepth = reply.optInt("bit_depth");
            sampleRate = (int) Math.round(reply.optDouble("sampling_rate", 0) * 1000);
            JSONArray restrictions = reply.optJSONArray("restrictions");
            int actualFormat = reply.optInt("format_id");
            downgraded = restrictions != null && restrictions.length() > 0 && actualFormat > 0 && actualFormat != requestedFormat;
            String quality = "";
            if ("flac".equals(format)) {
                quality = bitDepth > 16 || sampleRate > 48000 ? "HI_RES_LOSSLESS" : "LOSSLESS";
            }
            this.downloadFallbackUri = downloadFallbackUri;
            this.fallbackAuth = fallbackAuth;
            stream = new TidalClient.Stream(uri, null, format, quality, bitDepth, sampleRate, 0, playFallbackUri, fallbackAuth);
        }

        String resolution() {
            String summary = AudioSpec.reported(format, stream.quality, bitDepth, sampleRate, stream.bitrate).summary();
            return summary.isEmpty() ? "音频参数未知" : summary;
        }
    }

    /** The stream for a track; tries the candidate secrets and remembers the one Qobuz accepts. */
    Audio audio(long trackId, int formatId) throws Exception {
        if (!signedIn()) throw new IOException("请先在设置中登录 Qobuz");
        if (cloudShared()) {
            long id = nativeId(trackId);
            JSONObject res = MediaServerClient.cloudQobuzProxy(appContext, "track/getFileUrl",
                    "track_id", String.valueOf(id), "format_id", String.valueOf(formatId));
            String url = res.optString("url");
            if (url.isEmpty() || res.optBoolean("sample")) {
                throw new DownloadTasks.QualityUnavailable("Qobuz 当前区域未返回完整版音频流");
            }
            int qTier = MediaServerClient.qTierForQobuzFormat(formatId);
            Uri playFallback = MediaServerClient.cloudOnlineStreamUri(appContext, trackId, qTier, false);
            Uri dlFallback = MediaServerClient.cloudOnlineStreamUri(appContext, trackId, qTier, true);
            String auth = MediaServerClient.cloudAuthHeader(appContext);
            return new Audio(Uri.parse(url), res, formatId, playFallback, dlFallback, auth);
        }
        IOException last = null;
        for (String secret : candidateSecrets()) {
            String ts = String.valueOf(System.currentTimeMillis() / 1000);
            long id = nativeId(trackId);
            String sig = md5("trackgetFileUrlformat_id" + formatId + "intentstreamtrack_id" + id + ts + secret);
            JSONObject res;
            try {
                res = call("track/getFileUrl", true, "request_ts", ts, "request_sig", sig, "track_id", String.valueOf(id),
                        "format_id", String.valueOf(formatId), "intent", "stream");
            } catch (ApiError error) {
                last = error;
                if (error.status == 400 && error.getMessage().toLowerCase(Locale.ROOT).contains("signature")) continue;
                throw error;
            }
            if (!secret.equals(prefs.getString("secret", ""))) prefs.edit().putString("secret", secret).apply();
            String url = res.optString("url");
            if (url.isEmpty()) {
                if (res.optBoolean("sample")) throw new DownloadTasks.QualityUnavailable("Qobuz 只提供 30 秒试听，需要有效订阅");
                throw new DownloadTasks.QualityUnavailable("Qobuz 没有返回音频地址，可能是地区或版权限制");
            }
            if (res.optBoolean("sample")) throw new DownloadTasks.QualityUnavailable("Qobuz 只提供 30 秒试听，需要有效订阅");
            return new Audio(Uri.parse(url), res, formatId);
        }
        // All secrets rejected: the web player probably changed; scrape again once.
        if (System.currentTimeMillis() - prefs.getLong("scraped_at", 0) > 60_000) {
            prefs.edit().putLong("scraped_at", 0).apply();
            scrape();
            return audio(trackId, formatId);
        }
        throw last != null ? last : new IOException("Qobuz 密钥不可用");
    }

    // --- 自检 ---

    interface Report {
        void line(String text);
    }

    /** Step-by-step check on this device's network, each step reported as soon as it finishes. */
    void diagnose(Report out) {
        if (cloudShared()) {
            out.line("✓ 模式：" + accountLabel() + "（鉴权走云端，音频直连 CDN 优先、失败自动回退云端）");
        } else {
            try {
                if (prefs.getString("app_id", "").isEmpty() || System.currentTimeMillis() - prefs.getLong("scraped_at", 0) > 3600_000) {
                    out.line("✓ 抓取网页播放器：" + scrape());
                } else {
                    out.line("✓ 网页播放器密钥（1 小时内已抓取）：" + prefs.getString("bundle", "") + " · app_id " + prefs.getString("app_id", ""));
                }
            } catch (Exception e) {
                out.line("✗ 抓取网页播放器：" + readable(e));
                return;
            }
            if (!signedIn()) {
                out.line("· 尚未登录 Qobuz，后续步骤跳过");
                return;
            }
            try {
                JSONObject user = call("user/get", true, "user_id", prefs.getString("user_id", ""));
                saveUser(prefs.getString("token", ""), user);
                out.line("✓ 账号：" + accountLabel() + (prefs.getBoolean("hires", false) ? " · 支持 Hi-Res" : ""));
            } catch (Exception e) {
                out.line("· 账号信息读取失败（不影响播放）：" + readable(e));
            }
        }
        List<TidalClient.Track> found;
        try {
            found = search("Radiohead Paranoid Android", 0);
            out.line("✓ 搜索：" + found.size() + " 首" + (found.isEmpty() ? "" : "，例如「" + found.get(0).title + "」"));
        } catch (Exception e) {
            out.line("✗ 搜索：" + readable(e));
            return;
        }
        if (found.isEmpty()) return;
        long id = found.get(0).id;
        for (int i = 0; i < FORMATS.length; i++) {
            try {
                Audio audio = audio(id, FORMATS[i]);
                try {
                    String head = head(audio.stream.uri);
                    out.line("✓ " + FORMAT_NAMES[i] + "：实际 " + audio.resolution()
                            + (audio.downgraded ? "（已降级）" : "") + " · CDN 直连正常 (" + head + ")");
                } catch (Exception directErr) {
                    if (cloudShared() && audio.stream.fallbackUri != null) {
                        out.line("✓ " + FORMAT_NAMES[i] + "：实际 " + audio.resolution()
                                + " · 本机 CDN 直连受限，将自动走云端代理");
                    } else {
                        throw directErr;
                    }
                }
            } catch (Exception e) {
                out.line("✗ " + FORMAT_NAMES[i] + "：" + readable(e));
            }
        }
        out.line("完成");
    }

    /** The first bytes of a stream ("fLaC" for FLAC), to confirm it is directly playable. */
    private static String head(Uri uri) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) PlayerNetwork.open(new URL(uri.toString()));
        try {
            connection.setConnectTimeout(12000);
            connection.setReadTimeout(15000);
            connection.setRequestProperty("User-Agent", UA);
            connection.setRequestProperty("Range", "bytes=0-3");
            try (InputStream in = connection.getInputStream()) {
                byte[] buf = new byte[4];
                int n = in.read(buf);
                StringBuilder out = new StringBuilder();
                for (int i = 0; i < Math.max(0, n); i++) out.append(buf[i] >= 32 && buf[i] < 127 ? (char) buf[i] : '.');
                return out.toString();
            }
        } finally {
            connection.disconnect();
        }
    }

    // --- HTTP ---

    static final class ApiError extends IOException {
        final int status;

        ApiError(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private JSONObject call(String path, boolean auth, String... params) throws Exception {
        return request(path, auth, false, params);
    }

    /** GET with the parameters in the query, or POST with them as a form body. */
    private JSONObject request(String path, boolean auth, boolean post, String... params) throws Exception {
        if (auth && !post && cloudShared()) {
            return MediaServerClient.cloudQobuzProxy(appContext, path, params);
        }
        String appId = appId();
        StringBuilder query = new StringBuilder("app_id=").append(appId);
        for (int i = 0; i + 1 < params.length; i += 2) {
            query.append('&').append(params[i]).append('=').append(Uri.encode(params[i + 1]));
        }
        String url = API + path + (post ? "" : "?" + query);
        HttpURLConnection connection = (HttpURLConnection) PlayerNetwork.open(new URL(url));
        try {
            connection.setConnectTimeout(12000);
            connection.setReadTimeout(20000);
            connection.setRequestProperty("User-Agent", UA);
            connection.setRequestProperty("X-App-Id", appId);
            if (auth && signedIn()) connection.setRequestProperty("X-User-Auth-Token", prefs.getString("token", ""));
            if (post) {
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                try (java.io.OutputStream out = connection.getOutputStream()) {
                    out.write(query.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 200 && status < 300 ? connection.getInputStream() : connection.getErrorStream();
            String body = stream == null ? "" : TidalClient.readText(stream, 8 * 1024 * 1024);
            if (status == 200) return new JSONObject(body);
            throw error(status, body);
        } finally {
            connection.disconnect();
        }
    }

    static ApiError error(int status, String body) {
        if (body.contains("Access Denied") || body.trim().startsWith("<")) {
            return new ApiError(status, "Qobuz 拒绝了当前网络（HTTP " + status + "，出口 IP 被拦截），请换网络或代理");
        }
        String message = "";
        try {
            message = new JSONObject(body).optString("message");
        } catch (JSONException ignored) {}
        if (status == 401) return new ApiError(status, message.isEmpty() ? "Qobuz 登录已失效或密码错误" : "Qobuz：" + message);
        return new ApiError(status, "Qobuz HTTP " + status + (message.isEmpty() ? "" : " · " + message));
    }

    private static String fetch(String url, String accept) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) PlayerNetwork.open(new URL(url));
        try {
            connection.setConnectTimeout(12000);
            connection.setReadTimeout(30000);
            connection.setRequestProperty("User-Agent", UA);
            if (accept != null) connection.setRequestProperty("Accept", accept);
            int status = connection.getResponseCode();
            if (status != 200) {
                InputStream err = connection.getErrorStream();
                throw error(status, err == null ? "" : TidalClient.readText(err, 64 * 1024));
            }
            try (InputStream in = connection.getInputStream()) {
                return TidalClient.readText(in, 16 * 1024 * 1024);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static String readable(Exception e) {
        String message = e.getMessage();
        if (e instanceof java.net.UnknownHostException) return "无法连接网络";
        if (e instanceof java.net.SocketTimeoutException) return "连接超时";
        return message == null || message.isEmpty() ? e.getClass().getSimpleName() : message;
    }

    static String md5(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(String.format(Locale.ROOT, "%02x", b));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
