package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.tidalgui.player.TidalClient.Track;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class CloudVersionSearchTest {
    private static Track song(long id, String title, String album) throws Exception {
        return new Track(new JSONObject().put("id", id).put("title", title)
                .put("artist", new JSONObject().put("name", "Singer"))
                .put("album", new JSONObject().put("title", album)));
    }

    private static JSONObject profile(long preferred) throws Exception {
        JSONObject group = new JSONObject().put("preferredId", preferred)
                .put("ids", new JSONArray(Arrays.asList(-1, -2, -3)));
        return new JSONObject().put("versionGroups", new JSONArray().put(group));
    }

    @Test public void versionMetadataAndChangesAreIsolatedSnapshots() throws Exception {
        JSONObject profile = profile(-2);
        CloudVersionSearch first = new CloudVersionSearch(profile);
        profile.getJSONArray("versionGroups").getJSONObject(0).getJSONArray("ids").put(-4);
        assertEquals(3, first.count(-2));
        assertEquals(1, first.count(-4));
        assertEquals(first.groupId(-1), first.groupId(-3));
        assertEquals(-4, first.groupId(-4));
        assertEquals(-2, first.preferredId(-3));
        assertTrue(first.isPreferred(-2));
        CloudVersionSearch second = first.withPreference(-1, true);
        assertTrue(first.isPreferred(-2));
        assertTrue(second.isPreferred(-1));
        assertFalse(second.isPreferred(-2));
        assertSame(second, second.withPreference(-3, false));
        assertSame(second, second.withPreference(-4, true));
        assertEquals(0, second.withPreference(-1, false).preferredId(-2));
    }

    @Test public void malformedIdsAndOverlappingGroupsCannotJoinDifferentRecordings() throws Exception {
        JSONObject profile = profile(-99);
        profile.getJSONArray("versionGroups")
                .put(new JSONObject().put("ids", new JSONArray(Arrays.asList(-2, -5, -6))))
                .put(new JSONObject().put("ids", new JSONArray(Arrays.asList(0, 9, -7, -7, "bad", -8.9))));
        CloudVersionSearch versions = new CloudVersionSearch(profile);
        assertEquals(0, versions.preferredId(-1));
        assertEquals(3, versions.count(-2));
        for (long id : new long[]{0, 9, -5, -6, -7, -8}) assertEquals(1, versions.count(id));
        assertFalse(versions.isPreferred(0));
    }

    @Test public void choosesPreferredThenHighestWeightThenServerQualityWithinHits() throws Exception {
        Track best = song(-1, "Rain", "One");
        Track favorite = song(-2, "Rain", "Two");
        Track preferred = song(-3, "Rain", "Three");
        List<Track> hits = Arrays.asList(preferred, favorite, best);
        CloudVersionSearch versions = new CloudVersionSearch(profile(-3)
                .put("searchWeights", new JSONObject().put("-2", 1.75)));
        assertEquals(Collections.singletonList(preferred), versions.representatives(hits));
        assertEquals(Collections.singletonList(favorite), versions.representatives(Arrays.asList(best, favorite)));
        assertEquals(Collections.singletonList(best), new CloudVersionSearch(profile(0)).representatives(hits));
        assertEquals(3, hits.size());
    }

    @Test public void personalScoresOnlyReorderTiesAndDoNotReplaceAFocusedTitle() throws Exception {
        Track exact = song(-11, "Rain", "One");
        Track prefix = song(-12, "Rain Again", "Two");
        Track contains = song(-13, "After Rain", "Three");
        Track album = song(-14, "Other", "Rain");
        Track another = song(-15, "Ｒａｉｎ", "Four");
        Track plain = song(-16, "Rain", "Five");
        Track alias = song(-17, "雨", "Six");
        alias.payload.put("orig_title", "Rain");
        List<Track> hits = Arrays.asList(album, contains, prefix, another, exact, plain, alias);
        JSONObject weights = new JSONObject().put("-11", -3).put("-12", 3).put("-13", 30).put("-14", 300);
        CloudVersionSearch versions = new CloudVersionSearch(new JSONObject().put("searchWeights", weights));
        weights.put("-11", 999);
        SmartSearch.Query query = new SmartSearch.Query("Rain");
        assertEquals(Arrays.asList(plain, another, exact, prefix, contains, alias, album),
                query.prepare(hits, Collections::reverse, versions).tracks);
        assertEquals(query.select(hits), query.prepare(hits, null, null).tracks);
    }

    @Test public void aGroupedRecordingRetainsItsBestHitPositionAcrossPageBoundaries() throws Exception {
        Track exact = song(-1, "Rain", "One");
        Track unrelated = song(-8, "Rain Again", "Two");
        Track preferred = song(-3, "Rain (Remaster)", "Three");
        CloudVersionSearch versions = new CloudVersionSearch(profile(-3));
        List<Track> results = new SmartSearch.Query("Rain")
                .prepare(Arrays.asList(exact, unrelated, preferred), null, versions).tracks;
        assertEquals(Arrays.asList(preferred, unrelated), results);
        assertEquals(Collections.singletonList(preferred), results.subList(0, 1));
    }

    @Test public void explicitFiltersAndPinyinRunBeforeGroupingAndAlbumsKeepEveryHit() throws Exception {
        Track studio = song(-1, "夜曲", "Studio");
        Track live = song(-2, "夜曲 (Live)", "Concert");
        Track remaster = song(-3, "夜曲 (重制版)", "Remaster");
        for (Track t : Arrays.asList(studio, live, remaster)) t.payload.put("pinyin", "yequ yq");
        live.payload.put("year", 2007);
        remaster.payload.put("year", 2025);
        List<Track> all = Arrays.asList(live, studio, remaster);
        CloudVersionSearch versions = new CloudVersionSearch(profile(-1));
        String query = "title:yq";
        SmartSearch.Prepared prepared = new SmartSearch.Query(query).prepare(all, null, versions);
        assertEquals(Collections.singletonList(studio), prepared.tracks);
        SmartSearch.Result result = SmartSearch.finish(null, query, prepared);
        assertEquals(3, result.albums.size());
        assertEquals(3, result.artists.get(0).members.size());
        assertEquals(Collections.singletonList(live),
                new SmartSearch.Query("title:yq year:2007").prepare(all, null, versions).tracks);
        for (String text : Arrays.asList("title:重制版", "album:remaster")) {
            assertEquals(Collections.singletonList(remaster),
                    new SmartSearch.Query(text).prepare(all, null, versions).tracks);
        }
        assertEquals(all, new SmartSearch.Query("").prepare(all, null, versions).tracks);
        assertEquals(all, new SmartSearch.Query(query).prepare(all, null, null).tracks);
    }
}
