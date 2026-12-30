package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class SoundProfileTest {
    private static JSONObject response() throws Exception {
        JSONObject result = new JSONObject();
        for (String field : new String[]{"mix", "recent", "frequent", "favorites", "rediscover",
                "favoriteIds", "archiveIds", "explore", "familiar"}) result.put(field, new JSONArray());
        JSONObject windows = new JSONObject();
        for (String period : MusicProfile.WINDOWS) windows.put(period, new JSONObject());
        result.put("profile", new JSONObject().put("windows", windows));
        result.put("learningSupported", true).put("batchId", "abc");
        result.put("soundSupported", true).put("sound", new JSONObject().put("analyzed", 3)
                .put("total", 5).put("transition", "rise"));
        return result;
    }

    private static JSONObject row(long id, String section) throws Exception {
        JSONObject sound = new JSONObject().put("bpm", 0).put("tags", new JSONArray().put("低频饱满").put("节奏舒缓"));
        return new JSONObject().put("id", id).put("title", "单曲").put("artist", "歌手").put("sound", sound)
                .put("recSection", section).put("recBucket", "explore").put("recBatch", "abc");
    }

    @Test public void hideUnsupportedFeaturesOnOldOrIncompleteServers() throws Exception {
        JSONObject data = response().put("soundGems", new JSONArray().put(row(-1, "soundGems")));
        data.remove("soundSupported");
        CloudPersonal.Home old = new CloudPersonal.Home(data, null);
        assertNull(old.sound);
        assertTrue(old.soundGems.tracks.isEmpty());
        assertTrue(old.recordings.isEmpty());
        assertNull(new MusicProfile(data, null).sound);
        data.put("soundSupported", true).getJSONObject("sound").put("transition", "future");
        assertNull(SoundProfile.parse(data));
        data.getJSONObject("sound").put("transition", "natural").remove("total");
        assertNull(SoundProfile.parse(data));
        data.remove("sound");
        assertNull(SoundProfile.parse(data));
    }

    @Test public void homeGemsRespectExclusionsAndKeepRecommendationAttribution() throws Exception {
        JSONObject data = response();
        JSONArray rows = new JSONArray();
        for (long id : new long[]{-2, -2, 2, -3, -4}) rows.put(row(id, "gems"));
        data.put("soundGems", rows).put("archiveIds", new JSONArray("[-3]")).put("dislikedIds", new JSONArray("[-4]"));
        CloudPersonal.Home home = new CloudPersonal.Home(data, null);
        assertEquals(1, home.soundGems.tracks.size());
        assertEquals(1, home.recordings.size());
        assertEquals("低频饱满 · 节奏舒缓", home.recordings.get(-2L).description);
        TidalClient.Track song = home.soundGems.tracks.get(0);
        CloudPersonal.RecommendationQueue source = new CloudPersonal.RecommendationQueue("first", home.soundGems,
                home.soundGems.tracks);
        assertEquals("gems", source.find("first", song).section);
        assertNull(source.find("second", song));
        assertNull(new CloudPersonal.Home(response(), null).recordings.get(-2L));
    }

    @Test public void querySupportsAllFiltersAndUsesTheSelectedShelf() throws Exception {
        String[] keys = {"all", "artist", "fresh", "hifi"};
        for (int i = 0; i < keys.length; i++) {
            JSONObject query = SoundProfile.similar(-11, i);
            assertEquals("personal-home", query.getString("action"));
            assertEquals("fromTrack", query.getString("section"));
            assertEquals(-11, query.getLong("seedId"));
            assertEquals(keys[i], query.getString("soundFilter"));
            assertFalse(query.has("edit"));
        }
        assertThrows(IllegalArgumentException.class, () -> SoundProfile.similar(1, 0));
        assertThrows(IllegalArgumentException.class, () -> SoundProfile.similar(-1, 4));
        JSONObject data = response().put("fromTrack", new JSONArray().put(row(-7, "fromTrack")))
                .put("tracks", new JSONArray().put(row(-8, "fromTrack")));
        CloudPersonal.Home chosen = new CloudPersonal.Home(data, null, "fromTrack");
        assertEquals(-8, chosen.lists.get("fromTrack").tracks.get(0).id);
        assertEquals(-7, new CloudPersonal.Home(data, null).lists.get("fromTrack").tracks.get(0).id);
    }

    @Test public void onlyAnalyzedServerTracksCanCreateSoundFeedback() throws Exception {
        JSONObject parsed = row(-5, "now").getJSONObject("sound").put("bpm", 96);
        assertNull(SoundProfile.Recording.parse(-5, null));
        assertNull(SoundProfile.Recording.parse(-5, new JSONObject()));
        assertNull(SoundProfile.Recording.parse(5, parsed));
        SoundProfile.Recording recording = SoundProfile.Recording.parse(-5, parsed);
        assertEquals("低频饱满 · 节奏舒缓 · 96 BPM", recording.description);
        String[] keys = {"tempo", "tone", "bass", "dynamics", "quiet", "overall", "noisy", "fast", "heavy", "flat", "today"};
        assertEquals(keys.length, SoundProfile.Signal.values().length);
        for (SoundProfile.Signal signal : SoundProfile.Signal.values()) {
            JSONObject body = recording.submit(signal);
            assertEquals("personal-profile", body.getString("action"));
            assertEquals("sound", body.getString("edit"));
            assertEquals(-5, body.getLong("id"));
            assertEquals(keys[signal.ordinal()], body.getString("signal"));
            assertFalse(body.has("key"));
        }
    }

    @Test public void profileRendersDaysAndUndoUsesOnlyTheExactServerVersionAndKey() throws Exception {
        JSONObject data = response();
        JSONObject learned = new JSONObject().put("label", "日常 · 低频饱满").put("days", 4).put("bpm", 96)
                .put("tags", new JSONArray().put("低频饱满").put(JSONObject.NULL).put("节奏舒缓"));
        data.getJSONObject("sound").put("profiles", new JSONArray().put(learned).put(new JSONObject()));
        JSONArray corrections = new JSONArray();
        long version = 4_481_399_134_997L;
        for (String key : new String[]{"sound:fb:studio:tempo", "sound:transition", "deep:scene", "sound:fb:"})
            corrections.put(new JSONObject().put("key", key).put("label", "喜欢这种节奏").put("version", version));
        corrections.put(new JSONObject().put("key", "sound:fb:b").put("label", "太吵").put("version", -1));
        data.getJSONObject("sound").put("feedback", corrections);
        SoundProfile sound = new MusicProfile(data, null).sound;
        assertEquals(3, sound.analyzed);
        assertEquals(5, sound.total);
        assertEquals(2, sound.transition);
        assertEquals(Collections.singletonList("日常 · 低频饱满 · 4 天\n节奏舒缓 · 96 BPM"), sound.profiles);
        assertEquals(1, sound.feedback.size());
        JSONObject undo = sound.feedback.get(0).undo();
        assertEquals("personal-profile", undo.getString("action"));
        assertEquals("undoSound", undo.getString("edit"));
        assertEquals(version, undo.getLong("version"));
        assertEquals("sound:fb:studio:tempo", undo.getString("key"));
        assertFalse(undo.has("id"));
        assertTrue(new MusicProfile(response(), null).sound.feedback.isEmpty());
    }

    @Test public void transitionsOnlyEditTheListenersPreference() throws Exception {
        String[] keys = {"natural", "steady", "rise", "relax"};
        for (int i = 0; i < keys.length; i++) {
            JSONObject change = SoundProfile.transition(i);
            assertEquals("personal-profile", change.getString("action"));
            assertEquals("transition", change.getString("edit"));
            assertEquals(keys[i], change.getString("mode"));
            assertFalse(change.has("signal"));
            assertFalse(change.has("soundSeedId"));
        }
        assertThrows(IllegalArgumentException.class, () -> SoundProfile.transition(-1));
    }

    @Test public void radioKeepsSoundSeedAcrossRefillsButNeverSharesItWithNewListenersOrOtherModes() throws Exception {
        RadioSession station = new RadioSession("first", 0, 0);
        station.soundSeedId = -100;
        List<TidalClient.Track> queue = new ArrayList<>();
        queue.add(CloudPersonal.fromServer(row(-31, "now")));
        queue.add(CloudPersonal.fromServer(row(-32, "now")));
        JSONObject next = station.request(0, "", -31, true, queue, 0, 40, station.soundSeedId,
                station.transitionId(queue, 0, false));
        assertEquals("smart", next.getString("mode"));
        assertEquals(-100, next.getLong("soundSeedId"));
        assertEquals(-31, next.getLong("seedId"));
        assertEquals(-32, next.getLong("transitionId"));
        assertFalse(station.request(2, "", -31, false, queue, 0, 40).has("soundSeedId"));
        assertEquals(-100, station.request(0, "switch", -31, false, queue, 0, 40).getLong("soundSeedId"));
        RadioSession other = new RadioSession("second", 0, 0);
        assertFalse(other.request(0, "", -31, false, queue, 0, 40).has("soundSeedId"));
        assertFalse(other.request(0, "", 0, false, queue, 0, 40, 11, 12).has("transitionId"));
        assertEquals(0, other.transitionId(Collections.emptyList(), -1, false));
    }

    @Test public void steeringUsesTheLastRetainedTrackWithoutMutatingAnUnconfirmedQueue() throws Exception {
        RadioSession station = new RadioSession("listener", 5, 0);
        List<TidalClient.Track> queue = new ArrayList<>();
        JSONArray rows = new JSONArray().put(row(-1, "radio").put("radioWork", "symphony"))
                .put(row(-2, "radio").put("radioWork", "symphony")).put(row(-3, "radio"));
        JSONObject response = new JSONObject().put("tracks", rows).put("batchId", "abc").put("mode", "classical");
        station.append(queue, RadioSession.batch(response, 5, queue, new CloudPersonal.Feedback(new JSONObject()), 50), true);
        assertEquals("低频饱满 · 节奏舒缓", station.lookup(queue.get(0)).recording.description);
        assertEquals(-2, station.transitionId(queue, 0, true));
        queue.add(2, CloudPersonal.fromServer(row(-4, "mix")));
        assertEquals(-4, station.transitionId(queue, 0, true));
        assertEquals(-3, station.transitionId(queue, 0, false));
        assertEquals(4, queue.size());
        station.prune(queue, 0);
        assertEquals(3, queue.size());
        assertEquals(-4, queue.get(2).id);
    }
}
