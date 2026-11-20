package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

/** 下载完成推荐：找出刚下完的专辑、解析 AI 推荐、匹配 TIDAL 搜索结果。 */
public class DownloadRecsTest {
    private static DownloadTasks.Job job(String album, String title, DownloadTasks.State state) {
        DownloadTasks.Job job = new DownloadTasks.Job("j" + title, 1, title, "Artist " + album, "TIDAL", 0, null);
        job.albumId = album;
        job.albumTitle = "Album " + album;
        job.albumArtist = "Artist " + album;
        job.state = state;
        return job;
    }

    @Test public void latestFinishedSkipsRunningFailedAndHandled() {
        List<DownloadTasks.Job> jobs = Arrays.asList(
                job("1", "a", DownloadTasks.State.COMPLETE), job("1", "b", DownloadTasks.State.COMPLETE),
                job("2", "c", DownloadTasks.State.COMPLETE), job("2", "d", DownloadTasks.State.FAILED),
                job("3", "e", DownloadTasks.State.COMPLETE), job("3", "f", DownloadTasks.State.TRANSFERRING),
                job("4", "g", DownloadTasks.State.FAILED));
        Recommender.FinishedAlbum done = Recommender.latestFinished(jobs, Collections.emptySet());
        assertEquals("2", done.id);            // 3 still downloading, 4 saved nothing
        assertEquals("Album 2", done.title);
        assertEquals("Artist 2", done.artist);
        assertEquals("1", Recommender.latestFinished(jobs, new HashSet<>(Collections.singleton("2"))).id);
        assertNull(Recommender.latestFinished(jobs, new HashSet<>(Arrays.asList("1", "2"))));
    }

    @Test public void promptListsOwnedAlbumsAndParsesPicks() {
        String prompt = Recommender.downloadPrompt(new Recommender.FinishedAlbum("9", "Takk", "Sigur Rós"),
                Arrays.asList("Takk", "Hardcore"));
        assertTrue(prompt.contains("《Takk》— Sigur Rós"));
        assertTrue(prompt.contains("《Takk》《Hardcore》"));
        List<Recommender.AlbumPick> picks = Recommender.parseAlbumPicks("{\"albums\":[{\"artist\":\"Mogwai\",\"album\":\"Young Team\","
                + "\"reason\":\"同样宏大的吉他音墙\"},{\"artist\":\"\",\"album\":\"x\"},{\"artist\":\"Jónsi\",\"album\":\"Go\"}]}");
        assertEquals(2, picks.size());
        assertEquals("Young Team", picks.get(0).album);
        assertEquals("同样宏大的吉他音墙", picks.get(0).reason);
    }

    private static TidalClient.Collection album(String id, String title, String artist) throws Exception {
        return new TidalClient.Collection(new JSONObject().put("id", id).put("title", title)
                .put("artists", new JSONArray().put(new JSONObject().put("name", artist))), TidalClient.Collection.Kind.ALBUM);
    }

    @Test public void matchesOnlyWhenTitleAndArtistAgree() throws Exception {
        Recommender.AlbumPick pick = new Recommender.AlbumPick("Mogwai", "Young Team", "");
        List<TidalClient.Collection> results = Arrays.asList(
                album("1", "Young Team", "Some Tribute Band"),
                album("2", "Young Team (2008 Remaster)", "Mogwai"),
                album("3", "Mr. Beast", "Mogwai"));
        assertEquals("2", Recommender.matchAlbum(pick, results).id);
        assertNull(Recommender.matchAlbum(new Recommender.AlbumPick("Mogwai", "Hardcore", ""), results));
        assertEquals("takk", Recommender.loose("Takk... (Deluxe Edition)"));
    }
}
