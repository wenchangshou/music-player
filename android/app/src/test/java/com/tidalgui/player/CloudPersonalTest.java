package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.junit.Assert.*;

public class CloudPersonalTest {
    private static JSONObject row(long id, String why) throws Exception {
        return new JSONObject().put("id", id).put("title", "Song").put("artist", "Artist")
                .put("cover", "/api/artwork/" + id).put("album", "Album")
                .put("reason", why).put("duration", 220);
    }

    @Test public void serverOrderAndReasonsSurviveBeforeTheMobileDelta() throws Exception {
        JSONObject home = new JSONObject().put("personalRevision", "rev1").put("favoriteIds", new JSONArray("[-7,-2,-7,-8,1]"))
                .put("archiveIds", new JSONArray("[-8]"))
                .put("mix", new JSONArray().put(row(-7, "常听")).put(row(-8, "仅收录"))
                        .put(row(-2, "喜欢")).put(row(-7, "重复")).put(row(20, "在线")))
                .put("frequent", new JSONArray().put(row(-7, "近 30 天听了 3 天")))
                .put("favorites", new JSONArray().put(row(-7, "你点过红心")))
                .put("rediscover", new JSONArray())
                .put("recent", new JSONArray().put(row(-8, "仅收录")));
        CloudPersonal.Home data = new CloudPersonal.Home(home, null);
        assertEquals("rev1", data.revision);
        assertFalse(data.extended);
        assertFalse(data.feedback.extended);
        assertEquals(Arrays.asList(-7L, -2L), new ArrayList<>(data.favorites));
        assertEquals(2, data.mix.tracks.size());
        assertEquals(-7L, data.mix.tracks.get(0).id);
        assertEquals("Artist", data.mix.tracks.get(0).artist);
        assertEquals("Album", data.mix.tracks.get(0).album);
        assertEquals(ServerProfiles.origin() + "/api/artwork/-7", data.mix.tracks.get(0).cover);
        assertTrue(CloudPersonal.cloudTrack(data.mix.tracks.get(0)));
        assertEquals("常听", data.mix.reasons.get(0));
        assertEquals("你点过红心", data.liked.reasons.get(0));
        assertEquals(-8L, data.recent.tracks.get(0).id);
        assertEquals(0, data.rediscover.tracks.size());
    }

    @Test public void changesWhileChoosingDoNotMutateOlderFeedbackSnapshots() throws Exception {
        MediaServerClient.State state = new MediaServerClient.State("https://fixture.invalid");
        state.acceptFeedback(new CloudPersonal.Feedback(new JSONObject().put("archiveIds", new JSONArray("[-5,-7]"))));
        Set<Long> snapshot = state.feedback.archived;
        state.noteHeart(-7L);
        state.applyChange(new JSONObject().put("id", -3).put("archiveOnly", true), CloudPersonal.Change.ARCHIVE,
                Collections.singleton(-3L));
        assertEquals(new HashSet<>(Arrays.asList(-5L, -7L)), snapshot);
        assertEquals(new HashSet<>(Arrays.asList(-5L, -3L)), state.feedback.archived);
    }

    @Test public void feedbackExpiryAndArtistMuteStayIndependentOfHearts() throws Exception {
        CloudPersonal.Feedback previous = new CloudPersonal.Feedback(new JSONObject()
                .put("archiveIds", new JSONArray("[-1]")).put("dislikedIds", new JSONArray("[-2,-4]"))
                .put("mutedArtistIds", new JSONArray("[-2]")).put("similarIds", new JSONArray("[-5]"))
                .put("snoozedUntil", new JSONObject().put("-2", 123L).put("-3", 123L).put("5", 123L).put("x", 333L)));
        assertTrue(previous.extended);
        Set<Long> excluded = new HashSet<>();
        previous.exclude(excluded, 122);
        assertEquals(new HashSet<>(Arrays.asList(-1L, -2L, -3L, -4L)), excluded);
        assertTrue(previous.excluded(-3L, 122));
        assertFalse(previous.excluded(-3L, 123));
        CloudPersonal.Feedback updated = previous.withHeart(-2);
        assertTrue(updated.paused(-2, 122));
        assertTrue(updated.muted.contains(-2L));
        assertFalse(updated.disliked.contains(-2L));
        assertTrue(previous.disliked.contains(-2L));
        JSONObject result = new JSONObject().put("id", -2L).put("archiveOnly", false).put("artistMuted", false);
        updated = updated.withResponse(result, CloudPersonal.Change.ARTIST, Collections.singleton(-2L));
        assertTrue(updated.excluded(-2, 122));
        assertFalse(updated.excluded(-2, 123));
    }

    @Test public void albumAndBatchApplyOncePerTrackWithoutErasingUnrelatedPreferences() throws Exception {
        CloudPersonal.Feedback previous = new CloudPersonal.Feedback(new JSONObject()
                .put("similarIds", new JSONArray("[-2,-3,-4]")).put("mutedArtistIds", new JSONArray("[-2,-3]")));
        Set<Long> affected = new HashSet<>(Arrays.asList(-2L, -3L));
        JSONObject result = new JSONObject().put("id", -2L).put("archiveOnly", true).put("similar", false);
        CloudPersonal.Feedback archived = previous.withResponse(result, CloudPersonal.Change.ALBUM, affected);
        assertEquals(affected, archived.archived);
        assertEquals(Collections.singleton(-4L), archived.similar);
        CloudPersonal.Feedback restored = archived.withResponse(result.put("archiveOnly", false), CloudPersonal.Change.BATCH, affected);
        assertTrue(restored.archived.isEmpty());
        assertEquals(affected, restored.muted);
        assertEquals(Collections.singleton(-4L), restored.similar);
    }

    @Test public void recommendationShelvesHideExclusionsButManagementAndHistoryKeepThem() throws Exception {
        JSONArray all = new JSONArray().put(row(-3, "屏蔽歌手")).put(row(-2, "常听")).put(row(-4, "暂停推荐"))
                .put(row(-7, "推荐")).put(row(-5, "不喜欢")).put(row(-6, "未知").put("artist", "Other"));
        JSONObject home = new JSONObject().put("archiveIds", new JSONArray()).put("favoriteIds", new JSONArray("[-3]"))
                .put("mutedArtistIds", new JSONArray("[-3]")).put("dislikedIds", new JSONArray("[-5]"))
                .put("snoozedUntil", new JSONObject().put("-4", System.currentTimeMillis() / 1000 + 120))
                .put("total", 45).put("tracks", new JSONArray().put(row(-4, "暂停推荐")));
        for (String key : Arrays.asList("mix","familiar","explore","recent","favorites","rediscover","frequent")) home.put(key, all);
        for (String key : CloudPersonal.SMART_KEYS) home.put(key, all);
        CloudPersonal.Home data = new CloudPersonal.Home(home, null, "excluded");
        assertTrue(data.extended);
        assertEquals(3, data.mix.tracks.size());
        assertEquals(3, data.familiar.tracks.size());
        assertEquals(3, data.explore.tracks.size());
        for (String key : CloudPersonal.SMART_KEYS) assertEquals(3, data.lists.get(key).tracks.size());
        assertEquals(6, data.recent.tracks.size());
        assertEquals(6, data.liked.tracks.size());
        assertEquals(45, data.excludedCount);
        assertEquals("暂停推荐", data.lists.get("excluded").reasons.get(0));
        assertEquals(2, CloudPersonal.albumGroups(data.lists.get("oldAlbums")).size());
        assertFalse(PersonalFeedback.knownAlbum(" Unknown Album "));
        assertFalse(PersonalFeedback.knownAlbum("未知专辑"));
        assertTrue(PersonalFeedback.knownAlbum("Album"));
    }

    @Test public void feedbackPayloadUsesOnlyTheRequestedOperationAndRejectsPrivateIds() throws Exception {
        for (CloudPersonal.Change change : CloudPersonal.Change.values()) {
            JSONObject body = change.request(-3L, true, Arrays.asList(-3L, -4L, -3L));
            assertEquals(4 + (change == CloudPersonal.Change.ALBUM || change == CloudPersonal.Change.BATCH ? 1 : 0), body.length());
            if (change == CloudPersonal.Change.SNOOZE) {
                assertEquals(30, body.getInt("snoozeDays"));
                assertEquals(0, change.request(-3L, false, null).getInt("snoozeDays"));
            } else assertTrue(body.getBoolean(change.field));
            if (change == CloudPersonal.Change.ALBUM) assertEquals("album", body.getString("scope"));
            if (change == CloudPersonal.Change.BATCH) assertEquals(2, body.getJSONArray("ids").length());
        }
        CloudPersonal.Change batch = CloudPersonal.Change.BATCH;
        assertThrows(IllegalArgumentException.class, () -> batch.request(-3L, true, Arrays.asList(-3L, 4L)));
        assertThrows(IllegalArgumentException.class, () -> batch.request(-3L, true, Collections.singletonList(-4L)));
        assertThrows(IllegalArgumentException.class, () -> batch.request(-3L, true, Collections.nCopies(1001, -3L)));
    }

    @Test public void intentAndNaturalEndUseOneReplaySafeId() throws Exception {
        for (String intent : Arrays.asList("manual", "auto", "search", "replay")) {
            CloudPersonal.Play play = new CloudPersonal.Play("alice", -12, 123456789L, intent);
            JSONObject first = play.event(32000, "phone");
            assertEquals(intent, first.getString("intent"));
            assertFalse(first.has("ended"));
            play.submitted = 32000;
            play.ended = true;
            assertTrue(play.shouldSend(32000, 32, false));
            JSONObject ended = play.event(32000, "phone");
            assertTrue(ended.getBoolean("ended"));
            assertEquals(first.getString("playId"), ended.getString("playId"));
            play.endSubmitted = true;
            assertFalse(play.shouldSend(32000, 32, false));
        }
        assertFalse(new CloudPersonal.Play("alice", -12, 1234L).event(5000, "phone").has("intent"));
    }

    @Test public void negativeIdAloneNeverIdentifiesACloudRecording() throws Exception {
        JSONObject p = new JSONObject().put("id", -12).put("title", "Private");
        assertFalse(CloudPersonal.cloudTrack(new TidalClient.Track(p)));
        for (String url : Arrays.asList("https://elsewhere.invalid/api/stream/-12",
                ServerProfiles.origin() + "/dav/song.flac",
                ServerProfiles.origin() + "/api/stream/-123")) {
            assertFalse(CloudPersonal.cloudTrack(new TidalClient.Track(p.put("webdav_url", url))));
        }
        String stream = ServerProfiles.origin() + "/api/stream/-12?q=3";
        assertTrue(CloudPersonal.cloudTrack(new TidalClient.Track(p.put("webdav_url", stream))));
        assertFalse(CloudPersonal.cloudTrack(new TidalClient.Track(p.put("id", 12))));
    }

    @Test public void preferenceIsOneExplicitOperationIncludingRestore() throws Exception {
        JSONObject heart = CloudPersonal.preference(-5, false, true);
        assertEquals("library", heart.getString("op"));
        assertEquals("personal-preference", heart.getString("action"));
        assertTrue(heart.getBoolean("favorite"));
        assertFalse(heart.has("archiveOnly"));
        JSONObject restore = CloudPersonal.preference(-5, true, false);
        assertFalse(restore.getBoolean("archiveOnly"));
        assertFalse(restore.has("favorite"));
        assertThrows(IllegalArgumentException.class, () -> CloudPersonal.preference(5, false, true));
    }

    @Test public void retryAndPauseUpdateOnePlayButReplayGetsANewId() throws Exception {
        CloudPersonal.Play play = new CloudPersonal.Play("alice", -12, 123456789L);
        JSONObject first = play.event(34000, "phone");
        JSONObject last = play.event(90500, "phone");
        assertEquals(first.getString("playId"), last.getString("playId"));
        assertNotNull(UUID.fromString(last.getString("playId")));
        assertEquals(123456L, first.getLong("playedAt"));
        assertEquals(first.getLong("playedAt"), last.getLong("playedAt"));
        assertEquals(90500L, last.getLong("playedMs"));
        assertEquals(-12L, last.getLong("trackId"));
        assertNotEquals(play.playId, new CloudPersonal.Play("alice", -12, 123456789L).playId);
        assertNotEquals(CloudPersonal.storageKey("a", "alice"), CloudPersonal.storageKey("a", "bob"));
        assertNotEquals(CloudPersonal.storageKey("a", "alice"), CloudPersonal.storageKey("b", "alice"));
    }

    @Test public void checkpointsIgnoreLoadingAndDoNotFabricateEarlySkips() {
        CloudPersonal.Play play = new CloudPersonal.Play("alice", -1, 12345);
        assertFalse(play.shouldSend(2999, 180, false));
        assertTrue(play.shouldSend(3000, 180, false));
        assertFalse(play.shouldSend(15000, 180, true));
        assertTrue(play.shouldSend(15000, 30, true));
        assertTrue(play.shouldSend(30000, 180, true));
        play.submitted = 30000;
        assertFalse(play.shouldSend(30000, 180, false));
        assertFalse(play.shouldSend(45000, 180, true));
        assertTrue(play.shouldSend(90000, 180, true));
        assertTrue(play.shouldSend(45000, 180, false));
    }
}
