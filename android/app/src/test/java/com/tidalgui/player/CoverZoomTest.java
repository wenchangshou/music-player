package com.tidalgui.player;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class CoverZoomTest {
    @Test
    public void upgradesCoverUrlsToHighestResolution() {
        assertEquals(
                "https://stream.5ifly.art/api/artwork/-12345?raw=1",
                ArtworkLoader.highResCoverUrl("https://stream.5ifly.art/api/artwork/-12345"));
        assertEquals(
                "https://stream.5ifly.art/artwork/m/abcdef1234567890.jpg?raw=1",
                ArtworkLoader.highResCoverUrl("https://stream.5ifly.art/artwork/m/abcdef1234567890.jpg"));
        assertEquals(
                "https://p1.music.126.net/abc/123.jpg",
                ArtworkLoader.highResCoverUrl("https://p1.music.126.net/abc/123.jpg?param=300y300"));
        assertEquals(
                "https://static.qobuz.com/images/covers/ab/cd/12345_max.jpg",
                ArtworkLoader.highResCoverUrl("https://static.qobuz.com/images/covers/ab/cd/12345_600.jpg"));
        assertEquals(
                "https://resources.tidal.com/images/12345678/1234/1234/1234/1234567890ab/1280x1280.jpg",
                ArtworkLoader.highResCoverUrl("12345678-1234-1234-1234-1234567890ab"));
    }

    @Test
    public void sanitizesCoverFileNameSafely() {
        assertEquals("Beethoven_ Sym No.9", UiKit.sanitizeCoverFileName("Beethoven: Sym No.9\n"));
        assertEquals("ListeningRoom_Cover", UiKit.sanitizeCoverFileName("   "));
    }
}
