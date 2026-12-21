package com.tidalgui.player;

import java.io.FileInputStream;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class ClassicalCoverageTest {
    private ClassicalMeta.PerformanceEntry version(String... titles) throws Exception {
        ClassicalMeta.PerformanceEntry v = new ClassicalMeta.PerformanceEntry("take", "", "", "", "", 1, 400);
        for (int i = 0; i < titles.length; i++) {
            v.tracks.add(new TidalClient.Track(new JSONObject().put("id", -1 - i)
                    .put("title", titles[i]).put("trackNumber", 14 + i)));
            v.movementLabels.add("");
        }
        return v;
    }

    @Test public void excerptRetainsTheRealScoreNumbers() throws Exception {
        ClassicalCoverage partial = ClassicalCoverage.inspect(version(
                "2. Andante con moto", "3. Allegro", "4. Allegro"), 4);
        assertEquals(ClassicalCoverage.Status.PARTIAL, partial.status);
        assertEquals("未见第 1 乐章", partial.label);
        assertEquals(2, partial.numberAt(0));
        assertEquals(4, partial.numberAt(2));
        assertEquals("播放选段", ClassicalCoverage.action(partial));
        assertEquals("收录第 2 乐章", ClassicalCoverage.inspect(version("RV 297: II. Largo"), 3).label);
    }

    @Test public void neverInfersFromCountOrReleaseOrder() throws Exception {
        for (ClassicalMeta.PerformanceEntry v : java.util.Arrays.asList(
                version("I. Allegro", "II. Andante", "III. Presto", "IVa-b. Finale"),
                version("I. Allegro", "II. Andante", "IV. Presto", "IV. Finale"),
                version("I. Allegro", "II. Adagio", "Andante", "IV. Finale"),
                version("II. Lento", "I. Allegro", "III. Presto", "IV. Finale"),
                version("I. Allegro", "V. Finale"), version())) {
            assertEquals(ClassicalCoverage.Status.UNKNOWN, ClassicalCoverage.inspect(v, 4).status);
        }
        ClassicalMeta.PerformanceEntry v = version("I. Andante", "II. Adagio", "III. Finale");
        assertEquals(ClassicalCoverage.Status.COMPLETE, ClassicalCoverage.inspect(v, 3).status);
        v.movementLabels.set(1, "I. Andante");
        assertEquals(ClassicalCoverage.Status.UNKNOWN, ClassicalCoverage.inspect(v, 3).status);
        v.movementLabels.set(1, "");
        v.tracks.set(2, v.tracks.get(0));
        assertEquals(ClassicalCoverage.Status.UNKNOWN, ClassicalCoverage.inspect(v, 3).status);
        assertEquals("播放录音", ClassicalCoverage.action(null));
    }

    @Test public void filteredRecordingsPreserveOriginalCatalogueAndExcludeRehearsals() throws Exception {
        ClassicalGuide guide;
        try (FileInputStream input = new FileInputStream("src/main/assets/classical/guide.json")) {
            guide = ClassicalGuide.parse(TidalClient.readText(input, 2 * 1024 * 1024));
        }
        ClassicalMeta.Catalogue library = new ClassicalMeta.Catalogue();
        ClassicalMeta.WorkEntry work = new ClassicalMeta.WorkEntry("beethoven::cat:op67", "Symphony No. 5, Op. 67", "beethoven", "Beethoven");
        ClassicalMeta.PerformanceEntry full = version("I. Allegro", "II. Adagio", "III. Scherzo", "IV. Finale");
        ClassicalMeta.PerformanceEntry rehearsal = new ClassicalMeta.PerformanceEntry("take\0rehearsal", "", "", "", "", 0, 0);
        rehearsal.tracks.addAll(full.tracks);
        rehearsal.movementLabels.addAll(full.movementLabels);
        work.performances.add(version("II. Adagio"));
        work.performances.add(full);
        work.performances.add(rehearsal);
        library.works.add(work);
        ClassicalGuide.Index index = new ClassicalGuide.Index(guide, library);
        assertEquals(4, index.descriptions.get(work.key).movements);
        assertEquals(1, index.complete(work).size());
        assertSame(full, index.complete(work).get(0));
        assertEquals(3, work.performances.size());
        assertEquals(ClassicalCoverage.Status.REHEARSAL, index.coverage.get(rehearsal).status);
    }
}
