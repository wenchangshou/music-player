package com.tidalgui.player;

import org.junit.Test;

import static org.junit.Assert.*;

public class AudioPeqTest {

    @Test
    public void builtinPresetsIncludeHeadphonesAndGenres() {
        assertNotNull(AudioPeq.findPreset("autoeq_hd490_producer"));
        assertNotNull(AudioPeq.findPreset("autoeq_hd490_mixing"));
        assertNotNull(AudioPeq.findPreset("autoeq_rockies"));
        assertNotNull(AudioPeq.findPreset("autoeq_rockies_vocal"));
        assertNotNull(AudioPeq.findPreset("pop"));
        assertNotNull(AudioPeq.findPreset("rock"));
        assertNotNull(AudioPeq.findPreset("jazz"));
        assertNotNull(AudioPeq.findPreset("classical_hall"));
        assertNotNull(AudioPeq.findPreset("electronic"));
        assertNotNull(AudioPeq.findPreset("late_night"));
        for (AudioPeq.Preset p : AudioPeq.BUILTIN_PRESETS) {
            assertEquals("10 bands for " + p.id, 10, p.gains.length);
            assertTrue("preamp non-positive for " + p.id, p.preampDb <= 0f);
        }
    }

    @Test
    public void acousticBlendRespectsBaseHeadphoneAndPreference() {
        AudioPeq.AiTuneResult res = AudioPeq.computeAcousticBlend(
                "autoeq_rockies", "Ara Caeli", "Toundra", "I", "Post-Rock", false, "人声更靠前、柔化齿音");
        assertNotNull(res);
        assertEquals(10, res.gains.length);
        assertTrue(res.style.contains("摇滚"));
        assertTrue(res.reason.contains("Rockies"));
        assertTrue(res.preampDb <= 0f);
        for (float g : res.gains) {
            assertTrue(g >= -10f && g <= 10f);
        }
    }

    @Test
    public void parseAiEqJsonClampsGainsAndAntiClipPreamp() {
        String raw = "```json\n{\"style\":\"AI 古典柔润\",\"reason\":\"HD490 Pro 弦乐泛音与厅堂平衡\",\"preampDb\":2.0,\"gains\":[4.0,3.0,0.5,-0.5,0.0,0.5,1.0,1.5,15.0,1.0]}\n```";
        AudioPeq.AiTuneResult res = AudioPeq.parseAiEqJson(raw);
        assertNotNull(res);
        assertTrue(res.fromAi);
        assertEquals("AI 古典柔润", res.style);
        assertEquals(10.0f, res.gains[8], 0.01f);
        assertTrue("preamp must prevent clipping", res.preampDb <= -9.5f);
    }
}
