package com.tidalgui.player;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class RelaySearchTest {
    @Test public void onlyOnlineCatalogueSearchesRunAlongsidePlaybackCommands() throws Exception {
        JSONObject request = new JSONObject().put("op", "library").put("query", "MONO");
        for (String source : new String[] {"tidal", "netease", "qobuz"}) {
            assertTrue(CentralRelay.isOnlineSearch(request.put("action", source + "-search")));
            assertTrue(CentralRelay.isOnlineSearch(request.put("action", source + "-collections")));
        }
        for (String action : new String[] {"local", "play", "tidal-favorite", "qobuz-collection"}) {
            assertFalse(CentralRelay.isOnlineSearch(request.put("action", action)));
        }
        assertFalse(CentralRelay.isOnlineSearch(request.put("action", "tidal-collections").put("query", "")));
        assertFalse(CentralRelay.isOnlineSearch(request.put("query", "MONO").put("op", "download")));
    }

    @Test public void slowIoAndOnlineCommandsRunOffHeartbeatLoop() throws Exception {
        for (String op : new String[] {"library", "tidal", "netease", "download", "downloads",
                "library-scan", "files", "file-directory", "ai", "ai-config", "search", "add", "tracks", "artwork"}) {
            assertTrue(op, CentralRelay.isAsyncCommand(new JSONObject().put("op", op)));
        }
        for (String op : new String[] {"toggle", "next", "previous", "seek", "volume", "shuffle", "repeat"}) {
            assertFalse(op, CentralRelay.isAsyncCommand(new JSONObject().put("op", op)));
        }
    }
}
