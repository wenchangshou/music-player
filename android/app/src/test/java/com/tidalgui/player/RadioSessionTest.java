package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class RadioSessionTest {
    private static JSONObject row(long id) throws Exception {
        return new JSONObject().put("id", id).put("title", "曲 " + id).put("artist", "歌手")
                .put("reason", "常听这位歌手").put("recSection", "radio").put("recBucket", "explore")
                .put("recBatch", "b01");
    }

    private static JSONObject response() throws Exception {
        JSONArray rows = new JSONArray();
        for (long i = 1; i <= 6; i++) {
            JSONObject track = row(-i);
            if (i <= 3) track.put("radioWork", "work-1");
            rows.put(track);
        }
        return new JSONObject().put("tracks", rows).put("batchId", "b01").put("mode", "classical");
    }

    private static List<RadioSession.Song> batch(JSONObject data) throws Exception {
        return RadioSession.batch(data, 5, Collections.emptyList(), new CloudPersonal.Feedback(new JSONObject()), 100);
    }

    @Test public void oldAndPartialServersNeverExposeDefaults() throws Exception {
        JSONObject home = new JSONObject();
        for (String key : new String[]{"mix","recent","favorites","frequent","rediscover","favoriteIds","archiveIds"})
            home.put(key, new JSONArray());
        assertNull(new CloudPersonal.Home(home, null).radio);
        home.put("radio", new JSONObject().put("mode", "smart").put("version", 0));
        assertNull(new CloudPersonal.Home(home, null).radio);
        home.put("radioSupported", true);
        RadioSession.Defaults initial = new CloudPersonal.Home(home, null).radio;
        assertEquals(0, initial.mode);
        for (int i = 0; i < 7; i++) {
            JSONObject saved = initial.save(i);
            assertEquals("default", saved.getString("edit"));
            assertEquals(RadioSession.MODES[i], saved.getString("mode"));
            assertEquals(0, saved.getLong("expectedVersion"));
            assertEquals("personal-radio", saved.getString("action"));
            assertFalse(saved.has("recentIds"));
        }
        home.getJSONObject("radio").put("mode", "future");
        assertNull(new CloudPersonal.Home(home, null).radio);
        home.getJSONObject("radio").put("mode", "hifi").put("version", -1);
        assertNull(new CloudPersonal.Home(home, null).radio);
    }

    @Test public void startAndChangePreserveTheWorkThenAllManualItems() throws Exception {
        RadioSession s = new RadioSession("a", 5, 0);
        TidalClient.Track manual = CloudPersonal.fromServer(row(-900));
        List<TidalClient.Track> queue = new ArrayList<>(Collections.singletonList(manual));
        s.append(queue, batch(response()), true);
        assertEquals(7, queue.size());
        assertSame(manual, queue.get(3));
        assertEquals(3, s.afterWork(queue, 0));
        assertEquals(3, s.afterWork(queue, 2));
        assertEquals(4, s.afterWork(queue, 3));
        assertEquals("常听这位歌手", s.lookup(queue.get(0)).reason);
        assertEquals("radio", s.lookup(queue.get(0)).origin.section);
        assertNull(s.lookup(manual));
        TidalClient.Track repeated = s.manual(Collections.singletonList(queue.get(6))).get(0);
        queue.add(repeated);
        assertNotSame(repeated, queue.get(6));
        s.prune(queue, 1);
        assertEquals(5, queue.size());
        assertSame(manual, queue.get(3));
        assertSame(repeated, queue.get(4));
        assertEquals(-3, queue.get(2).id);
        assertNull(s.lookup(repeated));
    }

    @Test public void refillDoesNotDisturbCurrentOrPendingManualSongs() throws Exception {
        RadioSession s = new RadioSession("a", 5, 0);
        TidalClient.Track current = CloudPersonal.fromServer(row(-30));
        TidalClient.Track manual = CloudPersonal.fromServer(row(-31));
        List<TidalClient.Track> queue = new ArrayList<>();
        queue.add(current);
        queue.add(manual);
        s.append(queue, batch(response()), false);
        assertSame(current, queue.get(0));
        assertSame(manual, queue.get(1));
        assertEquals(8, queue.size());
        s.prune(queue, 0);
        assertEquals(2, queue.size());
        assertSame(manual, queue.get(1));
    }

    @Test public void staleResponsesDoNotRepeatOrTruncateClassicalWorks() throws Exception {
        JSONObject data = response();
        List<TidalClient.Track> queue = Collections.singletonList(CloudPersonal.fromServer(row(-2)));
        CloudPersonal.Feedback feedback = new CloudPersonal.Feedback(new JSONObject().put("archiveIds", new JSONArray("[-4]")));
        List<RadioSession.Song> fresh = RadioSession.batch(data, 5, queue, feedback, 10);
        assertEquals(2, fresh.size());
        assertEquals(-5, fresh.get(0).track.id);
        data.getJSONArray("tracks").getJSONObject(0).put("recBatch", "other");
        data.getJSONArray("tracks").getJSONObject(4).put("recSection", "now");
        assertEquals(2, batch(data).size());
        assertThrows(IllegalArgumentException.class, () -> batch(data.put("mode", "other")));
    }

    @Test public void pauseAndSessionIsolationKeepTransientHintsPrivate() throws Exception {
        RadioSession s = new RadioSession("a", 0, 0);
        for (int i = 1; i <= 20; i++) s.played(-i, i == 5, i);
        s.left(-18, true, 31);
        s.left(-19, true, 32);
        assertEquals(2, s.consecutiveSkips);
        s.boost(-19, true, 33);
        assertEquals(0, s.consecutiveSkips);
        JSONObject next = s.request(3, "more", -20, true, Collections.emptyList(), -1, 40);
        assertEquals("nostalgia", next.getString("mode"));
        assertEquals("more", next.getString("steer"));
        assertEquals(-20, next.getInt("seedId"));
        assertEquals(12, next.getJSONArray("recentIds").length());
        assertEquals(-9, next.getJSONArray("recentIds").getInt(0));
        assertEquals("[-5,-19]", next.getJSONArray("boostIds").toString());
        assertEquals("[-18]", next.getJSONArray("skipIds").toString());
        s.pauseUntil = 100;
        s.played(-21, true, 42);
        s.left(-20, true, 50);
        JSONObject paused = s.request(0, "", 0, false, Collections.emptyList(), -1, 60);
        for (String key : new String[]{"recentIds","boostIds","skipIds","seedId","steer"}) assertFalse(paused.has(key));
        assertEquals("[-5,-19]", s.request(0, "", 0, false, Collections.emptyList(), -1, 101).getJSONArray("boostIds").toString());
        RadioSession other = new RadioSession("b", 0, 0);
        assertEquals(0, other.request(0, "", 0, false, Collections.emptyList(), -1, 101).getJSONArray("boostIds").length());
    }

    @Test public void forgettingHistoryClearsAllTransientSignalsWithoutStoppingTheStation() throws Exception {
        RadioSession s = new RadioSession("a", 5, 0);
        List<TidalClient.Track> queue = new ArrayList<>();
        s.append(queue, batch(response()), true);
        s.played(-1, true, 40);
        s.left(-2, true, 50);
        s.clearHints();
        JSONObject body = s.request(5, "", -1, true, queue, 0, 60);
        for (String field : new String[]{"recentIds","skipIds","boostIds"}) assertEquals(0, body.getJSONArray(field).length());
        assertFalse(s.hasHeard(-1));
        assertEquals(0, s.consecutiveSkips);
        assertEquals(6, body.getJSONArray("excludeIds").length());
        assertNotNull(s.lookup(queue.get(0)));
    }

    @Test public void boundedExclusionsFavorCurrentSongAndUpcomingQueue() throws Exception {
        RadioSession s = new RadioSession("a", 0, 0);
        List<TidalClient.Track> queue = new ArrayList<>();
        for (int i = 1; i <= 1000; i++) queue.add(CloudPersonal.fromServer(row(-i)));
        JSONArray ids = s.request(0, "", -650, false, queue, 649, 200).getJSONArray("excludeIds");
        assertEquals(512, ids.length());
        assertTrue(CloudPersonal.ids(ids).contains(-650L));
        assertTrue(CloudPersonal.ids(ids).contains(-999L));
    }

    @Test public void onlyDeliberateEarlyDeparturesInfluenceTheStation() {
        CloudPersonal.Play play = new CloudPersonal.Play("a", -1, 1000L, "manual");
        assertFalse(RadioController.quickSkip(play, 1, 60));
        play.skipped = true;
        assertFalse(RadioController.quickSkip(play, 0, 60));
        assertTrue(RadioController.quickSkip(play, 1, 60));
        assertTrue(RadioController.quickSkip(play, 2999, 4));
        assertFalse(RadioController.quickSkip(play, 3000, 4));
        assertTrue(RadioController.quickSkip(play, 3499, 7));
        assertFalse(RadioController.quickSkip(play, 3500, 7));
        assertFalse(RadioController.quickSkip(play, 30000, 200));
        play.ended = true;
        assertFalse(RadioController.quickSkip(play, 1000, 200));
    }
}
