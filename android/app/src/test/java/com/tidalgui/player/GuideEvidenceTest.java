package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;
import org.junit.Test;

public class GuideEvidenceTest {
    /** A quiet intro, a loud middle and a quiet end, one value per second. */
    private static float[] quietLoudQuiet() {
        float[] db = new float[150];
        for (int i = 0; i < db.length; i++) db[i] = i < 40 ? -30 : i < 110 ? -12 : -28;
        return db;
    }

    @Test public void findsWhereTheRecordingChanges() {
        List<long[]> sections = GuideEvidence.sections(quietLoudQuiet());
        assertEquals(3, sections.size());
        assertTrue(Math.abs(sections.get(1)[0] - 40) <= 2);
        assertTrue(Math.abs(sections.get(2)[0] - 110) <= 2);
        assertEquals(-12, sections.get(1)[2]);
    }

    @Test public void steadyRecordingHasNoSections() {
        float[] db = new float[200];
        Arrays.fill(db, -14);
        assertEquals(1, GuideEvidence.sections(db).size());
        assertTrue(GuideEvidence.of(db, null).isEmpty());
    }

    @Test public void describesLevelsRelativeToTheLoudest() {
        GuideEvidence evidence = GuideEvidence.of(quietLoudQuiet(), null);
        assertFalse(evidence.isEmpty());
        assertTrue(evidence.facts, evidence.facts.contains("+0 dB  最强"));
        assertTrue(evidence.facts.contains("0:00–0:4"));
        assertEquals("响度变化", evidence.basis);
    }

    @Test public void readsVoiceEntryPausesAndRepeatsFromLyrics() {
        String lrc = "[00:00.00]作词：某人\n[00:20.00]第一句\n[00:25.00]第二句\n[00:30.00]副歌来了\n[00:35.00]副歌第二句\n"
                + "[01:10.00]第三句\n[01:15.00]第四句\n[01:20.00]副歌来了\n[01:25.00]副歌第二句\n";
        TreeSet<Long> anchors = new TreeSet<>();
        String text = GuideEvidence.vocalTimeline(lrc, anchors);
        assertTrue(text, text.contains("人声在 0:20 进入"));
        assertTrue(text, text.contains("人声停顿（多为间奏）：0:39–1:10"));
        assertTrue(text, text.contains("重复出现的段落（多为副歌）开始于：0:30、1:20"));
        assertFalse("words are not sent", text.contains("副歌来了"));
        assertTrue(anchors.containsAll(Arrays.asList(0L, 20L, 30L, 39L, 70L, 80L)));
    }

    @Test public void tooFewLyricLinesTellNothing() {
        assertEquals("", GuideEvidence.vocalTimeline("[00:10.00]一句\n[00:20.00]两句", new TreeSet<>()));
    }

    @Test public void guideTimesSnapToMeasuredOnes() {
        List<Long> anchors = Arrays.asList(0L, 41L, 110L);
        assertEquals(41, GuideEvidence.snap(36, anchors));
        assertEquals(110, GuideEvidence.snap(117, anchors));
        assertEquals(80, GuideEvidence.snap(80, anchors));
    }

    @Test public void measuredGuideUsesTheTimesAndSaysSo() throws Exception {
        GuideEvidence evidence = GuideEvidence.of(quietLoudQuiet(), null);
        String prompt = ListeningGuide.prompt(new TidalClient.Track(new org.json.JSONObject()
                .put("id", 1).put("title", "某曲").put("artist", new org.json.JSONObject().put("name", "某人"))), 150, "", evidence);
        assertTrue(prompt.contains("【实测依据：来自这条录音本身，可信】"));
        assertTrue(prompt.contains("必须从下面「实测依据」列出的时间点中选取"));
        assertFalse(prompt.contains("按本录音的总时长估算"));
        long middle = evidence.anchors.get(1);
        String lrc = ListeningGuide.toLrc("{\"segments\":[{\"t\":\"0:00\",\"title\":\"引子\",\"text\":\"轻\"},"
                + "{\"t\":\"0:" + (middle - 5) + "\",\"title\":\"高潮\",\"text\":\"强\"}]}", 150, evidence);
        assertTrue(lrc, lrc.contains(String.format("[00:%02d.00]【高潮】强", middle)));
        assertTrue(lrc.contains("分段依据本录音实测的响度变化"));
    }
}
