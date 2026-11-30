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
import java.util.Map;

/**
 * LRCLIB (lrclib.net), a free, open lyrics database: synced LRC lyrics by title, artist and length,
 * with no account or key. Strong on Western, Japanese and Korean music, where NetEase is thin.
 * Searches return the lyrics too, so the last results are kept and picking one needs no second call.
 */
final class LrcLib {
    static final String SOURCE = "LRCLIB";
    private static final String BASE = "https://lrclib.net/api/";
    // LRCLIB asks clients to name themselves; nothing about the user is sent.
    private static final String AGENT = "ListeningRoom/" + BuildConfig.VERSION_NAME + " (Android music player)";
    private static final int KEEP = 40;
    private static final Map<Long, JSONObject> SEEN = new LinkedHashMap<Long, JSONObject>(KEEP, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, JSONObject> eldest) {
            return size() > KEEP;
        }
    };

    private LrcLib() {
    }

    /** Songs with lyrics for this title and artist, or for both as one query when that finds none. */
    static List<TidalClient.Track> search(String title, String artist) throws Exception {
        JSONArray found = new JSONArray();
        if (!title.isEmpty() && !artist.isEmpty()) {
            found = array("search?track_name=" + Uri.encode(title) + "&artist_name=" + Uri.encode(artist));
        }
        if (found.length() == 0) found = array("search?q=" + Uri.encode((title + " " + artist).trim()));
        List<TidalClient.Track> songs = new ArrayList<>();
        for (int i = 0; i < found.length() && songs.size() < 10; i++) {
            JSONObject item = found.optJSONObject(i);
            if (item == null || item.optBoolean("instrumental") || item.optLong("id") <= 0) continue;
            remember(item);
            songs.add(track(item));
        }
        return songs;
    }

    /** {"synced": LRC or "", "plain": text or ""} of one LRCLIB entry. */
    static JSONObject lyrics(long id) throws Exception {
        JSONObject item;
        synchronized (SEEN) {
            item = SEEN.get(id);
        }
        if (item == null) {
            item = new JSONObject(get("get/" + id));
            remember(item);
        }
        return new JSONObject().put("synced", text(item, "syncedLyrics")).put("plain", text(item, "plainLyrics"));
    }

    private static String text(JSONObject item, String key) {
        return item.isNull(key) ? "" : item.optString(key);
    }

    private static void remember(JSONObject item) {
        item.remove("lyricsfile");
        synchronized (SEEN) {
            SEEN.put(item.optLong("id"), item);
        }
    }

    private static TidalClient.Track track(JSONObject item) throws Exception {
        return new TidalClient.Track(new JSONObject()
                .put("id", item.getLong("id"))
                .put("title", item.optString("trackName", item.optString("name")))
                .put("artist", new JSONObject().put("name", item.optString("artistName")))
                .put("album", new JSONObject().put("title", item.optString("albumName")))
                .put("duration", Math.round(item.optDouble("duration", 0))));
    }

    private static JSONArray array(String path) throws Exception {
        return new JSONArray(get(path));
    }

    private static String get(String path) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) PlayerNetwork.open(new URI(BASE + path).toURL());
        try {
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(15000);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", AGENT);
            int status = connection.getResponseCode();
            if (status == 404) throw new IOException("LRCLIB 没有这首歌的歌词");
            if (status != 200) throw new IOException("LRCLIB HTTP " + status);
            try (InputStream input = connection.getInputStream()) {
                return TidalClient.readText(input, 4 * 1024 * 1024);
            }
        } finally {
            connection.disconnect();
        }
    }
}
