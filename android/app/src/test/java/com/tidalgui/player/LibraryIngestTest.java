package com.tidalgui.player;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class LibraryIngestTest {
    @Test public void findsTheFolderThatHoldsADownload() {
        assertTrue(LocalLibrary.covers("primary:Music", "primary:Music/Radiohead/OK Computer/02. Paranoid Android.flac"));
        assertTrue(LocalLibrary.covers("primary:", "primary:Download/Radiohead/OK Computer/02.flac"));
        assertTrue(LocalLibrary.covers("primary:Download", "primary:Download"));
        assertFalse(LocalLibrary.covers("primary:Music", "primary:Musicals/x.flac"));
        assertFalse(LocalLibrary.covers("primary:Music", "1234-5678:Music/x.flac"));
        assertFalse(LocalLibrary.covers("", "primary:Music/x.flac"));
        assertFalse(LocalLibrary.covers("primary:Music", null));
    }
}
