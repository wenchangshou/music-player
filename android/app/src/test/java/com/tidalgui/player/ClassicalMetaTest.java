package com.tidalgui.player;

import static org.junit.Assert.assertArrayEquals;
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
    public void composerAliasesNeedFullNamesAndPreserveEstablishedKeys() throws Exception {
        for (String[] row : new String[][]{
                {"field", "1782–1837", "John Field", "约翰·菲尔德", "Field, John"},
                {"bruch", "1838–1920", "Max Bruch", "马克斯·布鲁赫", "Bruch, Max"},
                {"shostakovich", "1906–1975", "Dimitri Shostakovitch", "肖斯塔科维奇"},
                {"tormis", "1930–2017", "Veljo Tormis", "Tormis", "托尔米斯", "托爾米斯", "托米斯"},
                {"dvorak", "1841–1904", "Antonín Dvorák", "Dvořák", "Dvorak"},
                {"tchaikovsky", "1840–1893", "Pyotr Illitch Tchaïkovski", "Tchaikovski", "Tchaikovsky"},
                {"saint_saens", "1835–1921", "Saint-Saëns", "Saint-Saens"}
        }) {
            for (int i = 2; i < row.length; i++) {
                TidalClient.Track t = track(-2, "Prelude", "Pianist", "Recital", 1, 1);
                t.payload.put("composer", row[i]);
                ClassicalMeta.ParsedWork pw = ClassicalMeta.parse(t);
                assertEquals(row[i], row[0], pw.composerKey);
                assertEquals(row[1], ClassicalMeta.composerProfile(pw.composerKey, pw.composer).years);
            }
        }
        for (String raw : new String[]{"Field Recordings", "John Fielding", "Max Bruchner",
                "Ian Bousfield", "Academy of St Martin in the Fields"}) {
            assertEquals("", ClassicalMeta.parse(track(-3, "Prelude", raw, "Recital", 1, 1)).composerKey);
        }
    }

    @Test
    public void verifiedAlbumCreditsNeverReplaceAnotherComposer() throws Exception {
        for (String[] row : new String[][]{
                {"Grace: The Music of Michael Tilson Thomas", "Bay Brass", "tilson_thomas"},
                {"Rubinstein Collection, Vol. 49: Chopin: Nocturnes", "Arthur Rubinstein", "chopin"},
                {"Dvorák in Prague: A Celebration", "Seiji Ozawa", "dvorak"},
                {"Dvořák in Prague: A Celebration (Remastered)", "Rudolf Firkusny", "dvorak"},
                {"Dvorák: Piano Trios", "Emanuel Ax", "dvorak"}
        }) {
            TidalClient.Track t = track(-4, "Prelude", row[1], row[0], 1, 1);
            assertEquals(row[2], ClassicalMeta.parse(t).composerKey);
            t.payload.put("composer", "Mozart");
            assertEquals("mozart", ClassicalMeta.parse(t).composerKey);
            t.payload.put("composer", "Caroline Shaw");
            assertEquals("caroline shaw", ClassicalMeta.parse(t).composerKey);
        }
        TidalClient.Track conductor = track(-5, "Adagio", "Michael Tilson Thomas", "Mahler: Symphony No. 7", 1, 1);
        assertEquals("mahler", ClassicalMeta.parse(conductor).composerKey);
        TidalClient.Track mixed = track(-6, "Variations", "Soloist",
                "Dvorák: Cello Concerto / Tchaikovsky: Variations on a Rococo Theme", 1, 1);
        assertEquals("", ClassicalMeta.parse(mixed).composerKey);
        mixed.payload.put("composer", "Tchaikovsky");
        assertEquals("tchaikovsky", ClassicalMeta.parse(mixed).composerKey);
    }

    @Test
    public void tormisOvertureStaysSeparateFromAllFourMovementsOfShostakovichTen() throws Exception {
        String symphony = "Shostakovich: Symphony No. 10 in E Minor, Op. 93";
        String overture = "Tormis: Overture No. 2";
        String album = symphony + " & " + overture;
        String[] movements = {"I. Moderato", "II. Allegro", "III. Allegretto", "IV. Andante - Allegro"};
        List<TidalClient.Track> tracks = new java.util.ArrayList<>();
        for (int i = 0; i < movements.length; i++) {
            tracks.add(track(-1 - i, symphony + ": " + movements[i], "Orchestra", album, 1, i + 1));
        }
        TidalClient.Track finalTrack = track(-5, overture, "Orchestra", album, 1, 5);
        tracks.add(finalTrack);
        ClassicalMeta.ParsedWork parsed = ClassicalMeta.parse(finalTrack);
        assertEquals("tormis", parsed.composerKey);
        assertEquals("托尔米斯 · Veljo Tormis", parsed.composer);
        assertEquals("Overture No. 2", parsed.work);
        assertFalse(parsed.movementOnly);
        assertFalse(parsed.multiMovementCandidate);
        assertEquals("tormis::title:overture no 2", parsed.workKey);
        ClassicalMeta.Catalogue cat = ClassicalMeta.buildCatalogueFromClassicalTracks(tracks);
        assertEquals(2, cat.composers.size());
        assertEquals(2, cat.works.size());
        assertEquals(tracks.subList(0, 4), cat.workByKey.get("shostakovich::cat:op93").primaryTracks());
        assertEquals(Arrays.asList(finalTrack), cat.workByKey.get(parsed.workKey).primaryTracks());
    }

    @Test
    public void mixedComposerPrefixesDoNotPassOneComposersNumberToAnother() throws Exception {
        for (String separator : new String[]{" & ", " / ", "; ", "；", " | ", " – ", " — ", " - "}) {
            String album = "肖斯塔科维奇：Symphony No. 10, Op. 93" + separator + "Veljo Tormis: Winter Song";
            TidalClient.Track piece = track(-1, "Tormis: Winter Song", "Orchestra", album, 1, 5);
            assertEquals(separator, "tormis::title:winter song", ClassicalMeta.parse(piece).workKey);
            TidalClient.Track unknown = track(-2, "Short Piece", "Orchestra", album, 1, 6);
            ClassicalMeta.Catalogue cat = ClassicalMeta.buildCatalogueFromClassicalTracks(Arrays.asList(piece, unknown));
            assertEquals(1, cat.composerByKey.get("tormis").trackCount);
        }
        TidalClient.Track plain = track(-3, "Overture", "Orchestra", "Suite", 1, 1);
        assertTrue(ClassicalMeta.parse(plain).movementOnly);
    }

    @Test
    public void tartiniAndMozartRetainDistinctSonataNumbers() throws Exception {
        String album = "Tartini: Violin Sonata \"Devil's Trill\" - Mozart: Violin Sonata, K. 454";
        TidalClient.Track first = track(-1, "II. Allegro", "Violinist", album, 1, 2);
        first.payload.put("composer", "Giuseppe Tartini").put("work", "Violin Sonata in G Minor \"Devil's Trill\", K. 454");
        assertEquals("tartini", ClassicalMeta.parse(first).composerKey);
        assertTrue(ClassicalMeta.parse(first).work.endsWith("B. g5"));
        first.payload.put("composer", "Mozart").put("work", "Violin Sonata in B-Flat Major, K. 454");
        assertTrue(ClassicalMeta.parse(first).work.endsWith("K. 454"));
    }

    @Test
    public void mixedReleaseComposerRequiresMatchingAlbumAndUnambiguousNumber() throws Exception {
        String piano = "Liszt: Sonata in B Minor, Schumann: Kreisleriana, Arabesque";
        String cello = "Rachmaninoff & Prokofiev: Cello Sonatas";
        for (String[] row : new String[][]{
                {piano, "《钢琴奏鸣曲》b小调 S. 178", "liszt"},
                {piano, "Kreisleriana, Op. 16, No. 2", "schumann"},
                {piano, "Arabesque in C Major, Op. 18 (Leicht und zart)", "schumann"},
                {cello, "Cello Sonata in G minor, Op. 19: II. Allegro", "rachmaninoff"},
                {cello, "《大提琴奏鸣曲》C大调 Op.119", "prokofiev"}
        }) {
            String artist = row[0].equals(piano) ? "陈萨" : "Emanuel Ax";
            TidalClient.Track t = track(-8, row[1], artist, row[0], 1, 1);
            assertEquals(row[2], ClassicalMeta.parse(t).composerKey);
            TidalClient.Track movement = track(-9, "II. Adagio", artist, row[0], 1, 2);
            movement.payload.put("work", row[1]);
            assertEquals(row[2], ClassicalMeta.parse(movement).composerKey);
            movement.payload.put("composer", "Clara Wieck");
            assertEquals("clara wieck", ClassicalMeta.parse(movement).composerKey);
        }
        for (String[] row : new String[][]{
                {cello, "Sonata, Op. 19", "Sonata, Op. 119"},
                {cello, "", "Op. 190"}, {cello, "", "Op. 19a"},
                {piano, "", "Op. 19"}, {"Other album", "", "S. 178"}
        }) {
            TidalClient.Track t = track(-8, row[2], "Soloist", row[0], 1, 1);
            t.payload.put("work", row[1]);
            assertEquals("", ClassicalMeta.parse(t).composerKey);
        }
    }

    @Test
    public void explicitAndInferredPerformerRolesKeepStableKeysAndAvoidDuplicates() throws Exception {
        TidalClient.Track t = track(-7, "Prelude",
                "Emanuel Ax / Alex Doe / Aurora / Phoenix Chorale / Hans Graf / Seiji Ozawa", "Recital", 1, 1);
        t.payload.put("composer", "Mozart").put("conductor", "Alex Doe").put("ensemble", "Aurora / Phoenix Chorale");
        assertEquals(Arrays.asList("Emanuel Ax"), ClassicalMeta.parse(t).soloists);
        ClassicalMeta.Catalogue cat = ClassicalMeta.buildCatalogueFromClassicalTracks(Arrays.asList(t));
        assertEquals(6, cat.performers.size());
        assertEquals("指挥", cat.performerByKey.get("alex doe").role);
        assertEquals("乐团", cat.performerByKey.get("aurora").role);
        assertEquals("合唱团", cat.performerByKey.get("phoenix chorale").role);
        assertEquals("指挥", cat.performerByKey.get("hans graf").role);
        assertEquals("艾克斯 · Emanuel Ax", cat.performerByKey.get("emanuel ax").name);
        assertEquals("小泽征尔 · Seiji Ozawa", cat.performerByKey.get("seiji ozawa").name);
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
    public void pairsMovementsAcrossMissingAndReorderedTracksWithoutRelyingOnPosition() {
        ClassicalMeta.MovementAlignment alignment = new ClassicalMeta.MovementAlignment(
                Arrays.asList("I. Allegro", "II. Adagio", "III. Presto", "Prélude"),
                Arrays.asList("第三乐章 急板", "1. Allegro con brio", "Prelude", "Gigue"));
        assertEquals(3, alignment.matched);
        assertArrayEquals(new int[]{1, -1, 0, 2}, alignment.rightForLeft);
        assertArrayEquals(new int[]{2, 0, 3, -1}, alignment.leftForRight);
    }

    @Test
    public void ambiguousOrConflictingMovementsRemainAvailableForManualSelection() {
        ClassicalMeta.MovementAlignment alignment = new ClassicalMeta.MovementAlignment(
                Arrays.asList("I. Allegro", "II. Adagio", "Presto", "Presto", "IV. Finale", "V. Gigue"),
                Arrays.asList("I. Allegro", "I. Coda", "III. Adagio", "Presto", "Gigue", "Gavotte"));
        assertEquals(1, alignment.matched);
        assertArrayEquals(new int[]{-1, -1, -1, -1, -1, 4}, alignment.rightForLeft);
        assertArrayEquals(new int[]{-1, -1, -1, -1, 5, -1}, alignment.leftForRight);
    }

    @Test
    public void durationAndTrackCountsAccountForIncompleteEditionMetadata() throws Exception {
        TidalClient.Track excerpt = track(-30, "Symphony No. 5, Op. 67: II. Andante", "Beethoven", "A", 1, 1);
        TidalClient.Track first = track(-31, "Symphony No. 5, Op. 67: I. Allegro", "Beethoven", "B", 1, 1);
        TidalClient.Track second = track(-32, "Symphony No. 5, Op. 67: II. Andante", "Beethoven", "B", 1, 2);
        second.payload.remove("duration");
        ClassicalMeta.WorkEntry work = ClassicalMeta.buildCatalogue(Arrays.asList(excerpt, first, second))
                .works.get(0);
        assertTrue(work.hasMultipleMovements());
        assertEquals("1–2 轨", work.movementCountLabel());
        for (ClassicalMeta.PerformanceEntry p : work.performances) {
            assertEquals(p.tracks.size() == 2 ? 0 : 420, p.totalDurationSeconds);
        }
    }

    @Test
    public void soloistNavigationFindsTheirRecordingAlongsideConductorAndEnsemble() throws Exception {
        TidalClient.Track one = track(-40, "Piano Concerto No. 20, K. 466: I. Allegro", "First Artist", "Album A", 1, 1);
        TidalClient.Track two = track(-41, "Piano Concerto No. 20, K. 466: I. Allegro", "Second Artist", "Album B", 1, 1);
        one.payload.put("composer", "Mozart");
        two.payload.put("composer", "Mozart").put("conductor", "Conductor B").put("ensemble", "Ensemble B");
        ClassicalMeta.Catalogue catalogue = ClassicalMeta.buildCatalogue(Arrays.asList(one, two));
        ClassicalMeta.WorkEntry work = catalogue.works.get(0);
        ClassicalMeta.PerformanceEntry selected = work.recordingBy("second artist");
        assertEquals("Album B", selected.album);
        assertEquals(3, selected.contributors.size());
        assertEquals(selected, work.recordingBy("conductor b"));
        assertEquals(selected, work.recordingBy("ensemble b"));
        assertEquals(work, catalogue.performerByKey.get("second artist").works.get(0));
        assertEquals(Arrays.asList(two), catalogue.performerByKey.get("second artist").tracks);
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

    @Test
    public void bonusRehearsalDoesNotExtendTheMainRecording() throws Exception {
        String title = "Beethoven: Symphony No. 5 in C minor, Op. 67: I. Allegro con brio";
        TidalClient.Track first = track(-1, title, "Bruno Walter", "Symphony No. 5", 1, 1);
        TidalClient.Track extra = track(-2, title + " (Bruno Walter in Rehearsal)", "Bruno Walter", "Symphony No. 5", 1, 7);
        ClassicalMeta.Catalogue cat = ClassicalMeta.buildCatalogueFromClassicalTracks(Arrays.asList(extra, first));
        assertEquals(1, cat.works.size());
        assertEquals(2, cat.works.get(0).performances.size());
        assertEquals(first, cat.works.get(0).performances.get(0).sample());
        assertTrue(cat.works.get(0).performances.get(1).rehearsal());
    }
}
