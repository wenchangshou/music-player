package com.tidalgui.player;

import org.json.JSONObject;
import org.junit.Test;
import java.util.Arrays;
import java.util.Collections;
import static org.junit.Assert.*;

public class CloudPlaylistsTest {
    private TidalClient.Track track(long id, boolean classical) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id).put("title", "Track " + id)
                .put("webdav_url", "https://example.org/api/stream/" + id).put("classical", classical));
    }

    @Test public void mixedPlaylistKeepsMovementOrderAndDeduplicates() throws Exception {
        TidalClient.Track song = track(-8, false);
        TidalClient.Track first = track(-2, true), second = track(-9, true);
        assertEquals("标准 1 首 · 古典 2 轨", CloudPlaylists.summary(Arrays.asList(song, first, second)));
        JSONObject body = CloudPlaylists.request("混合", Arrays.asList(song, first, second, first), false);
        assertEquals("[-8,-2,-9]", body.getJSONObject("playlists").getJSONArray("混合").toString());
    }

    @Test public void removeDoesNotUploadStaleMembership() throws Exception {
        JSONObject body = CloudPlaylists.request("混合", Collections.singletonList(track(-2, true)), true);
        assertEquals("playlist-remove", body.getString("action"));
        assertEquals("[-2]", body.getJSONArray("ids").toString());
        assertFalse(body.has("playlists"));
        assertFalse(CloudPlaylists.request(null, Collections.emptyList(), false).has("playlists"));
    }

    @Test public void emptyPlaylistIsDifferentFromDeletion() throws Exception {
        JSONObject create = CloudPlaylists.request("新", Collections.emptyList(), false);
        assertEquals(0, create.getJSONObject("playlists").getJSONArray("新").length());
        JSONObject delete = CloudPlaylists.request("新", Collections.emptyList(), true);
        assertEquals("新", delete.getJSONArray("playlistsDelete").getString(0));
    }
}
