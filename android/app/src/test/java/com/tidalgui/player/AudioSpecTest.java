package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;

import org.json.JSONObject;
import org.junit.Test;

public class AudioSpecTest {
    @Test public void remoteSummaryUsesActualFactsAndSupportsOlderDevices() throws Exception {
        JSONObject state = new JSONObject().put("requestedQuality", "HI_RES_LOSSLESS");
        assertEquals("", RemoteDevices.State.reportedQuality(state));
        state.put("resolution", "44.1 kHz");
        assertEquals("44.1 kHz", RemoteDevices.State.reportedQuality(state));
        state.put("actualQuality", "ALAC");
        assertEquals("ALAC · 44.1 kHz", RemoteDevices.State.reportedQuality(state));
        state.put("audioSummary", "Opus · 48 kHz");
        assertEquals("Opus · 48 kHz", RemoteDevices.State.reportedQuality(state));
        state.put("audioSummary", "");
        assertEquals("", RemoteDevices.State.reportedQuality(state));
    }

    private static TidalClient.Track file(String name) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", -1).put("title", "Song")
                .put("file_name", name).put("webdav_url", "https://library.example/music/" + name));
    }

    private static TidalClient.Track online(long id) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id).put("title", "Song"));
    }

    @Test public void commonFileTypesKeepTheirOwnFormatOnRowsAndAlbumTracks() throws Exception {
        String[][] samples = {
                {"track.WAV", "WAV"}, {"track.ApE", "APE"}, {"track.opus", "Opus"},
                {"track.aac", "AAC"}, {"track.alac", "ALAC"}, {"track.flac", "FLAC"}
        };
        for (String[] sample : samples) {
            TidalClient.Track track = file(sample[0]);
            track.payload.put("sample_rate", 44100).put("bit_depth", 16);
            AudioSpec spec = AudioSpec.catalogue(track);
            assertEquals(sample[0], sample[1], spec.format);
            assertEquals(sample[0], sample[1], spec.badge);
            assertFalse(sample[0], spec.highlighted);
        }
    }

    @Test public void highResolutionFileRetainsItsFormatAndExactSamplingRate() throws Exception {
        TidalClient.Track wav = file("track.wav");
        wav.payload.put("bit_depth", 24).put("sample_rate", 88200);
        AudioSpec spec = AudioSpec.catalogue(wav);
        assertEquals("WAV", spec.format);
        assertTrue(spec.highlighted);
        assertEquals(88200, spec.sampleRate);
        assertTrue(spec.resolution().contains("88.2"));
    }

    @Test public void containerAndUnknownFilesDoNotImplyACodecOrLosslessness() throws Exception {
        TidalClient.Track m4a = file("track.m4a");
        // Older scans can have only a bitrate-based lossless flag, without a codec.
        m4a.payload.put("lossless", true);
        assertEquals("M4A", AudioSpec.catalogue(m4a).format);
        assertEquals("M4A", AudioSpec.catalogue(m4a).badge);
        assertEquals("ALAC", AudioSpec.playing(m4a, "audio/alac", "", 16, 44100, 0).format);
        assertEquals("AAC", AudioSpec.playing(m4a, "audio/mp4a-latm", "", 0, 44100, 256000).format);

        AudioSpec unknown = AudioSpec.catalogue(file("opaque.bin"));
        assertTrue(unknown.badge.isEmpty());
        assertFalse(unknown.highlighted);
        assertEquals("", unknown.resolution());
    }

    @Test public void dsdFileRateIsNotReplacedWithDecodedPcmRate() throws Exception {
        TidalClient.Track dsd = file("track.dsf");
        dsd.payload.put("sample_rate", 2822400);
        AudioSpec spec = AudioSpec.playing(dsd, "audio/raw", "", 24, 176400, 0);
        assertEquals("DSD64", spec.badge);
        assertEquals(2822400, spec.sampleRate);
    }

    @Test public void catalogueDoesNotInventAQualityWhenTheSourceOmitsIt() throws Exception {
        for (long id : new long[]{23, NeteaseClient.catalogueId(23), QobuzClient.catalogueId(23)}) {
            AudioSpec spec = AudioSpec.catalogue(online(id));
            assertTrue("missing quality for " + id, spec.badge.isEmpty());
        }
    }

    @Test public void fileSharesApplyTheSameFormatRules() throws Exception {
        TidalClient.Track smb = new TidalClient.Track(new JSONObject().put("id", -2).put("title", "Song")
                .put("file_name", "Song.ape").put("smb_url", "smb://music/library/Song.ape"));
        assertEquals(AudioSpec.catalogue(file("Song.ape")).badge, AudioSpec.catalogue(smb).badge);
    }

    @Test public void actualPlaybackDoesNotInheritAdvertisedHiRes() throws Exception {
        TidalClient.Track qobuz = online(QobuzClient.catalogueId(101));
        qobuz.payload.put("bitDepth", 24).put("sampleRate", 192000).put("audioQuality", "HI_RES_LOSSLESS");
        assertTrue(AudioSpec.catalogue(qobuz).highlighted);
        AudioSpec pending = AudioSpec.playing(qobuz, "", "", 0, 0, 0);
        assertFalse(pending.highlighted);
        assertTrue(pending.badge.isEmpty());
        assertEquals(0, pending.sampleRate);
        assertEquals(0, pending.bitDepth);
        AudioSpec playing = AudioSpec.playing(qobuz, "audio/mpeg", "MP3", 0, 44100, 320000);
        assertEquals("MP3", playing.format);
        assertFalse(playing.highlighted);
        assertEquals(44100, playing.sampleRate);
        assertEquals(0, playing.bitDepth);
        assertEquals(320000, playing.bitrate);
    }

    @Test public void lowerPlaybackLevelsTakePrecedenceForNeteaseAndTidal() throws Exception {
        TidalClient.Track netease = online(NeteaseClient.catalogueId(8));
        netease.payload.put("maxLevel", "jymaster");
        AudioSpec neteasePlayback = AudioSpec.playing(netease, "audio/mpeg", "网易云 · 标准", 0, 44100, 128000);
        assertEquals("MP3", neteasePlayback.format);
        assertFalse(neteasePlayback.highlighted);
        TidalClient.Track tidal = online(12);
        tidal.payload.put("audioQuality", "HI_RES_LOSSLESS");
        AudioSpec tidalPlayback = AudioSpec.playing(tidal, "audio/mp4a-latm", "HIGH", 0, 44100, 320000);
        assertEquals("AAC", tidalPlayback.format);
        assertFalse(tidalPlayback.highlighted);
    }

    @Test public void albumHeaderOnlyShowsBadgesSharedByEveryTrack() throws Exception {
        TidalClient.Track wav = file("track1.wav");
        AudioSpec singleFormat = LocalLibraryScreens.commonAlbumSpec(Arrays.asList(wav, file("track2.wav")));
        assertNotNull(singleFormat);
        assertEquals("WAV", singleFormat.badge);
        TidalClient.Track ape = file("track2.ape");
        assertNull(LocalLibraryScreens.commonAlbumSpec(Arrays.asList(wav, ape)));
        wav.payload.put("bit_depth", 24).put("sample_rate", 96000);
        ape.payload.put("bit_depth", 24).put("sample_rate", 96000);
        assertNull(LocalLibraryScreens.commonAlbumSpec(Arrays.asList(wav, ape)));
        assertNull(LocalLibraryScreens.commonAlbumSpec(Arrays.asList(wav, file("track2.bin"))));
        assertNull(LocalLibraryScreens.commonAlbumSpec(Collections.singletonList(file("track.bin"))));
        assertNull(LocalLibraryScreens.commonAlbumSpec(Collections.emptyList()));
    }
}
