package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.TimeZone;

import static org.junit.Assert.*;

public class MusicProfileTest {
    private static JSONObject home() throws Exception {
        JSONObject data = new JSONObject();
        for (String k : new String[]{"mix", "recent", "favorites", "frequent", "rediscover", "familiar", "explore",
                "favoriteIds", "archiveIds", "memories"}) data.put(k, new JSONArray());
        return data;
    }

    private static JSONObject recommendation(long id) throws Exception {
        return new JSONObject().put("id", id).put("title", "Example").put("artist", "Artist").put("album", "Release")
                .put("recSection", "now").put("recBatch", "abc_21-xyz").put("recBucket", "explore")
                .put("reason", "近 7 天常听这位歌手");
    }

    private static JSONObject tuning() throws Exception {
        return new JSONObject().put("version", 128L).put("pauseUntil", 0L).put("familiar", 60)
                .put("rediscover", 20).put("explore", 20).put("taste", "balanced").put("fatigue", "strong");
    }

    @Test public void smartModeNeverOverwritesTheExplicitMixOrLegacySettings() throws Exception {
        JSONObject envelope = new JSONObject().put("tuning", tuning());
        RecommendationTuning old = RecommendationTuning.from(envelope);
        assertFalse(old.smartSupported);
        assertFalse(old.smart(true).request(null).getJSONObject("tuning").has("smartMix"));
        envelope.getJSONObject("tuning").put("smartMix", false);
        RecommendationTuning base = RecommendationTuning.from(envelope);
        assertTrue(base.smartSupported);
        RecommendationTuning draft = base.smart(true);
        assertFalse(base.sameSettings(draft));
        assertTrue(draft.adjust(2, 30).choices(2, 0).request(null).getJSONObject("tuning").getBoolean("smartMix"));
        assertFalse(draft.request(true).has("tuning"));
        assertFalse(draft.defaults().smartMix);
        assertTrue(draft.sameSettings(draft.exact(new int[]{60, 20, 20})));
        JSONObject effective = new JSONObject().put("familiar", 50).put("rediscover", 35)
                .put("explore", 15).put("adaptive", true);
        envelope.put("effectiveMix", effective);
        assertEquals(50, draft.effective(envelope).share(0));
        assertEquals(60, draft.request(null).getJSONObject("tuning").getInt("familiar"));
        assertSame(base, base.effective(envelope));
        RecommendationTuning noExplore = draft.adjust(2, 0);
        assertSame(noExplore, noExplore.effective(envelope));
        effective.put("explore", 30);
        assertSame(draft, draft.effective(envelope));
    }

    @Test public void newShelvesRequireSupportRespectFeedbackAndKeepSourceSeparateFromHistory() throws Exception {
        JSONObject data = home().put("batchId", "abc_21-xyz");
        JSONArray rows = new JSONArray().put(recommendation(-5)).put(recommendation(-7));
        for (String s : new String[]{"now", "rising", "forYou", "fromTrack", "mix", "recent", "favorites"}) data.put(s, rows);
        data.put("archiveIds", new JSONArray("[-7]"));
        CloudPersonal.Home old = new CloudPersonal.Home(data, null);
        assertFalse(old.learning);
        assertFalse(Arrays.asList(old.smartKeys).contains("now"));
        assertTrue(old.mix.origins.isEmpty());
        CloudPersonal.Home feed = new CloudPersonal.Home(data.put("learningSupported", true), null);
        assertEquals("此刻想听", feed.smartTitles[0]);
        assertEquals("now", feed.smartKeys[0]);
        for (String key : new String[]{"now", "rising", "forYou", "fromTrack"}) {
            CloudPersonal.Shelf shelf = feed.lists.get(key);
            assertEquals(-5, shelf.tracks.get(0).id);
            assertEquals(1, shelf.tracks.size());
            assertEquals(1, shelf.origins.size());
        }
        assertTrue(feed.liked.origins.isEmpty());
        assertTrue(feed.recent.origins.isEmpty());
        assertEquals(2, feed.recent.tracks.size());
    }

    @Test public void bindingAppliesOnlyToTheQueueTracksAndOriginalAccount() throws Exception {
        JSONObject data = home().put("learningSupported", true).put("batchId", "abc_21-xyz")
                .put("now", new JSONArray().put(recommendation(-6)).put(recommendation(-8)));
        CloudPersonal.Shelf shelf = new CloudPersonal.Home(data, null).lists.get("now");
        TidalClient.Track song = shelf.tracks.get(0);
        CloudPersonal.RecommendationQueue queue = new CloudPersonal.RecommendationQueue("alice", shelf, shelf.tracks);
        assertNull(queue.find("bob", song));
        assertNull(queue.find("alice", CloudPersonal.fromServer(recommendation(song.id))));
        assertNotNull(queue.find("alice", shelf.tracks.get(1)));
        CloudPersonal.Play play = new CloudPersonal.Play("alice", song.id, 1777500000000L, "auto", queue.find("alice", song));
        JSONObject first = play.event(31400, "Android");
        assertEquals("explore", first.getString("recBucket"));
        assertEquals("now", first.getString("recSection"));
        assertEquals("abc_21-xyz", first.getString("recBatch"));
        assertEquals(TimeZone.getDefault().getOffset(1777500000000L) / 60000, first.getInt("utcOffset"));
        play.ended = true;
        JSONObject last = play.event(210000, "Android");
        assertTrue(last.getBoolean("ended"));
        assertEquals(first.getString("recBatch"), last.getString("recBatch"));
        assertEquals(first.getString("playId"), last.getString("playId"));
        assertFalse(last.has("endReason"));
        assertNull(CloudPersonal.Origin.parse(recommendation(-2), "other-batch"));
        assertNull(CloudPersonal.Origin.parse(recommendation(-2).put("recBucket", "other"), "abc_21-xyz"));
    }

    @Test public void aFastManualSkipIsDistinctFromAPauseOrConnectionLoss() throws Exception {
        CloudPersonal.Play play = new CloudPersonal.Play("alice", -3, 1777500000000L, "manual");
        assertFalse(play.shouldSend(2100, 300, false));
        assertFalse(play.event(3100, "Android").has("endReason"));
        assertFalse(play.event(3100, "Android").has("recBatch"));
        play.skipped = true;
        assertFalse(play.shouldSend(0, 300, false));
        assertTrue(play.shouldSend(1, 300, false));
        assertEquals("skip", play.event(1000, "Android").getString("endReason"));
        play.submitted = 3100;
        assertTrue(play.shouldSend(3100, 300, false));
        play.endSubmitted = true;
        assertFalse(play.shouldSend(3100, 300, false));
        assertFalse(play.shouldSend(2200, 300, false));
    }

    @Test public void profileEditingUsesOnlyTheRequestedOperation() throws Exception {
        JSONObject read = MusicProfile.request("", "", "");
        assertEquals("library", read.getString("op"));
        assertEquals("personal-profile", read.getString("action"));
        assertEquals(2, read.length());
        for (String key : MusicProfile.DIMENSIONS) {
            for (String edit : new String[]{"mute", "unmute"}) {
                JSONObject body = MusicProfile.request(edit, key, "例子");
                assertEquals(edit, body.getString("edit"));
                assertEquals(key, body.getString("dimension"));
                assertEquals("例子", body.getString("name"));
            }
        }
        for (String edit : new String[]{"clearWeek", "reset"}) {
            JSONObject body = MusicProfile.request(edit, "artists", "unused");
            assertEquals(edit, body.getString("edit"));
            assertFalse(body.has("name"));
            assertFalse(body.has("dimension"));
        }
        assertThrows(IllegalArgumentException.class, () -> MusicProfile.request("mute", "bad-key", "name"));
        assertThrows(IllegalArgumentException.class, () -> MusicProfile.request("mute", "artists", " "));
        assertThrows(IllegalArgumentException.class, () -> MusicProfile.request("delete", "", ""));
    }

    @Test public void readWindowAndDeduplicatePlayableDiscoveriesWithoutAReadyCatalogue() throws Exception {
        JSONObject periods = new JSONObject();
        for (String key : MusicProfile.WINDOWS) periods.put(key, new JSONObject().put("plays", 8).put("days", 3));
        JSONObject source = new JSONObject().put("windows", periods).put("period", "下午")
                .put("stats", new JSONObject().put("replayed", 2).put("eligible", 5).put("replayRate", 40))
                .put("discoveries", new JSONArray().put(recommendation(-9)).put(recommendation(-9)).put(recommendation(17)));
        MusicProfile profile = new MusicProfile(new JSONObject().put("profile", source).put("tuning", tuning()), null);
        assertEquals(8, profile.windows.getJSONObject("quarter").getInt("plays"));
        assertEquals("下午", profile.period);
        assertEquals(40, profile.stats.getInt("replayRate"));
        assertEquals(1, profile.songs.size());
        assertEquals(-9, profile.songs.get(0).id);
        assertTrue(CloudPersonal.cloudTrack(profile.songs.get(0)));
        assertThrows(Exception.class, () -> new MusicProfile(new JSONObject(), null));
    }
}
