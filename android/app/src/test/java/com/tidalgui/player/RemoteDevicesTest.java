package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.*;

public class RemoteDevicesTest {
    private static JSONObject snapshot() throws Exception {
        return new JSONObject().put("index", 1).put("rawIndex", 61)
                .put("queueOffset", 60).put("queueTotal", 199).put("queueRevision", 42)
                .put("queue", new JSONArray().put(new JSONObject().put("id", 7))
                        .put(new JSONObject().put("id", -7)).put(new JSONObject().put("id", -7)))
                .put("duration", 180000).put("volume", 40);
    }

    @Test public void browserAndDesktopCardsUseExplicitPlaybackIntents() throws Exception {
        for (String platform : new String[]{"web", "desktop"}) {
            JSONObject raw = new JSONObject().put("id", "web-token").put("platform", platform)
                    .put("online", true).put("volumeControllable", false).put("volume", 99)
                    .put("rawIndex", 62).put("revision", 17)
                    .put("playing", true).put("nowPlaying", new JSONObject().put("title", "Song").put("id", -9));
            RemoteDevices.Device device = RemoteDevices.Device.parse(raw);
            assertTrue(device.sessionPlayer());
            assertTrue(device.fixedVolume);
            assertEquals(-1, device.volume);
            assertEquals("pause", device.playbackCommand().getString("op"));
            assertEquals(-9, device.playbackCommand().getLong("expectedTrackId"));
            assertEquals(62, device.playbackCommand().getInt("expectedIndex"));
            assertEquals(17, device.playbackCommand().getInt("revision"));
            device = RemoteDevices.Device.parse(raw.put("playing", false));
            assertEquals("resume", device.playbackCommand().getString("op"));
            assertNull(RemoteDevices.Device.parse(raw.put("online", false)).playbackCommand());
        }
    }

    @Test public void cardSeekAndPullKeepTheExactSourceAndOccurrence() throws Exception {
        JSONObject raw = new JSONObject().put("id", "web-pc").put("platform", "desktop").put("online", true)
                .put("rawIndex", 38).put("revision", "rev-8").put("durationMs", 90000).put("positionMs", 24000)
                .put("seekable", true).put("nowPlaying", new JSONObject().put("id", -7));
        RemoteDevices.Device card = RemoteDevices.Device.parse(raw);
        assertTrue(card.transferable);
        assertTrue(card.sameCurrent(RemoteDevices.Device.parse(raw)));
        assertEquals(24000, card.positionMs);
        JSONObject seek = card.seekCommand(100000);
        assertEquals(90000, seek.getLong("ms"));
        assertEquals(-7, seek.getLong("expectedTrackId"));
        assertEquals(38, seek.getInt("expectedIndex"));
        assertEquals("rev-8", seek.getString("revision"));
        assertFalse(card.sameCurrent(RemoteDevices.Device.parse(raw.put("rawIndex", 39))));
        assertNull(RemoteDevices.Device.parse(raw.put("loading", true)).seekCommand(123));
        raw.put("id", "phone").put("platform", "android");
        assertFalse(RemoteDevices.Device.parse(raw).transferable);
        raw.getJSONObject("nowPlaying").put("cloudId", -7);
        assertTrue(RemoteDevices.Device.parse(raw).transferable);
    }

    @Test public void oldAndroidDoesNotGetAnUnsafeToggleFromAStaleCard() throws Exception {
        JSONObject raw = new JSONObject().put("id", "phone").put("platform", "android").put("online", true)
                .put("nowPlaying", new JSONObject().put("title", "Song").put("playing", true).put("id", 33));
        assertNull(RemoteDevices.Device.parse(raw).playbackCommand());
        RemoteDevices.Device updated = RemoteDevices.Device.parse(raw.put("supportsPause", true));
        assertEquals("pause", updated.playbackCommand().getString("op"));
        assertEquals(33, updated.playbackCommand().getLong("expectedTrackId"));
    }

    @Test public void serverCloudIdsDoNotAliasAndroidLocalFiles() throws Exception {
        JSONObject raw = snapshot();
        RemoteDevices.State local = RemoteDevices.State.parse(raw, 0);
        assertFalse(local.current().transferable());
        RemoteDevices.State web = RemoteDevices.State.parse(raw.put("remotePlayer", true)
                .put("volumeControllable", false).put("remoteSeekRevision", 12), 0);
        assertTrue(web.current().transferable());
        assertTrue(web.current().cloud);
        assertFalse(local.sameCurrent(web));
        assertTrue(web.seekable);
        assertTrue(web.supportsPause);
        assertEquals(12, web.transportRevision);
        assertEquals(-1, web.volume);
        raw.put("remotePlayer", false);
        raw.getJSONArray("queue").getJSONObject(1).put("kind", "webdav").put("cloudId", -7);
        assertTrue(RemoteDevices.State.parse(raw, 0).current().transferable());
    }

    @Test public void queueCommandsUseAbsoluteIndicesAndCheckDuplicateOccurrences() throws Exception {
        JSONObject raw = snapshot().put("remotePlayer", true);
        RemoteDevices.State state = RemoteDevices.State.parse(raw, 0);
        JSONObject move = state.queueCommand("move", 2, 0);
        assertEquals(62, move.getInt("from"));
        assertEquals(60, move.getInt("to"));
        assertEquals(42, move.getInt("revision"));
        assertEquals(61, state.queueCommand("play", 1, 0).getInt("index"));
        JSONObject seek = new JSONObject().put("op", "seek").put("ms", 12000);
        state.guardCurrent(seek);
        assertEquals(-7, seek.getLong("expectedTrackId"));
        assertEquals(61, seek.getInt("expectedIndex"));
        assertEquals(42, seek.getInt("revision"));
        assertTrue(state.sameCurrent(RemoteDevices.State.parse(raw, 0)));
        assertFalse(state.sameCurrent(RemoteDevices.State.parse(raw.put("index", 2).put("rawIndex", 62), 0)));
        raw.getJSONArray("queue").put(0, JSONObject.NULL);
        assertNull(RemoteDevices.State.parse(raw, 0));
    }

    @Test public void androidCloudAndServerPlaybackUseTheSameArtAndLyricsWithoutTidal() throws Exception {
        JSONObject raw = snapshot();
        JSONObject song = raw.getJSONArray("queue").getJSONObject(1)
                .put("kind", "webdav").put("cloudId", -7).put("title", "Test")
                .put("album", "Suite").put("artist", "Sample").put("cover", "/api/artwork/-7")
                .put("webdav_url", "https://peer.invalid/private").put("webdav_auth", "private");
        JSONObject card = new JSONObject().put("id", "phone").put("platform", "android").put("nowPlaying", song);
        String origin = ServerProfiles.origin();
        for (String cover : new String[] {"/api/artwork/-7", "", "content://device-only/file", "file:///local.jpg"}) {
            song.put("cover", cover);
            RemoteDevices.Track current = RemoteDevices.State.parse(raw, 0).current();
            assertTrue(current.cloud);
            assertEquals(origin + "/api/artwork/-7", current.cover);
            assertEquals(current.cover, RemoteDevices.Device.parse(card).nowCover);
            TidalClient.Track metadata = current.metadata();
            assertFalse(metadata.needsTidal());
            assertEquals(origin + "/api/stream/-7", metadata.webdavUrl);
            assertEquals("", metadata.webdavAuth);
            assertEquals("Sample", metadata.artist);
            assertEquals("Suite", metadata.album);
            assertEquals(TrackExtras.lyricKey(metadata), TrackExtras.remoteLyricKey(current, "phone-a"));
            assertEquals(TrackExtras.remoteLyricKey(current, "phone-b"), TrackExtras.remoteLyricKey(current, "phone-a"));
        }
        song.put("cover", "/artwork/m/token.jpg?v=3");
        assertEquals(origin + "/artwork/m/token.jpg?v=3", RemoteDevices.Device.parse(card).nowCover);
        song.remove("cloudId");
        song.put("kind", "cloud");
        assertTrue(RemoteDevices.State.parse(raw, 0).current().cloud);
    }

    @Test public void deviceOnlyArtAndLyricsNeverAliasSharedIdsOrOtherPhones() throws Exception {
        JSONObject raw = snapshot();
        JSONObject song = raw.getJSONArray("queue").getJSONObject(1)
                .put("kind", "local").put("cloudId", -8).put("cover", "/api/artwork/-7");
        RemoteDevices.Track local = RemoteDevices.State.parse(raw, 0).current();
        assertFalse(local.cloud);
        assertEquals("", local.cover);
        String first = TrackExtras.remoteLyricKey(local, "phone-a");
        assertNotEquals(first, TrackExtras.remoteLyricKey(local, "phone-b"));
        raw.put("nowPlaying", new JSONObject().put("id", -8).put("cover", "/artwork/r/different.jpg"));
        assertEquals("", RemoteDevices.State.parse(raw, 0).current().cover);
        raw.getJSONObject("nowPlaying").put("id", -7).put("cover", "/artwork/r/live.jpg");
        assertEquals(ServerProfiles.origin() + "/artwork/r/live.jpg", RemoteDevices.State.parse(raw, 0).current().cover);
        raw.remove("nowPlaying");
        song.put("cloudId", -7).put("kind", "webdav");
        assertNotEquals(first, TrackExtras.remoteLyricKey(RemoteDevices.State.parse(raw, 0).current(), "phone-a"));
    }

    @Test public void updatedCloudMarkerInNowPlayingRepairsAStaleQueueWindow() throws Exception {
        JSONObject raw = snapshot().put("nowPlaying", new JSONObject().put("id", -7)
                .put("cloudId", -7).put("kind", "webdav"));
        RemoteDevices.State state = RemoteDevices.State.parse(raw, 0);
        assertTrue(state.current().cloud);
        assertEquals(ServerProfiles.origin() + "/api/artwork/-7", state.current().cover);
        assertFalse(state.queue.get(2).cloud);
        assertEquals("", state.queue.get(2).cover);
    }

    @Test public void loadingOrUnconfirmedPlaybackIsNotATransferReceipt() throws Exception {
        JSONObject raw = snapshot().put("playing", true).put("loading", true);
        assertFalse(RemoteDevices.State.parse(raw, 0).actualPlaying);
        assertTrue(RemoteDevices.State.parse(raw.put("loading", false), 0).actualPlaying);
        assertFalse(RemoteDevices.State.parse(raw.put("remotePlayer", true), 0).actualPlaying);
        assertTrue(RemoteDevices.State.parse(raw.put("actualPlaying", true), 0).actualPlaying);
    }

    @Test public void onlyMissingStateEndsRemoteMode() {
        String state = "/api/state?device=phone";
        String control = "/api/control?device=phone";
        assertTrue(RemoteDevices.requestFailure(state, 404, "已移除") instanceof RemoteDevices.MissingDevice);
        IOException offline = RemoteDevices.requestFailure(state, 409, "离线");
        assertFalse(offline instanceof RemoteDevices.MissingDevice);
        assertTrue(offline.getMessage().contains("等待重连"));
        assertFalse(RemoteDevices.requestFailure(control, 404, "曲目已删除") instanceof RemoteDevices.MissingDevice);
        assertEquals("队列已更新", RemoteDevices.requestFailure(control, 409, "队列已更新").getMessage());
    }

    @Test public void transfersRequireTheExactRouteAndConfirmedPlayback() throws Exception {
        JSONObject request = RemoteDevices.transferCommand("phone", "web-pc", -7, 61, 42);
        assertEquals("zones", request.getString("op"));
        assertEquals("transfer", request.getString("action"));
        assertEquals(-7, request.getLong("expectedTrackId"));
        assertEquals(61, request.getInt("expectedIndex"));
        assertEquals(42, request.getInt("revision"));
        JSONObject reply = new JSONObject().put("ok", true).put("from", "phone").put("to", "web-pc");
        assertTrue(RemoteDevices.confirmedTransfer(request, reply.put("warning", "partial")));
        assertFalse(RemoteDevices.confirmedTransfer(request, reply.put("pending", true)));
        assertFalse(RemoteDevices.confirmedTransfer(request, reply.put("pending", false).put("to", "web-other")));
        assertFalse(RemoteDevices.confirmedTransfer(request, reply.put("to", "web-pc").put("from", "other")));
        assertFalse(RemoteDevices.confirmedTransfer(request, reply.put("from", "phone").put("error", "failed")));
    }

    @Test public void onePercentVolumeNeverMeansFullScale() throws Exception {
        assertEquals(1, PlaybackService.remoteVolumeStep(1, 100));
        assertEquals(0, PlaybackService.remoteVolumeStep(1, 15));
        assertEquals(8, PlaybackService.remoteVolumeStep(50, 15));
        assertEquals(15, PlaybackService.remoteVolumeStep(100, 15));
        for (double invalid : new double[]{-1, 101, Double.NaN}) {
            assertThrows(IOException.class, () -> PlaybackService.remoteVolumeStep(invalid, 15));
        }
    }
}
