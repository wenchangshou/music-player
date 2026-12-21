package com.tidalgui.player;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONObject;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Resolves any local, TIDAL, Qobuz, SMB, WebDAV or remote track to its corresponding NetEase song
 * so {@link NeteaseCommentsDialog} can display NetEase hot and latest comments universally.
 */
final class NeteaseCommentMatcher {
    private static final String PREFS = "netease_comment_map";
    private static final int MAX_CACHED_ENTRIES = 400;

    private static final Pattern EDITION_SUFFIX = Pattern.compile(
            "(?i)\\s*([(\\[（【][^)\\]）】]*(remaster|deluxe|anniversary|edition|version|explicit|clean|"
                    + "bonus|mono|stereo|digital|母带|重制|纪念|豪华|版)[^)\\]）】]*[)\\]）】]"
                    + "|-\\s*(remaster(ed)?(\\s+\\d{4})?|album version|single version|explicit)).*$");
    private static final Pattern BACKING_TRACK = Pattern.compile(
            "(?i)(伴奏|纯音乐版|karaoke|カラオケ|\\binstrumental\\b|\\bbacking track\\b)");
    private static final Pattern LIVE_TAG = Pattern.compile(
            "(?i)(\\blive\\b|现场|演唱会|音乐会|\\bconcert\\b)");
    private static final Pattern CJK = Pattern.compile("[\\u4e00-\\u9fff]");

    static final class Target {
        final String title;
        final String artist;
        final String album;
        final String composer;
        final long durationSec;
        /** Positive NetEase catalogue ID when the track itself is already from NetEase; 0 otherwise. */
        final long directNeteaseId;

        Target(String title, String artist, String album, String composer, long durationSec, long directNeteaseId) {
            this.title = title == null ? "" : title.trim();
            this.artist = artist == null ? "" : artist.trim();
            this.album = album == null ? "" : album.trim();
            this.composer = composer == null ? "" : composer.trim();
            this.durationSec = Math.max(0L, durationSec);
            this.directNeteaseId = directNeteaseId;
        }

        static Target fromTrack(TidalClient.Track track) {
            if (track == null) return new Target("", "", "", "", 0, 0);
            if (track.isNetease()) {
                return new Target(track.origTitle(), track.origArtist(), track.origAlbum(), "",
                        DownloadTasks.length(track), track.id);
            }
            ClassicalMeta.NowPlayingInfo np = ClassicalMeta.nowPlayingInfo(track);
            String cleanTitle = DownloadTasks.fileTitle(track.origTitle());
            String composer = np.classical ? np.composer : track.payload.optString("composer", "");
            return new Target(cleanTitle, track.origArtist(), track.origAlbum(), composer,
                    DownloadTasks.length(track), 0);
        }

        static Target fromRemoteJson(JSONObject obj) {
            if (obj == null) return new Target("", "", "", "", 0, 0);
            long id = obj.optLong("id");
            long neteaseId = NeteaseClient.owns(id) ? id : 0;
            String origT = obj.optString("origTitle", obj.optString("orig_title", "")).trim();
            String origA = obj.optString("origArtist", obj.optString("orig_artist", "")).trim();
            String origAlb = obj.optString("origAlbum", obj.optString("orig_album", "")).trim();
            return new Target(
                    DownloadTasks.fileTitle(origT.isEmpty() ? obj.optString("title") : origT),
                    origA.isEmpty() ? obj.optString("artist") : origA,
                    origAlb.isEmpty() ? obj.optString("album") : origAlb,
                    "",
                    Math.max(0L, obj.optLong("duration")),
                    neteaseId);
        }

        static Target fromRemotePlaying(RemoteDevices.Track track, long durationMs) {
            if (track == null) return new Target("", "", "", "", 0, 0);
            long neteaseId = 0;
            if ("网易云".equals(track.source) && track.id > 0) {
                try {
                    neteaseId = NeteaseClient.owns(track.id) ? track.id : NeteaseClient.catalogueId(track.id);
                } catch (Exception ignored) {}
            }
            return new Target(
                    DownloadTasks.fileTitle(track.title),
                    track.artist,
                    track.album,
                    "",
                    Math.max(0L, durationMs / 1000L),
                    neteaseId);
        }

        String defaultQuery() {
            String who = !artist.isEmpty() ? firstArtist(artist) : composer;
            return (title + " " + who).trim();
        }

        String cacheKey() {
            return norm(title) + "|" + norm(firstArtist(artist)) + "|" + norm(album) + "|" + durationSec;
        }
    }

    static final class ScoredCandidate {
        final TidalClient.Track track;
        final int score;
        final boolean confident;

        ScoredCandidate(TidalClient.Track track, int score, boolean confident) {
            this.track = track;
            this.score = score;
            this.confident = confident;
        }
    }

    static final class MatchResult {
        final TidalClient.Track matched;
        final List<ScoredCandidate> candidates;

        MatchResult(TidalClient.Track matched, List<ScoredCandidate> candidates) {
            this.matched = matched;
            this.candidates = candidates;
        }
    }

    private NeteaseCommentMatcher() {}

    /** Looks up a previously matched or user-picked NetEase song from SharedPreferences. */
    static TidalClient.Track loadCached(Context context, Target target) {
        if (context == null || target == null || target.title.isEmpty()) return null;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String raw = prefs.getString(target.cacheKey(), null);
        if (raw == null || raw.isEmpty()) return null;
        try {
            JSONObject obj = new JSONObject(raw);
            long id = obj.optLong("id");
            if (id <= 0) return null;
            JSONObject trackJson = new JSONObject()
                    .put("id", id)
                    .put("title", obj.optString("title"))
                    .put("duration", obj.optLong("duration"))
                    .put("artist", new JSONObject().put("name", obj.optString("artist")))
                    .put("album", new JSONObject().put("title", obj.optString("album")));
            return new TidalClient.Track(trackJson);
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Saves a matched or user-picked NetEase song for instant future comment lookups. */
    static void saveCached(Context context, Target target, TidalClient.Track picked) {
        if (context == null || target == null || picked == null || target.title.isEmpty()) return;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        Map<String, ?> existing = prefs.getAll();
        SharedPreferences.Editor editor = prefs.edit();
        if (existing.size() >= MAX_CACHED_ENTRIES) {
            // Evict oldest arbitrary half only when capacity is exceeded so lookups stay tiny.
            int drop = existing.size() / 2;
            for (String k : existing.keySet()) {
                if (drop-- <= 0) break;
                editor.remove(k);
            }
        }
        try {
            JSONObject saved = new JSONObject()
                    .put("id", picked.id)
                    .put("title", picked.title)
                    .put("artist", picked.artist)
                    .put("album", picked.album)
                    .put("duration", DownloadTasks.length(picked));
            editor.putString(target.cacheKey(), saved.toString()).apply();
        } catch (Exception ignored) {}
    }

    /** Searches NetEase and ranks candidates for {@code target}. Runs on a background thread. */
    static MatchResult resolve(NeteaseClient api, Target target, String overrideQuery) throws Exception {
        String primaryQuery = overrideQuery != null && !overrideQuery.trim().isEmpty()
                ? overrideQuery.trim() : target.defaultQuery();
        if (primaryQuery.isEmpty()) return new MatchResult(null, Collections.emptyList());

        List<TidalClient.Track> raw = new ArrayList<>(api.search(primaryQuery, 0));
        List<ScoredCandidate> ranked = rankCandidates(target, raw);

        // If artist-qualified search missed (e.g. translated foreign artist name or classical orchestra),
        // broaden to title (+ composer if present) and merge unique tracks.
        if (overrideQuery == null && (ranked.isEmpty() || !ranked.get(0).confident) && !target.title.isEmpty()) {
            String fallbackQuery = !target.composer.isEmpty() && !primaryQuery.contains(target.composer)
                    ? (target.title + " " + firstArtist(target.composer)).trim()
                    : target.title;
            if (!fallbackQuery.equalsIgnoreCase(primaryQuery)) {
                try {
                    List<TidalClient.Track> extra = api.search(fallbackQuery, 0);
                    java.util.Set<Long> seen = new java.util.HashSet<>();
                    for (TidalClient.Track t : raw) seen.add(t.id);
                    for (TidalClient.Track t : extra) {
                        if (seen.add(t.id)) raw.add(t);
                    }
                    ranked = rankCandidates(target, raw);
                } catch (Exception ignored) {}
            }
        }

        TidalClient.Track best = !ranked.isEmpty() && ranked.get(0).confident ? ranked.get(0).track : null;
        return new MatchResult(best, ranked);
    }

    static List<ScoredCandidate> rankCandidates(Target target, List<TidalClient.Track> candidates) {
        if (candidates == null || candidates.isEmpty()) return Collections.emptyList();
        List<ScoredCandidate> list = new ArrayList<>(candidates.size());
        for (int i = 0; i < candidates.size(); i++) {
            TidalClient.Track cand = candidates.get(i);
            ScoredCandidate scored = scoreCandidate(target, cand, i);
            list.add(scored);
        }
        Collections.sort(list, Comparator.comparingInt((ScoredCandidate c) -> c.score).reversed());
        return list;
    }

    static ScoredCandidate scoreCandidate(Target target, TidalClient.Track cand, int searchRank) {
        String tTitleNorm = norm(target.title);
        String cTitleNorm = norm(cand.title);
        String tTitleBase = norm(stripEdition(target.title));
        String cTitleBase = norm(stripEdition(cand.title));

        int titleScore = 0;
        if (!tTitleNorm.isEmpty() && tTitleNorm.equals(cTitleNorm)) {
            titleScore = 100;
        } else if (!tTitleBase.isEmpty() && tTitleBase.equals(cTitleBase)) {
            titleScore = 88;
        } else if (!tTitleBase.isEmpty() && !cTitleBase.isEmpty()
                && Math.min(tTitleBase.length(), cTitleBase.length()) >= 2
                && (cTitleBase.contains(tTitleBase) || tTitleBase.contains(cTitleBase))) {
            titleScore = 58;
        }

        int artistScore = 0;
        String tFirstArtist = norm(firstArtist(target.artist));
        String cFirstArtist = norm(firstArtist(cand.artist));
        String cAllArtist = norm(cand.artist);
        String tComposer = norm(firstArtist(target.composer));
        if (!tFirstArtist.isEmpty() && tFirstArtist.equals(cFirstArtist)) {
            artistScore = 60;
        } else if (!tFirstArtist.isEmpty() && (!cAllArtist.isEmpty()
                && (cAllArtist.contains(tFirstArtist) || tFirstArtist.contains(cFirstArtist)))) {
            artistScore = 42;
        } else if (!tComposer.isEmpty() && !cAllArtist.isEmpty() && cAllArtist.contains(tComposer)) {
            artistScore = 36;
        }

        int albumScore = 0;
        String tAlbum = norm(stripEdition(target.album));
        String cAlbum = norm(stripEdition(cand.album));
        if (!tAlbum.isEmpty() && !cAlbum.isEmpty() && (tAlbum.equals(cAlbum) || cAlbum.contains(tAlbum) || tAlbum.contains(cAlbum))) {
            albumScore = 28;
        }

        int durationScore = 0;
        long candDur = DownloadTasks.length(cand);
        long durDiff = (target.durationSec > 0 && candDur > 0) ? Math.abs(target.durationSec - candDur) : -1;
        if (durDiff >= 0) {
            if (durDiff <= 3) durationScore = 26;
            else if (durDiff <= 8) durationScore = 12;
            else if (durDiff > 30) durationScore = -28;
        }

        int versionAdjust = 0;
        boolean targetBacking = BACKING_TRACK.matcher(target.title).find();
        boolean candBacking = BACKING_TRACK.matcher(cand.title).find();
        if (!targetBacking && candBacking) versionAdjust -= 120;

        boolean targetLive = LIVE_TAG.matcher(target.title + " " + target.album).find();
        boolean candLive = LIVE_TAG.matcher(cand.title + " " + cand.album).find();
        if (!targetLive && candLive) versionAdjust -= 16;

        // Slight tie-breaker favoring NetEase's top search order among otherwise equal tracks.
        int rankBonus = Math.max(0, 6 - searchRank);
        int total = titleScore + artistScore + albumScore + durationScore + versionAdjust + rankBonus;

        // Prevent short generic titles (e.g. "Intro", "Home") from auto-matching an unrelated artist.
        boolean distinctiveTitle = countCjk(tTitleBase) >= 4 || tTitleBase.length() >= 10;
        boolean corroborated = artistScore > 0 || albumScore > 0 || (durDiff >= 0 && durDiff <= 4) || distinctiveTitle;
        boolean confident = titleScore >= 58 && corroborated && total >= 82;

        return new ScoredCandidate(cand, total, confident);
    }

    private static String stripEdition(String value) {
        if (value == null) return "";
        return EDITION_SUFFIX.matcher(value.trim()).replaceFirst("").trim();
    }

    private static String firstArtist(String artist) {
        if (artist == null) return "";
        return artist.split("\\s*(,|;|&|/|、|，| feat\\.? | ft\\.? )\\s*", 2)[0].trim();
    }

    static String norm(String value) {
        if (value == null || value.isEmpty()) return "";
        String simplified = LyricsFill.simplified(value);
        String nfkc = Normalizer.normalize(simplified, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return nfkc.replaceAll("[\\s\\p{Punct}·・—–‘’“”「」『』《》（）【】]+", "");
    }

    private static int countCjk(String text) {
        int n = 0;
        java.util.regex.Matcher m = CJK.matcher(text);
        while (m.find()) n++;
        return n;
    }
}
