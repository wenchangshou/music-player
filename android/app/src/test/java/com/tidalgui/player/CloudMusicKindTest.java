package com.tidalgui.player;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class CloudMusicKindTest {
    private TidalClient.Track movement(long id, String album, int number) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id)
                .put("title", number == 1 ? "I. Allegro" : "II. Adagio")
                .put("classical", true).put("composer", "Ludwig van Beethoven")
                .put("work", "Symphony No. 5, Op. 67").put("trackNumber", number)
                .put("artist", new JSONObject().put("name", "Orchestra"))
                .put("album", new JSONObject().put("title", album)));
    }

    @Test public void explicitSourceOverridesMetadataAndPathsStaySeparate() throws Exception {
        TidalClient.Track standard = movement(1, "a/b", 1);
        standard.payload.put("classical", false);
        TidalClient.Track classical = movement(2, "a/b", 2);
        classical.payload.put("classical", 1);
        assertEquals(CloudMusicKind.STANDARD, CloudMusicKind.of(standard));
        assertEquals(CloudMusicKind.CLASSICAL, CloudMusicKind.of(classical));
        assertNotEquals(CloudMusicKind.of(standard).storage, CloudMusicKind.of(classical).storage);
        assertArrayEquals(new String[]{"标准音乐/Orchestra", "a_b"}, MusicDownload.cloudPath(standard));
        String[] path = MusicDownload.cloudPath(classical);
        assertTrue(path[0].startsWith("古典音乐/"));
        assertEquals(3, path[0].split("/").length);
        assertFalse(path[1].contains("/"));
    }

    @Test public void missingMovementsStayWithinOneRecording() throws Exception {
        TidalClient.Track a1 = movement(-1, "First", 1), a2 = movement(-2, "First", 2);
        TidalClient.Track b1 = movement(-3, "Second", 1), b2 = movement(-4, "Second", 2);
        ClassicalMeta.Catalogue catalogue = ClassicalMeta.buildCatalogueFromClassicalTracks(Arrays.asList(a1,a2,b1,b2));
        SavedRecordings saved = new SavedRecordings(catalogue, new HashSet<>(Arrays.asList(1L,3L,4L)));
        assertEquals(1, saved.works);
        assertEquals(2, saved.versions.size());
        assertEquals(1, saved.complete);
        for (SavedRecordings.Recording version : saved.versions) {
            if (version.saved.contains(a1)) assertEquals(Collections.singletonList(a2), version.missing);
            else assertTrue(version.missing.isEmpty());
        }
    }

    @Test public void clearingOneCategoryPreservesOtherJobs() throws Exception {
        TidalClient.Track a = movement(1, "A", 1), b = movement(2, "B", 2);
        a.payload.put("classical", false);
        CloudQueue queue = new CloudQueue();
        List<CloudQueue.Job> jobs = queue.add(Arrays.asList(a,b), false);
        assertEquals(CloudMusicKind.STANDARD, jobs.get(0).kind);
        assertEquals(CloudMusicKind.CLASSICAL, jobs.get(1).kind);
        queue.finish(jobs.get(0), null);
        queue.finish(jobs.get(1), null);
        queue.clearCompleted(Collections.singletonList(jobs.get(0)));
        assertEquals(Collections.singletonList(jobs.get(1)), queue.snapshot());
    }
}
