package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.*;

public class DeepProfileTest {
    private static JSONObject scene(boolean enabled) throws Exception {
        return new JSONObject().put("label", "周末 · 午后").put("days", 4)
                .put("enabled", enabled).put("hint", "你在这个时段常听爵士");
    }

    private static JSONObject home() throws Exception {
        JSONObject result = new JSONObject().put("learningSupported", true);
        for (String key : new String[]{"mix", "frequent", "favorites", "rediscover", "recent", "favoriteIds", "archiveIds"})
            result.put(key, new JSONArray());
        return result;
    }

    private static JSONObject profile() throws Exception {
        JSONObject windows = new JSONObject();
        for (String key : MusicProfile.WINDOWS) windows.put(key, new JSONObject().put("days", 3));
        JSONObject deep = new JSONObject().put("scene", scene(true));
        return new JSONObject().put("profile", new JSONObject().put("windows", windows)).put("deep", deep);
    }

    @Test public void oldServerAndMalformedResponsesDoNotExposeDeepActions() throws Exception {
        JSONObject response = home().put("scene", scene(true));
        assertNull(new CloudPersonal.Home(response, null).scene);
        assertNull(new MusicProfile(profile(), null).deep);
        response.put("deepSupported", true);
        assertEquals("周末 · 午后", new CloudPersonal.Home(response, null).scene.label);
        response.getJSONObject("scene").remove("enabled");
        assertNull(new CloudPersonal.Home(response, null).scene);
        response.put("scene", scene(true).put("label", JSONObject.NULL));
        assertNull(new CloudPersonal.Home(response, null).scene);
        assertNull(DeepProfile.parse(new JSONObject().put("deepSupported", true)));
        for (DeepProfile.Signal signal : DeepProfile.Signal.values()) assertFalse(signal.available(null));
    }

    @Test public void noMetadataLeaksToNextProfileAndSceneToggleOnlyTouchesScene() throws Exception {
        DeepProfile.Scene first = DeepProfile.Scene.parse(scene(true));
        DeepProfile.Scene second = DeepProfile.Scene.parse(scene(false));
        assertEquals(4, first.days);
        assertTrue(first.hint.contains("爵士"));
        assertFalse(second.hint.contains("爵士"));
        assertFalse(first.toggle().getBoolean("enabled"));
        assertTrue(second.toggle().getBoolean("enabled"));
        assertEquals("personal-profile", second.toggle().getString("action"));
        assertEquals("scene", second.toggle().getString("edit"));
        assertEquals(4, second.toggle().length());
        assertFalse(DeepProfile.Signal.SCENE_MORE.available(second));
        assertFalse(DeepProfile.Signal.SCENE_LESS.available(second));
        assertTrue(DeepProfile.Signal.LATER.available(second));
        assertThrows(IllegalArgumentException.class, () -> DeepProfile.Signal.SCENE_LESS.submit(-10, second));
    }

    @Test public void signedInCloudTracksHaveExactlyEightScopedActions() throws Exception {
        Set<String> keys = new HashSet<>();
        DeepProfile.Scene enabled = DeepProfile.Scene.parse(scene(true));
        for (DeepProfile.Signal signal : DeepProfile.Signal.values()) {
            JSONObject body = signal.submit(-23456789012L, enabled);
            assertTrue(keys.add(body.getString("signal")));
            assertEquals("library", body.getString("op"));
            assertEquals("personal-profile", body.getString("action"));
            assertEquals("deep", body.getString("edit"));
            assertEquals(-23456789012L, body.getLong("id"));
            assertEquals(5, body.length());
            assertThrows(IllegalArgumentException.class, () -> signal.submit(0, enabled));
            assertThrows(IllegalArgumentException.class, () -> signal.submit(74, enabled));
        }
        assertEquals(8, keys.size());
        for (String name : new String[]{"more", "later", "tired", "lessArtist", "lessStyle", "sceneMore", "sceneLess", "ignorePlay"})
            assertTrue(keys.contains(name));
    }

    @Test public void undoOnlyReferencesServerIssuedCorrectionAndPreservesLongVersion() throws Exception {
        JSONObject response = profile().put("deepSupported", true);
        long version = 1798435928458L;
        JSONObject valid = new JSONObject().put("label", "少听这类歌").put("key", "deep:abc:312").put("version", version);
        response.getJSONObject("deep").put("feedback", new JSONArray().put(valid)
                .put(new JSONObject(valid.toString()).put("key", "radio:mode"))
                .put(new JSONObject(valid.toString()).put("version", 0))
                .put(new JSONObject(valid.toString()).put("label", "   ")).put(42));
        DeepProfile deep = new MusicProfile(response, null).deep;
        assertEquals(1, deep.corrections.size());
        DeepProfile.Correction entry = deep.corrections.get(0);
        assertEquals("少听这类歌", entry.label);
        JSONObject undo = entry.undo();
        assertEquals("undoDeep", undo.getString("edit"));
        assertEquals("deep:abc:312", undo.getString("key"));
        assertEquals(version, undo.getLong("version"));
        assertEquals(5, undo.length());
        assertTrue(new MusicProfile(profile().put("deepSupported", true), null).deep.corrections.isEmpty());
    }

    @Test public void trendsUseEligiblePlaysAndNewDiscoveriesAsSeparateDenominators() throws Exception {
        JSONObject result = profile().put("deepSupported", true);
        JSONObject current = new JSONObject().put("total", 15).put("accepted", 10).put("skipped", 1)
                .put("eligible", 8).put("replayed", 3).put("fresh", 3).put("liked", 1);
        JSONObject previous = new JSONObject().put("total", 2).put("accepted", 0).put("eligible", 0);
        result.getJSONObject("deep").put("trends", new JSONObject().put("current", current).put("previous", previous));
        DeepProfile deep = new MusicProfile(result, null).deep;
        assertEquals("67%", DeepProfile.rate(deep.current, "accepted", "total"));
        assertEquals("7%", DeepProfile.rate(deep.current, "skipped", "total"));
        assertEquals("38%", DeepProfile.rate(deep.current, "replayed", "eligible"));
        assertEquals("33%", DeepProfile.rate(deep.current, "liked", "fresh"));
        assertEquals("0%", DeepProfile.rate(deep.previous, "accepted", "total"));
        assertEquals("待观察", DeepProfile.rate(deep.previous, "replayed", "eligible"));
        assertEquals("待观察", DeepProfile.rate(null, "liked", "fresh"));
        assertEquals("待观察", DeepProfile.rate(current, "accepted", "fresh"));
    }

    @Test public void checkpointCrossesLongRecordingThresholdWithoutWaitingAnExtraMinute() throws Exception {
        CloudPersonal.Play play = new CloudPersonal.Play("alice", -6, 1777500000000L, "manual");
        assertTrue(play.shouldSend(30000, 600, true));
        play.submitted = 30000;
        assertFalse(play.shouldSend(59999, 600, true));
        assertTrue(play.shouldSend(60000, 600, true));
        play.submitted = 60000;
        assertFalse(play.shouldSend(61999, 600, true));
        assertFalse(play.shouldSend(119999, 7200, true));
        play.submitted = 90000;
        assertTrue(play.shouldSend(120000, 7200, true));
        assertFalse(play.event(120000, "Android").has("endReason"));
    }

    @Test public void pairedTracksKeepDirectionAndListeningDaysWithoutDeviceIds() throws Exception {
        JSONObject response = profile().put("deepSupported", true);
        JSONArray rows = new JSONArray().put(new JSONObject().put("from", "曲目甲").put("to", "曲目乙").put("days", 3))
                .put(new JSONObject().put("from", "曲目乙").put("days", 3)).put("bad");
        response.getJSONObject("deep").put("links", rows);
        DeepProfile deep = new MusicProfile(response, null).deep;
        assertEquals(1, deep.links.size());
        assertEquals("曲目甲  →  曲目乙  ·  3 天", deep.links.get(0));
    }
}
