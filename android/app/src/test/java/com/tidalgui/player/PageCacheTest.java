package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class PageCacheTest {
    private static TidalClient.Track track(long id) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id).put("title", "T" + id));
    }

    private static PageCache.Entry entry(long at, String version, long... ids) throws Exception {
        List<TidalClient.Track> tracks = new ArrayList<>();
        for (long id : ids) tracks.add(track(id));
        return new PageCache.Entry(tracks, Collections.emptyList(), null, true, at, version);
    }

    private static String search(SearchSource source, String account, int filter, String query) {
        return PageCache.key(Page.SEARCH, PageCache.source(Page.SEARCH, source, null), account, filter, query, null);
    }

    @Test public void sameQueryStaysWithItsSourceAccountAndSelectedTab() throws Exception {
        PageCache cache = new PageCache(10);
        String tidal = search(SearchSource.TIDAL, "A", 0, "MONO");
        String qobuz = search(SearchSource.QOBUZ, "A", 0, "MONO");
        cache.put(tidal, entry(0, "", 1));
        assertNull(cache.get(qobuz, 1, PageCache.MINUTE, ""));
        cache.put(qobuz, entry(0, "", 2));
        assertEquals(1, cache.get(tidal, 1, PageCache.MINUTE, "").tracks.get(0).id);
        assertEquals(2, cache.get(qobuz, 1, PageCache.MINUTE, "").tracks.get(0).id);
        assertNull(cache.get(search(SearchSource.NETEASE, "A", 0, "MONO"), 1, PageCache.MINUTE, ""));
        assertNull(cache.get(search(SearchSource.QOBUZ, "B", 0, "MONO"), 1, PageCache.MINUTE, ""));
        assertNull(cache.get(search(SearchSource.QOBUZ, "A", 1, "MONO"), 1, PageCache.MINUTE, ""));
        assertNull(cache.get(search(SearchSource.QOBUZ, "A", 0, "Mogwai"), 1, PageCache.MINUTE, ""));
    }

    @Test public void collectionUsesItsOwnSourceAndIgnoresUnrelatedSearchState() throws Exception {
        TidalClient.Collection album = new TidalClient.Collection(new JSONObject().put("id", "qobuz:123")
                .put("title", "Album"), TidalClient.Collection.Kind.ALBUM);
        SearchSource source = PageCache.source(Page.COLLECTION, SearchSource.TIDAL, album);
        assertEquals(SearchSource.QOBUZ, source);
        String key = PageCache.key(Page.COLLECTION, source, "A", 0, "old query", album);
        PageCache cache = new PageCache(10);
        cache.put(key, entry(0, "", 1));
        assertNotNull(cache.get(PageCache.key(Page.COLLECTION, source, "A", 3, "new query", album),
                1, PageCache.MINUTE, ""));
        assertNull(cache.get(PageCache.key(Page.COLLECTION, source, "B", 3, "new query", album),
                1, PageCache.MINUTE, ""));
        TidalClient.Collection artist = new TidalClient.Collection(new JSONObject().put("id", "qobuz:123")
                .put("name", "Artist"), TidalClient.Collection.Kind.ARTIST);
        assertNull(cache.get(PageCache.key(Page.COLLECTION, source, "A", 0, "", artist),
                1, PageCache.MINUTE, ""));
        assertEquals(SearchSource.TIDAL, PageCache.source(Page.LIBRARY, SearchSource.QOBUZ, album));
    }

    @Test public void servesFreshPagesAndDropsStaleOnes() throws Exception {
        PageCache cache = new PageCache(10);
        cache.put("album|1", entry(1_000, "", 1, 2));
        assertEquals(2, cache.get("album|1", 1_000 + 5 * PageCache.MINUTE, 10 * PageCache.MINUTE, "").tracks.size());
        assertNull(cache.get("album|1", 1_000 + 11 * PageCache.MINUTE, 10 * PageCache.MINUTE, ""));
        assertEquals(0, cache.size()); // stale entries are removed
        assertNull(cache.get("missing", 0, PageCache.MINUTE, ""));
    }

    @Test public void favouritesChangeInvalidatesLibrary() throws Exception {
        PageCache cache = new PageCache(10);
        cache.put("LIBRARY|tidal", entry(0, "3:99", 1));
        assertNotNull(cache.get("LIBRARY|tidal", 1, PageCache.MINUTE, "3:99"));
        assertNull(cache.get("LIBRARY|tidal", 1, PageCache.MINUTE, "4:120"));
    }

    @Test public void evictsLeastRecentlyViewed() throws Exception {
        PageCache cache = new PageCache(2);
        cache.put("a", entry(0, "", 1));
        cache.put("b", entry(0, "", 2));
        cache.get("a", 0, PageCache.MINUTE, ""); // a viewed again
        cache.put("c", entry(0, "", 3));
        assertNotNull(cache.get("a", 0, PageCache.MINUTE, ""));
        assertNull(cache.get("b", 0, PageCache.MINUTE, ""));
        assertNotNull(cache.get("c", 0, PageCache.MINUTE, ""));
    }

    @Test public void keepsItsOwnCopyOfThePage() throws Exception {
        List<TidalClient.Track> shown = new ArrayList<>(Collections.singletonList(track(1)));
        PageCache cache = new PageCache(4);
        cache.put("k", new PageCache.Entry(shown, Collections.emptyList(), null, false, 0, null));
        shown.clear(); // the screen clears its list when leaving the page
        assertEquals(1, cache.get("k", 0, PageCache.MINUTE, "").tracks.size());
    }

    @Test public void lifetimesFitHowOftenPagesChange() {
        assertEquals(360 * PageCache.MINUTE, PageCache.ttl(Page.COLLECTION, TidalClient.Collection.Kind.ALBUM));
        assertEquals(60 * PageCache.MINUTE, PageCache.ttl(Page.COLLECTION, TidalClient.Collection.Kind.ARTIST));
        assertEquals(30 * PageCache.MINUTE, PageCache.ttl(Page.COLLECTION, TidalClient.Collection.Kind.PLAYLIST));
        assertEquals(10 * PageCache.MINUTE, PageCache.ttl(Page.SEARCH, null));
    }
}
