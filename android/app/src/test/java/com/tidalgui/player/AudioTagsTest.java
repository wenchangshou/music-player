package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;

/** Downloaded songs keep the album introduction and credits in their FLAC and MP3 tags. */
public class AudioTagsTest {
    @Test public void readsFlacSourceResolutionBeforeAnyComments() throws Exception {
        byte[] flac = new byte[42];
        System.arraycopy(new byte[]{'f', 'L', 'a', 'C', (byte) 0x80, 0, 0, 34}, 0, flac, 0, 8);
        // STREAMINFO: 88,200 Hz (20 bits), stereo, 24-bit samples (stored as 23).
        flac[18] = 0x15;
        flac[19] = (byte) 0x88;
        flac[20] = (byte) 0x83;
        flac[21] = 0x70;
        JSONObject spec = AudioTags.read(new ByteArrayInputStream(flac));
        assertEquals("audio/flac", spec.getString("codec"));
        assertEquals(88200, spec.getInt("sampleRate"));
        assertEquals(24, spec.getInt("bitDepth"));
        assertFalse(AudioTags.read(new ByteArrayInputStream(flac, 0, 20)).has("bitDepth"));
    }

    @Test public void flacAndMp3RoundTrip() throws Exception {
        DownloadTasks.Job job = tagged();
        assertEquals("简介\n第二行", read("flac", job).getString("description"));
        assertEquals("厂牌", read("flac", job).getString("label"));
        assertEquals("(P) 2011", read("flac", job).getString("copyright"));
        assertEquals("123456789012", read("flac", job).getString("upc"));
        assertEquals("作曲家", read("flac", job).getString("composer"));
        assertEquals("作词人", read("flac", job).getString("lyricist"));
        assertEquals("制作人", read("flac", job).getString("producer"));
        assertEquals("Symphony No. 5, Op. 67", read("flac", job).getString("work"));
        assertEquals("I. Allegro con brio", read("flac", job).getString("part"));
        assertEquals("Herbert von Karajan", read("flac", job).getString("conductor"));
        assertEquals("Berliner Philharmoniker", read("flac", job).getString("ensemble"));
        assertEquals("CD 1: Symphonies 1 & 5", read("flac", job).getString("disc_subtitle"));
        JSONObject mp3 = read("mp3", job);
        assertEquals("简介\n第二行", mp3.getString("description"));
        assertEquals("厂牌", mp3.getString("label"));
        assertEquals("(P) 2011", mp3.getString("copyright"));
        assertEquals("123456789012", mp3.getString("upc"));
        assertEquals("作曲家", mp3.getString("composer"));
        assertEquals("作词人", mp3.getString("lyricist"));
        assertEquals("制作人", mp3.getString("producer"));
        assertEquals("Symphony No. 5, Op. 67", mp3.getString("work"));
        assertEquals("I. Allegro con brio", mp3.getString("part"));
        assertEquals("Herbert von Karajan", mp3.getString("conductor"));
        assertEquals("Berliner Philharmoniker", mp3.getString("ensemble"));
        assertEquals("CD 1: Symphonies 1 & 5", mp3.getString("disc_subtitle"));
        assertTrue(AudioTags.complete(new ByteArrayInputStream(bytes("flac", job))));
        assertTrue(AudioTags.complete(new ByteArrayInputStream(bytes("mp3", job))));
    }

    @Test public void plainTextDropsHtml() {
        assertEquals("第一行\n第二行", AudioTags.plain("第一行<br>第二行"));
        assertEquals("厂牌 & 歌手", AudioTags.plain("厂牌 &amp; 歌手"));
    }

    private static DownloadTasks.Job tagged() {
        DownloadTasks.Job job = new DownloadTasks.Job("1", 1, "歌名", "歌手", "TIDAL", 0, null);
        job.albumTitle = "专辑";
        job.albumArtist = "歌手";
        job.date = "2011-01-01";
        job.number = 1;
        job.description = "简介\n第二行";
        job.label = "厂牌";
        job.copyright = "(P) 2011";
        job.upc = "123456789012";
        job.composer = "作曲家";
        job.lyricist = "作词人";
        job.producer = "制作人";
        job.work = "Symphony No. 5, Op. 67";
        job.part = "I. Allegro con brio";
        job.conductor = "Herbert von Karajan";
        job.ensemble = "Berliner Philharmoniker";
        job.discSubtitle = "CD 1: Symphonies 1 & 5";
        return job;
    }

    private static JSONObject read(String extension, DownloadTasks.Job job) throws Exception {
        return AudioTags.read(new ByteArrayInputStream(bytes(extension, job)));
    }

    private static byte[] bytes(String extension, DownloadTasks.Job job) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (OutputStream tagged = new AudioTags(job, new byte[]{1, 2, 3}).wrap(out, extension)) {
            tagged.write("flac".equals(extension) ? flac() : new byte[]{(byte) 0xff, (byte) 0xfb, 1, 2, 3, 4, 5, 6, 7, 8, 9});
        }
        return out.toByteArray();
    }

    private static byte[] flac() throws Exception {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        raw.write(new byte[]{'f', 'L', 'a', 'C', (byte) 0x80, 0, 0, 34});
        raw.write(new byte[34]);
        raw.write(new byte[]{9, 9, 9});
        return raw.toByteArray();
    }
}
