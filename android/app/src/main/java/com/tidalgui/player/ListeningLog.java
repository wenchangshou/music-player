package com.tidalgui.player;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 本地聆听记录：每次播放一首歌（换歌或停止时）记一行 JSON，保存在本机私有目录，完全离线。
 * 推荐、续播与「我的聆听」都基于它；不上传任何地方。
 */
final class ListeningLog {
    /** Shorter plays are loading noise or accidental taps, not listening. */
    static final long MIN_PLAY_SECONDS = 3;
    private static final long KEEP_DAYS = 400;
    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor();

    static final class Entry {
        final long at;          // start, epoch millis
        final long id;
        final String title, artist, album, albumArtist, genre, kind;
        final long played;      // seconds actually playing
        final long duration;    // seconds, 0 when unknown
        final boolean skipped, completed;

        Entry(long at, long id, String title, String artist, String album, String albumArtist, String genre,
              String kind, long played, long duration) {
            this.at = at;
            this.id = id;
            this.title = title;
            this.artist = artist;
            this.album = album;
            this.albumArtist = albumArtist;
            this.genre = genre;
            this.kind = kind;
            this.played = played;
            this.duration = duration;
            this.completed = duration > 0 && played >= duration * 0.8;
            // Left early: within 30 s, or before half of a short track.
            this.skipped = !completed && duration >= 60 && played < Math.min(30, duration / 2);
        }

        String albumKey() {
            return AutoDj.norm(album) + "|" + AutoDj.norm(albumArtist.isEmpty() ? artist : albumArtist);
        }

        JSONObject json() throws JSONException {
            return new JSONObject().put("t", at).put("id", id).put("ti", title).put("ar", artist).put("al", album)
                    .put("aa", albumArtist).put("g", genre).put("k", kind).put("p", played).put("d", duration);
        }

        static Entry parse(String line) {
            try {
                JSONObject o = new JSONObject(line);
                return new Entry(o.getLong("t"), o.getLong("id"), o.optString("ti"), o.optString("ar"), o.optString("al"),
                        o.optString("aa"), o.optString("g"), o.optString("k"), o.optLong("p"), o.optLong("d"));
            } catch (JSONException broken) {
                return null;
            }
        }

        static Entry of(TidalClient.Track track, long at, long played, long duration) {
            String kind = track.isLocal() ? "local" : track.isWebdav() ? "webdav" : track.isSmb() ? "smb"
                    : track.isNetease() ? "netease" : "tidal";
            return new Entry(at, track.id, track.title, track.artist, track.album,
                    track.payload.optString("album_artist"), track.payload.optString("genre"), kind, played, duration);
        }
    }

    /** Tracks one play of the current song: playing time only, pauses excluded. Main thread. */
    static final class Session {
        TidalClient.Track track;
        long startedAt;
        long playedMs;
        long playingSince = -1;
        long durationMs;

        void playing(boolean on, long durationMsNow) {
            long now = android.os.SystemClock.elapsedRealtime();
            if (durationMsNow > 0) durationMs = durationMsNow;
            if (on && playingSince < 0) playingSince = now;
            if (!on && playingSince >= 0) {
                playedMs += now - playingSince;
                playingSince = -1;
            }
        }

        /** Ends the play of the previous song when another becomes current; returns its entry, if any. */
        Entry switchTo(TidalClient.Track next, boolean playingNow) {
            Entry done = finish();
            track = next;
            startedAt = System.currentTimeMillis();
            playedMs = 0;
            durationMs = 0;
            playingSince = playingNow ? android.os.SystemClock.elapsedRealtime() : -1;
            return done;
        }

        Entry finish() {
            if (track == null) return null;
            if (playingSince >= 0) {
                long now = android.os.SystemClock.elapsedRealtime();
                playedMs += now - playingSince;
                playingSince = now;
            }
            long played = playedMs / 1000;
            long duration = durationMs > 0 ? durationMs / 1000 : DownloadTasks.length(track);
            Entry entry = played >= MIN_PLAY_SECONDS ? Entry.of(track, startedAt, played, duration) : null;
            track = null;
            return entry;
        }
    }

    private final File file;
    private List<Entry> entries;

    private ListeningLog(Context context) {
        File dir = new File(context.getFilesDir(), ServerProfiles.key("listening"));
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        file = new File(dir, "log.jsonl");
    }

    static synchronized ListeningLog get(Context context) {
        ServerProfiles.Profile profile = ServerProfiles.current();
        if (profile.listening == null) profile.listening = new ListeningLog(context.getApplicationContext());
        return profile.listening;
    }

    /** All entries, oldest first (loaded once, then kept in memory). */
    synchronized List<Entry> entries() {
        if (entries == null) {
            entries = new ArrayList<>();
            long cutoff = System.currentTimeMillis() - KEEP_DAYS * 86_400_000L;
            boolean stale = false;
            if (file.isFile()) {
                // FileReader(File, Charset) needs Android 13; this works on every version.
                try (BufferedReader in = new BufferedReader(new java.io.InputStreamReader(
                        new java.io.FileInputStream(file), StandardCharsets.UTF_8))) {
                    for (String line; (line = in.readLine()) != null; ) {
                        Entry entry = Entry.parse(line);
                        if (entry == null || entry.at < cutoff) stale = true;
                        else entries.add(entry);
                    }
                } catch (IOException ignored) {
                    // An unreadable log only means fewer personal suggestions.
                }
            }
            if (stale) rewrite(new ArrayList<>(entries));
        }
        return Collections.unmodifiableList(new ArrayList<>(entries));
    }

    synchronized int size() {
        return entries().size();
    }

    /** Entry count if already in memory, else -1 (never reads the disk). */
    synchronized int sizeIfLoaded() {
        return entries == null ? -1 : entries.size();
    }

    void record(Entry entry) {
        if (entry == null) return;
        // Not loaded yet: just append to the file (no disk read on the main thread); it is read in full later.
        synchronized (this) {
            if (entries != null) entries.add(entry);
        }
        WRITER.execute(() -> {
            try (FileOutputStream out = new FileOutputStream(file, true)) {
                out.write((entry.json().toString() + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (IOException | JSONException ignored) {
                // Losing one entry is harmless.
            }
        });
    }

    private void rewrite(List<Entry> keep) {
        WRITER.execute(() -> {
            File tmp = new File(file.getPath() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                for (Entry entry : keep) out.write((entry.json().toString() + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (IOException | JSONException error) {
                return;
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(file);
        });
    }
}
