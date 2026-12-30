package com.tidalgui.player;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Shared selection and wire format for phone, server and playback-device downloads. */
final class DownloadRequest {
    private DownloadRequest() {}

    static String source(TidalClient.Collection item) {
        return item.isNetease() ? "netease" : item.isQobuz() ? "qobuz" : "tidal";
    }

    static JSONObject collection(TidalClient.Collection item) throws JSONException {
        return new JSONObject().put("source", source(item)).put("title", item.title)
                .put(item.kind == TidalClient.Collection.Kind.PLAYLIST ? "playlist" : "album", item.id);
    }

    /** A mixed song batch can require more than the one platform named in "source". */
    static Set<SearchSource> sources(JSONObject command) {
        Set<SearchSource> result = java.util.EnumSet.noneOf(SearchSource.class);
        String source = command.optString("source");
        result.add("qobuz".equals(source) ? SearchSource.QOBUZ
                : "netease".equals(source) ? SearchSource.NETEASE : SearchSource.TIDAL);
        if (command.has("netease")) result.add(SearchSource.NETEASE);
        JSONArray ids = command.optJSONArray("ids");
        for (int i = 0; ids != null && i < ids.length(); i++) {
            long id = ids.optLong(i);
            result.add(QobuzClient.owns(id) ? SearchSource.QOBUZ
                    : NeteaseClient.owns(id) ? SearchSource.NETEASE : SearchSource.TIDAL);
        }
        return result;
    }

    static final class Songs {
        final List<TidalClient.Track> tidal = new ArrayList<>(), netease = new ArrayList<>(), qobuz = new ArrayList<>();
        final String title;

        Songs(List<TidalClient.Track> selected) {
            Set<Long> seen = new HashSet<>();
            String first = "";
            for (TidalClient.Track song : selected) {
                if (!DownloadScreens.downloadable(song) || !seen.add(song.id)) continue;
                if (seen.size() == 1) first = song.title;
                if (song.isNetease()) netease.add(song);
                else if (song.isQobuz()) qobuz.add(song);
                else tidal.add(song);
            }
            title = size() == 1 ? "歌曲「" + first + "」" : size() + " 首歌曲";
        }

        int size() { return tidal.size() + netease.size() + qobuz.size(); }

        JSONObject command(DownloadTarget target) throws JSONException, IOException {
            boolean server = target.kind == DownloadTarget.Kind.SERVER;
            if (!server && (tidal.size() > 100 || qobuz.size() > 100 || netease.size() > 100))
                throw new IOException("播放设备每种音源一次最多接收 100 首，请分批选择或改用本机、云端");
            if (!server && !tidal.isEmpty() && !qobuz.isEmpty())
                throw new IOException("播放设备需分开下载 TIDAL 和 Qobuz 歌曲，请分批选择或改用本机、云端");
            JSONObject request = new JSONObject();
            JSONArray ids = new JSONArray();
            for (TidalClient.Track track : tidal) ids.put(track.id);
            for (TidalClient.Track track : qobuz) ids.put(track.id);
            if (ids.length() > 0) request.put("ids", ids);
            if (!netease.isEmpty()) {
                JSONArray details = new JSONArray();
                for (TidalClient.Track track : netease) {
                    // The server catalogue uses flat fields. Never forward device-only payloads or credentials.
                    JSONObject song = new JSONObject().put("id", track.id).put("title", track.title)
                            .put("artist", track.artist).put("album", track.album).put("cover", track.cover)
                            .put("albumId", track.albumId).put("source", "网易云").put("kind", "netease");
                    if (!server) {
                        song.put("album", new JSONObject().put("id", track.albumId)
                                .put("title", track.album).put("cover", track.cover));
                        song.put("artists", new JSONArray().put(new JSONObject()
                                .put("id", track.artistId).put("name", track.artist)));
                    }
                    for (String key : new String[]{"duration", "trackNumber", "volumeNumber", "fee", "maxLevel", "noCopyright"}) {
                        if (track.payload.has(key)) song.put(key, track.payload.get(key));
                    }
                    details.put(song);
                }
                request.put("netease", details);
            }
            return request.put("source", !tidal.isEmpty() ? "tidal" : !qobuz.isEmpty() ? "qobuz" : "netease");
        }
    }

    /** Keep the chosen edition paired with its ID even if an earlier album fails to resolve. */
    static final class Albums {
        final List<TidalClient.Collection> selected = new ArrayList<>();
        final LinkedHashMap<String, AlbumEditions.Edition> editions = new LinkedHashMap<>();
        final int strategy;

        Albums(List<TidalClient.Collection> albums, int strategy) {
            this.strategy = strategy;
            for (TidalClient.Collection album : albums) {
                AlbumEditions.Edition edition = strategy < 0 ? null : AlbumEditions.pickForStrategy(album, strategy);
                TidalClient.Collection choice = edition == null ? album : album.selectEdition(edition);
                if (choice.kind != TidalClient.Collection.Kind.ALBUM || choice.id.trim().isEmpty()
                        || editions.containsKey(choice.id)) continue;
                selected.add(choice);
                editions.put(choice.id, edition);
            }
        }

        int quality() {
            return strategy == AlbumEditions.STRATEGY_LOW ? 1
                    : strategy == AlbumEditions.STRATEGY_HIGH ? 0 : DownloadTasks.HIGHEST;
        }

        JSONObject command(DownloadTarget target, String title) throws JSONException {
            JSONArray items = new JSONArray();
            for (TidalClient.Collection album : selected) {
                AlbumEditions.Edition edition = editions.get(album.id);
                if (edition != null) items.put(new JSONObject().put("id", album.id).put("quality", target.quality(edition)));
                else items.put(album.id);
            }
            JSONObject command = new JSONObject().put("source", source(selected.get(0))).put("albums", items)
                    .put("title", title + " · " + selected.size() + " 张专辑");
            if (strategy >= 0) command.put("quality", target.quality(quality()));
            return command;
        }
    }
}
