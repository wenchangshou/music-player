package com.tidalgui.player;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Personal data belongs to one signed-in listener at one server, never to a phone's whole library. */
final class CloudPersonal {
    private CloudPersonal() {}

    static boolean cloudTrack(TidalClient.Track track) {
        if (track == null || track.id >= 0 || !track.isWebdav() || track.isLocal() || track.isSmb()) return false;
        String path = ServerProfiles.origin() + "/api/stream/" + track.id;
        return track.webdavUrl.equals(path) || track.webdavUrl.startsWith(path + "?");
    }

    static String account(Context context) {
        if (!ServerProfiles.current().active() || MediaServerClient.state().leaving
                || PureLocal.on(context) || !MediaServerClient.isCloudAuthorized(context)) return "";
        return MediaServerClient.username(context);
    }

    static JSONObject request(Context context, String user, JSONObject body) throws Exception {
        // Pin the token before checking the owner. A sign-in racing this request must never
        // make an outgoing edit or play use the *new* listener's credentials.
        String token = MediaServerClient.token(context);
        if (token.isEmpty() || user.isEmpty() || !user.equals(account(context)))
            throw new IOException("请重新打开云端曲库");
        String action = body.optString("action");
        if ("personal-home".equals(action) || "personal-profile".equals(action) || "personal-radio".equals(action))
            body.put("utcOffset", offsetMinutes(System.currentTimeMillis()));
        JSONObject response = MediaServerClient.postControl(context, body.put("expectedUsername", user), token);
        if (!user.equals(account(context)) || !token.equals(MediaServerClient.token(context)))
            throw new IOException("已切换账号");
        if (!response.optBoolean("ok")) throw new IOException(response.optString("error", "服务器未确认"));
        return response;
    }

    private static int offsetMinutes(long when) {
        return java.util.TimeZone.getDefault().getOffset(when) / 60000;
    }

    enum Change {
        HEART("favorite", "已加入我喜欢", "已取消喜欢"),
        ARCHIVE("archiveOnly", "已设为仅收录，仍可在曲库中找到", "已取消仅收录"),
        SNOOZE("snoozeDays", "已暂停推荐 30 天", "已取消暂停推荐"),
        SIMILAR("similar", "会多推荐相似的歌", "已撤销多推荐类似"),
        DISLIKE("disliked", "已标记不喜欢", "已撤销不喜欢"),
        ARTIST("artistMuted", "不再推荐这位歌手", "已恢复歌手推荐"),
        ALBUM("archiveOnly", "整张专辑已设为仅收录", "已取消整张专辑仅收录"),
        BATCH("archiveOnly", "已批量设为仅收录", "已批量取消仅收录");

        final String field, enabled, disabled;
        Change(String field, String enabled, String disabled) {
            this.field = field;
            this.enabled = enabled;
            this.disabled = disabled;
        }

        JSONObject request(long id, boolean value, List<Long> batch) throws Exception {
            if (id >= 0) throw new IllegalArgumentException("仅支持云端曲目");
            JSONObject request = new JSONObject().put("op", "library").put("action", "personal-preference").put("id", id);
            if (this == SNOOZE) request.put(field, value ? 30 : 0);
            else request.put(field, value);
            if (this == ALBUM) request.put("scope", "album");
            if (this == BATCH) {
                if (batch == null || !batch.contains(id) || batch.size() > MAX_BATCH)
                    throw new IllegalArgumentException("请选择 1 至 " + MAX_BATCH + " 首云端曲目");
                for (Long item : batch) if (item == null || item >= 0) throw new IllegalArgumentException("仅支持云端曲目");
                request.put("ids", new JSONArray(new LinkedHashSet<>(batch)));
            }
            return request;
        }
    }

    static final int MAX_BATCH = 1000;
    static JSONObject preference(long id, boolean archive, boolean value) throws Exception {
        return (archive ? Change.ARCHIVE : Change.HEART).request(id, value, null);
    }

    static Set<Long> ids(JSONArray values) {
        Set<Long> result = new LinkedHashSet<>();
        if (values == null) return result;
        for (int i = 0; i < values.length(); i++) {
            long id = values.optLong(i);
            if (id < 0) result.add(id);
        }
        return result;
    }

    /** Published as one snapshot so a concurrent playlist refresh cannot momentarily unmute tracks. */
    static final class Feedback {
        final Set<Long> archived, similar, disliked, muted;
        final Map<Long, Long> snoozed;
        final boolean extended;

        Feedback(JSONObject data) {
            archived = ids(data.optJSONArray("archiveIds"));
            similar = ids(data.optJSONArray("similarIds"));
            disliked = ids(data.optJSONArray("dislikedIds"));
            muted = ids(data.optJSONArray("mutedArtistIds"));
            extended = data.has("snoozedUntil") || data.has("dislikedIds") || data.has("mutedArtistIds");
            snoozed = new HashMap<>();
            JSONObject until = data.optJSONObject("snoozedUntil");
            if (until == null) return;
            Iterator<String> keys = until.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                try {
                    long id = Long.parseLong(key);
                    long value = until.optLong(key);
                    if (id < 0 && value > 0) snoozed.put(id, value);
                } catch (NumberFormatException ignored) { }
            }
        }

        private Feedback(Feedback previous) {
            archived = new LinkedHashSet<>(previous.archived);
            similar = new LinkedHashSet<>(previous.similar);
            disliked = new LinkedHashSet<>(previous.disliked);
            muted = new LinkedHashSet<>(previous.muted);
            snoozed = new HashMap<>(previous.snoozed);
            extended = previous.extended;
        }

        boolean paused(long id, long now) { return snoozed.getOrDefault(id, 0L) > now; }

        boolean excluded(long id, long now) {
            return archived.contains(id) || disliked.contains(id) || muted.contains(id) || paused(id, now);
        }

        void exclude(Set<Long> ids, long now) {
            ids.addAll(archived);
            ids.addAll(disliked);
            ids.addAll(muted);
            for (Map.Entry<Long, Long> entry : snoozed.entrySet()) if (entry.getValue() > now) ids.add(entry.getKey());
        }

        private static void flag(Set<Long> ids, long id, boolean value) {
            if (value) ids.add(id);
            else ids.remove(id);
        }

        Feedback withResponse(JSONObject result, Change change, Set<Long> affected) throws Exception {
            long id = result.getLong("id");
            Feedback next = new Feedback(this);
            if (change == Change.ARTIST) {
                for (long member : affected) flag(next.muted, member, result.getBoolean("artistMuted"));
            } else if (change == Change.BATCH || change == Change.ALBUM) {
                boolean archive = result.getBoolean("archiveOnly");
                for (long member : affected) {
                    flag(next.archived, member, archive);
                    if (archive) next.similar.remove(member);
                }
            }
            flag(next.archived, id, result.getBoolean("archiveOnly"));
            if (result.has("disliked")) flag(next.disliked, id, result.getBoolean("disliked"));
            if (result.has("similar")) flag(next.similar, id, result.getBoolean("similar"));
            if (result.has("artistMuted")) flag(next.muted, id, result.getBoolean("artistMuted"));
            if (result.has("snoozedUntil")) {
                long until = result.optLong("snoozedUntil");
                if (until > 0) next.snoozed.put(id, until);
                else next.snoozed.remove(id);
            }
            return next;
        }

        Feedback withHeart(long id) {
            if (!archived.contains(id) && !disliked.contains(id)) return this;
            Feedback next = new Feedback(this);
            next.archived.remove(id);
            next.disliked.remove(id);
            return next;
        }
    }

    /** Pin async recommendations to the original library and listener. The queue may
     * still contain songs added manually, even when now marked archive-only. */
    static final class Selection {
        final ServerProfiles.Profile owner = ServerProfiles.current();
        final LocalLibrary library;
        final String user;

        Selection(PlaybackService service) {
            library = service.activeLibrary();
            user = library == service.mediaServerLibrary ? account(service) : null;
        }

        boolean current(PlaybackService service) {
            return owner.active() && !owner.media.leaving && service != null && library == service.activeLibrary()
                    && (user == null || (!user.isEmpty() && user.equals(account(service))));
        }

        List<TidalClient.Track> recommendations(List<TidalClient.Track> tracks, Set<Long> occupied) {
            if (user == null) return tracks;
            return CloudVersions.recommendations(library.versionSearch(), owner.media.feedback, tracks,
                    occupied, System.currentTimeMillis() / 1000L);
        }

        boolean allows(TidalClient.Track track) {
            return user == null || !owner.media.feedback.excluded(track.id, System.currentTimeMillis() / 1000L);
        }

        AutoDj.Signals signals(Context context) {
            if (user == null) return ListeningStats.signals(ListeningLog.get(context).entries(),
                    System.currentTimeMillis(), java.util.TimeZone.getDefault());
            // The phone's offline log is device-local. Cloud recommendations must not
            // learn from another account that previously used this phone.
            Set<Long> hearts = new java.util.HashSet<>();
            for (TidalClient.Track t : library.search("", CloudPlaylists.LIKES)) hearts.add(t.id);
            return track -> hearts.contains(track.id) ? 1.0 : 0.0;
        }
    }

    /** Provenance is scoped to a recommendation card, never stored on a shared catalogue track. */
    static final class Origin {
        final String section, bucket, batch;
        private Origin(String section, String bucket, String batch) {
            this.section = section;
            this.bucket = bucket;
            this.batch = batch;
        }

        static Origin parse(JSONObject row, String expectedBatch) {
            String section = row.optString("recSection"), bucket = row.optString("recBucket");
            String batch = row.optString("recBatch");
            if (!batch.equals(expectedBatch) || !batch.matches("[a-zA-Z0-9_-]{1,128}")
                    || !section.matches("[a-zA-Z0-9_-]{1,48}")
                    || !("familiar".equals(bucket) || "rediscover".equals(bucket) || "explore".equals(bucket)))
                return null;
            return new Origin(section, bucket, batch);
        }

        void attach(JSONObject body) throws Exception {
            body.put("recSection", section).put("recBucket", bucket).put("recBatch", batch);
        }
    }

    /** Playback may be shuffled or extended. Only tracks from the selected list inherit attribution. */
    static final class RecommendationQueue {
        private final ServerProfiles.Profile owner = ServerProfiles.current();
        private final String user;
        private final IdentityHashMap<TidalClient.Track, Origin> rows = new IdentityHashMap<>();

        RecommendationQueue(String user, Shelf shelf, List<TidalClient.Track> tracks) {
            this.user = user;
            for (TidalClient.Track t : tracks) {
                Origin origin = shelf.origins.get(t);
                if (origin != null) rows.put(t, origin);
            }
        }

        Origin find(String account, TidalClient.Track track) {
            return owner.active() && owner == ServerProfiles.current() && !user.isEmpty() && user.equals(account)
                    ? rows.get(track) : null;
        }
    }

    static final class Shelf {
        final List<TidalClient.Track> tracks = new ArrayList<>();
        final List<String> reasons = new ArrayList<>();
        final Map<TidalClient.Track, Origin> origins = new IdentityHashMap<>();
        // New shelves report their real name on screen, but playback must echo
        // the compatible recSection assigned to each individual track.
        final String exposureSection;
        Shelf(String section) { exposureSection = section; }
    }

    static final class Home {
        final Set<Long> favorites;
        final Feedback feedback;
        final String revision;
        final CloudVersionSearch versions;
        final RecommendationTuning tuning, effective;
        final RadioSession.Defaults radio;
        DeepProfile.Scene scene;
        final SoundProfile sound;
        final Shelf soundGems;
        final boolean dnaSupported;
        final Map<Long, String> enhancedTags = new HashMap<>();
        final Map<Long, SoundProfile.Recording> recordings = new HashMap<>();
        final long learningResetVersion;
        final boolean learning;
        final String batch;
        final String[] smartKeys;
        final boolean personalSyncSupported;
        final String[] smartTitles;
        final Shelf mix, frequent, liked, rediscover, recent, familiar, explore;
        final Map<String, Shelf> lists = new HashMap<>();
        final int excludedCount;
        final boolean extended;

        Home(JSONObject data, LocalLibrary library) throws Exception {
            this(data, library, "");
        }

        Home(JSONObject data, LocalLibrary library, String section) throws Exception {
            revision = data.optString("personalRevision");
            versions = CloudVersions.snapshot(data);
            tuning = RecommendationTuning.from(data);
            personalSyncSupported = data.optBoolean("personalSyncSupported");
            learning = data.optBoolean("learningSupported");
            learningResetVersion = data.optLong("learningResetVersion", -1);
            radio = data.optBoolean("radioSupported") ? RadioSession.Defaults.parse(data) : null;
            scene = learning ? DeepProfile.Scene.home(data) : null;
            sound = learning ? SoundProfile.parse(data) : null;
            dnaSupported = learning && data.optBoolean("dnaSupported");
            batch = learning ? data.optString("batchId") : "";
            effective = tuning == null || !learning ? tuning : tuning.effective(data);
            String[] legacy = data.optJSONArray("memories") == null
                    ? java.util.Arrays.copyOf(SMART_TITLES, SMART_TITLES.length - 1) : SMART_TITLES;
            smartTitles = dnaSupported ? prepend(DNA_TITLES, legacy)
                    : learning ? prepend(LEARNING_TITLES, legacy) : legacy;
            smartKeys = dnaSupported ? prepend(DNA_KEYS, SMART_KEYS)
                    : learning ? prepend(LEARNING_KEYS, SMART_KEYS) : SMART_KEYS;
            data.getJSONArray("archiveIds"); // Never erase local preferences on a partial response.
            feedback = new Feedback(data);
            favorites = ids(data.getJSONArray("favoriteIds"));
            favorites.removeAll(feedback.archived);
            mix = tracks(data.getJSONArray("mix"), library, true);
            frequent = tracks(data.getJSONArray("frequent"), library, true);
            liked = tracks(data.getJSONArray("favorites"), library, false);
            rediscover = tracks(data.getJSONArray("rediscover"), library, true);
            recent = tracks(data.getJSONArray("recent"), library, false);
            extended = data.has("familiar") && data.has("explore");
            familiar = tracks(data.optJSONArray("familiar"), library, true);
            explore = tracks(data.optJSONArray("explore"), library, true);
            soundGems = tracks(sound == null ? null : data.optJSONArray("soundGems"), library, true, "soundGems");
            for (String key : smartKeys) {
                boolean selected = "fromTrack".equals(key) && key.equals(section) && data.has("tracks");
                lists.put(key, tracks(data.optJSONArray(selected ? "tracks" : key), library, true, key));
            }
            if (dnaSupported && "dnaGroup".equals(section))
                lists.put("dnaGroup", tracks(data.getJSONArray("tracks"), library, true, "dnaGroup"));
            boolean manage = "excluded".equals(section) && data.has("tracks");
            lists.put("excluded", tracks(data.optJSONArray(manage ? "tracks" : "excluded"), library, false));
            JSONObject counts = data.optJSONObject("counts");
            excludedCount = manage ? data.optInt("total", 0) : counts == null ? 0 : counts.optInt("excluded");
        }

        /** Upgrades add lists before the daily mix. Keep the selected section by name. */
        int selectionFrom(Home previous, int index) {
            if (previous == null || index < 0 || index >= previous.smartTitles.length) return 0;
            String wanted = previous.smartKeys[index];
            for (int i = 0; i < smartTitles.length; i++) if (wanted.equals(smartKeys[i])) return i;
            return 0;
        }

        private Shelf tracks(JSONArray rows, LocalLibrary library, boolean recommended) throws Exception {
            return tracks(rows, library, recommended, "");
        }

        private Shelf tracks(JSONArray rows, LocalLibrary library, boolean recommended, String section) throws Exception {
            Shelf result = new Shelf(dnaSupported ? section : "");
            if (rows == null) return result;
            Set<Long> seen = new LinkedHashSet<>();
            long now = System.currentTimeMillis() / 1000L;
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                long id = row == null ? 0 : row.optLong("id");
                if (id >= 0 || !seen.add(id) || (recommended && feedback.excluded(id, now))) continue;
                TidalClient.Track track = library == null ? null : library.trackOrNull(id);
                // A new track can reach the feed before the next mobile catalogue delta.
                if (track == null) track = fromServer(row);
                if (!cloudTrack(track)) continue;
                if (sound != null) {
                    SoundProfile.Recording recording = SoundProfile.Recording.parse(id, row.optJSONObject("sound"));
                    if (recording != null) recordings.put(id, recording);
                }
                if (dnaSupported) {
                    String tags = MusicDna.tags(row);
                    if (!tags.isEmpty()) enhancedTags.put(id, tags);
                }
                result.tracks.add(track);
                result.reasons.add(row.optString("reason").trim());
                if (learning && recommended) {
                    Origin origin = Origin.parse(row, batch);
                    if (origin != null) result.origins.put(track, origin);
                }
            }
            return result;
        }
    }

    private static String[] prepend(String[] first, String[] other) {
        String[] list = java.util.Arrays.copyOf(first, first.length + other.length);
        System.arraycopy(other, 0, list, first.length, other.length);
        return list;
    }

    private static final String[] LEARNING_KEYS = {"now", "rising", "forYou", "fromTrack"};
    private static final String[] LEARNING_TITLES = {"此刻想听", "最近迷上了", "你可能会爱上", "从这首歌出发"};
    private static final String[] DNA_KEYS = {"now", "rising", "forYou", "fromTrack", "potential",
            "missed", "years", "newVoices", "secondChance"};
    private static final String[] DNA_TITLES = {"此刻想听", "最近越来越喜欢", "你可能会爱上", "从这首歌出发",
            "你的潜在最爱", "你可能错过的好歌", "那些年你很喜欢的歌", "同样感觉，不同歌手", "值得再听一次"};
    static final String[] SMART_KEYS = {"daily", "repeat", "gems", "newPicks", "night", "hifi", "oldAlbums", "memories"};
    static final String[] SMART_TITLES = {"每日私人精选", "最近单曲循环", "曲库宝藏", "最近入库值得听",
            "深夜聆听", "私人 Hi-Fi 精选", "好久没听的专辑", "智能重温"};

    static List<List<TidalClient.Track>> albumGroups(Shelf shelf) {
        List<List<TidalClient.Track>> albums = new ArrayList<>();
        String last = null;
        for (TidalClient.Track song : shelf.tracks) {
            String key = AutoDj.norm(song.album) + "\n" + AutoDj.norm(AutoDj.albumArtist(song));
            if (!key.equals(last)) albums.add(new ArrayList<>());
            albums.get(albums.size() - 1).add(song);
            last = key;
        }
        return albums;
    }

    static TidalClient.Track fromServer(JSONObject row) throws Exception {
        long id = row.getLong("id");
        String base = ServerProfiles.origin();
        String cover = row.optString("cover");
        if (cover.startsWith("/")) cover = base + cover;
        JSONObject payload = new JSONObject().put("id", id).put("title", row.optString("title", "未知曲目"))
                .put("webdav_url", base + "/api/stream/" + id)
                .put("codec", row.optString("audioFormat"))
                .put("album_artist", row.optString("albumArtist"))
                .put("artist", new JSONObject().put("name", row.optString("artist")))
                .put("album", new JSONObject().put("title", row.optString("album")).put("cover", cover));
        for (String field : new String[]{"codec", "duration", "classical", "bitDepth", "sampleRate", "lossless",
                "genre", "composer", "work", "part", "conductor", "ensemble", "year"})
            if (row.has(field)) payload.put(field, row.opt(field));
        return new TidalClient.Track(payload);
    }

    /** A single identifier survives checkpoints, pauses and network retries. */
    static final class Play {
        final ServerProfiles.Profile owner = ServerProfiles.current();
        final String user;
        final long id, at;
        final String playId = UUID.randomUUID().toString();
        final String intent;
        long submitted;
        final Origin origin;
        boolean ended, skipped, endSubmitted;

        Play(String user, long id, long startMillis) { this(user, id, startMillis, ""); }

        Play(String user, long id, long startMillis, String intent) {
            this(user, id, startMillis, intent, null);
        }

        Play(String user, long id, long startMillis, String intent, Origin origin) {
            this.origin = origin;
            this.user = user;
            this.id = id;
            this.at = startMillis / 1000L;
            this.intent = intent;
        }

        JSONObject event(long playedMs, String device) throws Exception {
            JSONObject body = new JSONObject().put("op", "listening-stats").put("action", "record")
                    .put("trackId", id).put("playedMs", playedMs).put("device", device)
                    .put("playedAt", at).put("playId", playId).put("utcOffset", offsetMinutes(at * 1000));
            if (!intent.isEmpty()) body.put("intent", intent);
            if (ended) body.put("ended", true);
            else if (skipped) body.put("endReason", "skip");
            if (origin != null) origin.attach(body);
            return body;
        }

        boolean shouldSend(long playedMs, long durationSec, boolean checkpoint) {
            if (playedMs < submitted || playedMs < (skipped ? 1L : ListeningLog.MIN_PLAY_SECONDS * 1000L)) return false;
            if (playedMs == submitted) return (ended || skipped) && !endSubmitted;
            // Keep the first checkpoint for older servers. Long recordings get another
            // update when they cross the learning threshold, even within the normal minute.
            long threshold = Math.max(30_000L, Math.min(1200L, durationSec) * 100L);
            boolean crossed = submitted < threshold && playedMs >= threshold;
            return !checkpoint || (PlaybackService.shouldReportCloudPlay(playedMs / 1000L, durationSec)
                    && (submitted == 0 || submitted < 30_000L || crossed || playedMs - submitted >= 60_000L));
        }

        void report(Context context, long playedMs, long durationSec, boolean checkpoint) {
            if (!shouldSend(playedMs, durationSec, checkpoint) || owner != ServerProfiles.current()
                    || user.isEmpty() || !user.equals(account(context))) return;
            String device = android.os.Build.MODEL;
            try {
                String value = event(playedMs, device == null || device.isEmpty() ? "Android" : device).toString();
                SharedPreferences pending = outbox(context, user);
                synchronized (LOCK) {
                    pending.edit().putString(playId, value).apply();
                }
                submitted = playedMs;
                endSubmitted = ended || skipped;
                retry(context);
            } catch (Exception ignored) { }
        }
    }

    static String storageKey(String origin, String user) {
        return "listening_outbox_" + UUID.nameUUIDFromBytes((origin + "\n" + user).getBytes(StandardCharsets.UTF_8));
    }

    private static SharedPreferences outbox(Context context, String user) {
        return context.getSharedPreferences(storageKey(ServerProfiles.origin(), user), Context.MODE_PRIVATE);
    }

    private static final Object LOCK = new Object();
    private static final ExecutorService SENDER = Executors.newSingleThreadExecutor();

    static void retry(Context context) {
        String user = account(context);
        if (user.isEmpty()) return;
        Context app = context.getApplicationContext();
        SENDER.execute(ServerProfiles.scoped(() -> {
            if (!user.equals(account(app))) return;
            SharedPreferences pending = outbox(app, user);
            for (Map.Entry<String, ?> item : pending.getAll().entrySet()) {
                try {
                    request(app, user, new JSONObject((String) item.getValue()));
                } catch (MediaServerClient.ControlFailure failure) {
                    // A deleted track must not block the remaining queue indefinitely.
                    if (failure.status != 404 && failure.status != 400) return;
                } catch (Exception offline) {
                    return; // Retry on reconnect, foregrounding, or the next verified play.
                }
                // Do not delete a newer checkpoint that arrived during the request.
                synchronized (LOCK) {
                    if (item.getValue().equals(pending.getString(item.getKey(), "")))
                        pending.edit().remove(item.getKey()).apply();
                }
            }
        }));
    }
}
