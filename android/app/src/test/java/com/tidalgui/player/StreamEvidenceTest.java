package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public class StreamEvidenceTest {
    @Test public void tidalQualityComesFromTheStreamResponse() throws Exception {
        JSONObject reply = new JSONObject().put("audioQuality", JSONObject.NULL).put("sampleRate", 44100);
        TidalClient.Stream stream = TidalClient.Stream.tidal(null, null, reply, "mp4a.40.2");
        assertEquals("", stream.quality);
        assertEquals("mp4a.40.2", stream.format);
        assertEquals(0, stream.bitDepth);
        assertEquals(44100, stream.sampleRate);
        reply.put("audioQuality", "LOSSLESS");
        assertEquals("LOSSLESS", TidalClient.Stream.tidal(null, null, reply, "flac").quality);
    }

    @Test public void neteaseKeepsReportedLevelAndCodecIndependent() throws Exception {
        JSONObject reply = new JSONObject().put("type", "m4a").put("encodeType", "alac")
                .put("br", 840000).put("sr", 48000);
        NeteaseClient.Audio audio = new NeteaseClient.Audio(null, reply);
        assertEquals("", audio.stream.quality);
        assertEquals("m4a", audio.format);
        assertEquals("alac", audio.stream.format);
        assertEquals(48000, audio.stream.sampleRate);
        assertEquals(840000, audio.stream.bitrate);
        reply.put("level", "exhigh");
        assertEquals("网易云 · 极高", new NeteaseClient.Audio(null, reply).stream.quality);
    }

    @Test public void qobuzLeavesMissingDimensionsUnknown() throws Exception {
        JSONObject reply = new JSONObject().put("mime_type", "audio/flac");
        QobuzClient.Audio audio = new QobuzClient.Audio(null, reply, 27);
        assertEquals("flac", audio.stream.format);
        assertEquals("LOSSLESS", audio.stream.quality);
        assertEquals(0, audio.stream.bitDepth);
        assertEquals(0, audio.stream.sampleRate);
        assertEquals("FLAC", audio.resolution());
        reply.put("sampling_rate", 88.2).put("bit_depth", 24);
        audio = new QobuzClient.Audio(null, reply, 27);
        assertEquals("HI_RES_LOSSLESS", audio.stream.quality);
        assertEquals(88200, audio.sampleRate);
        assertEquals("Hi-Res FLAC · 24 bit / 88.2 kHz", audio.resolution());
        audio = new QobuzClient.Audio(null, new JSONObject().put("mime_type", "audio/mpeg"), 5);
        assertEquals("MP3", audio.resolution());
        assertEquals(0, audio.stream.bitrate);
    }

    @Test public void sparseQobuzCatalogueEntryHasNoInventedTier() throws Exception {
        JSONArray items = new JSONArray().put(new JSONObject().put("id", 9).put("title", "Song"));
        TidalClient.Track track = QobuzClient.tracks(items, null).get(0);
        assertFalse(track.payload.has("audioQuality"));
    }
}
