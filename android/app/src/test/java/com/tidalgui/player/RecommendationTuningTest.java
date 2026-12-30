package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;

public class RecommendationTuningTest {
    private JSONObject settings() throws Exception {
        return new JSONObject().put("familiar", 60).put("rediscover", 20).put("explore", 20)
                .put("taste", "balanced").put("fatigue", "balanced")
                .put("pauseUntil", 1777507200L).put("version", 1777500000000L);
    }

    private RecommendationTuning parsed(JSONObject data) throws Exception {
        return RecommendationTuning.from(new JSONObject().put("tuning", data));
    }

    @Test public void legacyAndMalformedProfilesDoNotOfferEditableDefaults() throws Exception {
        assertNull(RecommendationTuning.from(new JSONObject()));
        for (String key : new String[]{"familiar", "rediscover", "explore", "taste", "fatigue", "version", "pauseUntil"}) {
            JSONObject partial = settings();
            partial.remove(key);
            assertNull(parsed(partial));
        }
        assertNull(parsed(settings().put("familiar", 61)));
        assertNull(parsed(settings().put("rediscover", -1).put("explore", 41)));
        assertNull(parsed(settings().put("explore", 20.9)));
        assertNull(parsed(settings().put("pauseUntil", -1)));
        assertNull(parsed(settings().put("version", -1)));
        assertNull(parsed(settings().put("taste", "future")));
        assertNull(parsed(settings().put("fatigue", "random")));
        assertNotNull(parsed(settings().put("version", 0)));
    }

    @Test public void autoBalancePreservesTotalAndProportionsAtEveryPosition() throws Exception {
        RecommendationTuning initial = parsed(settings());
        for (int index = 0; index < 3; index++) {
            for (int percent = 0; percent <= 100; percent++) {
                RecommendationTuning next = initial.adjust(index, percent);
                assertEquals(percent, next.share(index));
                assertEquals(100, next.share(0) + next.share(1) + next.share(2));
                for (int j = 0; j < 3; j++) {
                    if (j == index) continue;
                    double ideal = initial.share(j) * (100.0 - percent) / (100.0 - initial.share(index));
                    assertEquals(ideal, next.share(j), 0.5);
                }
            }
        }
        RecommendationTuning full = initial.adjust(2, 100);
        RecommendationTuning balanced = full.adjust(2, 10);
        assertEquals(45, balanced.share(0));
        assertEquals(45, balanced.share(1));
        assertEquals(10, balanced.share(2));
        assertTrue(initial.sameSettings(initial.defaults()));
    }

    @Test public void numericEditsAreExactAndIsolatedUntilSaved() throws Exception {
        RecommendationTuning original = parsed(settings());
        assertNull(original.exact(new int[]{50, 50, 1}));
        assertNull(original.exact(new int[]{-1, 1, 100}));
        assertNull(original.exact(new int[]{0, 40, 59}));
        int[] values = {33, 0, 67};
        RecommendationTuning draft = original.exact(values).choices(2, 3);
        values[0] = 50;
        assertEquals(33, draft.share(0));
        assertEquals(0, draft.share(1));
        assertFalse(original.sameSettings(draft));
        assertTrue(original.sameSettings(draft.defaults()));
        assertEquals(original.pauseUntil, draft.defaults().pauseUntil);
        assertEquals(original.version, draft.defaults().version);
    }

    @Test public void preferenceWritesDoNotToggleTheTemporaryPause() throws Exception {
        RecommendationTuning draft = parsed(settings()).adjust(1, 0).choices(2, 3);
        JSONObject body = draft.request(null);
        assertEquals("library", body.getString("op"));
        assertEquals("personal-tuning", body.getString("action"));
        assertEquals(1777500000000L, body.getLong("expectedVersion"));
        assertFalse(body.has("pauseLearning"));
        JSONObject tuning = body.getJSONObject("tuning");
        assertEquals(5, tuning.length());
        assertEquals(75, tuning.getInt("familiar"));
        assertEquals(0, tuning.getInt("rediscover"));
        assertEquals(25, tuning.getInt("explore"));
        assertEquals("longTerm", tuning.getString("taste"));
        assertEquals("off", tuning.getString("fatigue"));
        assertTrue(draft.sameSettings(parsed(tuning.put("version", 9).put("pauseUntil", 0))));
    }

    @Test public void pauseAndResumeSendNoWeightsAndUseServerExpiry() throws Exception {
        RecommendationTuning current = parsed(settings());
        assertTrue(current.paused(1777507199L));
        assertFalse(current.paused(1777507200L));
        for (boolean pause : new boolean[]{true, false}) {
            JSONObject body = current.request(pause);
            assertEquals(pause, body.getBoolean("pauseLearning"));
            assertEquals(current.version, body.getLong("expectedVersion"));
            assertFalse(body.has("tuning"));
            assertFalse(body.has("pauseUntil"));
        }
    }

    @Test public void memoriesRespectExclusionsAndDoNotLeakAcrossHomeSnapshots() throws Exception {
        JSONObject home = new JSONObject();
        for (String key : new String[]{"archiveIds", "favoriteIds", "mix", "frequent", "favorites", "rediscover",
                "recent", "familiar", "explore"}) home.put(key, new JSONArray());
        CloudPersonal.Home legacy = new CloudPersonal.Home(home, null);
        assertNull(legacy.tuning);
        assertFalse(Arrays.asList(legacy.smartTitles).contains("智能重温"));
        home.put("tuning", settings().put("taste", "recent").put("fatigue", "strong"));
        home.put("memories", new JSONArray()
                .put(new JSONObject().put("id", -2).put("reason", "约一年前的常听歌曲"))
                .put(new JSONObject().put("id", -1)));
        home.put("archiveIds", new JSONArray("[-1]"));
        CloudPersonal.Home latest = new CloudPersonal.Home(home, null);
        assertEquals(1, latest.tuning.taste);
        assertEquals(2, latest.tuning.fatigue);
        assertEquals("智能重温", latest.smartTitles[latest.smartTitles.length - 1]);
        assertEquals(1, latest.lists.get("memories").tracks.size());
        assertEquals(-2, latest.lists.get("memories").tracks.get(0).id);
        assertEquals("约一年前的常听歌曲", latest.lists.get("memories").reasons.get(0));
        assertTrue(legacy.lists.get("memories").tracks.isEmpty());
    }
}
