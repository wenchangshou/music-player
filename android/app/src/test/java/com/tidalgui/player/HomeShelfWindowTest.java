package com.tidalgui.player;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

public class HomeShelfWindowTest {
    @Test public void handheldOnlyBindsTheVisibleCardsAndOneAhead() {
        assertEquals(0, HomeShelfWindow.start(0, 132));
        assertEquals(4, HomeShelfWindow.end(0, 360, 132, 20));
        assertEquals(2, HomeShelfWindow.end(0, 360, 132, 2));
    }

    @Test public void oldScrollPositionStillBindsTheVisibleCardsAfterTheListShrinks() {
        assertEquals(0, HomeShelfWindow.initial(1600, 360, 132, 2, 12));
        int initial = HomeShelfWindow.initial(1600, 360, 132, 8, 12);
        assertEquals(684, initial);
        assertEquals(8, HomeShelfWindow.end(initial, 360, 132, 8));
        assertEquals(430, HomeShelfWindow.initial(430, 360, 132, 8, 12));
    }

    @Test public void flingAndOverscrollStayWithinBounds() {
        assertEquals(0, HomeShelfWindow.start(-60, 132));
        assertEquals(5, HomeShelfWindow.start(845, 132));
        assertEquals(10, HomeShelfWindow.end(845, 328, 132, 20));
        assertEquals(20, HomeShelfWindow.end(2312, 328, 132, 20));
    }

    private static TidalClient.Track song(long id, String album) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", -id)
                .put("title", "Song " + id).put("webdav_url", "/api/stream/" + id)
                .put("album", new JSONObject().put("title", album)));
    }

    @Test public void recentAlbumsLeadAndDuplicatesDoNotDisplaceTheNextAlbum() throws Exception {
        TidalClient.Track recent = song(1, "Album A");
        List<LocalLibrary.LocalGroup> albums = HomeScreens.albums(Collections.singletonList(recent),
                Arrays.asList(song(2, "album a"), song(3, "云端"), song(4, "Album C")), 2);
        assertEquals(2, albums.size());
        assertEquals(1, albums.get(0).members.size());
        assertSame(recent, albums.get(0).members.get(0));
        assertEquals("云端", albums.get(1).label);
    }

    @Test public void earlyPreviewStopsWithoutCopyingOrScanningTheWholeLibrary() throws Exception {
        List<TidalClient.Track> head = Arrays.asList(song(1, "One"), song(2, "Two"), song(3, "Three"), song(4, "Four"));
        List<TidalClient.Track> large = new AbstractList<TidalClient.Track>() {
            @Override public int size() { return 28557; }
            @Override public TidalClient.Track get(int index) {
                if (index >= 4) throw new AssertionError("Read beyond requested albums");
                return head.get(index);
            }
        };
        assertEquals(4, HomeScreens.albums(Collections.emptyList(), large, 4).size());
    }
}
