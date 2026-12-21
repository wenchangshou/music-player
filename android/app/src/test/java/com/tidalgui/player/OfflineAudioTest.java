package com.tidalgui.player;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class OfflineAudioTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void rangeUsesFullObjectSizeAndChecksResumeOffset() throws Exception {
        assertEquals(9000, OfflineAudio.responseSize(206, "bytes 100-199/9000", 100, 100));
        assertEquals(9000, OfflineAudio.responseSize(200, null, 500, 9000));
        assertThrows(IOException.class, () -> OfflineAudio.responseSize(206, "bytes 0-99/9000", 100, 100));
        assertThrows(IOException.class, () -> OfflineAudio.responseSize(206, "bytes 100-199/9000", 100, 99));
    }

    @Test public void rejectsErrorDocumentsEvenWhenReturnedWithStatus200() throws Exception {
        assertThrows(IOException.class, () -> OfflineAudio.checkType("text/html;charset=UTF-8"));
        assertThrows(IOException.class, () -> OfflineAudio.checkType("application/json"));
        File file = temp.newFile();
        try (RandomAccessFile out = new RandomAccessFile(file,"rw")) {
            out.writeBytes("<!DOCTYPE html>");
            out.setLength(10000);
        }
        assertThrows(IOException.class, () -> OfflineAudio.check(file));
    }

    @Test public void correctsOnlyKnownPaddingPatternAndIsIdempotent() throws Exception {
        File file = temp.newFile();
        try (RandomAccessFile out = new RandomAccessFile(file,"rw")) {
            out.writeBytes("fLaC");
            out.writeInt(0x80000022);
            out.seek(42);
            out.writeInt(0x81000400);
            out.seek(42 + 1028);
            out.writeShort(0x00f8);
            out.setLength(10000);
            OfflineAudio.check(file);
            OfflineAudio.check(file);
            out.seek(4);
            assertEquals(0x22, out.readInt());
            out.seek(42 + 1028);
            assertEquals(0xfff8, out.readUnsignedShort());
            assertEquals(10000, out.length());
        }
    }
}
