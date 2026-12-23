package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ClassicalGuideTest {
    private static ClassicalGuide guide(String key, String code, String title, String... aliases) throws Exception {
        JSONObject work = new JSONObject().put("title", title).put("code", code)
                .put("aliases", new JSONArray(aliases));
        JSONObject composer = new JSONObject().put("key", key).put("name", key)
                .put("works", new JSONArray().put(work))
                .put("timeline", new JSONArray().put(new JSONArray().put("1700").put("test")));
        return ClassicalGuide.parse(new JSONObject().put("composers", new JSONArray().put(composer)).toString());
    }

    private static ClassicalMeta.WorkEntry piece(String composer, String title, int versions) {
        ClassicalMeta.WorkEntry piece = new ClassicalMeta.WorkEntry(composer + title, title, composer, composer);
        for (int i = 0; i < versions; i++) {
            piece.performances.add(new ClassicalMeta.PerformanceEntry("edition" + i, "", "", "", "", 1, 60));
        }
        return piece;
    }

    @Test public void guideAvailableWithoutRecordingsAndSearchableAcrossLanguages() throws Exception {
        ClassicalGuide guide = guide("bach", "BWV 988", "哥德堡变奏曲", "Goldberg Variations");
        ClassicalGuide.Work work = guide.works.get(0);
        assertEquals("1700", work.composer.timeline.get(0)[0]);
        assertEquals("bach BWV 988", work.query());
        assertTrue(ClassicalGuide.matches(work.searchText, new String[]{"Bach", "bwv988"}));
        assertTrue(ClassicalGuide.matches(work.searchText, new String[]{"哥德堡", "Goldberg"}));
        assertFalse(ClassicalGuide.matches(work.searchText, new String[]{"Bach", "BWV 1043"}));
        ClassicalGuide.Index index = new ClassicalGuide.Index(guide, new ClassicalMeta.Catalogue());
        assertEquals(0, index.count(work));
        assertTrue(index.recordings(work).isEmpty());
    }

    @Test public void composerAndCatalogueNumberMustAgreeAndPreserveIndividualVersions() throws Exception {
        ClassicalGuide guide = guide("mozart", "K. 466", "第二十钢琴协奏曲");
        ClassicalGuide.Work work = guide.works.get(0);
        ClassicalMeta.Catalogue library = new ClassicalMeta.Catalogue();
        ClassicalMeta.WorkEntry match = piece("mozart", "Piano Concerto no. 20, KV466", 2);
        library.works.add(match);
        library.works.add(piece("mozart", "Piano Concerto K 466a", 4));
        library.works.add(piece("mozart", "Piano Concerto K. 4660", 4));
        library.works.add(piece("bach", "Piano Concerto no. 20, KV 466", 4));
        ClassicalGuide.Index index = new ClassicalGuide.Index(guide, library);
        assertEquals(2, index.count(work));
        assertEquals(1, index.recordings(work).size());
        assertEquals(match, index.recordings(work).get(0));
        assertEquals(work, index.descriptions.get(match.key));
    }

    @Test public void acceptsAlternateCatalogueNumbersButReservesNicknamesForSearch() throws Exception {
        ClassicalGuide guide = guide("haydn", "Hob. I:104", "伦敦", "London Symphony", "Op. 98");
        ClassicalMeta.Catalogue library = new ClassicalMeta.Catalogue();
        library.works.add(piece("haydn", "Symphony No. 104, Hob I.104", 1));
        library.works.add(piece("haydn", "Ｌｏｎｄｏｎ Symphony", 1));
        library.works.add(piece("haydn", "Symphony Op. 98", 1));
        library.works.add(piece("haydn", "Symphony No. 103, Hob. I:103", 1));
        ClassicalGuide.Index index = new ClassicalGuide.Index(guide, library);
        assertEquals(2, index.count(guide.works.get(0)));
        assertTrue(ClassicalGuide.matches(guide.works.get(0).searchText, new String[]{"London Symphony"}));
    }

    @Test public void guideSearchAcceptsKVAndKeepsSetNumbersExact() throws Exception {
        ClassicalGuide.Work mozart = guide("mozart", "K. 525", "弦乐小夜曲").works.get(0);
        assertTrue(mozart.matchesQuery("Mozart KV 525"));
        assertTrue(mozart.matchesQuery("ＫＶ５２５"));
        assertFalse(mozart.matchesQuery("KV 525a"));
        ClassicalGuide.Work chopin = guide("chopin", "Op. 28 No. 15", "雨滴").works.get(0);
        assertTrue(chopin.matchesQuery("雨滴 Op. 28"));
        assertTrue(chopin.matchesQuery("Op.28/15"));
        assertFalse(chopin.matchesQuery("Op. 28 No. 1"));
    }

    @Test public void rejectsNeighbouringOpusSubnumbers() throws Exception {
        ClassicalGuide guide = guide("chopin", "Op. 9 No. 2", "夜曲");
        ClassicalMeta.Catalogue library = new ClassicalMeta.Catalogue();
        library.works.add(piece("chopin", "Nocturne Op 9, No. 2", 1));
        library.works.add(piece("chopin", "Nocturne Op. 9 No. 1", 1));
        library.works.add(piece("chopin", "Nocturne Op. 9", 1));
        ClassicalGuide.Index index = new ClassicalGuide.Index(guide, library);
        assertEquals(1, index.count(guide.works.get(0)));
    }

    @Test public void bundledGuideDistinguishesDebussyAliasesAndUnnumberedMahlerSymphonies() throws Exception {
        File folder = new File("src/main/assets/classical");
        ClassicalGuide guide;
        try (FileInputStream input = new FileInputStream(new File(folder, "guide.json"))) {
            guide = ClassicalGuide.parse(TidalClient.readText(input, 2 * 1024 * 1024));
        }
        ClassicalMeta.Catalogue library = new ClassicalMeta.Catalogue();
        for (ClassicalGuide.Composer person : guide.composers.values()) {
            assertFalse(person.bio.isEmpty());
            assertFalse(person.works.isEmpty());
            assertFalse(person.timeline.isEmpty());
        }
        for (ClassicalGuide.Work work : guide.works) {
            library.works.add(piece(work.composer.key, work.code, 1));
        }
        ClassicalGuide.Index index = new ClassicalGuide.Index(guide, library);
        for (ClassicalGuide.Work work : guide.works) {
            assertEquals(work.composer.key + " " + work.code, 1, index.count(work));
        }
        library.works.clear();
        library.works.add(piece("debussy", "Suite bergamasque, CD 82", 1));
        library.works.add(piece("debussy", "Clair de lune", 2));
        library.works.add(piece("mahler", "Symphonie Nr. 5 in cis-Moll", 1));
        library.works.add(piece("mahler", "第五交响曲", 1));
        library.works.add(piece("mahler", "Adagietto", 2));
        index = new ClassicalGuide.Index(guide, library);
        assertEquals(3, index.descriptions.size());
        assertEquals("L. 75", index.descriptions.get("debussySuite bergamasque, CD 82").code);
        assertEquals("Symphony No. 5", index.descriptions.get("mahler第五交响曲").code);
    }

    @Test public void applyIntroductionsUpdatesMatchingWorkWithoutOverwritingNote() throws Exception {
        File folder = new File("src/main/assets/classical");
        ClassicalGuide guide;
        try (FileInputStream input = new FileInputStream(new File(folder, "guide.json"))) {
            guide = ClassicalGuide.parse(TidalClient.readText(input, 2 * 1024 * 1024));
        }
        ClassicalGuide.Work spring = guide.composers.get("vivaldi").works.get(0);
        assertEquals("RV 269", spring.code);
        String originalNote = spring.note;
        assertFalse(originalNote.isEmpty());
        java.util.Map<String, String> overrides = new java.util.HashMap<>();
        overrides.put("vivaldi::RV 269", "服务端最新在线维护的作品介绍测试文本");
        overrides.put("unknown::XX 999", "不应影响任何作品");
        assertTrue(guide.applyIntroductions(overrides));
        assertEquals("服务端最新在线维护的作品介绍测试文本", spring.introduction);
        assertEquals(originalNote, spring.note);
        assertTrue(spring.matchesQuery("在线维护"));
    }
}
