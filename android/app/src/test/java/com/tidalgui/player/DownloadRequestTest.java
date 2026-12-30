package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import static org.junit.Assert.*;

public final class DownloadRequestTest {
    private static final DownloadTarget SERVER = DownloadTarget.server("https://test.invalid", "tester", "测试");
    private static final DownloadTarget PLAYER = DownloadTarget.player("android-1", "平板");
    private static final long NETEASE = 1L << 52, QOBUZ = 1L << 51;

    private static TidalClient.Track track(long id) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id).put("title", "测试 " + id)
                .put("artist", new JSONObject().put("name", "艺人"))
                .put("album", new JSONObject().put("title", "专辑").put("id", NETEASE + 22))
                .put("audioQuality", "HIGH").put("webdav_auth", "private"));
    }

    private static TidalClient.Collection album(String id, String title, String quality) throws Exception {
        return new TidalClient.Collection(new JSONObject().put("id", id).put("title", title)
                .put("audioQuality", quality).put("numberOfTracks", 8), TidalClient.Collection.Kind.ALBUM);
    }

    @Test public void playbackNeverReplacesThePhoneAndCannotRedirectAStaleChoice() {
        assertEquals(Collections.singletonList(DownloadTarget.PHONE), DownloadTarget.choices(null, null));
        assertEquals(Arrays.asList(DownloadTarget.PHONE, SERVER), DownloadTarget.choices(SERVER, null));
        assertEquals(Arrays.asList(DownloadTarget.PHONE, PLAYER), DownloadTarget.choices(null, PLAYER));
        assertEquals(Arrays.asList(DownloadTarget.PHONE, SERVER, PLAYER), DownloadTarget.choices(SERVER, PLAYER));
        assertTrue(PLAYER.matches(DownloadTarget.player("android-1", "新名称")));
        assertFalse(PLAYER.matches(DownloadTarget.player("android-2", PLAYER.label)));
        assertFalse(SERVER.matches(DownloadTarget.server("https://different.invalid", "tester", "测试")));
        assertFalse(SERVER.matches(DownloadTarget.server("https://test.invalid", "other", "测试")));
        assertFalse(SERVER.matches(DownloadTarget.player(SERVER.key, SERVER.label)));
        assertFalse(PLAYER.matches(null));
        assertNotEquals(DownloadScreens.qualityKey(SERVER.key), DownloadScreens.qualityKey(PLAYER.key));
        assertNotEquals(DownloadScreens.qualityKey(SERVER.key), DownloadScreens.qualityKey(DownloadTarget.PHONE.key));
    }

    @Test public void serverAndPlaybackDeviceUseTheirOwnQualityTokens() throws Exception {
        assertEquals("LOW", SERVER.quality(1));
        assertEquals("LOW96", SERVER.quality(2));
        assertEquals("HIGH", PLAYER.quality(1));
        assertEquals("LOW", PLAYER.quality(2));
        for (int q = 0; q < DownloadTasks.QUALITY_NAMES.length; q++) {
            assertEquals(q, RemoteTidal.quality(PLAYER.quality(q)));
        }
        assertEquals(3, RemoteTidal.quality("7"));
        assertEquals(0, RemoteTidal.quality("6"));
    }

    @Test public void qobuzAndNeteaseSongsKeepSourceAndSendOnlyDownloadMetadata() throws Exception {
        TidalClient.Track qobuz = track(QOBUZ + 5);
        assertTrue(DownloadScreens.downloadable(qobuz));
        DownloadRequest.Songs songs = new DownloadRequest.Songs(Arrays.asList(qobuz, track(NETEASE + 1), qobuz));
        assertEquals(2, songs.size());
        JSONObject cmd = songs.command(PLAYER);
        assertEquals("qobuz", cmd.getString("source"));
        assertEquals(QOBUZ + 5, cmd.getJSONArray("ids").getLong(0));
        JSONObject netease = songs.command(SERVER).getJSONArray("netease").getJSONObject(0);
        assertEquals("艺人", netease.getString("artist"));
        assertEquals("专辑", netease.getString("album"));
        assertFalse(netease.has("webdav_auth"));
    }

    @Test public void mixedCloudBatchesCheckAllProviderPermissions() throws Exception {
        DownloadRequest.Songs songs = new DownloadRequest.Songs(Arrays.asList(track(3), track(NETEASE + 4), track(QOBUZ + 5)));
        assertEquals(java.util.EnumSet.of(SearchSource.TIDAL, SearchSource.NETEASE, SearchSource.QOBUZ),
                DownloadRequest.sources(songs.command(SERVER)));
        assertEquals(java.util.EnumSet.of(SearchSource.QOBUZ),
                DownloadRequest.sources(DownloadRequest.collection(album("qobuz:qa", "Q", ""))));
    }

    @Test public void songBatchesAreNeverSilentlyTruncated() throws Exception {
        List<TidalClient.Track> tracks = new ArrayList<>();
        for (int i = 1; i <= 103; i++) tracks.add(track(i));
        DownloadRequest.Songs songs = new DownloadRequest.Songs(tracks);
        assertEquals(103, songs.command(SERVER).getJSONArray("ids").length());
        try {
            songs.command(PLAYER);
            fail("legacy device may only receive 100 songs");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("100"));
        }
    }

    @Test public void onlyChosenAlbumsAndTheirMatchingEditionsAreSentInOrder() throws Exception {
        List<TidalClient.Collection> catalogue = AlbumEditions.collapse(Arrays.asList(
                album("101", "A", "HI_RES_LOSSLESS"), album("102", "A", "HIGH"),
                album("201", "B", "LOSSLESS"), album("301", "C", "LOSSLESS")));
        DownloadRequest.Albums batch = new DownloadRequest.Albums(Arrays.asList(catalogue.get(2), catalogue.get(0),
                catalogue.get(2)), AlbumEditions.STRATEGY_LOW);
        assertEquals(2, batch.selected.size());
        JSONArray selected = batch.command(SERVER, "艺人").getJSONArray("albums");
        assertEquals("301", selected.getJSONObject(0).getString("id"));
        assertEquals("LOSSLESS", selected.getJSONObject(0).getString("quality"));
        assertEquals("102", selected.getJSONObject(1).getString("id"));
        assertEquals("LOW", selected.getJSONObject(1).getString("quality"));
        assertEquals("HIGH", batch.command(PLAYER, "艺人").getJSONArray("albums").getJSONObject(1).getString("quality"));
    }

    @Test public void artistBatchIsNotCappedAndRetainsQobuzIds() throws Exception {
        List<TidalClient.Collection> releases = new ArrayList<>();
        for (int i = 1; i <= 126; i++) releases.add(album("qobuz:q" + i, "Album " + i, ""));
        DownloadRequest.Albums batch = new DownloadRequest.Albums(releases, -1);
        JSONObject request = batch.command(SERVER, "艺人");
        assertEquals("qobuz", request.getString("source"));
        assertEquals(126, request.getJSONArray("albums").length());
        assertEquals("qobuz:q126", request.getJSONArray("albums").getString(125));
        assertFalse(request.has("quality"));
        assertTrue(new DownloadRequest.Albums(Collections.emptyList(), -1).selected.isEmpty());
    }

    @Test public void previewUsesPerAlbumQualityAndDisclosesUnreadableSelections() throws Exception {
        DownloadPreview.Plan low = new DownloadPreview.Plan("TIDAL", Collections.singletonList(track(1)), album("1", "A", "HIGH"));
        low.selectedQuality = 1;
        DownloadPreview.Plan high = new DownloadPreview.Plan("TIDAL", Collections.singletonList(track(2)), album("2", "B", "HIGH"));
        DownloadPreview.Plan failed = new DownloadPreview.Plan("", Collections.emptyList(), album("3", "C", "HIGH"));
        DownloadPreview preview = DownloadPreview.ofPlans(Arrays.asList(low, failed, high), null, DownloadTasks.HIGHEST);
        assertEquals(2, preview.total);
        assertEquals(Collections.singletonList("测试 2"), preview.lossy);
        assertEquals(Collections.singletonList("C"), preview.failedAlbums);
        assertTrue(preview.summary().contains("无法读取 1 张专辑"));
    }

    @Test public void backgroundAlbumExpansionShowsCountsWhileWaitingForFirstSong() throws Exception {
        JSONObject response = new JSONObject().put("expanding", new JSONObject().put("active", true)
                .put("done", 3).put("total", 50).put("queued", 0).put("skipped", 11).put("failed", 1));
        String text = ServerDownloadPanel.expansionStatus(response);
        assertTrue(text.contains("3/50"));
        assertTrue(text.contains("跳过 11 首"));
        assertTrue(text.contains("失败 1 张"));
        assertTrue(ServerDownloadPanel.expansionStatus(new JSONObject()).isEmpty());
    }
}
