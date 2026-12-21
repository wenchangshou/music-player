package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;

public class CloudStreamingRoutingTest {
    @Test
    public void mapsQualityTiersConsistentlyAcrossAllThreePlatforms() {
        assertEquals(3, MediaServerClient.qTierForTidalQuality("HI_RES_LOSSLESS"));
        assertEquals(0, MediaServerClient.qTierForTidalQuality("LOSSLESS"));
        assertEquals(1, MediaServerClient.qTierForTidalQuality("HIGH"));
        assertEquals(2, MediaServerClient.qTierForTidalQuality("LOW"));

        assertEquals(3, MediaServerClient.qTierForQobuzFormat(27));
        assertEquals(3, MediaServerClient.qTierForQobuzFormat(7));
        assertEquals(0, MediaServerClient.qTierForQobuzFormat(6));
        assertEquals(1, MediaServerClient.qTierForQobuzFormat(5));

        assertEquals(3, MediaServerClient.qTierForNeteaseLevel("jymaster"));
        assertEquals(3, MediaServerClient.qTierForNeteaseLevel("hires"));
        assertEquals(0, MediaServerClient.qTierForNeteaseLevel("lossless"));
        assertEquals(1, MediaServerClient.qTierForNeteaseLevel("exhigh"));
        assertEquals(2, MediaServerClient.qTierForNeteaseLevel("standard"));
    }

    @Test
    public void cloudSharedTidalClientSupportsLocalStreamingAndHiRes() {
        TidalClient cloud = TidalClient.cloud((m, p, f) -> "{}", true, "https://stream.5ifly.art:alice", null);
        assertTrue(cloud.proxied());
        assertTrue(cloud.cloudShared());
        assertTrue(cloud.canStreamLocally());
        assertTrue(cloud.hasHiResSession());
        assertEquals("cloud:https://stream.5ifly.art:alice", cloud.catalogueAccount(""));

        TidalClient borrowed = new TidalClient((m, p, f) -> "{}");
        assertTrue(borrowed.proxied());
        assertFalse(borrowed.cloudShared());
        assertFalse(borrowed.canStreamLocally());
        assertFalse(borrowed.hasHiResSession());
    }

    @Test
    public void downloadCancellationNeverTriggersCloudProxyFallback() {
        assertTrue(MusicDownload.isUserCancelled(new IOException("下载已取消")));
        assertFalse(MusicDownload.isUserCancelled(new IOException("connect timed out")));
        assertNull(new DownloadTasks.Audio(null, "flac", "Hi-Res").fallbackUri);
    }
}
