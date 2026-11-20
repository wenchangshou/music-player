package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class LibrarySearchTest {
    private static TidalClient.Track track(long id, String title, String artist, String album, String genre, int no)
            throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id).put("title", title)
                .put("artist", new JSONObject().put("name", artist))
                .put("album", new JSONObject().put("title", album)).put("genre", genre).put("track_number", no));
    }

    @Test public void tellsDescriptionsFromNames() {
        assertTrue(LibrarySearch.looksNatural("适合深夜一个人听的钢琴"));
        assertTrue(LibrarySearch.looksNatural("有大提琴的室内乐"));
        assertTrue(LibrarySearch.looksNatural("songs for a rainy night"));
        assertFalse(LibrarySearch.looksNatural("后摇"));
        assertFalse(LibrarySearch.looksNatural("宋冬野"));
        assertFalse(LibrarySearch.looksNatural("Sigur Rós Takk"));
        assertFalse(LibrarySearch.looksNatural(null));
    }

    private static List<TidalClient.Track> library() throws Exception {
        return Arrays.asList(
                track(-3, "Hoppípolla", "Sigur Rós", "Takk", "后摇", 3),
                track(-1, "Takk...", "Sigur Rós", "Takk", "后摇", 1),
                track(-2, "Glósóli", "Sigur Rós", "Takk", "后摇", 2),
                track(-10, "Nocturne Op. 9 No. 1", "Tom Hicks", "Chopin Nocturnes", "古典", 1),
                track(-11, "Nocturne Op. 9 No. 2", "Tom Hicks", "Chopin Nocturnes", "古典", 2));
    }

    @Test public void albumListIsOrderedAndCoded() throws Exception {
        List<List<TidalClient.Track>> albums = LibrarySearch.albums(library());
        assertEquals(2, albums.size());
        assertEquals(Arrays.asList("Takk...", "Glósóli", "Hoppípolla"),
                Arrays.asList(albums.get(0).get(0).title, albums.get(0).get(1).title, albums.get(0).get(2).title));
        String prompt = LibrarySearch.prompt("适合深夜的钢琴", albums);
        assertTrue(prompt.contains("a1|Takk|Sigur Rós|后摇||3首|Takk... / Glósóli / Hoppípolla"));
        assertTrue(prompt.contains("a2|Chopin Nocturnes|Tom Hicks|古典||2首|"));
        assertTrue(prompt.contains("「适合深夜的钢琴」"));
    }

    @Test public void parsesPicksWithNamedTitlesFirst() throws Exception {
        List<List<TidalClient.Track>> albums = LibrarySearch.albums(library());
        String reply = "```json\n{\"intent\":\"深夜安静的钢琴独奏\",\"albums\":[{\"id\":\"a2\",\"titles\":[\"Nocturne Op. 9 No. 2\"]},"
                + "{\"id\":\"a9\"},{\"id\":\"x\"},{\"id\":\"a1\",\"titles\":[]}]}\n```";
        LibrarySearch.Result result = LibrarySearch.parse(reply, albums);
        assertEquals("深夜安静的钢琴独奏", result.intent);
        assertEquals(Arrays.asList(-11L, -1L, -2L, -3L), result.ids);
        LibrarySearch.Result back = LibrarySearch.Result.parse(result.json());
        assertEquals(result.ids, back.ids);
        assertEquals(result.intent, back.intent);
    }

    @Test public void rejectsUnusableReplies() throws Exception {
        List<List<TidalClient.Track>> albums = LibrarySearch.albums(library());
        assertNull(LibrarySearch.parse("没有找到", albums));
        assertNull(LibrarySearch.parse("{\"albums\":[{\"id\":\"a7\"}]}", albums));
        assertNull(LibrarySearch.Result.parse("broken"));
    }

    @Test public void capsTrackCount() throws Exception {
        List<TidalClient.Track> big = new ArrayList<>();
        for (int i = 0; i < 120; i++) big.add(track(-1000 - i, "T" + i, "A", "Big", "古典", i + 1));
        List<List<TidalClient.Track>> albums = LibrarySearch.albums(big);
        LibrarySearch.Result r = LibrarySearch.parse("{\"albums\":[{\"id\":\"a1\"}]}", albums);
        assertEquals(LibrarySearch.MAX_TRACKS, r.ids.size());
    }
}
