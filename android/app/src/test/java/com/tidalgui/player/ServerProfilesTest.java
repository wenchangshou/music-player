package com.tidalgui.player;

import org.junit.Test;
import static org.junit.Assert.*;

public class ServerProfilesTest {
    @Test public void legacyAndCustomStorageAreSeparate() {
        assertEquals("", ServerProfiles.suffix(ServerProfiles.STREAM));
        assertEquals("_home", ServerProfiles.suffix(ServerProfiles.HOME));
        assertNotEquals(ServerProfiles.suffix("https://music.local"), ServerProfiles.suffix("https://music.local:8443"));
        assertNotEquals(ServerProfiles.suffix("https://music.local"), ServerProfiles.suffix(ServerProfiles.HOME));
    }

    @Test public void normalizeEndpoints() throws Exception {
        assertEquals("https://music.example", ServerProfiles.normalize(" Music.Example:443/ "));
        assertEquals(ServerProfiles.HOME, CentralRelay.normalizeOrigin(ServerProfiles.HOME));
        for (String bad : new String[]{"http://elsewhere.example", "https://name@music.example", "https://music.example/path", "https://music.example?x=1"}) {
            assertThrows(IllegalArgumentException.class, () -> ServerProfiles.normalize(bad));
        }
    }

    @Test public void onlyCurrentOriginMatches() {
        assertTrue(MediaServerClient.isMediaServerUrl(null, ServerProfiles.STREAM+"/api/stream/1"));
        assertFalse(MediaServerClient.isMediaServerUrl(null, ServerProfiles.HOME+"/api/stream/1"));
        assertFalse(MediaServerClient.isMediaServerUrl(null, ServerProfiles.STREAM+":444/api/stream/1"));
    }

    @Test public void lateJobsRetainNamespaceAndNeverAcquireTheNextLogin() throws Exception {
        String before = ServerProfiles.origin();
        try {
            ServerProfiles.activate(ServerProfiles.STREAM);
            ServerProfiles.Profile first = ServerProfiles.current();
            first.media.cachedToken = "fixture-a";
            first.media.lastLibrarySuccessMs = 1234;
            assertEquals("Bearer fixture-a", MediaServerClient.authHeaderForUrl(ServerProfiles.STREAM+"/art"));
            Runnable late = ServerProfiles.scoped(() -> {
                assertSame(first, ServerProfiles.current());
                assertFalse(first.active());
                assertEquals("relay_key", ServerProfiles.key("relay_key"));
                assertNull(MediaServerClient.authHeaderForUrl(ServerProfiles.HOME+"/art"));
                assertNull(MediaServerClient.authHeaderForUrl(ServerProfiles.STREAM+"/art"));
                assertThrows(java.io.InterruptedIOException.class, first.media::checkActive);
            });
            first.media.leave();
            ServerProfiles.activate(ServerProfiles.HOME);
            MediaServerClient.state().cachedToken = "fixture-b";
            late.run();
            assertEquals("Bearer fixture-b", MediaServerClient.authHeaderForUrl(ServerProfiles.HOME+"/art"));
            assertEquals("cloud_offline_cache_home", StorageLocations.directory(StorageLocations.AUDIO));
            assertNotSame(first.offline, CloudOfflineCache.state());
            ServerProfiles.activate(ServerProfiles.STREAM);
            late.run();
            assertNotSame(first, ServerProfiles.current());
            assertEquals(-1, MediaServerClient.state().lastLibrarySuccessMs);
        } finally { ServerProfiles.activate(before); }
    }
}
