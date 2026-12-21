package com.tidalgui.player;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.Collections;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class OfflineIndexTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    private void file(String name, long size) throws Exception {
        try (RandomAccessFile out = new RandomAccessFile(folder.newFile(name), "rw")) {
            out.setLength(size);
        }
    }

    @Test public void excludesIncompleteFilesAndPrefetch() throws Exception {
        file("t_1.flac", 8192);
        file("t_2.mp3", 9000);
        file("t_3.flac.tmp", 8500);
        file("t_4.lrc", 5200);
        file("t_5.wav", 4096);
        file("t_bad.ogg", 12000);
        OfflineIndex index = new OfflineIndex(folder.getRoot(), Collections.singleton(-2L));
        assertEquals(Collections.singleton(1L), index.saved.keySet());
        assertEquals(8192, index.savedBytes);
        assertEquals(9000, index.temporaryBytes);
        assertEquals(Collections.singleton(2L), index.temporary.keySet());
    }

    @Test public void promotionIsIdempotentAndDoesNotChangeOldSnapshot() throws Exception {
        file("t_12.flac", 8500);
        OfflineIndex before = new OfflineIndex(folder.getRoot(), Collections.singleton(12L));
        OfflineIndex after = new OfflineIndex(new OfflineIndex(before, -12, 8500), -12, 8500);
        assertEquals(8500, before.temporaryBytes);
        assertTrue(before.saved.isEmpty());
        assertTrue(after.temporary.isEmpty());
        assertEquals(0, after.temporaryBytes);
        assertEquals(8500, after.savedBytes);
    }

    @Test public void loweringQuotaDoesNotDeleteDownloads() throws Exception {
        file("t_1.flac", 10000);
        OfflineIndex index = new OfflineIndex(folder.getRoot(), Collections.emptySet());
        assertFalse(index.fits(5000, 4097));
        assertTrue(index.fits(15000, 5000));
        assertTrue(index.fits(0, 9000000000L));
        assertTrue(new File(folder.getRoot(), "t_1.flac").isFile());
    }

    @Test public void oldAndNewDirectoriesRemainVisibleWithoutCountingDuplicates() throws Exception {
        file("t_1.flac", 9000);
        file("t_2.mp3", 6000);
        File next = folder.newFolder("sd");
        try (RandomAccessFile out = new RandomAccessFile(new File(next, "t_1.flac"), "rw")) {
            out.setLength(10000);
        }
        try (RandomAccessFile out = new RandomAccessFile(new File(next, "t_3.flac"), "rw")) {
            out.setLength(8000);
        }
        OfflineIndex idx = new OfflineIndex(new File[]{next, folder.getRoot()}, Collections.singleton(-2L));
        assertEquals(2, idx.saved.size());
        assertEquals(18000, idx.savedBytes);
        assertEquals(6000, idx.temporaryBytes);
    }
}
