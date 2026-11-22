package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

public class LibraryInsightsTest {
    private static final TimeZone ZONE = TimeZone.getTimeZone("Asia/Shanghai");

    private static TidalClient.Track track(long id, String title, String artist, long seconds, boolean lossless, long size)
            throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id).put("title", title)
                .put("artist", new JSONObject().put("name", artist)).put("album", new JSONObject().put("title", "专辑"))
                .put("duration", seconds).put("lossless", lossless).put("scan_size", size).put("scan_modified", id));
    }

    private static ListeningLog.Entry play(long id, long at, long played) {
        return new ListeningLog.Entry(at, id, "歌" + id, "艺人", "专辑", "", "", "local", played, 200);
    }

    @Test
    public void foldersOfDocumentIds() {
        assertEquals("primary:Music/Jazz", LibraryInsights.parentOf("primary:Music/Jazz/01.flac"));
        assertEquals("primary:", LibraryInsights.parentOf("primary:01.flac"));
        assertEquals("Jazz", LibraryInsights.folderName("primary:Music/Jazz"));
        assertEquals("存储根目录", LibraryInsights.folderName("primary:"));
        assertTrue(LibraryInsights.within("primary:Music/Jazz", "primary:Music"));
        assertTrue(!LibraryInsights.within("primary:Music2/A", "primary:Music"));
    }

    @Test
    public void browsesOneLevelAtATime() throws Exception {
        List<TidalClient.Track> tracks = Arrays.asList(track(1, "a", "x", 100, true, 1), track(2, "b", "x", 100, true, 1),
                track(3, "c", "x", 100, true, 1), track(4, "d", "x", 100, true, 1));
        Map<Long, String> folders = new HashMap<>();
        folders.put(1L, "primary:Music");
        folders.put(2L, "primary:Music/Jazz/Live");
        folders.put(3L, "primary:Music/Jazz");
        // 4: picked on its own, in no scanned folder
        List<String> roots = Arrays.asList("primary:Music");

        LibraryInsights.FolderView top = LibraryInsights.browse(tracks, folders, roots, null);
        assertEquals(2, top.folders.size());
        assertEquals(3, top.folders.get(0).songs);
        assertEquals(LibraryInsights.OTHER, top.folders.get(1).path);

        LibraryInsights.FolderView music = LibraryInsights.browse(tracks, folders, roots, "primary:Music");
        assertEquals(1, music.folders.size());
        assertEquals("Jazz", music.folders.get(0).name);
        assertEquals(2, music.folders.get(0).songs);
        assertEquals(1, music.tracks.size());

        LibraryInsights.FolderView jazz = LibraryInsights.browse(tracks, folders, roots, "primary:Music/Jazz");
        assertEquals("Live", jazz.folders.get(0).name);
        assertEquals(3L, jazz.tracks.get(0).id);

        assertEquals(4L, LibraryInsights.browse(tracks, folders, roots, LibraryInsights.OTHER).tracks.get(0).id);
        assertEquals("primary:Music", LibraryInsights.up("primary:Music/Jazz", roots));
        assertNull(LibraryInsights.up("primary:Music", roots));
    }

    @Test
    public void findsDuplicatesBestCopyFirst() throws Exception {
        List<TidalClient.Track> tracks = new ArrayList<>(Arrays.asList(
                track(1, "晴天", "周杰伦", 269, false, 9_000_000),
                track(2, "晴天", "周杰伦", 270, true, 30_000_000),
                track(3, "晴天 (Live)", "周杰伦", 300, true, 30_000_000),
                track(4, "晴天", "周杰伦", 330, true, 40_000_000),   // another recording: 60 s longer
                track(5, "七里香", "周杰伦", 299, true, 30_000_000)));
        List<List<TidalClient.Track>> groups = LibraryInsights.duplicates(tracks);
        assertEquals(1, groups.size());
        assertEquals(2L, groups.get(0).get(0).id); // lossless kept
        assertEquals(1L, groups.get(0).get(1).id);
    }

    @Test
    public void smartPlaylistsFromTheLog() throws Exception {
        long day = 86_400_000L, now = 1000 * day;
        List<TidalClient.Track> library = Arrays.asList(track(1, "a", "x", 200, true, 1), track(2, "b", "x", 200, false, 1),
                track(3, "c", "x", 200, true, 1));
        List<ListeningLog.Entry> log = Arrays.asList(play(1, now - day, 200), play(1, now - 2 * day, 200),
                play(2, now - 100 * day, 200));
        assertEquals(1L, LibraryInsights.smart(LibraryInsights.Smart.MOST, library, log, now).get(0).id);
        assertEquals(1, LibraryInsights.smart(LibraryInsights.Smart.MOST, library, log, now).size());
        assertEquals(2L, LibraryInsights.smart(LibraryInsights.Smart.FORGOTTEN, library, log, now).get(0).id);
        assertEquals(3L, LibraryInsights.smart(LibraryInsights.Smart.UNPLAYED, library, log, now).get(0).id);
        assertEquals(2, LibraryInsights.smart(LibraryInsights.Smart.LOSSLESS, library, log, now).size());
        assertEquals(3L, LibraryInsights.smart(LibraryInsights.Smart.RECENT, library, log, now).get(0).id);
    }

    @Test
    public void statsForAPeriod() {
        Calendar calendar = Calendar.getInstance(ZONE);
        calendar.set(2026, Calendar.NOVEMBER, 19, 22, 30, 0); // a Thursday
        long now = calendar.getTimeInMillis();
        long week = LibraryInsights.periodStart(LibraryInsights.Period.WEEK, now, ZONE);
        Calendar monday = Calendar.getInstance(ZONE);
        monday.setTimeInMillis(week);
        assertEquals(Calendar.MONDAY, monday.get(Calendar.DAY_OF_WEEK));
        assertEquals(16, monday.get(Calendar.DAY_OF_MONTH));

        List<ListeningLog.Entry> log = Arrays.asList(play(1, now - 3_600_000L, 200), play(1, now - 7_200_000L, 200),
                play(2, now - 60_000L, 10), play(3, week - 1, 200));
        LibraryInsights.Stats stats = LibraryInsights.stats(log, week, now, ZONE);
        assertEquals(410, stats.seconds);
        assertEquals(2, stats.plays); // the 10-second play of song 2 is a skip
        assertEquals(1, stats.songs);
        assertEquals(1L, stats.topSongs.get(0).id);
        assertEquals("1 小时 1 分钟", LibraryInsights.hoursText(3660));
    }
}
