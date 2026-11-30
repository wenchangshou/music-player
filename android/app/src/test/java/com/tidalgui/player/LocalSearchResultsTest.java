package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class LocalSearchResultsTest {
    @Test public void countsEveryAlbumAndEveryCreditedTrack() throws Exception {
        List<TidalClient.Track> tracks = new ArrayList<>();
        for (int i = 0; i < 95; i++) {
            String artist = i % 2 == 0 ? "ＭＯＮＯ" : "MONO~Guest";
            tracks.add(new TidalClient.Track(new JSONObject().put("id", -i - 1).put("title", "Song " + i)
                    .put("artist", new JSONObject().put("name", artist))
                    .put("album", new JSONObject().put("title", "Live " + i))));
        }
        List<LocalLibrary.LocalGroup> albums = LocalLibraryScreens.matchingGroups(
                LocalLibraryScreens.groupTracks(tracks, 1), "live");
        assertEquals(95, albums.size());
        assertEquals("Live 94", albums.get(94).label);
        List<LocalLibrary.LocalGroup> artists = LocalLibraryScreens.matchingGroups(
                LocalLibraryScreens.groupTracks(tracks, 3), "mono");
        assertEquals(1, artists.size());
        assertEquals(95, artists.get(0).members.size());
    }

    @Test public void localSearchDetailReturnsToSearchAfterVisitingPlayer() {
        PageHistory history = new PageHistory();
        history.visitDetail(Page.SEARCH, Page.LOCAL);
        assertEquals(Page.SEARCH, history.destination(Page.LOCAL, false));
        history.visit(Page.LOCAL, Page.PLAYER, false);
        assertEquals(Page.LOCAL, history.back());
        assertTrue(history.hasParent(Page.SEARCH));
        assertEquals(Page.SEARCH, history.back());

        history.visitDetail(Page.SEARCH, Page.LOCAL);
        history.visit(Page.LOCAL, Page.LOCAL, false);
        assertFalse(history.hasParent(Page.SEARCH));
        assertEquals(Page.LOCAL, history.destination(Page.LOCAL, false));
    }
}
