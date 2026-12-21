package com.tidalgui.player;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class CloudFolderBrowseTest {

    private static TidalClient.Track cloudTrack(long id, String title, String folder) throws Exception {
        JSONObject data = new JSONObject()
                .put("id", id)
                .put("title", title)
                .put("webdav_url", "https://stream.5ifly.art/api/stream/" + id)
                .put("cloud_folder", folder)
                .put("artist", new JSONObject().put("name", "Artist"))
                .put("album", new JSONObject().put("title", "Album"));
        return new TidalClient.Track(data);
    }

    @Test
    public void cloudFolderHierarchyBrowseAndUpNavigation() throws Exception {
        TidalClient.Track t1 = cloudTrack(-1, "Track 1", "cloud:115音乐下载/Toundra/I");
        TidalClient.Track t2 = cloudTrack(-2, "Track 2", "cloud:115音乐下载/Toundra/II");
        TidalClient.Track t3 = cloudTrack(-3, "Track 3", "cloud:115古典/Chopin");
        List<TidalClient.Track> all = Arrays.asList(t1, t2, t3);

        Map<Long, String> map = LibraryScreens.folders(all);
        assertEquals("cloud:115音乐下载/Toundra/I", map.get(-1L));
        assertEquals("cloud:115音乐下载", LibraryScreens.cloudRootOf(map.get(-1L)));

        List<String> roots = Arrays.asList("cloud:115音乐下载", "cloud:115古典");
        LibraryInsights.FolderView top = LibraryInsights.browse(all, map, roots, null);
        assertEquals(2, top.folders.size());
        assertEquals("115音乐下载", top.folders.get(0).name);
        assertEquals(2, top.folders.get(0).songs);

        LibraryInsights.FolderView lvl1 = LibraryInsights.browse(all, map, roots, "cloud:115音乐下载");
        assertEquals(1, lvl1.folders.size());
        assertEquals("Toundra", lvl1.folders.get(0).name);

        LibraryInsights.FolderView leaf = LibraryInsights.browse(all, map, roots, "cloud:115音乐下载/Toundra/I");
        assertTrue(leaf.folders.isEmpty());
        assertEquals(1, leaf.tracks.size());
        assertEquals("Track 1", leaf.tracks.get(0).title);

        assertEquals("cloud:115音乐下载/Toundra", LibraryInsights.up("cloud:115音乐下载/Toundra/I", roots));
        assertEquals("cloud:115音乐下载", LibraryInsights.up("cloud:115音乐下载/Toundra", roots));
        assertNull(LibraryInsights.up("cloud:115音乐下载", roots));
    }
}
