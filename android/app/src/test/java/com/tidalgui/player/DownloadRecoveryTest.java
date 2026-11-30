package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class DownloadRecoveryTest {
    private static final long NETEASE = 1L << 52;

    @Test
    public void singleDownloadDefaultsAreScopedToTheStableDeviceId() {
        java.util.Set<String> keys = new java.util.HashSet<>(Arrays.asList(
                DownloadScreens.qualityKey(null), DownloadScreens.qualityKey("phone-a"),
                DownloadScreens.qualityKey("phone-b"), DownloadScreens.qualityKey("single_download_quality")));
        assertEquals(4, keys.size());
    }

    @Test
    public void onlyConfiguredSinglesWithAWritableDestinationSkipTheDialog() {
        assertTrue(DownloadScreens.canQuickDownload(false, DownloadTasks.HIGHEST, true));
        assertTrue(DownloadScreens.canQuickDownload(false, 0, true));
        assertFalse(DownloadScreens.canQuickDownload(false, -1, true));
        assertFalse(DownloadScreens.canQuickDownload(false, 99, true));
        assertFalse(DownloadScreens.canQuickDownload(false, 0, false));
        assertFalse(DownloadScreens.canQuickDownload(true, 0, true));
    }

    @Test
    public void downloadReceiptDistinguishesAddedDuplicateAndDisconnectedTracks() {
        assertEquals("已加入下载 1 首", DownloadScreens.receiptMessage(1, 0, 0));
        assertEquals("2 首已下载或在队列中", DownloadScreens.receiptMessage(0, 2, 0));
        assertEquals("已加入下载 2 首，3 首已下载或在队列中，1 首未加入，请连接对应音源",
                DownloadScreens.receiptMessage(2, 3, 1));
        assertEquals("已加入下载", DownloadScreens.receiptMessage(-1, 0, 0));
        assertEquals("没有新下载", DownloadScreens.receiptMessage(0, 0, 0));
    }

    @Test
    public void classifiesFailureMessages() {
        assertEquals(DownloadTasks.Failure.UNAVAILABLE, DownloadTasks.failure("网易云曲目不可用，可能需要登录、会员或地区授权"));
        // 最高可用 falls back to High and reports both: the song itself is unavailable.
        assertEquals(DownloadTasks.Failure.UNAVAILABLE,
                DownloadTasks.failure("没有可保存的无损音源 · 网易云曲目不可用，可能需要登录、会员或地区授权"));
        assertEquals(DownloadTasks.Failure.MEMBER, DownloadTasks.failure("只提供试听片段，完整音频需要相应权限"));
        assertEquals(DownloadTasks.Failure.MEMBER, DownloadTasks.failure("TIDAL 拒绝了当前会话的完整音源请求，请确认账号和曲目权限。"));
        assertEquals(DownloadTasks.Failure.QUALITY, DownloadTasks.failure("网易云返回 exhigh / mp3，未满足所选无损音质"));
        assertEquals(DownloadTasks.Failure.QUALITY, DownloadTasks.failure("该会话只返回 LOSSLESS，无法确认 Max。可选择 High 或检查 TIDAL 会话"));
        assertEquals(DownloadTasks.Failure.OTHER, DownloadTasks.failure("下载中断，可重新下载"));
        assertEquals(DownloadTasks.Failure.OTHER, DownloadTasks.failure(null));
    }

    @Test
    public void lowersQualityStepByStep() {
        assertEquals(1, DownloadTasks.lowerQuality(DownloadTasks.HIGHEST));
        assertEquals(0, DownloadTasks.lowerQuality(3));
        assertEquals(1, DownloadTasks.lowerQuality(0));
        assertEquals(2, DownloadTasks.lowerQuality(1));
        assertEquals(-1, DownloadTasks.lowerQuality(2));
        assertEquals("TIDAL", DownloadTasks.otherSource("网易云"));
        assertEquals("网易云", DownloadTasks.otherSource("TIDAL"));
    }

    private static TidalClient.Track netease(long id, String title, JSONObject extra) throws Exception {
        JSONObject data = new JSONObject().put("id", NETEASE + id).put("title", title)
                .put("artists", new JSONArray().put(new JSONObject().put("name", "周杰伦")));
        for (java.util.Iterator<String> keys = extra.keys(); keys.hasNext(); ) {
            String key = keys.next();
            data.put(key, extra.get(key));
        }
        return new TidalClient.Track(data);
    }

    @Test
    public void previewsLikelyProblems() throws Exception {
        TidalClient.Track fine = netease(1, "告白气球", new JSONObject().put("fee", 8).put("maxLevel", "hires"));
        TidalClient.Track blocked = netease(2, "床边故事", new JSONObject().put("noCopyright", true));
        TidalClient.Track member = netease(3, "说走就走", new JSONObject().put("fee", 1));
        TidalClient.Track lossy = netease(4, "一点点", new JSONObject().put("maxLevel", "exhigh"));
        TidalClient.Track tidalHigh = new TidalClient.Track(new JSONObject().put("id", 5).put("title", "Yellow")
                .put("audioQuality", "HIGH"));
        TidalClient.Track tidalGone = new TidalClient.Track(new JSONObject().put("id", 6).put("title", "Gone")
                .put("streamReady", false));
        List<TidalClient.Track> all = Arrays.asList(fine, blocked, member, lossy, tidalHigh, tidalGone);

        DownloadPreview lossless = DownloadPreview.of(all, null, DownloadTasks.HIGHEST);
        assertEquals(6, lossless.toQueue());
        assertEquals(Arrays.asList("床边故事", "Gone"), lossless.unavailable);
        assertEquals(Arrays.asList("说走就走"), lossless.member);
        assertEquals(Arrays.asList("一点点", "Yellow"), lossless.lossy);
        assertTrue(lossless.worthShowing());
        assertEquals(4, lossless.available(all).size());
        assertTrue(lossless.summary().contains("可能无版权或已下架"));

        // A lossy quality expects no lossless version: only unavailable and member songs remain.
        DownloadPreview high = DownloadPreview.of(all, null, 1);
        assertTrue(high.lossy.isEmpty());
        assertNull(DownloadPreview.issue(lossy, 1));
        assertFalse(DownloadPreview.of(Arrays.asList(fine), null, DownloadTasks.HIGHEST).worthShowing());
    }

    @Test
    public void readsNeteaseLevels() {
        assertTrue(NeteaseClient.losslessLevel("lossless"));
        assertTrue(NeteaseClient.losslessLevel("hires"));
        assertTrue(NeteaseClient.losslessLevel("jymaster"));
        assertFalse(NeteaseClient.losslessLevel("exhigh"));
        assertFalse(NeteaseClient.losslessLevel(""));
    }

    @Test
    public void albumKeysWork() {
        // A key from the album title alone needs a placeholder artist that survives normalising.
        assertNull(DownloadTasks.nameKey("叶惠美", "-"));
        assertEquals("叶惠美|album", DownloadTasks.nameKey("叶惠美", "album"));
    }

    @Test
    public void rejectsNonNeteaseSongsFromOtherDevices() throws Exception {
        try {
            RemoteTidal.neteaseSong(new JSONObject().put("id", 42).put("title", "x"));
            fail("TIDAL ids must not be taken as 网易云 songs");
        } catch (java.io.IOException expected) {
            // ok
        }
        try {
            RemoteTidal.neteaseSong(new JSONObject().put("id", NETEASE + 1).put("title", ""));
            fail("a song needs a title");
        } catch (java.io.IOException expected) {
            // ok
        }
    }

    @Test
    public void lendsOnlyAccountReadsToOtherDevices() {
        assertTrue(NeteaseClient.lendable("recommend/songs"));
        assertTrue(NeteaseClient.lendable("user/account"));
        assertTrue(NeteaseClient.lendable("user/playlist?uid=1&limit=30&offset=0"));
        assertTrue(NeteaseClient.lendable("playlist/track/all?id=1&limit=20&offset=0"));
        assertFalse(NeteaseClient.lendable("song/url/v1?id=1&level=lossless"));
        assertFalse(NeteaseClient.lendable("login/qr/start"));
        assertFalse(NeteaseClient.lendable("user/../login/qr/start"));
        assertFalse(NeteaseClient.lendable("user/account#x"));
        assertFalse(NeteaseClient.lendable("user/account\n"));
        assertFalse(NeteaseClient.lendable(null));
    }
}
