package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 曲库「艺人」：多位艺人合署时拆开，同一位艺人只出现一次。 */
public class ArtistSplitTest {
    private static TidalClient.Track track(long id, String artist, String albumArtist) throws Exception {
        JSONObject data = new JSONObject().put("id", id).put("title", "T" + id)
                .put("artist", new JSONObject().put("name", artist)).put("album", new JSONObject().put("title", "A" + id));
        if (albumArtist != null) data.put("album_artist", albumArtist);
        return new TidalClient.Track(data);
    }

    @Test public void splitsCreditsButKeepsBandNames() {
        assertEquals(Arrays.asList("Kathryn Stott", "Yo-Yo Ma"), LocalLibrary.splitArtists("Kathryn Stott~Yo-Yo Ma"));
        assertEquals(Arrays.asList("Chloe Chua", "Hans Graf", "Singapore Symphony Orchestra"),
                LocalLibrary.splitArtists("Chloe Chua~Hans Graf~Singapore Symphony Orchestra"));
        assertEquals(Arrays.asList("A", "B"), LocalLibrary.splitArtists("A; B"));
        assertEquals(Arrays.asList("A", "B"), LocalLibrary.splitArtists("A / B"));
        assertEquals(Arrays.asList("Drake", "Rihanna"), LocalLibrary.splitArtists("Drake feat. Rihanna"));
        assertEquals(Arrays.asList("毛不易", "周深"), LocalLibrary.splitArtists("毛不易, 周深"));
        assertEquals(Arrays.asList("宋冬野", "马頔"), LocalLibrary.splitArtists("宋冬野、马頔"));
        // Not split: band names with "&", ",", or a bare "/".
        assertEquals(Collections.singletonList("Simon & Garfunkel"), LocalLibrary.splitArtists("Simon & Garfunkel"));
        assertEquals(Collections.singletonList("Earth, Wind & Fire"), LocalLibrary.splitArtists("Earth, Wind & Fire"));
        assertEquals(Collections.singletonList("AC/DC"), LocalLibrary.splitArtists("AC/DC"));
        // Repeats and spacing.
        assertEquals(Collections.singletonList("Yo-Yo Ma"), LocalLibrary.splitArtists("  Yo-Yo  Ma ~ yo-yo ma "));
        assertTrue(LocalLibrary.splitArtists("  ").isEmpty());
    }

    @Test public void eachArtistIsListedOnceWithAllTheirSongs() throws Exception {
        List<TidalClient.Track> library = Arrays.asList(
                track(-1, "Yo-Yo Ma", null), track(-2, "Kathryn Stott~Yo-Yo Ma", null),
                track(-3, "Chloe Chua~Hans Graf~Singapore Symphony Orchestra", null),
                track(-4, "Chloe Chua~Rodolfo Barráez~Singapore Symphony Orchestra", null),
                track(-5, "ＹＯ-ＹＯ　ＭＡ", null)); // full-width
        Map<String, List<Long>> artists = new LinkedHashMap<>();
        for (TidalClient.Track t : library) {
            for (LocalLibrary.LocalGroup g : LocalLibrary.groupsFor(t, 3)) {
                // Grouped by key (as the library does): full-width and case variants fall together.
                artists.computeIfAbsent(g.key.replace("\u0000", ""), k -> new ArrayList<>()).add(t.id);
            }
        }
        assertEquals(Arrays.asList(-1L, -2L, -5L), artists.get("yo-yo ma"));
        assertEquals(Arrays.asList(-3L, -4L), artists.get("chloe chua"));
        assertEquals(Arrays.asList(-3L, -4L), artists.get("singapore symphony orchestra"));
        assertEquals(6, artists.size()); // Yo-Yo Ma, Kathryn Stott, Chloe Chua, Hans Graf, SSO, Rodolfo Barráez
    }

    @Test public void membershipAndPrimaryGroup() throws Exception {
        TidalClient.Track duet = track(-2, "Kathryn Stott~Yo-Yo Ma", "Yo-Yo Ma");
        String yoyo = LocalLibrary.groupsFor(track(-1, "Yo-Yo Ma", null), 3).get(0).key;
        assertTrue(LocalLibrary.inGroup(duet, yoyo, 3));
        assertFalse(LocalLibrary.inGroup(track(-9, "Mogwai", null), yoyo, 3));
        assertEquals("Kathryn Stott", LocalLibrary.groupFor(duet, 3).label); // opening "the artist" uses the first name
        assertEquals("Yo-Yo Ma", LocalLibrary.groupFor(duet, 4).label);
        assertEquals("未知艺人", LocalLibrary.groupFor(track(-8, "", null), 3).label);
        // Other categories are unchanged: one group each.
        assertEquals(1, LocalLibrary.groupsFor(duet, 1).size());
        assertEquals("A-2", LocalLibrary.groupFor(duet, 1).label);
    }
}
