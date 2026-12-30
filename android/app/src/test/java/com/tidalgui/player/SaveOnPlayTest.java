package com.tidalgui.player;

import java.util.Collections;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class SaveOnPlayTest {
    private static final String ORIGIN = "https://library.example";
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    private TidalClient.Track song(long id, boolean classical) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id).put("title", "Fixture")
                .put("webdav_url", ORIGIN + "/api/stream/" + id).put("classical", classical));
    }

    @Test public void onlyCurrentLibraryStreamWithMatchingIdIsEligible() throws Exception {
        TidalClient.Track song = song(-7, false);
        assertTrue(CloudOfflineCache.isLibrarySong(song, ORIGIN));
        assertFalse(CloudOfflineCache.isLibrarySong(null, ORIGIN));
        assertFalse(CloudOfflineCache.isLibrarySong(song(7, false), ORIGIN));
        assertFalse(CloudOfflineCache.isLibrarySong(song, "https://another.example"));
        for (String url : new String[]{"", ORIGIN + "/file.flac", ORIGIN + "/api/stream/-71",
                ORIGIN + "/api/stream/-7/foo", ORIGIN + ".other.example/api/stream/-7"}) {
            assertFalse(CloudOfflineCache.isLibrarySong(new TidalClient.Track(
                    song.payload.put("webdav_url", url)), ORIGIN));
        }
        assertTrue(CloudOfflineCache.isLibrarySong(new TidalClient.Track(
                song.payload.put("webdav_url", ORIGIN + "/api/stream/-7?renew=1")), ORIGIN));
    }

    @Test public void settingsAreSeparateByListenerAndKind() {
        String key = CloudOfflineCache.playKey("a", CloudMusicKind.STANDARD);
        assertNotEquals(key, CloudOfflineCache.playKey("b", CloudMusicKind.STANDARD));
        assertNotEquals(key, CloudOfflineCache.playKey("a", CloudMusicKind.CLASSICAL));
    }

    @Test public void playbackSharesOfflineQueueButNeverReplacesAManualRequest() throws Exception {
        CloudQueue queue = new CloudQueue();
        TidalClient.Track track = song(-1, false);
        assertNull(queue.addPlaying(track, ""));
        CloudQueue.Job manual = queue.add(Collections.singletonList(track), false).get(0);
        assertNull(queue.addPlaying(track, "a"));
        assertFalse(queue.savingForPlayback(track.id, "a"));
        queue.cancelPlaying(manual);
        assertEquals(1, queue.count());
        assertSame(manual, queue.offline(track.id));
        queue.finish(manual, "未完成");
        CloudQueue.Job save = queue.addPlaying(track, "a");
        assertTrue(queue.savingForPlayback(track.id, "a"));
        assertFalse(queue.savingForPlayback(track.id, "b"));
        assertFalse(save.export);
        assertEquals(CloudMusicKind.STANDARD, save.kind);
        assertTrue(queue.add(Collections.singletonList(track), false).isEmpty());
        assertNull(queue.addPlaying(track, "a"));
        assertEquals(1, queue.add(Collections.singletonList(track), true).size());
    }

    @Test public void cancellingOneCategoryPreservesTheOtherAndManualPause() throws Exception {
        CloudQueue queue = new CloudQueue();
        CloudQueue.Job a = queue.addPlaying(song(-1, false), "a");
        CloudQueue.Job b = queue.addPlaying(song(-2, true), "a");
        assertEquals(CloudMusicKind.CLASSICAL, b.kind);
        queue.active = a;
        queue.toggle();
        queue.cancelPlaying(a);
        queue.cancelPlaying(a);
        assertNull(queue.active);
        assertNull(queue.offline(-1));
        assertEquals(1, queue.count());
        assertTrue(queue.paused);
        assertSame(b, queue.offline(-2));
        queue.cancelPlaying(b);
        assertFalse(queue.busy());
        assertFalse(queue.paused);
    }

    @Test public void playbackHasNoManualQuotaAndSurvivesPrefetchRotation() throws Exception {
        CloudQueue queue = new CloudQueue();
        OfflineIndex index = new OfflineIndex(folder.getRoot(), Collections.emptySet());
        long length = 4_294_967_296L;
        for (int n = 1; n <= 25; n++) {
            CloudQueue.Job save = queue.addPlaying(song(-n, n % 2 == 0), "a");
            assertTrue(save.fits(index, 1024L, length));
            index = new OfflineIndex(index, save.id, length);
            queue.finish(save, null);
        }
        assertEquals(25, index.saved.size());
        assertEquals(25 * length, index.savedBytes);
        assertTrue(index.temporary.isEmpty());
        CloudQueue.Job manual = new CloudQueue.Job(song(-26, false), false);
        assertFalse(manual.fits(index, 1024L, length));
        assertTrue(manual.fits(index, 0L, length));
    }
}
