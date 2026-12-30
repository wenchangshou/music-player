package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

public class MusicDnaTest {
    private static JSONObject data() throws Exception {
        JSONObject result = new JSONObject();
        for (String field : new String[]{"mix", "recent", "frequent", "favorites", "rediscover", "favoriteIds",
                "archiveIds", "explore", "familiar", "memories"}) result.put(field, new JSONArray());
        JSONObject windows = new JSONObject();
        for (String period : MusicProfile.WINDOWS) windows.put(period, new JSONObject());
        result.put("learningSupported", true).put("batchId", "b01");
        result.put("profile", new JSONObject().put("windows", windows));
        JSONObject dna = new JSONObject().put("analyzed", 6).put("total", 10)
                .put("adaptive", true).put("exploration", "manual").put("status", "继续听歌");
        return result.put("dnaSupported", true).put("dna", dna);
    }

    private static JSONObject row(long id) throws Exception {
        return new JSONObject().put("id", id).put("title", "单曲").put("artist", "歌手")
                .put("enhanced", new JSONObject().put("tags", new JSONArray().put("温暖").put("细腻")
                        .put("温暖").put(JSONObject.NULL).put(" ")))
                .put("recSection", "forYou").put("recBucket", "explore").put("recBatch", "b01");
    }

    @Test public void oldServersHideAllDnaFeaturesWithoutChangingExistingLists() throws Exception {
        JSONObject response = data().put("potential", new JSONArray().put(row(-1))).put("mix", new JSONArray().put(row(-2)));
        response.remove("dnaSupported");
        assertNull(new MusicProfile(response, null).dna);
        CloudPersonal.Home old = new CloudPersonal.Home(response, null);
        assertFalse(old.dnaSupported);
        assertFalse(old.lists.containsKey("potential"));
        assertTrue(old.enhancedTags.isEmpty());
        assertEquals("最近迷上了", old.smartTitles[1]);
        assertEquals(-2, old.mix.tracks.get(0).id);
        response.put("dnaSupported", true).getJSONObject("dna").put("exploration", "unknown");
        assertNull(MusicDna.parse(response));
        response.getJSONObject("dna").put("exploration", "auto").remove("adaptive");
        assertNull(MusicDna.parse(response));
    }

    @Test public void newListsKeepAttributionAndExcludeArchivedRows() throws Exception {
        JSONObject data = data().put("archiveIds", new JSONArray("[-2]"));
        String[] kinds = {"potential", "missed", "years", "newVoices", "secondChance", "rising"};
        for (String key : kinds) data.put(key, new JSONArray().put(row(-1)).put(row(-2)).put(row(-1)).put(row(3)));
        CloudPersonal.Home home = new CloudPersonal.Home(data, null);
        assertTrue(home.dnaSupported);
        assertEquals("最近越来越喜欢", home.smartTitles[1]);
        assertEquals(home.smartTitles.length, home.smartKeys.length);
        for (String key : kinds) {
            assertTrue(Arrays.asList(home.smartKeys).contains(key));
            CloudPersonal.Shelf list = home.lists.get(key);
            assertEquals(key, list.exposureSection);
            assertEquals(1, list.tracks.size());
            assertEquals("forYou", list.origins.get(list.tracks.get(0)).section);
        }
        assertEquals("温暖 · 细腻", home.enhancedTags.get(-1L));
        assertFalse(home.enhancedTags.containsKey(-2L));
        assertFalse(home.lists.containsKey("dnaGroup"));
    }

    @Test public void appRefreshDuringServerUpgradeRetainsTheSameSmartListOrReturnsToDefault() throws Exception {
        CloudPersonal.Home newer = new CloudPersonal.Home(data(), null);
        CloudPersonal.Home older = new CloudPersonal.Home(data().put("dnaSupported", false), null);
        int daily = Arrays.asList(older.smartKeys).indexOf("daily");
        int changed = newer.selectionFrom(older, daily);
        assertNotEquals(daily, changed);
        assertEquals("daily", newer.smartKeys[changed]);
        assertEquals(daily, older.selectionFrom(newer, changed));
        assertEquals(0, older.selectionFrom(newer, Arrays.asList(newer.smartKeys).indexOf("secondChance")));
    }

    @Test public void groupSongsAreRequestedOnDemandAndNeverReusedAcrossUsers() throws Exception {
        JSONObject response = data();
        JSONObject item = new JSONObject().put("key", "tone/ambient").put("label", "舒缓")
                .put("reason", "多次主动重听").put("days", 5).put("signal", "less");
        response.getJSONObject("dna").put("groups", new JSONArray().put(item).put(item)
                .put(new JSONObject().put("label", "无效")));
        MusicDna model = new MusicProfile(response, null).dna;
        assertEquals(1, model.groups.size());
        MusicDna.Group group = model.groups.get(0);
        assertEquals(5, group.days);
        assertEquals(1, group.signal);
        assertEquals("多次主动重听", group.reason);
        JSONObject query = group.songs();
        assertEquals("personal-home", query.getString("action"));
        assertEquals("dnaGroup", query.getString("section"));
        assertEquals("tone/ambient", query.getString("dnaKey"));
        assertFalse(query.has("id"));
        response.put("tracks", new JSONArray().put(row(-45)));
        CloudPersonal.Home home = new CloudPersonal.Home(response, null, "dnaGroup");
        CloudPersonal.Shelf tracks = home.lists.get("dnaGroup");
        assertEquals(-45, tracks.tracks.get(0).id);
        CloudPersonal.RecommendationQueue q = new CloudPersonal.RecommendationQueue("first", tracks, tracks.tracks);
        assertEquals("forYou", q.find("first", tracks.tracks.get(0)).section);
        assertNull(q.find("second", tracks.tracks.get(0)));
        assertTrue(new MusicProfile(data(), null).dna.groups.isEmpty());
    }

    @Test public void groupsSupportMoreLessAndMuteByKeyOnly() throws Exception {
        JSONObject response = data();
        response.getJSONObject("dna").put("groups", new JSONArray().put(new JSONObject().put("key", "abc").put("label", "轻柔")));
        MusicDna.Group group = MusicDna.parse(response).groups.get(0);
        assertEquals(-1, group.signal);
        String[] names = {"more", "less", "mute"};
        for (int i = 0; i < names.length; i++) {
            JSONObject request = group.adjust(i);
            assertEquals("personal-profile", request.getString("action"));
            assertEquals("dna", request.getString("edit"));
            assertEquals("abc", request.getString("dnaKey"));
            assertEquals(names[i], request.getString("signal"));
            assertFalse(request.has("id"));
        }
        assertThrows(IllegalArgumentException.class, () -> group.adjust(-1));
    }

    @Test public void undoChecksNamespaceAndPreservesLongServerVersion() throws Exception {
        JSONObject response = data();
        long stamp = 1_800_000_000_021L;
        JSONArray feedback = new JSONArray();
        for (String key : new String[]{"dna:group:abc", "dna:group:", "dna:adaptive", "deep:scene", "sound:fb:tempo"})
            feedback.put(new JSONObject().put("key", key).put("version", stamp).put("label", "多推荐这类"));
        feedback.put(new JSONObject().put("key", "dna:group:bc").put("version", 0).put("label", "少推荐这类"));
        response.getJSONObject("dna").put("feedback", feedback);
        MusicDna model = MusicDna.parse(response);
        assertEquals(1, model.feedback.size());
        JSONObject undo = model.feedback.get(0).undo();
        assertEquals("personal-profile", undo.getString("action"));
        assertEquals("undoDna", undo.getString("edit"));
        assertEquals(stamp, undo.getLong("version"));
        assertEquals("dna:group:abc", undo.getString("key"));
    }

    @Test public void adaptiveLearningAndExplorationChangeIndependently() throws Exception {
        JSONObject response = data();
        MusicDna model = MusicDna.parse(response);
        assertEquals(3, model.exploration);
        JSONObject toggle = model.toggleAdaptive();
        assertEquals("dnaAdaptive", toggle.getString("edit"));
        assertFalse(toggle.getBoolean("enabled"));
        assertFalse(toggle.has("mode"));
        String[] modes = {"auto", "steady", "curious", "manual"};
        for (int i = 0; i < modes.length; i++) {
            JSONObject request = MusicDna.explore(i);
            assertEquals("personal-profile", request.getString("action"));
            assertEquals("dnaExploration", request.getString("edit"));
            assertEquals(modes[i], request.getString("mode"));
            assertFalse(request.has("enabled"));
        }
        assertThrows(IllegalArgumentException.class, () -> MusicDna.explore(4));
    }

    @Test public void trendsAndWeightsTolerateInsufficientSamples() throws Exception {
        JSONObject response = data();
        JSONObject data = response.getJSONObject("dna");
        data.put("metrics", new JSONObject().put("starts", 4).put("quickSkips", 1).put("eligible", 0).put("replays", 0));
        data.put("weights", new JSONArray().put(new JSONObject().put("label", "听感")
                .put("base", 40).put("percent", 42).put("samples", 30)).put(new JSONObject()));
        data.put("longTerm", new JSONArray().put(new JSONObject().put("label", "温暖").put("days", 23)));
        data.put("recent", new JSONArray().put(new JSONObject().put("label", "节拍鲜明").put("days", 3)));
        MusicDna model = MusicDna.parse(response);
        assertEquals(6, model.analyzed);
        assertEquals(10, model.total);
        assertEquals("继续听歌", model.status);
        assertEquals("25%", DeepProfile.rate(model.metrics, "quickSkips", "starts"));
        assertEquals("待观察", DeepProfile.rate(model.metrics, "replays", "eligible"));
        assertEquals(1, model.weights.size());
        assertEquals(42, model.weights.get(0).percent);
        assertEquals(30, model.weights.get(0).samples);
        assertEquals(Collections.singletonList("温暖 · 23 天"), model.longTerm);
        assertEquals(Collections.singletonList("节拍鲜明 · 3 天"), model.recent);
    }

    @Test public void radioRetainsGroupDuringRefillWithoutLeakingAcrossModesOrListeners() throws Exception {
        RadioSession station = new RadioSession("one", 0, 0);
        station.dnaKey = "soft";
        JSONObject refill = station.request(0, "more", -1, false, Collections.emptyList(), -1, 10, 0, -7);
        assertEquals("smart", refill.getString("mode"));
        assertEquals("soft", refill.getString("dnaKey"));
        assertEquals(-7, refill.getLong("transitionId"));
        assertFalse(refill.has("soundSeedId"));
        JSONObject tentative = station.request(0, "", -1, false, Collections.emptyList(), -1, 10, -4, -7, "");
        assertFalse(tentative.has("dnaKey"));
        assertEquals(-4, tentative.getLong("soundSeedId"));
        assertEquals("soft", station.request(0, "", -1, false, Collections.emptyList(), -1, 20).getString("dnaKey"));
        assertFalse(station.request(1, "", -1, false, Collections.emptyList(), -1, 20).has("dnaKey"));
        assertFalse(new RadioSession("two", 0, 0).request(0, "", 0, false, Collections.emptyList(), -1, 40).has("dnaKey"));
    }
}
