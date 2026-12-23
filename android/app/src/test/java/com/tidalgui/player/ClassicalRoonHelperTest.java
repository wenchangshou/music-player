package com.tidalgui.player;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ClassicalRoonHelperTest {

    private static TidalClient.Track track(long id, String title, String part, int disc, int bitDepth, int sampleRate, String codec) throws Exception {
        JSONObject p = new JSONObject()
                .put("id", id)
                .put("title", title)
                .put("part", part)
                .put("discNumber", disc)
                .put("bitDepth", bitDepth)
                .put("sampleRate", sampleRate)
                .put("codec", codec)
                .put("lossless", true)
                .put("artist", new JSONObject().put("name", "Karajan"))
                .put("album", new JSONObject().put("title", "Album"));
        return new TidalClient.Track(p);
    }

    @Test
    public void sortEditionsCoversAllModesNonDestructively() throws Exception {
        ClassicalMeta.PerformanceEntry p1 = new ClassicalMeta.PerformanceEntry("a", "Alb A", "Perf A", "1998", "DG", 1, 2400);
        p1.tracks.add(track(1, "I. Allegro", "", 1, 16, 44100, "FLAC"));

        ClassicalMeta.PerformanceEntry p2 = new ClassicalMeta.PerformanceEntry("b", "Alb B", "Perf B", "1963", "DG", 1, 1800);
        p2.tracks.add(track(2, "I. Allegro", "", 1, 24, 96000, "FLAC"));

        ClassicalMeta.PerformanceEntry p3 = new ClassicalMeta.PerformanceEntry("c", "Alb C", "Perf C", "", "Decca", 1, 0);
        p3.tracks.add(track(3, "I. Allegro", "", 1, 1, 2822400, "DSD64"));

        List<ClassicalMeta.PerformanceEntry> orig = Arrays.asList(p1, p2, p3);
        assertEquals(Arrays.asList(p2, p1, p3), ClassicalRoonHelper.sortEditions(orig, ClassicalRoonHelper.EditionSort.DURATION_ASC));
        assertEquals(Arrays.asList(p1, p2, p3), ClassicalRoonHelper.sortEditions(orig, ClassicalRoonHelper.EditionSort.DURATION_DESC));
        assertEquals(Arrays.asList(p2, p1, p3), ClassicalRoonHelper.sortEditions(orig, ClassicalRoonHelper.EditionSort.YEAR_ASC));
        assertEquals(Arrays.asList(p1, p2, p3), ClassicalRoonHelper.sortEditions(orig, ClassicalRoonHelper.EditionSort.YEAR_DESC));
        assertEquals(Arrays.asList(p3, p2, p1), ClassicalRoonHelper.sortEditions(orig, ClassicalRoonHelper.EditionSort.HIRES));
        assertEquals(Arrays.asList(p1, p2, p3), orig);
    }

    @Test
    public void extractSectionGroupDetectsActsBooksAndDiscs() throws Exception {
        TidalClient.Track act1 = track(10, "Act I, Scene 1: Ouverture", "", 1, 16, 44100, "FLAC");
        TidalClient.Track act2 = track(11, "Act 2: Aria", "", 1, 16, 44100, "FLAC");
        TidalClient.Track cnAct = track(12, "第二幕：终曲", "", 1, 16, 44100, "FLAC");
        TidalClient.Track book2 = track(13, "Well-Tempered Clavier, Book II: Prelude", "", 1, 16, 44100, "FLAC");
        TidalClient.Track disc2 = track(14, "I. Allegro", "", 2, 16, 44100, "FLAC");

        assertEquals("Act I", ClassicalRoonHelper.extractSectionGroup(act1, ""));
        assertEquals("Act 2", ClassicalRoonHelper.extractSectionGroup(act2, ""));
        assertEquals("第二幕", ClassicalRoonHelper.extractSectionGroup(cnAct, ""));
        assertEquals("Book II", ClassicalRoonHelper.extractSectionGroup(book2, ""));
        assertEquals("Disc 2", ClassicalRoonHelper.extractSectionGroup(disc2, ""));
        assertTrue(ClassicalRoonHelper.hasDistinctSections(Arrays.asList(act1, act2), Arrays.asList("", "")));
        assertFalse(ClassicalRoonHelper.hasDistinctSections(Arrays.asList(act1, act1), Arrays.asList("", "")));
    }

    @Test
    public void buildRelatedFindsSameComposerPerformerAndPeerWorks() {
        ClassicalMeta.Catalogue cat = new ClassicalMeta.Catalogue();
        ClassicalMeta.PerformerEntry karajan = new ClassicalMeta.PerformerEntry("karajan", "Herbert von Karajan", "指挥");

        ClassicalMeta.WorkEntry sym5 = new ClassicalMeta.WorkEntry("beethoven::cat:op67", "Symphony No. 5", "beethoven", "贝多芬");
        ClassicalMeta.PerformanceEntry p5 = new ClassicalMeta.PerformanceEntry("p5", "Beethoven 5", "Karajan", "1963", "DG", 1, 1900);
        p5.contributors.add(karajan);
        sym5.performances.add(p5);

        ClassicalMeta.WorkEntry sym7 = new ClassicalMeta.WorkEntry("beethoven::cat:op92", "Symphony No. 7", "beethoven", "贝多芬");
        ClassicalMeta.PerformanceEntry p7 = new ClassicalMeta.PerformanceEntry("p7", "Beethoven 7", "Karajan", "1963", "DG", 1, 2100);
        p7.contributors.add(karajan);
        sym7.performances.add(p7);

        ClassicalMeta.WorkEntry moz41 = new ClassicalMeta.WorkEntry("mozart::cat:k551", "Symphony No. 41", "mozart", "莫扎特");
        ClassicalMeta.PerformanceEntry pm = new ClassicalMeta.PerformanceEntry("pm", "Mozart 41", "Karajan", "1970", "DG", 1, 1800);
        pm.contributors.add(karajan);
        moz41.performances.add(pm);

        karajan.works.addAll(Arrays.asList(sym5, sym7, moz41));
        cat.performers.add(karajan);
        cat.performerByKey.put(karajan.key, karajan);
        cat.works.addAll(Arrays.asList(sym5, sym7, moz41));

        ClassicalRoonHelper.RelatedWorks rel = ClassicalRoonHelper.buildRelated(cat, sym5);
        assertFalse(rel.isEmpty());
        assertEquals(1, rel.sameComposer.size());
        assertEquals("beethoven::cat:op92", rel.sameComposer.get(0).key);
        assertEquals("karajan", rel.performerKey);
        assertEquals(2, rel.samePerformer.size());
        assertEquals(1, rel.samePeer.size());
        assertEquals("mozart::cat:k551", rel.samePeer.get(0).key);
    }
}
