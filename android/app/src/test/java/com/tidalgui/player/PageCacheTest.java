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
