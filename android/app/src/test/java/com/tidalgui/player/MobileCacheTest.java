package com.tidalgui.player;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class MobileCacheTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static final long HIGH = Long.MAX_VALUE - 3;
    private final LinkedHashMap<Long, TidalClient.Track> base = new LinkedHashMap<>();
    private final Map<String, List<Long>> lists = new LinkedHashMap<>();

    private static TidalClient.Track track(long id, String title) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id).put("title", title)
                .put("webdav_url", "https://example.org/" + id));
    }

    public MobileCacheTest() throws Exception {
        for (long i : new long[]{1, 2, HIGH}) base.put(i, track(i, "Song " + i));
        lists.put("我喜欢的", Arrays.asList(HIGH, 1L));
        lists.put("歌单一", Arrays.asList(1L, HIGH, 1L));
    }

    private static MobileDelta patch(String from, List<TidalClient.Track> merged, Integer... positions) {
        MobileDelta patch = new MobileDelta();
        patch.base = from;
        patch.idsHash = MobileDelta.idsHash(merged);
        patch.total = merged.size();
        patch.positions.addAll(Arrays.asList(positions));
        return patch;
    }

    @Test public void coalescesEditsAndReplaysAgainstOriginalCheckpoint() throws Exception {
        File file = tmp.newFile();
        TidalClient.Track insert = track(9, "New");
        List<TidalClient.Track> first = Arrays.asList(base.get(HIGH), insert, base.get(1L));
        MobileDelta a = patch("d1-a", first, 1);
        a.order = Arrays.asList(HIGH, 9L, 1L);
        a.removed.add(2L);
        MobileCache active = MobileCache.checkpoint(a.base).advance(a, first, "d1-b");
        assertTrue(active.save(file, lists));
        LinkedHashMap<Long, TidalClient.Track> loaded = new LinkedHashMap<>(base);
        active = MobileCache.restore(file, "d1-a", loaded, new LinkedHashMap<>());
        assertEquals("d1-b", active.revision);
        assertEquals(a.order, new ArrayList<>(loaded.keySet()));

        List<TidalClient.Track> second = Arrays.asList(track(2, "Back"), base.get(HIGH), track(1, "改名"));
        MobileDelta b = patch("d1-b", second, 0, 2);
        b.removed.add(9L);
        active = active.advance(b, second, "d1-c");
        assertTrue(active.save(file, lists));
        loaded = new LinkedHashMap<>(base);
        Map<String, List<Long>> restoredLists = new LinkedHashMap<>();
        assertEquals("d1-c", MobileCache.restore(file, "d1-a", loaded, restoredLists).revision);
        assertEquals(Arrays.asList(2L, HIGH, 1L), new ArrayList<>(loaded.keySet()));
        assertEquals("改名", loaded.get(1L).title);
        assertEquals("Back", loaded.get(2L).title);
        assertSame(base.get(HIGH), loaded.get(HIGH));
        assertEquals(lists, restoredLists);
    }

    @Test public void rejectsCorruptionAndIncompatibleBasesWithoutPartialWrites() throws Exception {
        File file = tmp.newFile();
        List<TidalClient.Track> merged = Collections.singletonList(base.get(1L));
        MobileDelta delta = patch("d1-a", merged);
        delta.removed.addAll(Arrays.asList(2L, HIGH));
        MobileCache active = MobileCache.checkpoint(delta.base).advance(delta, merged, "d1-b");
        assertTrue(active.save(file, lists));
        Map<String, List<Long>> oldLists = new LinkedHashMap<>();
        assertEquals("d1-foreign", MobileCache.restore(file, "d1-foreign", base, oldLists).revision);
        try (RandomAccessFile edit = new RandomAccessFile(file, "rw")) {
            edit.setLength(edit.length() - 1);
        }
        assertEquals("d1-a", MobileCache.restore(file, "d1-a", base, oldLists).revision);
        delta.idsHash = "invalid";
        assertTrue(MobileCache.checkpoint(delta.base).advance(delta, merged, "d1-b").save(file, lists));
        assertEquals("d1-a", MobileCache.restore(file, "d1-a", base, oldLists).revision);
        assertTrue(oldLists.isEmpty());
        assertEquals(3, base.size());
    }

    @Test public void profileOnlyWritesDoNotRequireTrackMetadata() throws Exception {
        File file = tmp.newFile();
        MobileCache cache = MobileCache.checkpoint("d1-a");
        assertTrue(cache.save(file, lists));
        Map<String, List<Long>> restoredLists = new LinkedHashMap<>();
        assertEquals(cache.revision, MobileCache.restore(file, cache.revision, base, restoredLists).revision);
        assertEquals(lists, restoredLists);
        assertNull(MobileCache.checkpoint("legacy"));
        assertNull(cache.advance(null, new ArrayList<>(base.values()), "d1-b"));
        MobileDelta large = new MobileDelta();
        large.base = "d1-a";
        large.removed.addAll(Collections.nCopies(513, 4L));
        assertNull(cache.advance(large, Collections.emptyList(), "d1-c"));
    }

    @Test public void addingOneTrackToLargeLibraryPersistsOnlySmallPatch() throws Exception {
        File file = tmp.newFile();
        for (int i = 3; i < 22000; i++) base.put((long)i, track(i, "已有歌曲 #" + i));
        List<TidalClient.Track> merged = new ArrayList<>(base.values());
        merged.add(1, track(90000, "一首新歌"));
        MobileDelta delta = patch("d1-a", merged, 1);
        MobileCache active = MobileCache.checkpoint(delta.base).advance(delta, merged, "d1-b");
        assertTrue(active.save(file, lists));
        assertTrue(file.length() < 1024);
        assertEquals("d1-b", MobileCache.restore(file, "d1-a", base, new LinkedHashMap<>()).revision);
        assertEquals("一首新歌", base.get(90000L).title);
        assertEquals(delta.idsHash, MobileDelta.idsHash(new ArrayList<>(base.values())));
    }

    @Test public void handlesRepeatedSwitchesWithoutWritingToTheOtherServer() throws Exception {
        File home = tmp.newFile("home.delta"), stream = tmp.newFile("stream.delta");
        assertTrue(MobileCache.checkpoint("d1-a").save(home, lists));
        MobileCache cache = MobileCache.checkpoint("d1-a");
        List<TidalClient.Track> current = new ArrayList<>(base.values());
        for (int i = 0; i < 20; i++) {
            int position = i % current.size();
            TidalClient.Track removed = current.remove(position);
            TidalClient.Track added = track(100 + i, "Added " + i);
            int target = (position + 1) % (current.size() + 1);
            current.add(target, added);
            MobileDelta update = patch(cache.revision, current, target);
            update.removed.add(removed.id);
            cache = cache.advance(update, current, "d1-rev" + i);
            assertTrue(cache.save(stream, Collections.emptyMap()));
            Map<Long, TidalClient.Track> loaded = new LinkedHashMap<>(base);
            Map<String, List<Long>> restoredLists = new LinkedHashMap<>();
            cache = MobileCache.restore(stream, "d1-a", loaded, restoredLists);
            assertEquals("d1-rev" + i, cache.revision);
            assertEquals(update.idsHash, MobileDelta.idsHash(new ArrayList<>(loaded.values())));
            assertTrue(restoredLists.isEmpty());
            assertEquals("d1-a", MobileCache.restore(home, "d1-a", base, restoredLists).revision);
            assertEquals(lists, restoredLists);
            assertEquals(Arrays.asList(1L, 2L, HIGH), new ArrayList<>(base.keySet()));
        }
    }
}
