package com.tidalgui.player;

import java.io.File;
import java.io.RandomAccessFile;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class ArtworkBudgetTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test public void loweringBudgetEvictsOldestCoverOnly() throws Exception {
        File old = folder.newFile("old.art");
        File recent = folder.newFile("recent.art");
        File pending = folder.newFile("pending.tmp");
        for (File file : new File[]{old, recent}) {
            try (RandomAccessFile out = new RandomAccessFile(file, "rw")) {
                out.setLength(40L * 1024 * 1024);
            }
        }
        assertTrue(old.setLastModified(100000));
        ArtworkBudget cache = new ArtworkBudget(folder.getRoot());
        cache.trim(16384);
        assertTrue(old.exists());
        cache.trim(64);
        assertFalse(old.exists());
        assertTrue(recent.exists());
        assertTrue(pending.exists());
    }

    @Test public void largeLimitUsesLongArithmetic() {
        assertEquals("16 GB", ArtworkBudget.label(16384));
        assertEquals("192 MB", ArtworkBudget.label(192));
    }

    @Test public void oldAndNewDirectoriesShareOneBudget() throws Exception {
        File next = folder.newFolder("covers");
        File old = folder.newFile("old.art");
        File recent = new File(next, "recent.art");
        for (File file : new File[]{old, recent}) {
            try (RandomAccessFile out = new RandomAccessFile(file, "rw")) {
                out.setLength(40L * 1024 * 1024);
            }
        }
        assertTrue(old.setLastModified(100000));
        new ArtworkBudget(next, folder.getRoot()).trim(64);
        assertFalse(old.exists());
        assertTrue(recent.exists());
    }
}
