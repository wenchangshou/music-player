package com.tidalgui.player;

import org.json.JSONObject;
import org.junit.Test;
import java.util.Arrays;
import java.util.List;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class NeteaseCommentMatcherTest {

    private static TidalClient.Track makeTrack(long id, String title, String artist, String album, long durationSec)
            throws Exception {
        JSONObject obj = new JSONObject()
                .put("id", id)
                .put("title", title)
                .put("duration", durationSec)
                .put("artist", new JSONObject().put("name", artist))
                .put("album", new JSONObject().put("title", album));
        return new TidalClient.Track(obj);
    }

    @Test public void prefersStudioAlbumOverLiveAndRejectsBackingTrack() throws Exception {
        NeteaseCommentMatcher.Target target = new NeteaseCommentMatcher.Target(
                "安和桥", "宋冬野", "安和桥北", "", 251, 0);

        TidalClient.Track backing = makeTrack(101, "安和桥 (伴奏)", "宋冬野", "安和桥北", 251);
        TidalClient.Track live = makeTrack(102, "安和桥 (Live)", "宋冬野", "草莓音乐节现场", 268);
        TidalClient.Track studio = makeTrack(103, "安和桥", "宋冬野", "安和桥北", 251);

        List<NeteaseCommentMatcher.ScoredCandidate> ranked = NeteaseCommentMatcher.rankCandidates(
                target, Arrays.asList(backing, live, studio));

        assertEquals(103L, ranked.get(0).track.id);
        assertTrue(ranked.get(0).confident);
        // Backing track is pushed to the bottom and never marked confident.
        assertEquals(101L, ranked.get(2).track.id);
        assertFalse(ranked.get(2).confident);
    }

    @Test public void matchesRemasteredEditionSuffixCleanly() throws Exception {
        NeteaseCommentMatcher.Target target = new NeteaseCommentMatcher.Target(
                "End Of Music (Remastered 2023)", "Do Make Say Think", "& Yet & Yet (Deluxe Edition)", "", 413, 0);

        TidalClient.Track netease = makeTrack(201, "End Of Music", "Do Make Say Think", "& Yet & Yet", 413);
        NeteaseCommentMatcher.ScoredCandidate scored = NeteaseCommentMatcher.scoreCandidate(target, netease, 0);
        assertTrue(scored.confident);
    }

    @Test public void preventsShortGenericTitleFalsePositiveOnDifferentArtist() throws Exception {
        NeteaseCommentMatcher.Target target = new NeteaseCommentMatcher.Target(
                "Intro", "The xx", "xx", "", 127, 0);

        TidalClient.Track unrelated = makeTrack(301, "Intro", "周杰伦", "跨时代", 45);
        NeteaseCommentMatcher.ScoredCandidate scored = NeteaseCommentMatcher.scoreCandidate(target, unrelated, 0);
        assertFalse("Short generic title with different artist, album and duration must not auto-match",
                scored.confident);
    }

    @Test public void matchesTranslatedArtistNameWhenTitleAndDurationAlign() throws Exception {
        NeteaseCommentMatcher.Target target = new NeteaseCommentMatcher.Target(
                "Summer", "Joe Hisaishi", "Kikujiro", "", 381, 0);

        TidalClient.Track netease = makeTrack(401, "Summer", "久石让", "菊次郎的夏天", 381);
        NeteaseCommentMatcher.ScoredCandidate scored = NeteaseCommentMatcher.scoreCandidate(target, netease, 0);
        assertTrue("Exact title + matching duration (±3s) should auto-match across English/Chinese artist names",
                scored.confident);
    }
}
