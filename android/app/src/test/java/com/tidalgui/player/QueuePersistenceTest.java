package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class QueuePersistenceTest {
    @Test public void localTracksEncodeAsCompactIdsAndRoundTripWithOnlineTracks() throws Exception {
        Map<Long, TidalClient.Track> library = new HashMap<>();
        List<TidalClient.Track> queue = new ArrayList<>();
        for (int i = 1; i <= 500; i++) {
            long id = -1_000_000L - i;
            TidalClient.Track local = new TidalClient.Track(new JSONObject()
                    .put("id", id)
                    .put("title", "Post-Rock Track " + i)
                    .put("artist", new JSONObject().put("name", "pg.lost"))
                    .put("album", new JSONObject().put("title", "Yes I Am (Remastered)")));
            library.put(id, local);
            queue.add(local);
        }
        TidalClient.Track online = new TidalClient.Track(new JSONObject()
                .put("id", 98765432L)
                .put("title", "Halcyon")
                .put("artist", new JSONObject().put("name", "MONO"))
                .put("album", new JSONObject().put("title", "Hymn to the Immortal Wind")));
        queue.add(online);

        String encoded = PlaybackService.encodeQueueJson(queue, library::get);
        // 500 local IDs + 1 online track object stays well under 8 KB (instead of >80 KB full JSON).
        assertTrue("Expected compact encoding, got " + encoded.length() + " bytes", encoded.length() < 8_000);

        List<TidalClient.Track> restored = PlaybackService.decodeQueueJson(encoded, library::get);
        assertEquals(501, restored.size());
        assertEquals("Post-Rock Track 1", restored.get(0).title);
        assertEquals("Post-Rock Track 500", restored.get(499).title);
        assertEquals(98765432L, restored.get(500).id);
        assertEquals("Halcyon", restored.get(500).title);
    }

    @Test public void legacyFullJsonQueueStillDecodesCleanly() throws Exception {
        JSONArray legacy = new JSONArray()
                .put(new JSONObject().put("id", 111L).put("title", "First"))
                .put(new JSONObject().put("id", 222L).put("title", "Second"));
        List<TidalClient.Track> restored = PlaybackService.decodeQueueJson(legacy.toString(), id -> null);
        assertEquals(2, restored.size());
        assertEquals("First", restored.get(0).title);
        assertEquals("Second", restored.get(1).title);
    }
}
