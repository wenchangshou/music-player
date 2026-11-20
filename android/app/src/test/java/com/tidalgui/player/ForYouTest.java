package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.TimeZone;

/** Listening log, personal signals, 「接下来听」 and the home 「为你推荐」 shelves. */
public class ForYouTest {
    private static final TimeZone UTC = TimeZone.getTimeZone("UTC");

    private static long at(int day, int hour) {
        Calendar c = Calendar.getInstance(UTC);
        c.clear();
        c.set(2026, Calendar.NOVEMBER, day, hour, 0, 0);
        return c.getTimeInMillis();
    }

    private static TidalClient.Track track(long id, String title, String artist, String album, String genre) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id).put("title", title)
                .put("artist", new JSONObject().put("name", artist))
                .put("album", new JSONObject().put("title", album)).put("genre", genre));
    }

    private static ListeningLog.Entry play(TidalClient.Track t, long when, long played, long duration) {
        return ListeningLog.Entry.of(t, when, played, duration);
    }

    @Test public void classifiesSkipsAndCompletesAndRoundTrips() throws Exception {
        TidalClient.Track t = track(-1, "A", "X", "Alb", "后摇 · 氛围后摇");
        assertTrue(play(t, 0, 12, 300).skipped);
        assertFalse(play(t, 0, 12, 300).completed);
        assertTrue(play(t, 0, 250, 300).completed);
        assertFalse(play(t, 0, 120, 300).skipped);
        assertFalse(play(t, 0, 10, 40).skipped); // very short tracks are never "skipped"
        ListeningLog.Entry back = ListeningLog.Entry.parse(play(t, 123, 250, 300).json().toString());
        assertEquals(123, back.at);
        assertEquals(-1, back.id);
        assertEquals("后摇 · 氛围后摇", back.genre);
        assertTrue(back.completed);
        assertNull(ListeningLog.Entry.parse("not json"));
    }

    @Test public void hourWindowWrapsAroundMidnight() {
        assertEquals(2, ListeningStats.hourDistance(23, 1));
        assertEquals(0, ListeningStats.hourDistance(5, 5));
        assertEquals(12, ListeningStats.hourDistance(0, 12));
    }

    @Test public void albumMinutesCountOnlyThisTimeOfDayAndRealListening() throws Exception {
        TidalClient.Track night = track(-1, "N", "Sigur Rós", "Takk", "后摇");
        TidalClient.Track day = track(-2, "D", "毛不易", "平凡的一天", "民谣");
        List<ListeningLog.Entry> log = Arrays.asList(
                play(night, at(10, 23), 600, 600), play(night, at(11, 0), 300, 300),
                play(day, at(11, 14), 600, 600), play(night, at(12, 23), 10, 300)); // the last one is a skip
        java.util.Map<String, Double> m = ListeningStats.albumMinutesAt(log, at(13, 23), 23, 2, 60, UTC);
        assertEquals(15.0, m.get(ListeningStats.albumKey(night)), 0.01);
        assertNull(m.get(ListeningStats.albumKey(day)));
    }

    @Test public void oftenSkippedSongsSinkAndHabitualAlbumsRise() throws Exception {
        TidalClient.Track skipped = track(-1, "S", "A", "AlbS", "流行");
        TidalClient.Track loved = track(-2, "L", "B", "AlbL", "后摇");
        List<ListeningLog.Entry> log = new ArrayList<>();
        for (int i = 0; i < 3; i++) log.add(play(skipped, at(10 + i, 22), 8, 240));
        for (int i = 0; i < 4; i++) log.add(play(loved, at(10 + i, 23), 600, 600));
        AutoDj.Signals signals = ListeningStats.signals(log, at(15, 23), UTC);
        assertEquals(-3, signals.adjust(skipped), 0.001);
        assertEquals(1.5, signals.adjust(loved), 0.001);
        assertEquals(0, ListeningStats.signals(Collections.emptyList(), 0, UTC).adjust(loved), 0.001);
    }

    @Test public void nextPicksSkipCurrentAlbumAndRepeatAlbums() throws Exception {
        TidalClient.Track current = track(-1, "Now", "Sigur Rós", "Takk", "后摇");
        List<TidalClient.Track> lib = new ArrayList<>();
        lib.add(current);
        lib.add(track(-2, "Same album", "Sigur Rós", "Takk", "后摇"));
        lib.add(track(-3, "Mog 1", "Mogwai", "Hardcore", "后摇"));
        lib.add(track(-4, "Mog 2", "Mogwai", "Hardcore", "后摇"));
        lib.add(track(-5, "GIAA", "God is an Astronaut", "All Is Violent", "后摇"));
        lib.add(track(-6, "Sigur other", "Sigur Rós", "Ágætis byrjun", "后摇"));
        List<AutoDj.Candidate> pool = Recommender.nextPool(Collections.singletonList(current),
                Collections.singleton(current.id), lib, AutoDj.Signals.NONE, new Random(1));
        List<Recommender.Suggestion> picks = Recommender.pickNext(pool, current, 3);
        assertEquals(3, picks.size());
        java.util.Set<String> albums = new java.util.HashSet<>();
        for (Recommender.Suggestion s : picks) {
            assertFalse(s.track.album.equals("Takk"));
            assertTrue(albums.add(s.track.album));
            assertFalse(s.reason.isEmpty());
        }
    }

    @Test public void parsesAiNextPicksWithReasons() throws Exception {
        TidalClient.Track current = track(-1, "Now", "A", "Cur", "后摇");
        List<AutoDj.Candidate> pool = Arrays.asList(
                new AutoDj.Candidate(track(-2, "One", "B", "X", "后摇"), 1),
                new AutoDj.Candidate(track(-3, "Two", "C", "X", "后摇"), 1),
                new AutoDj.Candidate(track(-4, "Three", "D", "Cur", "后摇"), 1),
                new AutoDj.Candidate(track(-5, "Four", "E", "Y", "后摇"), 1));
        String reply = "{\"picks\":[{\"id\":\"c1\",\"reason\":\"同样空灵的吉他回声\"},{\"id\":\"c2\"},"
                + "{\"id\":\"c3\",\"reason\":\"同专辑\"},{\"id\":\"c9\"},{\"id\":\"c4\",\"reason\":\"这是一条特别特别特别特别特别长的推荐理由\"}]}";
        List<Recommender.Suggestion> picks = Recommender.parseNext(reply, pool, current, 3);
        assertEquals(Arrays.asList("One", "Four"), Arrays.asList(picks.get(0).track.title, picks.get(1).track.title));
        assertEquals("同样空灵的吉他回声", picks.get(0).reason);
        assertEquals(20, picks.get(1).reason.length());
    }

    @Test public void forNowStartsFromGenreAndBecomesPersonal() throws Exception {
        List<TidalClient.Track> lib = new ArrayList<>();
        String[][] albums = {{"后摇", "P1"}, {"后摇", "P2"}, {"古典", "C1"}, {"爵士", "J1"}, {"流行", "Pop1"}, {"流行", "Pop2"}};
        long id = -1;
        for (String[] a : albums) for (int i = 0; i < 2; i++) lib.add(track(id--, a[1] + i, "Artist " + a[1], a[1], a[0]));
        // Cold start at night: night-friendly genres only, no pop.
        Recommender.Shelf cold = Recommender.forNow(lib, Collections.emptyList(), at(20, 23), UTC, 10);
        assertFalse(cold.personal);
        assertEquals("适合此刻 · 深夜", cold.title);
        assertEquals(4, cold.albums.size());
        for (List<TidalClient.Track> a : cold.albums) assertFalse(AutoDj.genre(a.get(0)).equals("流行"));
        // Same day and slot gives the same order; it is stable across renders.
        assertEquals(cold.albums.get(0).get(0).album,
                Recommender.forNow(lib, Collections.emptyList(), at(20, 23), UTC, 10).albums.get(0).get(0).album);
        // With habits at this hour, it becomes 「此刻常听」 led by the most-played album, even if it is pop.
        List<ListeningLog.Entry> log = new ArrayList<>();
        for (int i = 0; i < 3; i++) log.add(play(lib.get(8), at(10 + i, 23), 900, 900));   // Pop1
        log.add(play(lib.get(0), at(13, 22), 600, 600));                                    // P1
        log.add(play(lib.get(4), at(14, 0), 400, 400));                                     // C1
        Recommender.Shelf mine = Recommender.forNow(lib, log, at(20, 23), UTC, 10);
        assertTrue(mine.personal);
        assertEquals("此刻常听 · 深夜", mine.title);
        assertEquals("Pop1", mine.albums.get(0).get(0).album);
    }

    @Test public void longUnplayedNeedsRepeatPlaysAndAMonthAway() throws Exception {
        TidalClient.Track old = track(-1, "O", "A", "Old", "民谣");
        TidalClient.Track once = track(-2, "Q", "B", "Once", "民谣");
        TidalClient.Track recent = track(-3, "R", "C", "Recent", "民谣");
        List<TidalClient.Track> lib = Arrays.asList(old, once, recent);
        long now = at(30, 12);
        long longAgo = now - 60L * 86_400_000L;
        List<ListeningLog.Entry> log = Arrays.asList(play(old, longAgo, 300, 300), play(old, longAgo + 1000, 300, 300),
                play(once, longAgo, 300, 300), play(recent, longAgo, 300, 300), play(recent, now - 86_400_000L, 300, 300));
        Recommender.Shelf shelf = Recommender.longUnplayed(lib, log, now, 30, 10);
        assertEquals(1, shelf.albums.size());
        assertEquals("Old", shelf.albums.get(0).get(0).album);
    }

    @Test public void shelfTitleIsShortAndClean() {
        assertEquals("后摇与钢琴的低语", Recommender.parseShelfTitle("{\"title\":\"《后摇与钢琴的低语》。\"}"));
        assertNull(Recommender.parseShelfTitle("{\"title\":\"\"}"));
        assertNull(Recommender.parseShelfTitle("{\"title\":\"一个非常非常非常非常非常非常长的标题\"}"));
        assertNotNull(Recommender.bucket(3));
        assertEquals("清晨", Recommender.bucket(6).name);
        assertEquals("深夜", Recommender.bucket(22).name);
    }
}
