package com.tidalgui.player;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * 在线目录页（专辑、歌单、艺人、搜索结果、我的收藏）的内存缓存：返回或再次打开时直接显示，不再
 * 重复请求。按页面类型设有效期，最近最少查看的先淘汰；失败的结果不缓存。
 */
final class PageCache {
    static final long MINUTE = 60_000L;
    static final int CAPACITY = 40;

    static final class Entry {
        final List<TidalClient.Track> tracks;
        final List<TidalClient.Collection> collections;
        final ArtistDetails artist;
        final boolean more;
        final long at;
        /** For 「我的收藏」: the favourites it was loaded with; a different set means it is stale. */
        final String version;

        Entry(List<TidalClient.Track> tracks, List<TidalClient.Collection> collections, ArtistDetails artist,
              boolean more, long at, String version) {
            this.tracks = new ArrayList<>(tracks);
            this.collections = new ArrayList<>(collections);
            this.artist = artist;
            this.more = more;
            this.at = at;
            this.version = version == null ? "" : version;
        }
    }

    private final int capacity;
    private final Map<String, Entry> entries;

    PageCache(int capacity) {
        this.capacity = capacity;
        this.entries = new LinkedHashMap<String, Entry>(16, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, PageCache.Entry> eldest) {
                return size() > PageCache.this.capacity;
            }
        };
    }

    /** The cached page, or null when missing, older than {@code ttl}, or loaded for another version. */
    synchronized Entry get(String key, long now, long ttl, String version) {
        Entry entry = entries.get(key);
        if (entry == null) return null;
        if (now - entry.at > ttl || !entry.version.equals(version == null ? "" : version)) {
            entries.remove(key);
            return null;
        }
        return entry;
    }

    synchronized void put(String key, Entry entry) {
        entries.put(key, entry);
    }

    synchronized void clear() {
        entries.clear();
    }

    synchronized int size() {
        return entries.size();
    }

    static SearchSource source(Page page, SearchSource searchSource, TidalClient.Collection collection) {
        if (page == Page.SEARCH) return searchSource;
        if (page == Page.COLLECTION) {
            if (collection.isQobuz()) return SearchSource.QOBUZ;
            if (collection.isNetease()) return SearchSource.NETEASE;
        }
        return SearchSource.TIDAL;
    }

    /** Keep login tokens out of the keys retained by the cache. */
    static String sessionTag(String token) {
        return UUID.nameUUIDFromBytes(token.getBytes(StandardCharsets.UTF_8)).toString();
    }

    static String key(Page page, SearchSource source, String account, int filter, String query,
                      TidalClient.Collection collection) {
        String prefix = page + "|" + source + "|" + account.length() + ":" + account + "|";
        if (page == Page.COLLECTION) return prefix + collection.kind + "|" + collection.id;
        if (page == Page.SEARCH) return prefix + filter + "|" + query;
        return prefix + filter;
    }

    /** How long a page stays fresh: albums rarely change, playlists and search results do. */
    static long ttl(Page page, TidalClient.Collection.Kind kind) {
        if (page == Page.COLLECTION) {
            if (kind == TidalClient.Collection.Kind.ALBUM) return 360 * MINUTE;
            if (kind == TidalClient.Collection.Kind.ARTIST) return 60 * MINUTE;
            return 30 * MINUTE; // playlists and mixes
        }
        if (page == Page.SEARCH) return 10 * MINUTE;
        return 10 * MINUTE; // 我的收藏, also checked against the favourites set
    }
}
