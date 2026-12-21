package com.tidalgui.player;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class MediaServerClientTest {
    @Test
    public void normalizesBuiltInOriginAndHashRoutes() throws Exception {
        assertEquals("https://stream.5ifly.art", MediaServerClient.DEFAULT_ORIGIN);
        assertEquals("https://stream.5ifly.art",
                MediaServerClient.normalizeOrigin("https://stream.5ifly.art/#/player"));
        assertEquals("https://music.zoolon.com.cn:8443",
                MediaServerClient.normalizeOrigin("https://music.zoolon.com.cn:8443/"));
        assertEquals("http://192.168.11.19:8880",
                MediaServerClient.normalizeOrigin("http://192.168.11.19:8880/#/library?tab=classical"));
    }

    @Test
    public void bypassesOverseasProxyForMediaServerAndBaiduCdnDomains() {
        assertTrue(MediaServerClient.isDirectHost("stream.5ifly.art"));
        assertTrue(MediaServerClient.isDirectHost("music.zoolon.com.cn"));
        assertTrue(MediaServerClient.isDirectHost("5ifly.art"));
        assertTrue(MediaServerClient.isDirectHost("cdnfhnfile.115cdn.net"));
        assertTrue(MediaServerClient.isDirectHost("bjbgp01.baidupcs.com"));
        assertFalse(MediaServerClient.isDirectHost("api.tidal.com"));
    }

    @Test
    public void appendsStreamQualityTierToMediaServerUrlsOnly() {
        assertEquals("原盘302直连", MediaServerClient.qualityShortLabel(3));
        assertEquals("https://stream.5ifly.art/api/stream/-12345?q=3",
                MediaServerClient.appendQualityParam("https://stream.5ifly.art/api/stream/-12345", 3));
        assertEquals("https://stream.5ifly.art/api/stream/-12345?q=3",
                MediaServerClient.appendQualityParam("https://stream.5ifly.art/api/stream/-12345", 99));
        assertEquals("http://5ifly.art:5244/dav/baidu/test.flac",
                MediaServerClient.appendQualityParam("http://5ifly.art:5244/dav/baidu/test.flac", 3));
    }

    @org.junit.Test public void foregroundRefreshChecksFreshProcessAndCoalescesRapidReturns() {
        org.junit.Assert.assertTrue(MediaServerClient.shouldRefreshLibrary(100L, -1L));
        org.junit.Assert.assertFalse(MediaServerClient.shouldRefreshLibrary(5099L, 100L));
        org.junit.Assert.assertTrue(MediaServerClient.shouldRefreshLibrary(5100L, 100L));
    }
}
