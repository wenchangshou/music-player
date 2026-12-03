package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Random;

public class ClassicalMetaTest {

    private static TidalClient.Track track(long id, String title, String artist, String album, int disc, int trackNum)
            throws Exception {
        JSONObject data = new JSONObject()
                .put("id", id)
                .put("title", title)
                .put("trackNumber", trackNum)
                .put("disc_number", disc)
                .put("duration", 420)
                .put("artist", new JSONObject().put("name", artist))
                .put("album", new JSONObject().put("title", album));
        return new TidalClient.Track(data);
    }

    @Test
    public void splitsUntaggedClassicalTitleAndNormalizesComposer() throws Exception {
        TidalClient.Track t = track(-1, "Beethoven: Symphony No. 5 in C minor, Op. 67: I. Allegro con brio",
                "Herbert von Karajan; Berliner Philharmoniker", "Beethoven: 9 Symphonies", 1, 1);
        assertTrue(ClassicalMeta.isClassical(t));
        ClassicalMeta.ParsedWork pw = ClassicalMeta.parse(t);
        assertEquals("beethoven", pw.composerKey);
        assertTrue(pw.composer.contains("贝多芬"));
        assertEquals("Symphony No. 5 in C minor, Op. 67", pw.work);
        assertEquals("I. Allegro con brio", pw.movement);
        assertEquals("Herbert von Karajan", pw.conductor);
        assertEquals("Berliner Philharmoniker", pw.ensemble);
        assertTrue(pw.multiMovementCandidate);
    }

    @Test
    public void mergesMultipleRecordingsOfSameWorkAcrossDifferentWording() throws Exception {
        // Recording 1: Karajan 1963 (English title with key signature)
        TidalClient.Track k1 = track(-10, "Symphony No. 5 in C minor, Op. 67: I. Allegro con brio",
                "Herbert von Karajan, Berliner Philharmoniker", "Beethoven: Symphonies (1963)", 1, 1);
        k1.payload.put("composer", "Ludwig van Beethoven").put("year", "1963").put("label", "Deutsche Grammophon");
        TidalClient.Track k2 = track(-11, "Symphony No. 5 in C minor, Op. 67: II. Andante con moto",
                "Herbert von Karajan, Berliner Philharmoniker", "Beethoven: Symphonies (1963)", 1, 2);
        k2.payload.put("composer", "Ludwig van Beethoven").put("year", "1963").put("label", "Deutsche Grammophon");

        // Recording 2: Kleiber 1975 (Slightly shorter work title + Chinese composer tag)
        TidalClient.Track c1 = track(-20, "Symphony No. 5, Op. 67 - 1. Allegro con brio",
                "Carlos Kleiber; Wiener Philharmoniker", "Beethoven: Symphonies Nos. 5 & 7", 1, 1);
        c1.payload.put("composer", "贝多芬").put("year", "1975").put("label", "DG");
        TidalClient.Track c2 = track(-21, "Symphony No. 5, Op. 67 - 2. Andante con moto",
                "Carlos Kleiber; Wiener Philharmoniker", "Beethoven: Symphonies Nos. 5 & 7", 1, 2);
        c2.payload.put("composer", "贝多芬").put("year", "1975").put("label", "DG");

        // Non-classical pop song should be excluded from the Classical catalogue
        TidalClient.Track pop = track(-99, "七里香", "周杰伦", "七里香", 1, 1);
        pop.payload.put("genre", "Pop");
        assertFalse(ClassicalMeta.isClassical(pop));

        ClassicalMeta.Catalogue cat = ClassicalMeta.buildCatalogue(Arrays.asList(k1, k2, c1, c2, pop));
        assertEquals(4, cat.classicalTracks.size());
        assertEquals(1, cat.composers.size());
        assertEquals("beethoven", cat.composers.get(0).key);
        assertEquals(1, cat.works.size());

        ClassicalMeta.WorkEntry symphony5 = cat.works.get(0);
        assertEquals(2, symphony5.performances.size());
        assertEquals(2, symphony5.performances.get(0).tracks.size());
        assertEquals("I. Allegro con brio", symphony5.performances.get(0).movementLabels.get(0));
        assertEquals("1. Allegro con brio", symphony5.performances.get(1).movementLabels.get(0));
    }

    @Test
    public void distinguishesSubNumbersWithinSameOpusSet() {
        String q1 = ClassicalMeta.buildWorkKey("beethoven", "String Quartet No. 1 in F major, Op. 18, No. 1");
        String q2 = ClassicalMeta.buildWorkKey("beethoven", "String Quartet No. 2 in G major, Op. 18, No. 2");
        assertFalse("Op. 18 No. 1 and Op. 18 No. 2 must not collide", q1.equals(q2));
    }

    @Test
    public void shuffleByWorkPreservesMovementOrderInsideEverySymphony() throws Exception {
        TidalClient.Track b1 = track(-1, "Symphony No. 5, Op. 67: I. Allegro", "Karajan", "Album A", 1, 1);
        TidalClient.Track b2 = track(-2, "Symphony No. 5, Op. 67: II. Andante", "Karajan", "Album A", 1, 2);
        TidalClient.Track b3 = track(-3, "Symphony No. 5, Op. 67: III. Scherzo", "Karajan", "Album A", 1, 3);
        TidalClient.Track m1 = track(-4, "Piano Concerto No. 20, K. 466: I. Allegro", "Mozart / Uchida", "Album B", 1, 1);
        TidalClient.Track m2 = track(-5, "Piano Concerto No. 20, K. 466: II. Romance", "Mozart / Uchida", "Album B", 1, 2);

        for (int seed = 0; seed < 10; seed++) {
            List<TidalClient.Track> shuffled = ClassicalMeta.shuffleByWork(
                    Arrays.asList(b1, b2, b3, m1, m2), new Random(seed));
            assertEquals(5, shuffled.size());
            int idxB1 = shuffled.indexOf(b1);
            assertEquals(idxB1 + 1, shuffled.indexOf(b2));
            assertEquals(idxB1 + 2, shuffled.indexOf(b3));
            int idxM1 = shuffled.indexOf(m1);
            assertEquals(idxM1 + 1, shuffled.indexOf(m2));
        }
    }

    @Test
    public void groupsAlbumTracksIntoWorkBlocksAndNowPlayingTiers() throws Exception {
        TidalClient.Track t1 = track(-1, "Cello Suite No. 1 in G Major, BWV 1007: I. Prélude",
                "Yo-Yo Ma", "Bach: Six Unaccompanied Cello Suites", 1, 1);
        t1.payload.put("composer", "Johann Sebastian Bach").put("disc_subtitle", "Suites Nos. 1-3");
        TidalClient.Track t2 = track(-2, "Cello Suite No. 1 in G Major, BWV 1007: II. Allemande",
                "Yo-Yo Ma", "Bach: Six Unaccompanied Cello Suites", 1, 2);
        t2.payload.put("composer", "Johann Sebastian Bach").put("disc_subtitle", "Suites Nos. 1-3");

        List<ClassicalMeta.WorkBlock> blocks = ClassicalMeta.groupAlbumByWork(Arrays.asList(t1, t2));
        assertEquals(1, blocks.size());
        assertEquals("Cello Suite No. 1 in G Major, BWV 1007", blocks.get(0).workTitle);
        assertEquals("Suites Nos. 1-3", blocks.get(0).discSubtitle);
        assertEquals(Arrays.asList("I. Prélude", "II. Allemande"), blocks.get(0).displayTitles);

        ClassicalMeta.NowPlayingInfo np = ClassicalMeta.nowPlayingInfo(t1);
        assertTrue(np.classical);
        assertTrue(np.composer.contains("巴赫"));
        assertEquals("Cello Suite No. 1 in G Major, BWV 1007", np.primaryTitle);
        assertEquals("I. Prélude", np.movement);
        assertEquals("Yo-Yo Ma", np.performerLine);
    }

    @Test
    public void separatesClassicalFolderAndPopularFolderExplicitly() throws Exception {
        TidalClient.Track inClassicalDir = track(-1, "Unknown Piece", "Unknown Performer", "My Rip", 1, 1);
        inClassicalDir.payload.put("file_name", "/sdcard/Classical/Bach/01.flac");
        assertTrue(ClassicalMeta.isClassical(inClassicalDir));

        TidalClient.Track inPopularDir = track(-2, "Prelude", "Indie Band", "Debut", 1, 1);
        inPopularDir.payload.put("file_name", "/sdcard/Popular/Indie Band/01.flac");
        assertFalse(ClassicalMeta.isClassical(inPopularDir));
    }

    @Test
    public void regroupsMovementOnlyTitlesIntoConcertos() throws Exception {
        String[] titles = {
                "I. Allegro", "II. Largo", "III. Allegro pastorale",
                "I. Allegro non molto", "II. Adagio - Presto", "III. Presto",
                "I. Allegro", "II. Adagio molto", "III. Allegro",
                "I. Allegro non molto", "II. Largo", "III. Allegro",
                "I. Allegro - Capriccio", "II. Largo - Presto - Adagio", "III. Allegro - Capriccio"
        };
        List<TidalClient.Track> tracks = new java.util.ArrayList<>();
        for (int i = 0; i < titles.length; i++) {
            TidalClient.Track t = track(-100 - i, titles[i], "Chloe Chua", "Vivaldi: The Four Seasons", 1, i + 1);
            t.payload.put("composer", "Antonio Vivaldi");
            tracks.add(t);
        }
        ClassicalMeta.Catalogue cat = ClassicalMeta.buildCatalogue(tracks);
        assertEquals(5, cat.works.size());
        ClassicalMeta.WorkEntry spring = workNamed(cat, "Primavera");
        assertEquals(3, spring.primaryTracks().size());
        assertEquals("I. Allegro", spring.performances.get(0).movementLabels.get(0));
        assertEquals("II. Largo", spring.performances.get(0).movementLabels.get(1));
        assertEquals("III. Allegro pastorale", spring.performances.get(0).movementLabels.get(2));
        assertEquals(3, workNamed(cat, "L'estate").primaryTracks().size());
        assertEquals(3, workNamed(cat, "L'autunno").primaryTracks().size());
        assertEquals(3, workNamed(cat, "L'inverno").primaryTracks().size());
        ClassicalMeta.WorkEntry capriccio = workNamed(cat, "随想");
        assertEquals(3, capriccio.primaryTracks().size());
        assertEquals("I. Allegro - Capriccio", capriccio.performances.get(0).movementLabels.get(0));
        assertEquals("II. Largo - Presto - Adagio", capriccio.performances.get(0).movementLabels.get(1));
        ClassicalMeta.WorkEntry summer = workNamed(cat, "L'estate");
        assertEquals("II. Adagio - Presto", summer.performances.get(0).movementLabels.get(1));
        for (ClassicalMeta.WorkEntry work : cat.works) {
            assertFalse(work.title.startsWith("I."));
            assertFalse(work.title.startsWith("II."));
            assertFalse(work.title.startsWith("III."));
        }

        TidalClient.Track s1 = track(-1, "I. Allegro con brio", "Karajan", "Symphony No. 5 in C minor, Op. 67", 1, 1);
        TidalClient.Track s2 = track(-2, "II. Andante con moto", "Karajan", "Symphony No. 5 in C minor, Op. 67", 1, 2);
        TidalClient.Track s3 = track(-3, "III. Scherzo. Allegro", "Karajan", "Symphony No. 5 in C minor, Op. 67", 1, 3);
        TidalClient.Track s4 = track(-4, "IV. Allegro", "Karajan", "Symphony No. 5 in C minor, Op. 67", 1, 4);
        for (TidalClient.Track t : new TidalClient.Track[]{s1, s2, s3, s4}) {
            t.payload.put("composer", "Ludwig van Beethoven");
        }
        ClassicalMeta.Catalogue symphony = ClassicalMeta.buildCatalogue(java.util.Arrays.asList(s1, s2, s3, s4));
        assertEquals(1, symphony.works.size());
        assertEquals("Symphony No. 5 in C minor, Op. 67", symphony.works.get(0).title);
        assertEquals(4, symphony.works.get(0).primaryTracks().size());
        assertFalse(ClassicalMeta.buildWorkKey("mozart", "Violin Concerto No. 1, K. 207")
                .equals(ClassicalMeta.buildWorkKey("mozart", "Violin Concerto No. 2, K. 211")));
    }

    @Test
    public void keepsStandaloneRondosApartAndJoinsRequiemSections() throws Exception {
        TidalClient.Track r269 = track(-1, "Rondo in B-Flat Major, K. 269", "Chloe Chua", "Mozart: Violin Concertos", 3, 4);
        TidalClient.Track r373 = track(-2, "Rondo in C Major, K. 373", "Chloe Chua", "Mozart: Violin Concertos", 3, 5);
        TidalClient.Track introitus = track(-3, "Requiem (Introitus)", "Academy of St Martin in the Fields Chorus",
                "Mozart : Requiem KV 626", 1, 1);
        TidalClient.Track kyrie = track(-4, "Mozart: Requiem, K. 626 (Ed. Beyer): II. Kyrie",
                "Academy of St Martin in the Fields Chorus", "Mozart : Requiem KV 626", 1, 2);
        for (TidalClient.Track t : new TidalClient.Track[]{r269, r373, introitus, kyrie}) {
            t.payload.put("composer", "Wolfgang Amadeus Mozart");
        }
        introitus.payload.put("album_artist", "Academy of St Martin in the Fields Chorus");
        kyrie.payload.put("album_artist", "Ileana Cotrubas");
        ClassicalMeta.Catalogue cat = ClassicalMeta.buildCatalogue(java.util.Arrays.asList(r269, r373, introitus, kyrie));
        assertEquals(3, cat.works.size());
        ClassicalMeta.WorkEntry requiem = workNamed(cat, "626");
        assertEquals(2, requiem.primaryTracks().size());
        assertEquals(1, requiem.performances.size());
        for (ClassicalMeta.WorkEntry work : cat.works) {
            assertFalse(work.title.equals("Violin Concertos"));
            assertFalse(work.title.equals("Mozart"));
        }
    }

    @Test
    public void splitsUnnumberedDanceCyclesWhenTheOpeningReturns() throws Exception {
        String[] cycle = {
                "I. Prélude", "Allemande", "Courante", "Sarabande", "Menuet 1 and 2", "Gigue",
                "Prelude", "Allemande", "Courante", "Sarabande", "Bourée 1 and 2", "Gigue"
        };
        List<TidalClient.Track> tracks = new java.util.ArrayList<>();
        for (int i = 0; i < cycle.length; i++) {
            TidalClient.Track t = track(-100 - i, cycle[i], "Janos Starker",
                    "Johann Sebastian Bach : Suites for Solo Cello", 1, i + 1);
            t.payload.put("composer", "Johann Sebastian Bach");
            tracks.add(t);
        }
        ClassicalMeta.Catalogue cat = ClassicalMeta.buildCatalogue(tracks);
        assertEquals(2, cat.works.size());
        for (ClassicalMeta.WorkEntry work : cat.works) {
            assertEquals(6, work.primaryTracks().size());
            assertFalse(work.title.equals("Bourée 1 and 2"));
            assertFalse(work.title.equals("Menuet 1 and 2"));
        }
    }

    @Test
    public void editorialComposerProfileAndCatalogueHelpers() {
        ClassicalMeta.ComposerProfile bach = ClassicalMeta.composerProfile("bach", "巴赫 · J.S. Bach");
        assertEquals("巴赫", bach.primaryName);
        assertEquals("J.S. Bach", bach.secondaryName);
        assertEquals(ClassicalMeta.ERA_BAROQUE, bach.era);
        assertEquals("1685–1750", bach.years);
        assertEquals("巴洛克 · 1685–1750", bach.eraAndYears());

        ClassicalMeta.ComposerProfile gorecki = ClassicalMeta.composerProfile("gorecki", "Henryk Górecki");
        assertEquals("Henryk Górecki", gorecki.primaryName);
        assertEquals("", gorecki.secondaryName);
        assertEquals(ClassicalMeta.ERA_MODERN, gorecki.era);

        ClassicalMeta.ComposerProfile unknown = ClassicalMeta.composerProfile("unknown_composer_xyz", "Unknown Master");
        assertEquals("Unknown Master", unknown.primaryName);
        assertEquals("", unknown.era);

        assertEquals("交响曲", ClassicalMeta.classifyWorkForm("降E大调第3号交响曲“英雄”，Op. 55"));
        assertEquals("协奏曲", ClassicalMeta.classifyWorkForm("Piano Concerto No. 5 in E-Flat Major, Op. 73"));
        assertEquals("宗教与合唱", ClassicalMeta.classifyWorkForm("b小调弥撒，BWV 232"));
        assertEquals("独奏与组曲", ClassicalMeta.classifyWorkForm("哥德堡变奏曲，BWV 988"));

        assertEquals("BWV 988", ClassicalMeta.extractCatalogueCode("Goldberg Variations, bwv988"));
        assertEquals("Op. 67", ClassicalMeta.extractCatalogueCode("Symphony No. 5 in C Minor, op.67"));
        assertEquals("K. 626", ClassicalMeta.extractCatalogueCode("Requiem KV 626"));
        assertEquals("", ClassicalMeta.extractCatalogueCode("Lerchenmusik: Recitatives and Ariosos"));

        assertEquals("I", ClassicalMeta.romanMovement(1));
        assertEquals("IV", ClassicalMeta.romanMovement(4));
        assertEquals("XIV", ClassicalMeta.romanMovement(14));
        assertEquals("32", ClassicalMeta.romanMovement(32));

        ClassicalMeta.PerformanceEntry p1 = new ClassicalMeta.PerformanceEntry("a", "Alb1", "Glenn Gould / Sony", "1955", "Sony", 1, 2340);
        ClassicalMeta.PerformanceEntry p2 = new ClassicalMeta.PerformanceEntry("b", "Alb2", "Glenn Gould", "1981", "Sony", 1, 3060);
        assertEquals("39–51 分钟", ClassicalMeta.durationRangeLabel(java.util.Arrays.asList(p1, p2)));
        assertEquals("39 分钟", ClassicalMeta.durationRangeLabel(java.util.Collections.singletonList(p1)));
        assertEquals("1955 · Glenn Gould", ClassicalMeta.shortPerformerLabel(p1, 1));
    }

    private static ClassicalMeta.WorkEntry workNamed(ClassicalMeta.Catalogue cat, String needle) {
        for (ClassicalMeta.WorkEntry work : cat.works) {
            if (work.title.contains(needle)) return work;
        }
        throw new AssertionError("missing work " + needle);
    }
}
