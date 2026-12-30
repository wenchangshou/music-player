package com.tidalgui.player;

import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

@androidx.media3.common.util.UnstableApi
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
final class RemoteLibrary {
    interface Dispatcher {
        <T> T run(Callable<T> action) throws Exception;
    }

    static JSONObject execute(PlaybackService player, Dispatcher main, JSONObject input) throws Exception {
        LocalLibrary library = player.localLibrary;
        String action = input.getString("action");
        String name = bounded(input, "playlist", 64);
        int offset = input.optInt("offset", 0);
        if (offset < 0 || offset > 100_000) throw new IOException("分页超出范围");
        String query = bounded(input, "query", 160);
        long id = input.optLong("id");
        switch (action) {
            case "local": {
                String artist = input.optString("artist");
                int category = input.optInt("category", 0);
                String group = input.optString("group");
                String sort = input.optString("sort");
                boolean unfiltered = query.isEmpty() && name.isEmpty() && artist.isEmpty();
                if (unfiltered) {
                    if (category == 1 || (category >= 3 && category <= 6)) {
                        if (group.isEmpty()) {
                            return groupsPage(library.cachedPopularGroups(category), offset)
                                    .put("playlists", new JSONArray(library.playlists()));
                        }
                        List<TidalClient.Track> members = library.cachedPopularGroupMembers(category, group);
                        if (!sort.isEmpty() && !"added".equals(sort)) sortRemoteTracks(members, sort);
                        else if (category == 1) sortAlbum(members);
                        int limit = Math.max(1, Math.min(input.optInt("limit", 50), 500));
                        int start = Math.min(offset, members.size());
                        int end = Math.min(members.size(), start + limit);
                        return page(members.subList(start, end), end < members.size() ? end : -1)
                                .put("total", members.size())
                                .put("playlists", new JSONArray(library.playlists()));
                    }
                    List<TidalClient.Track> sorted = library.cachedRemotePopularSortedTracks(sort);
                    int limit = Math.max(1, Math.min(input.optInt("limit", 50), 500));
                    int start = Math.min(offset, sorted.size());
                    int end = Math.min(sorted.size(), start + limit);
                    return page(sorted.subList(start, end), end < sorted.size() ? end : -1)
                            .put("total", sorted.size())
                            .put("playlists", new JSONArray(library.playlists()));
                }
                List<TidalClient.Track> tracks;
                if (query.isEmpty() && name.isEmpty() && !artist.isEmpty()) {
                    String key = LocalLibrary.nameKey(artist);
                    java.util.LinkedHashMap<Long, TidalClient.Track> byArtist = new java.util.LinkedHashMap<>();
                    for (TidalClient.Track t : library.cachedPopularGroupMembers(3, key)) byArtist.put(t.id, t);
                    for (TidalClient.Track t : library.cachedPopularGroupMembers(4, key)) byArtist.put(t.id, t);
                    tracks = new ArrayList<>(byArtist.values());
                } else {
                    tracks = name.isEmpty() ? library.searchPopular(query) : library.search(query, name);
                    if (!artist.isEmpty()) {
                        String key = LocalLibrary.nameKey(artist);
                        for (int i = tracks.size() - 1; i >= 0; i--) {
                            TidalClient.Track track = tracks.get(i);
                            // Any credited artist or album artist counts ("A~B" belongs to both A and B).
                            boolean match = false;
                            for (int cat = 3; cat <= 4 && !match; cat++) {
                                for (LocalLibrary.LocalGroup g : LocalLibrary.groupsFor(track, cat)) {
                                    if (LocalLibrary.nameKey(g.label).equals(key)) match = true;
                                }
                            }
                            if (!match) tracks.remove(i);
                        }
                    }
                }
                if (category == 1 || (category >= 3 && category <= 6)) {
                    if (group.isEmpty()) return groups(tracks, category, offset)
                            .put("playlists", new JSONArray(library.playlists()));
                    List<TidalClient.Track> members = new ArrayList<>();
                    for (TidalClient.Track track : tracks) {
                        if (LocalLibrary.inGroup(track, group, category)) members.add(track);
                    }
                    tracks = members;
                }
                if (!sort.isEmpty() && !"added".equals(sort)) {
                    sortRemoteTracks(tracks, sort);
                } else if (category == 1 && !group.isEmpty()) {
                    sortAlbum(tracks);
                }
                int limit = Math.max(1, Math.min(input.optInt("limit", 50), 500));
                int start = Math.min(offset, tracks.size());
                int end = Math.min(tracks.size(), start + limit);
                return page(tracks.subList(start, end), end < tracks.size() ? end : -1)
                        .put("total", tracks.size())
                        .put("playlists", new JSONArray(library.playlists()));
            }
            case "classical":
                return classicalResponse(library, input, query, ClassicalRelease.directory(player));
            case "autodj": {
                boolean enabled = input.getBoolean("enabled");
                return main.run(() -> {
                    player.setAutoDj(enabled);
                    return player.remoteSnapshot();
                });
            }
            case "genre-update": {
                JSONObject albumGenres = input.optJSONObject("genres");
                JSONObject trackGenres = input.optJSONObject("tracks");
                int count = library.updateGenres(albumGenres, trackGenres);
                return changed(player, main).put("updated", count);
            }
            case "lyrics-status":
                return LyricsFill.get(player).status();
            case "lyrics-fill": {
                JSONArray chosen = input.optJSONArray("ids");
                List<Long> ids = null;
                if (chosen != null) {
                    if (chosen.length() > 2000) throw new IOException("每次最多 2000 首");
                    ids = new ArrayList<>();
                    for (int i = 0; i < chosen.length(); i++) ids.add(chosen.getLong(i));
                }
                LyricsFill.get(player).start(ids, input.optBoolean("retry"));
                return LyricsFill.get(player).status();
            }
            case "lyrics-stop":
                LyricsFill.get(player).stop();
                return LyricsFill.get(player).status();
            case "lyrics-missing": {
                List<TidalClient.Track> without = new ArrayList<>();
                String term = query.toLowerCase(java.util.Locale.ROOT);
                for (TidalClient.Track track : library.withoutLyrics()) {
                    if (term.isEmpty() || (track.title + " " + track.artist + " " + track.album + " "
                            + track.rawOrigTitle() + " " + track.rawOrigArtist() + " " + track.rawOrigAlbum() + " "
                            + track.payload.optString("orig_names"))
                            .toLowerCase(java.util.Locale.ROOT).contains(term)) without.add(track);
                }
                int start = Math.min(offset, without.size());
                int end = Math.min(without.size(), start + 50);
                return page(without.subList(start, end), end < without.size() ? end : -1).put("total", without.size());
            }
            case "album-notes": {
                TidalClient.Track song = library.track(id);
                String notes = library.albumNotes(song);
                if (notes == null || notes.isEmpty()) notes = AiNotes.cachedNotes(player, song);
                return new JSONObject().put("text", notes == null ? "" : notes);
            }
            case "lyrics-candidates": {
                TidalClient.Track song = library.track(id);
                String customTitle = input.has("title") ? input.optString("title") : null;
                String customArtist = input.has("artist") ? input.optString("artist") : null;
                return new JSONObject().put("candidates",
                        LyricsFill.json(LyricsFill.get(player).candidates(song, customTitle, customArtist)));
            }
            case "lyrics-preview":
                return LyricsFill.get(player).fetch(input.optString("source"), input.getLong("track"));
            case "lyrics-save": {
                TidalClient.Track song = library.track(id);
                JSONObject words = LyricsFill.get(player).fetch(input.optString("source"), input.getLong("track"));
                String text = words.optString("synced");
                if (text.isEmpty() && input.optBoolean("plain")) text = words.optString("plain");
                if (text.trim().isEmpty()) throw new IOException("这个版本没有带时间轴的歌词");
                LyricsFill.get(player).save(song, text);
                return changed(player, main).put("synced", !words.optString("synced").isEmpty());
            }
            case "recent":
                return page(main.run(() -> new ArrayList<>(player.history)), -1);
            case "create":
                if (!library.create(name)) throw new IOException("请输入未使用的歌单名称");
                return changed(player, main);
            case "delete":
                if (name.isEmpty() || !input.optBoolean("confirmed")) throw new IOException("请确认删除歌单");
                library.deletePlaylist(name);
                return changed(player, main);
            case "local-favorite":
                library.toggleLike(library.track(id));
                return changed(player, main);
            case "playlist-add":
                if (!library.playlists().contains(name)) throw new IOException("找不到歌单");
                library.add(name, library.track(id));
                return changed(player, main);
            case "playlist-remove":
                if (name.isEmpty()) throw new IOException("请选择歌单");
                library.track(id);
                library.remove(name, id);
                return changed(player, main);
            case "quality":
                int selected = input.getInt("quality");
                if (selected < 0 || selected >= PlaybackService.QUALITIES.length) throw new IOException("无效音质");
                return main.run(() -> {
                    player.setQuality(selected);
                    return new JSONObject().put("ok", true);
                });
            case "listening-guide": {
                TidalClient.Track track = main.run(player::current);
                if (track == null || track.id != id) throw new IOException("当前歌曲已切换");
                String job = input.optString("job");
                if (!job.isEmpty()) return RemoteAi.result(job);
                if (!input.optBoolean("generate")) {
                    String saved = library.listeningGuide(track);
                    return new JSONObject().put("lyrics", saved == null ? "" : saved)
                            .put("canGenerate", !PureLocal.on() && AiProxy.available(player));
                }
                if (PureLocal.on() || !AiProxy.available(player)) {
                    throw new IOException("请在播放器联网并配置 AI 服务");
                }
                long seconds = DownloadTasks.length(track);
                if (seconds <= 0) seconds = main.run(() -> Math.max(0L, player.player.getDuration() / 1000));
                long total = seconds;
                return RemoteAi.start(() -> {
                    String subtitles = "";
                    if (track.isLocal()) {
                        try {
                            subtitles = LocalMusicFiles.lyrics(player.getContentResolver(), library.latest(track))
                                    .optString("subtitles");
                        } catch (Exception ignored) {}
                    }
                    float[] loudness = track.isLocal() ? GuideEvidence.measure(player, track.localUri) : null;
                    String guide = ListeningGuide.generate(player, track, total, "", GuideEvidence.of(loudness, subtitles));
                    return new JSONObject().put("lyrics", guide).put("canGenerate", true);
                });
            }
            case "lyrics": {
                TidalClient.Track track = main.run(player::current);
                if (track == null || track.id != id) throw new IOException("当前歌曲已切换");
                JSONObject words = track.isLocal()
                        ? LocalMusicFiles.lyrics(player.getContentResolver(), library.latest(track))
                        : PureLocal.on() ? new JSONObject()
                        : track.isWebdav() ? WebDavClient.lyrics(player, track)
                        : track.isSmb() ? SmbClient.lyrics(player, track)
                        : track.isNetease() ? player.netease().lyrics(id)
                        : track.needsTidal() ? account(player, main).lyrics(id) : new JSONObject();
                String lyrics = words.optString("subtitles");
                if (!lyrics.isEmpty()) {
                    // Chinese under foreign lyrics: the kept translation now, a new one for next time.
                    String synced = lyrics;
                    lyrics = LyricTranslation.withCached(player, track, synced);
                    if (LyricTranslation.wanted(player, track, synced)) {
                        new Thread(() -> LyricTranslation.translate(player, track, synced), "lyric-translation").start();
                    }
                }
                if (lyrics.isEmpty()) lyrics = words.optString("lyrics");
                return new JSONObject().put("lyrics", lyrics.substring(0, Math.min(lyrics.length(), 32000)));
            }
            case "song": {
                String mode = input.getString("mode");
                if (!"play".equals(mode) && !"next".equals(mode) && !"add".equals(mode)) throw new IOException("无效播放操作");
                TidalClient.Track track = resolve(player, main, id, input.optJSONObject("track"), null, false);
                return main.run(() -> {
                    if ("play".equals(mode)) player.replaceQueue(Collections.singletonList(track), 0, false);
                    else player.enqueue(track, "next".equals(mode));
                    return player.remoteSnapshot();
                });
            }
            case "play-list": {
                boolean withTracks = input.has("tracks");
                JSONArray entries = input.getJSONArray(withTracks ? "tracks" : "ids");
                if (entries.length() < 1 || entries.length() > 500) throw new IOException("每次可播放 1–500 首歌曲");
                boolean orderedCycle = input.optBoolean("orderedCycle");
                boolean transfer = input.optBoolean("transfer");
                JSONArray ids = orderedCycle && withTracks && input.has("ids") ? input.getJSONArray("ids") : null;
                if (ids != null && ids.length() != entries.length()) throw new IOException("整套曲目数量不一致");
                HashSet<Long> seen = orderedCycle ? new HashSet<>() : null;
                int requested = Math.max(0, Math.min(entries.length() - 1, input.optInt("index", input.optInt("start", 0))));
                Map<Long, TidalClient.Track> known = PureLocal.on(player) ? knownTracks(player, main) : null;
                List<TidalClient.Track> tracks = new ArrayList<>();
                int beforeStart = 0;
                for (int i = 0; i < entries.length(); i++) {
                    JSONObject sent = withTracks ? entries.getJSONObject(i) : null;
                    long trackId = sent == null ? entries.getLong(i) : sent.getLong("id");
                    if (orderedCycle && (!seen.add(trackId) || ids != null && ids.getLong(i) != trackId)) {
                        throw new IOException("整套曲目重复或顺序不一致");
                    }
                    // A cycle needs every movement. Validate before changing the queue or playback modes.
                    boolean transferTrack = transfer && i == requested;
                    TidalClient.Track track = resolve(player, main, trackId, sent, known, !orderedCycle && !transferTrack);
                    if (transferTrack && (track == null || track.id != trackId)) throw new IOException("无法在本机播放转移的歌曲");
                    if (orderedCycle && (track == null || track.id != trackId)) throw new IOException("整套录音缺少乐章");
                    if (track == null) continue;
                    if (i < requested) beforeStart++;
                    tracks.add(track);
                }
                if (tracks.isEmpty()) throw new IOException("未找到可播放曲目");
                int start = Math.min(beforeStart, tracks.size() - 1);
                long position = Math.max(0, input.optLong("position"));
                boolean shuffle = input.optBoolean("shuffle");
                return main.run(() -> {
                    if (orderedCycle) player.playOrderedCycle(tracks);
                    else if (transfer) player.receiveTransfer(tracks, start, position);
                    else {
                        if (!shuffle && player.shuffle) player.toggleShuffle();
                        player.replaceQueue(tracks, start, shuffle, position);
                    }
                    return player.remoteSnapshot();
                });
            }
            default:
                return tidal(player, main, input, action, query, offset, id);
        }
    }

    private static JSONObject tidal(PlaybackService player, Dispatcher main, JSONObject input,
            String action, String query, int offset, long id) throws Exception {
        if (PureLocal.on()) throw new IOException("该设备处于纯本地模式，不使用网络");
        if (action.startsWith("qobuz-")) {
            QobuzClient qobuz = player.qobuz();
            if (!qobuz.signedIn()) throw new IOException("请先在播放器的 Qobuz 首页登录");
            switch (action) {
                case "qobuz-search":
                    if (query.isEmpty()) throw new IOException("请输入搜索内容");
                    return tidalPage(qobuz.search(query, offset), offset);
                case "qobuz-collections": {
                    TidalClient.Collection.Kind kind = TidalClient.Collection.Kind.valueOf(input.getString("kind"));
                    List<TidalClient.Collection> collections = qobuz.collections(query, kind, offset);
                    int rawEst = 0;
                    for (TidalClient.Collection c : collections) rawEst += Math.max(1, c.editions.size());
                    return collections(collections, rawEst >= 40 ? offset + rawEst : -1);
                }
                case "qobuz-collection": {
                    TidalClient.Collection.Kind kind = TidalClient.Collection.Kind.valueOf(input.getString("kind"));
                    String collectionId = qobuzCollection(input);
                    JSONObject data = new JSONObject().put("id", collectionId).put("uuid", collectionId)
                            .put("name", "").put("title", "");
                    List<TidalClient.Track> tracks = qobuz.collectionTracks(new TidalClient.Collection(data, kind), offset);
                    return page(tracks, kind == TidalClient.Collection.Kind.PLAYLIST && tracks.size() >= 50 ? offset + 50 : -1);
                }
                case "qobuz-artist-albums":
                    return collections(qobuz.artistAlbums(qobuzCollection(input)), -1);
                default:
                    throw new IOException("无效音乐库操作");
            }
        }
        if (action.startsWith("netease-")) {
            NeteaseClient netease = player.netease();
            switch (action) {
                case "netease-search":
                    if (query.isEmpty()) throw new IOException("请输入搜索内容");
                    return tidalPage(netease.search(query, offset), offset);
                case "netease-collections": {
                    TidalClient.Collection.Kind kind = TidalClient.Collection.Kind.valueOf(input.getString("kind"));
                    List<TidalClient.Collection> collections = netease.collections(query, kind, offset);
                    return collections(collections, collections.size() >= 30 ? offset + collections.size() : -1);
                }
                case "netease-collection": {
                    TidalClient.Collection.Kind kind = TidalClient.Collection.Kind.valueOf(input.getString("kind"));
                    String collectionId = bounded(input, "collection", 100);
                    JSONObject data = new JSONObject().put("id", collectionId).put("uuid", collectionId)
                            .put("name", "").put("title", "");
                    return tidalPage(netease.collectionTracks(new TidalClient.Collection(data, kind), offset), offset);
                }
                case "netease-artist-albums": {
                    String artist = bounded(input, "collection", 100);
                    if (!artist.matches("[0-9]+")) throw new IOException("无效艺人标识");
                    return collections(netease.artistAlbums(artist), -1);
                }
                case "netease-recommended": {
                    List<TidalClient.Collection> collections = netease.recommendedPlaylists(netease.signedIn());
                    return collections(collections, -1);
                }
            }
        }
        TidalClient api = account(player, main);
        switch (action) {
            case "tidal-favorites":
                return tidalPage(api.favorites(offset), offset);
            case "tidal-search":
                if (query.isEmpty()) throw new IOException("请输入搜索内容");
                return tidalPage(api.search(query, offset), offset);
            case "tidal-favorite":
                if (id <= 0) throw new IOException("无效 TIDAL 曲目");
                api.favorite(id, input.getBoolean("enabled"));
                return new JSONObject().put("ok", true);
            case "tidal-audio-spec": {
                if (id <= 0) throw new IOException("无效的 TIDAL 曲目标识");
                TidalClient.Stream stream = api.stream(id, "HI_RES_LOSSLESS");
                return new JSONObject().put("bitDepth", stream.bitDepth).put("sampleRate", stream.sampleRate);
            }
            case "tidal-radio":
                return tidalPage(api.radio(id), 0).put("next", -1);
            case "tidal-artist-albums": {
                String artist = bounded(input, "collection", 100);
                if (!artist.matches("[0-9]+")) throw new IOException("无效艺人标识");
                return collections(api.artistAlbums(artist), -1);
            }
            case "tidal-collections":
            case "tidal-collection": {
                TidalClient.Collection.Kind kind = TidalClient.Collection.Kind.valueOf(input.getString("kind"));
                if ("tidal-collections".equals(action)) {
                    List<TidalClient.Collection> collections = api.collections(query, kind, offset,
                            kind == TidalClient.Collection.Kind.PLAYLIST && query.isEmpty());
                    int rawEst = 0;
                    for (TidalClient.Collection c : collections) rawEst += Math.max(1, c.editions.size());
                    return collections(collections, rawEst >= 40 ? offset + 40 : -1);
                }
                String collectionId = bounded(input, "collection", 100);
                if (!collectionId.matches("[A-Za-z0-9-]+")) throw new IOException("无效收藏标识");
                JSONObject data = new JSONObject().put("id", collectionId).put("uuid", collectionId)
                        .put("name", "").put("title", "");
                return tidalPage(api.collectionTracks(new TidalClient.Collection(data, kind), offset), offset);
            }
            default:
                throw new IOException("无效音乐库操作");
        }
    }

    /** A Qobuz album, artist or playlist id from the browser, with the "qobuz:" prefix. */
    private static String qobuzCollection(JSONObject input) throws IOException {
        String value = bounded(input, "collection", 100);
        String bare = QobuzClient.nativeCollection(value);
        if (!bare.matches("[A-Za-z0-9-]{1,60}")) throw new IOException("无效 Qobuz 标识");
        return QobuzClient.PREFIX + bare;
    }

    private static int trackNumber(TidalClient.Track track, String field, int fallback) {
        String value = track.payload.optString(field).split("/", 2)[0].trim();
        try { return Integer.parseInt(value); }
        catch (NumberFormatException absent) { return fallback; }
    }

    private static void sortAlbum(List<TidalClient.Track> tracks) {
        Collections.sort(tracks, (a, b) -> {
            int disc = Integer.compare(trackNumber(a, "disc_number", 1), trackNumber(b, "disc_number", 1));
            if (disc != 0) return disc;
            int track = Integer.compare(trackNumber(a, "track_number", Integer.MAX_VALUE),
                    trackNumber(b, "track_number", Integer.MAX_VALUE));
            return track != 0 ? track : a.title.compareToIgnoreCase(b.title);
        });
    }

    private static void sortRemoteTracks(List<TidalClient.Track> tracks, String sort) {
        java.text.Collator collator = java.text.Collator.getInstance();
        Map<TidalClient.Track, java.text.CollationKey> primary = new java.util.IdentityHashMap<>(tracks.size());
        Map<TidalClient.Track, java.text.CollationKey> secondary = new java.util.IdentityHashMap<>(tracks.size());
        for (TidalClient.Track t : tracks) {
            String mainField = "artist".equals(sort) ? t.artist : "album".equals(sort) ? t.album : t.title;
            primary.put(t, collator.getCollationKey(mainField == null ? "" : mainField));
            secondary.put(t, collator.getCollationKey(t.title == null ? "" : t.title));
        }
        Collections.sort(tracks, (left, right) -> {
            int cmp = primary.get(left).compareTo(primary.get(right));
            return cmp != 0 ? cmp : secondary.get(left).compareTo(secondary.get(right));
        });
    }

    private static JSONObject groups(List<TidalClient.Track> tracks, int category, int offset) throws Exception {
        java.util.Map<String, LocalLibrary.LocalGroup> groups = new java.util.LinkedHashMap<>();
        for (TidalClient.Track track : tracks) {
            for (LocalLibrary.LocalGroup candidate : LocalLibrary.groupsFor(track, category)) {
                LocalLibrary.LocalGroup group = groups.get(candidate.key);
                if (group == null) {
                    group = candidate;
                    groups.put(group.key, group);
                }
                group.members.add(track);
            }
        }
        List<LocalLibrary.LocalGroup> sorted = new ArrayList<>(groups.values());
        java.text.Collator collator = java.text.Collator.getInstance();
        Collections.sort(sorted, (left, right) -> collator.compare(left.label, right.label));
        return groupsPage(sorted, offset);
    }

    private static JSONObject groupsPage(List<LocalLibrary.LocalGroup> sorted, int offset) throws Exception {
        JSONArray result = new JSONArray();
        int start = Math.min(offset, sorted.size());
        int end = Math.min(start + 50, sorted.size());
        for (int i = start; i < end; i++) {
            LocalLibrary.LocalGroup group = sorted.get(i);
            JSONObject item = new JSONObject().put("id", group.key).put("title", group.label)
                    .put("detail", group.detail).put("count", group.members.size());
            if (!group.members.isEmpty()) {
                TidalClient.Track first = group.members.get(0);
                item.put("artwork_id", first.id);
                item.put("cover", "/api/artwork/" + first.id);
                String year = "";
                for (TidalClient.Track m : group.members) {
                    String y = m.payload.optString("year");
                    if (!y.isEmpty()) { year = y; break; }
                }
                item.put("year", year);
            }
            result.put(item);
        }
        return new JSONObject().put("groups", result)
                .put("next", end < sorted.size() ? end : -1)
                .put("total", sorted.size());
    }

    private static JSONObject collections(List<TidalClient.Collection> result, int next) throws Exception {
        JSONArray items = new JSONArray();
        for (TidalClient.Collection item : result) {
            android.net.Uri cover = item.cover.isEmpty() ? null : TidalClient.artwork(item.cover, 320);
            JSONObject row = new JSONObject().put("id", item.id).put("title", item.title).put("kind", item.kind.name())
                    .put("artist", item.albumArtist).put("year", item.year)
                    .put("subtitle", item.displaySubtitle()).put("cover", cover == null ? "" : cover.toString())
                    .put("qualityLabel", item.qualityLabel).put("qualityTier", item.qualityTier)
                    .put("specSummary", item.specSummary).put("editionCount", item.editions.size());
            if (!item.editions.isEmpty()) {
                JSONArray eds = new JSONArray();
                for (AlbumEditions.Edition ed : item.editions) eds.put(ed.toJson());
                row.put("editions", eds);
            }
            items.put(row);
        }
        return new JSONObject().put("collections", items).put("next", next);
    }

    private static JSONObject tidalPage(List<TidalClient.Track> tracks, int offset) throws Exception {
        return page(tracks, tracks.size() >= 50 ? offset + 50 : -1);
    }

    private static JSONObject page(List<TidalClient.Track> tracks, int next) throws Exception {
        JSONArray items = new JSONArray();
        for (TidalClient.Track track : tracks) items.put(PlaybackService.remoteTrack(track));
        return new JSONObject().put("tracks", items).put("next", next);
    }

    private static JSONObject classicalPerformer(ClassicalMeta.PerformerEntry p) throws Exception {
        TidalClient.Track sample = p.sample();
        return new JSONObject()
                .put("key", p.key)
                .put("name", p.name)
                .put("role", p.role)
                .put("workCount", p.works.size())
                .put("trackCount", p.tracks.size())
                .put("cover", sample == null ? "" : "/api/artwork/" + sample.id);
    }

    // Use the same edition key for detail links, performer lists and album cards.
    // Different recordings can have exactly the same published album title.
    static String classicalAlbumKey(ClassicalMeta.PerformanceEntry p, ClassicalRelease disc) {
        return disc == null ? p.album : "release:" + disc.id;
    }

    private static JSONObject classicalRecording(ClassicalMeta.PerformanceEntry p, ClassicalRelease disc) throws Exception {
        TidalClient.Track sample = p.sample();
        JSONArray credits = new JSONArray();
        for (ClassicalMeta.PerformerEntry contributor : p.contributors) {
            credits.put(new JSONObject().put("name", contributor.name).put("role", contributor.role)
                    .put("key", contributor.key));
        }
        return new JSONObject()
                .put("recordingKey", p.key)
                .put("albumKey", classicalAlbumKey(p, disc))
                .put("releaseId", disc == null ? "" : disc.id)
                .put("rehearsal", p.rehearsal())
                .put("credits", credits)
                .put("album", p.album)
                .put("performerLine", p.performerLine)
                .put("year", p.year)
                .put("label", disc != null && p.label.isEmpty() ? disc.label : p.label)
                .put("duration", p.totalDurationSeconds)
                .put("cover", sample == null ? "" : "/api/artwork/" + sample.id);
    }

    private static JSONObject classicalWorkDetail(ClassicalMeta.WorkEntry work, ClassicalRelease.Directory releases) throws Exception {
        JSONArray perfs = new JSONArray();
        for (ClassicalMeta.PerformanceEntry p : work.performances) {
            JSONArray pTracks = new JSONArray();
            for (int i = 0; i < p.tracks.size(); i++) {
                JSONObject tj = PlaybackService.remoteTrack(p.tracks.get(i));
                tj.put("movementLabel", p.movementLabels.get(i));
                pTracks.put(tj);
            }
            perfs.put(classicalRecording(p, releases.match(p))
                    .put("editionMeta", p.editionMeta())
                    .put("tracks", pTracks));
        }
        return new JSONObject()
                .put("key", work.key)
                .put("title", work.title)
                .put("composer", work.composer)
                .put("composerKey", work.composerKey)
                .put("performances", perfs);
    }

    private static JSONObject classicalResponse(LocalLibrary library, JSONObject input, String query,
                                                ClassicalRelease.Directory releases) throws Exception {
        String workKey = bounded(input, "workKey", 1024);
        String albumKey = workKey.isEmpty() ? bounded(input, "albumKey", 1024) : "";
        java.util.LinkedHashSet<String> workKeys = null;
        if (workKey.isEmpty() && albumKey.isEmpty() && input.has("workKeys")) {
            JSONArray requested = input.optJSONArray("workKeys");
            JSONObject empty = new JSONObject().put("workDetails", new JSONArray());
            if (requested == null || requested.length() < 1 || requested.length() > 16) return empty;
            workKeys = new java.util.LinkedHashSet<>();
            for (int i = 0; i < requested.length(); i++) {
                Object raw = requested.opt(i);
                if (!(raw instanceof String)) return empty;
                String key = ((String) raw).trim();
                if (key.isEmpty() || key.length() > 1024) return empty;
                workKeys.add(key);
            }
        }
        boolean compact = input.optBoolean("compact");
        List<TidalClient.Track> classicalOnly = library.classicalTracks();
        String needle = query == null ? "" : query.trim().toLowerCase(java.util.Locale.ROOT);
        if (!needle.isEmpty()) {
            List<TidalClient.Track> filtered = new ArrayList<>();
            for (TidalClient.Track t : classicalOnly) {
                if ((t.title + " " + t.artist + " " + t.album + " " + t.payload.optString("composer")
                        + " " + t.payload.optString("work")).toLowerCase(java.util.Locale.ROOT).contains(needle)) {
                    filtered.add(t);
                }
            }
            classicalOnly = filtered;
        }
        ClassicalMeta.Catalogue cat = ClassicalMeta.buildCatalogueFromClassicalTracks(classicalOnly, releases);
        if (!workKey.isEmpty()) {
            ClassicalMeta.WorkEntry work = cat.workByKey.get(workKey);
            if (work == null) throw new IOException("未找到该古典作品");
            return classicalWorkDetail(work, releases);
        }
        if (workKeys != null) {
            JSONArray details = new JSONArray();
            for (String key : workKeys) {
                ClassicalMeta.WorkEntry work = cat.workByKey.get(key);
                if (work != null) details.put(classicalWorkDetail(work, releases));
            }
            return new JSONObject().put("workDetails", details);
        }

        if (!albumKey.isEmpty()) {
            java.util.IdentityHashMap<TidalClient.Track, String[]> trackMeta = new java.util.IdentityHashMap<>();
            java.util.HashSet<Long> seenIds = new java.util.HashSet<>();
            List<TidalClient.Track> albumTracks = new ArrayList<>();
            List<String> compNames = new ArrayList<>();
            String albumTitle = albumKey;
            // Legacy links used the title. Resolve only when it identifies one edition.
            String resolvedKey = albumKey;
            if (!albumKey.startsWith("release:")) {
                String candidate = null;
                for (ClassicalMeta.WorkEntry work : cat.works) {
                    for (ClassicalMeta.PerformanceEntry perf : work.performances) {
                        if (!albumKey.equals(perf.album)) continue;
                        String key = classicalAlbumKey(perf, releases.match(perf));
                        if (candidate == null) candidate = key;
                        else if (!candidate.equals(key)) candidate = albumKey;
                    }
                }
                if (candidate != null) resolvedKey = candidate;
            }
            String compKey = "";
            String perfLine = "";
            int workCount = 0;
            long totalDur = 0;
            for (ClassicalMeta.WorkEntry w : cat.works) {
                for (ClassicalMeta.PerformanceEntry p : w.performances) {
                    if (resolvedKey.equals(classicalAlbumKey(p, releases.match(p)))) {
                        workCount++;
                        albumTitle = p.album;
                        if (w.composer != null && !w.composer.isEmpty()) {
                            String shortComp = w.composer.split(" · ")[0];
                            if (!compNames.contains(shortComp)) compNames.add(shortComp);
                        }
                        if (compKey.isEmpty() && w.composerKey != null) compKey = w.composerKey;
                        if (perfLine.isEmpty() && p.performerLine != null) perfLine = p.performerLine;
                        totalDur += p.totalDurationSeconds;
                        for (int i = 0; i < p.tracks.size(); i++) {
                            TidalClient.Track t = p.tracks.get(i);
                            if (seenIds.add(t.id)) {
                                albumTracks.add(t);
                                String mov = i < p.movementLabels.size() ? p.movementLabels.get(i) : t.title;
                                trackMeta.put(t, new String[] { mov, w.title, w.key });
                            }
                        }
                    }
                }
            }
            albumTracks.sort((a, b) -> {
                int da = a.payload == null ? 1 : Math.max(1, a.payload.optInt("disc_number", 1));
                int db = b.payload == null ? 1 : Math.max(1, b.payload.optInt("disc_number", 1));
                if (da != db) return Integer.compare(da, db);
                int ta = a.payload == null ? 999 : a.payload.optInt("track_number", 999);
                int tb = b.payload == null ? 999 : b.payload.optInt("track_number", 999);
                return Integer.compare(ta, tb);
            });
            JSONArray outTracks = new JSONArray();
            for (TidalClient.Track t : albumTracks) {
                JSONObject tj = PlaybackService.remoteTrack(t);
                String[] meta = trackMeta.get(t);
                if (meta != null) {
                    if (meta[0] != null) tj.put("movementLabel", meta[0]);
                    if (meta[1] != null) tj.put("workTitle", meta[1]);
                    if (meta[2] != null) tj.put("workKey", meta[2]);
                }
                outTracks.put(tj);
            }
            String compStr = compNames.isEmpty() ? ""
                    : String.join(" / ", compNames.subList(0, Math.min(2, compNames.size())))
                            + (compNames.size() > 2 ? " 等" : "");
            TidalClient.Track first = albumTracks.isEmpty() ? null : albumTracks.get(0);
            String cover = first == null ? "" : "/api/artwork/" + first.id;
            String badge = first != null && first.isLocal() ? AudioSpec.catalogue(first).badge : "";
            ClassicalRelease disc = releases.match(albumTracks);
            ClassicalRelease.Tags tags = new ClassicalRelease.Tags();
            for (TidalClient.Track t : albumTracks) tags.add(t);
            return new JSONObject()
                    .put("key", albumKey)
                    .put("releaseId", disc == null ? "" : disc.id)
                    .put("label", disc != null && tags.label().isEmpty() ? disc.label : tags.label())
                    .put("title", albumTitle)
                    .put("composer", compStr)
                    .put("composerKey", compKey)
                    .put("performerLine", perfLine)
                    .put("year", tags.year())
                    .put("audioBadge", badge)
                    .put("workCount", workCount)
                    .put("cover", cover)
                    .put("duration", totalDur)
                    .put("tracks", outTracks);
        }

        String composerKey = bounded(input, "composerKey", 120);
        String performerKey = bounded(input, "performerKey", 120);
        ClassicalMeta.PerformerEntry performer = null;
        List<ClassicalMeta.WorkEntry> targetWorks = cat.works;
        String filterTitle = "";
        if (!composerKey.isEmpty()) {
            ClassicalMeta.ComposerEntry c = cat.composerByKey.get(composerKey);
            // A guide profile can be opened before adding any recording to the device.
            targetWorks = c == null ? java.util.Collections.emptyList() : c.works;
            filterTitle = c == null ? composerKey : c.name;
        } else if (!performerKey.isEmpty()) {
            performer = cat.performerByKey.get(performerKey);
            targetWorks = performer == null ? Collections.emptyList() : performer.works;
            filterTitle = performer == null ? performerKey : performer.name;
        }

        JSONArray composersJson = new JSONArray();
        for (ClassicalMeta.ComposerEntry c : cat.composers) {
            TidalClient.Track s = c.sample();
            composersJson.put(new JSONObject()
                    .put("key", c.key)
                    .put("name", c.name)
                    .put("workCount", c.works.size())
                    .put("trackCount", c.trackCount)
                    .put("cover", s == null ? "" : "/api/artwork/" + s.id));
        }

        JSONArray worksJson = new JSONArray();
        int workLimit = compact ? targetWorks.size() : Math.min(targetWorks.size(), 150);
        for (int i = 0; i < workLimit; i++) {
            ClassicalMeta.WorkEntry w = targetWorks.get(i);
            ClassicalMeta.PerformanceEntry primary = w.recordingBy(performerKey);
            if (primary == null) primary = w.performances.get(0);
            TidalClient.Track s = primary.sample();
            JSONArray primaryTracks = null;
            if (!compact) {
                primaryTracks = new JSONArray();
                for (TidalClient.Track pt : primary.tracks) primaryTracks.put(PlaybackService.remoteTrack(pt));
            }
            ClassicalRelease disc = releases.match(primary);
            worksJson.put(new JSONObject()
                    .put("releaseId", disc == null ? "" : disc.id)
                    .put("label", disc != null && primary.label.isEmpty() ? disc.label : primary.label)
                    .put("year", primary.year)
                    .put("primaryAlbumKey", classicalAlbumKey(primary, disc))
                    .put("key", w.key)
                    .put("title", w.title)
                    .put("composer", w.composer)
                    .put("composerKey", w.composerKey)
                    .put("versionCount", w.performances.size())
                    .put("recordingKey", primary.key)
                    .put("rehearsal", primary.rehearsal())
                    .put("movementCount", primary.tracks.size())
                    .put("duration", primary.totalDurationSeconds)
                    .put("performerLine", primary.performerLine)
                    .put("cover", s == null ? "" : "/api/artwork/" + s.id)
                    .put("primaryTracks", primaryTracks));
        }

        JSONArray performersJson = new JSONArray();
        int perfLimit = compact ? cat.performers.size() : Math.min(cat.performers.size(), 120);
        for (int i = 0; i < perfLimit; i++) {
            performersJson.put(classicalPerformer(cat.performers.get(i)));
        }

        JSONArray recordings = performer != null && Boolean.TRUE.equals(input.opt("includeRecordings"))
                ? new JSONArray() : null;
        java.util.LinkedHashMap<String, JSONObject> albumMap = new java.util.LinkedHashMap<>();
        for (ClassicalMeta.WorkEntry w : targetWorks) {
            for (ClassicalMeta.PerformanceEntry p : w.performances) {
                // The catalogue shares one PerformerEntry per key across all credited recordings.
                if (performer != null && !p.contributors.contains(performer)) continue;
                ClassicalRelease disc = releases.match(p);
                if (recordings != null && p.sample() != null) {
                    recordings.put(classicalRecording(p, disc)
                            .put("workKey", w.key)
                            .put("title", w.title)
                            .put("composer", w.composer)
                            .put("composerKey", w.composerKey)
                            .put("versionCount", w.performances.size())
                            .put("movementCount", p.tracks.size())
                            .put("firstTrackId", Long.toString(p.sample().id)));
                }
                if (p.album == null || p.album.isEmpty()) continue;
                String editionKey = classicalAlbumKey(p, disc);
                JSONObject existing = albumMap.get(editionKey);
                if (existing == null) {
                    TidalClient.Track s = p.sample();
                    String badge = s != null && s.isLocal() ? AudioSpec.catalogue(s).badge : "";
                    existing = new JSONObject()
                            .put("key", editionKey)
                            .put("releaseId", disc == null ? "" : disc.id)
                            .put("label", disc != null && p.label.isEmpty() ? disc.label : p.label)
                            .put("title", p.album)
                            .put("composer", w.composer == null ? "" : w.composer.split(" · ")[0])
                            .put("composerKey", w.composerKey == null ? "" : w.composerKey)
                            .put("performerLine", p.performerLine == null ? "" : p.performerLine)
                            .put("year", p.year == null ? "" : p.year)
                            .put("audioBadge", badge)
                            .put("workCount", 1)
                            .put("trackCount", p.tracks.size())
                            .put("duration", p.totalDurationSeconds)
                            .put("cover", s == null ? "" : "/api/artwork/" + s.id);
                    albumMap.put(editionKey, existing);
                } else {
                    if (disc == null && !existing.optString("label").equalsIgnoreCase(p.label)) existing.put("label", "");
                    if (!existing.optString("year").equals(p.year)) existing.put("year", "");
                    existing.put("workCount", existing.optInt("workCount", 1) + 1);
                    existing.put("trackCount", existing.optInt("trackCount", 0) + p.tracks.size());
                    existing.put("duration", existing.optLong("duration", 0) + p.totalDurationSeconds);
                }
            }
        }
        JSONArray albumsJson = new JSONArray();
        JSONObject performerProfile = performer == null ? null
                : classicalPerformer(performer).put("albumCount", albumMap.size()).put("recordings", recordings);
        for (JSONObject aj : albumMap.values()) {
            if (!compact && albumsJson.length() >= 500) break;
            albumsJson.put(aj);
        }

        JSONArray shuffledPreview = new JSONArray();
        if (!compact && !targetWorks.isEmpty()) {
            int n = java.util.concurrent.ThreadLocalRandom.current().nextInt(targetWorks.size());
            ClassicalMeta.WorkEntry pick = targetWorks.get(n);
            ClassicalMeta.PerformanceEntry recording = pick.recordingBy(performerKey);
            if (recording == null) recording = pick.performances.get(0);
            for (TidalClient.Track track : recording.tracks) shuffledPreview.put(PlaybackService.remoteTrack(track));
        }

        return new JSONObject()
                .put("filterTitle", filterTitle)
                .put("performerProfile", performerProfile)
                .put("stats", new JSONObject()
                        .put("works", targetWorks.size())
                        .put("composers", cat.composers.size())
                        .put("performers", cat.performers.size())
                        .put("albums", albumMap.size())
                        .put("tracks", cat.classicalTracks.size()))
                .put("composers", composersJson)
                .put("works", worksJson)
                .put("performers", performersJson)
                .put("albums", albumsJson)
                .put("shuffledTracks", shuffledPreview);
    }

    private static JSONObject changed(PlaybackService player, Dispatcher main) throws Exception {
        return main.run(() -> {
            player.libraryChanged();
            return new JSONObject().put("ok", true);
        });
    }

    /**
     * The song a remote asks to play, looked up by its id on this device: a browser only sends
     * the shortened form of PlaybackService.remoteTrack, without the local file or the artist and
     * album records. NetEase songs, which cannot be looked up by id, are rebuilt from that form.
     */
    static TidalClient.Track resolveTrack(PlaybackService player, Dispatcher main, long id, JSONObject sent) throws Exception {
        return resolve(player, main, id, sent, null, false);
    }

    private static TidalClient.Track resolve(PlaybackService player, Dispatcher main, long id, JSONObject sent,
            Map<Long, TidalClient.Track> known, boolean keepUnavailable) throws Exception {
        if (id == 0) throw new IOException("无效曲目");
        if (PureLocal.on(player)) return offlineTrack(player, main, id, sent, known, keepUnavailable);
        if (sent != null && ("cloud".equals(sent.optString("kind"))
                || id < 0 && sent.optLong("cloudId") == id)) return cloudTrack(player, id);
        if (id < 0) {
            try {
                return player.localLibrary.track(id);
            } catch (IOException notOnDevice) {
                // Cloud library songs also have negative ids; they are played from the server.
                if (player.mediaServerLibrary == null) throw notOnDevice;
                return cloudTrack(player, id);
            }
        }
        if (QobuzClient.owns(id)) {
            if (sent == null || sent.optString("title").isEmpty()) return player.qobuz().track(id);
            return summary(id, sent);
        }
        if (NeteaseClient.owns(id)) {
            if (sent == null || sent.optString("title").isEmpty()) throw new IOException("缺少网易云曲目信息");
            return summary(id, sent);
        }
        TidalClient api = main.run(player::tidal);
        // The switch can change while this request is waiting on the player thread.
        if (PureLocal.on(player)) return offlineTrack(player, main, id, sent, known, keepUnavailable);
        if (api == null) throw new IOException("请先在设备登录 TIDAL");
        // A transfer already carries display metadata. Playback resolves its own stream by id.
        if (sent != null && !sent.optString("title").isEmpty()) return summary(id, sent);
        return api.track(id);
    }

    /** A song of the cloud library this device has synced, which it streams from the server. */
    static TidalClient.Track cloudTrack(PlaybackService player, long id) throws IOException {
        LocalLibrary cloud = player.mediaServerLibrary;
        if (cloud == null) throw new IOException("此设备未登录云端曲库");
        try {
            return cloud.track(id);
        } catch (IOException notSynced) {
            // The server library may have grown since this device last synced.
            try {
                MediaServerClient.syncForMissingTrack(player, cloud);
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("同步云端曲库失败：" + e.getMessage(), e);
            }
            try {
                return cloud.track(id);
            } catch (IOException stillMissing) {
                throw new IOException("云端曲库里找不到这首歌");
            }
        }
    }

        private static Map<Long, TidalClient.Track> knownTracks(PlaybackService player, Dispatcher main) throws Exception {
        return main.run(() -> {
            Map<Long, TidalClient.Track> known = new HashMap<>();
            for (TidalClient.Track track : player.history) known.put(track.id, track);
            for (TidalClient.Track track : player.queue) known.put(track.id, track);
            TidalClient.Track current = player.current();
            if (current != null) known.put(current.id, current);
            return known;
        });
    }

    /** Keep catalogue IDs and list positions so the player can skip unavailable songs and later stream them. */
    private static TidalClient.Track offlineTrack(PlaybackService player, Dispatcher main, long id, JSONObject sent,
            Map<Long, TidalClient.Track> known, boolean keepUnavailable) throws Exception {
        TidalClient.Track saved = (known == null ? knownTracks(player, main) : known).get(id);
        if (id < 0) {
            if (saved == null) {
                try {
                    saved = player.localLibrary.track(id);
                } catch (IOException removed) {
                    // A browser may still show a file removed from this device. Only this device knows its URI.
                    if (keepUnavailable) return null;
                    throw removed;
                }
            }
            if (keepUnavailable || saved.isLocal() && DownloadTasks.get(player).openable(saved.localUri)) return saved;
            throw new IOException("这首歌曲没有可播放的本地副本");
        }
        if (saved == null && sent != null && !sent.optString("title").isEmpty()) saved = summary(id, sent);
        if (keepUnavailable && saved != null) return saved;
        TidalClient.Track copy = DownloadTasks.get(player).playableCopy(id);
        if (!keepUnavailable && copy == null) throw new IOException("这首歌曲没有可播放的本地副本");
        if (saved != null) return saved;
        JSONObject metadata = new JSONObject().put("title", copy == null ? "曲目 " + id : copy.title);
        if (copy != null) metadata.put("artist", copy.artist).put("album", copy.album);
        return summary(id, metadata);
    }

    /** Only accept display metadata from a controller. File and stream locations come from this player. */
    static TidalClient.Track summary(long id, JSONObject sent) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id).put("title", sent.optString("title"))
                .put("artist", new JSONObject().put("name", sent.optString("artist")))
                .put("album", new JSONObject().put("title", sent.optString("album")).put("cover", sent.optString("cover"))));
    }

    private static TidalClient account(PlaybackService player, Dispatcher main) throws Exception {
        TidalClient api = main.run(() -> player.client);
        if (api == null) throw new IOException("请先在设备登录 TIDAL");
        return api;
    }

    private static String bounded(JSONObject input, String key, int max) throws IOException {
        String value = input.optString(key).trim();
        if (value.length() > max) throw new IOException("输入内容过长");
        return value;
    }

    private static final Object SCAN = new Object();
    private static Thread scanning;
    private static int scanned = -1;
    private static String scanError = "";

    /**
     * Rescans the authorized folders in the background, since a large library takes longer than a
     * relay receipt waits. {"status": true} only reports progress: running, scanned, error.
     */
    static JSONObject scan(PlaybackService player, JSONObject input, Runnable changed) throws Exception {
        synchronized (SCAN) {
            if (!input.optBoolean("status") && scanning == null) {
                List<Uri> folders = player.localLibrary.folders();
                if (folders.isEmpty()) throw new IOException("请先在手机授权音乐目录");
                scanned = -1;
                scanError = "";
                scanning = new Thread(() -> {
                    int tracks = 0;
                    String error = "";
                    try {
                        for (Uri folder : folders) tracks += player.localLibrary.scan(folder).total;
                    } catch (Exception e) {
                        error = e.getMessage() == null ? "扫描失败" : e.getMessage();
                    }
                    synchronized (SCAN) {
                        scanned = tracks;
                        scanError = error;
                        scanning = null;
                    }
                    changed.run();
                }, "remote-library-scan");
                scanning.start();
            }
            return new JSONObject().put("running", scanning != null).put("scanned", Math.max(0, scanned))
                    .put("error", scanError);
        }
    }
}
