package com.tidalgui.player;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

public final class DirectOutputTest {

    private static DirectOutput.FormatCandidate cand(int rate, int depth, boolean isFloat, int ch, int enc, int idx) {
        return new DirectOutput.FormatCandidate(rate, depth, isFloat, ch, enc, 0, idx);
    }

    @Test
    public void selectsExactRateAndBitDepthMatch() {
        List<DirectOutput.FormatCandidate> list = Arrays.asList(
                cand(44100, 16, false, 2, 2, 0),
                cand(44100, 24, false, 2, 21, 1),
                cand(96000, 24, false, 2, 21, 2),
                cand(192000, 32, false, 2, 22, 3)
        );
        DirectOutput.FormatCandidate hit = DirectOutput.selectBestCandidate(list, 96000, 24, false, 2);
        assertNotNull(hit);
        assertEquals(2, hit.index);
        assertEquals(96000, hit.sampleRate);
        assertEquals(24, hit.bitDepth);
    }

    @Test
    public void prefersSmallestLosslessWiderContainerWhenExactBitDepthMissing() {
        // Common USB DAC pattern: exposes 24-bit and 32-bit slots at 44.1 kHz, no 16-bit slot.
        List<DirectOutput.FormatCandidate> list = Arrays.asList(
                cand(44100, 32, false, 2, 22, 0),
                cand(44100, 24, false, 2, 21, 1),
                cand(48000, 16, false, 2, 2, 2)
        );
        DirectOutput.FormatCandidate hit = DirectOutput.selectBestCandidate(list, 44100, 16, false, 2);
        assertNotNull(hit);
        assertEquals(1, hit.index);
        assertEquals(24, hit.bitDepth);
    }

    @Test
    public void prefersLossless32BitOverTruncating24BitTo16Bit() {
        List<DirectOutput.FormatCandidate> list = Arrays.asList(
                cand(192000, 16, false, 2, 2, 0),
                cand(192000, 32, false, 2, 22, 1)
        );
        DirectOutput.FormatCandidate hit = DirectOutput.selectBestCandidate(list, 192000, 24, false, 2);
        assertNotNull(hit);
        assertEquals(1, hit.index);
        assertEquals(32, hit.bitDepth);
    }

    @Test
    public void rejectsSampleRateMismatchToPreventSrc() {
        List<DirectOutput.FormatCandidate> list = Arrays.asList(
                cand(44100, 24, false, 2, 21, 0),
                cand(48000, 24, false, 2, 21, 1),
                cand(96000, 24, false, 2, 21, 2)
        );
        assertNull(DirectOutput.selectBestCandidate(list, 352800, 24, false, 2));
        assertNull(DirectOutput.selectBestCandidate(Collections.emptyList(), 44100, 16, false, 2));
    }

    @Test
    public void mapsMonoSourceToStereoDacWhenMonoSlotMissing() {
        List<DirectOutput.FormatCandidate> list = Collections.singletonList(
                cand(44100, 24, false, 2, 21, 0)
        );
        DirectOutput.FormatCandidate hit = DirectOutput.selectBestCandidate(list, 44100, 16, false, 1);
        assertNotNull(hit);
        assertEquals(2, hit.channelCount);
    }

    @Test
    public void neverDropsStereoToMono() {
        List<DirectOutput.FormatCandidate> list = Collections.singletonList(
                cand(44100, 16, false, 1, 2, 0)
        );
        assertNull(DirectOutput.selectBestCandidate(list, 44100, 16, false, 2));
    }

    @Test
    public void formatsRatesAndEncodingsCleanly() {
        assertEquals("44.1 kHz", DirectOutput.formatRate(44100));
        assertEquals("96 kHz", DirectOutput.formatRate(96000));
        assertEquals("192 kHz", DirectOutput.formatRate(192000));
        assertEquals("352.8 kHz", DirectOutput.formatRate(352800));
        assertEquals(24, DirectOutput.bitDepthFromAndroidEncoding(21));
        assertEquals(32, DirectOutput.bitDepthFromAndroidEncoding(22));
        assertEquals("PCM 24-bit", DirectOutput.androidEncodingLabel(21));
    }

    @Test
    public void filtersAndSortsSelectableMediaOutputs() {
        // USB DAC (11), Wired Headphones (3), Bluetooth A2DP (8), Built-in Speaker (2)
        assertEquals(true, DirectOutput.isSelectableMediaOutput(11));
        assertEquals(true, DirectOutput.isSelectableMediaOutput(22));
        assertEquals(true, DirectOutput.isSelectableMediaOutput(8));
        assertEquals(true, DirectOutput.isSelectableMediaOutput(2));
        // Earpiece (1) and Telephony (18) should be excluded from music output picker
        assertEquals(false, DirectOutput.isSelectableMediaOutput(1));
        assertEquals(false, DirectOutput.isSelectableMediaOutput(18));

        // USB DAC sorts ahead of Wired, which sorts ahead of Bluetooth and Speaker
        assertEquals(true, DirectOutput.outputSortOrder(11) < DirectOutput.outputSortOrder(3));
        assertEquals(true, DirectOutput.outputSortOrder(3) < DirectOutput.outputSortOrder(8));
        assertEquals(true, DirectOutput.outputSortOrder(8) < DirectOutput.outputSortOrder(2));

        assertEquals("FiiO KA17", DirectOutput.compactDeviceName("FiiO KA17"));
        assertEquals("Shanling …", DirectOutput.compactDeviceName("Shanling UA4 Pro"));
        assertEquals("输出", DirectOutput.compactDeviceName(""));
    }
}
