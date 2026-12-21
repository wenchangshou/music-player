package com.tidalgui.player;

import org.json.JSONObject;
import org.junit.Test;

import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class ClassicalCycleTest {
    private ClassicalGuide guide() throws Exception {
        try (FileInputStream input = new FileInputStream("src/main/assets/classical/guide.json")) {
            return ClassicalGuide.parse(TidalClient.readText(input, 2 * 1024 * 1024));
        }
    }

    private TidalClient.Track track(long id, String title, String artist, String album, int number) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id).put("title", title)
                .put("composer", "Antonio Vivaldi").put("trackNumber", number)
                .put("artist", new JSONObject().put("name", artist))
                .put("album", new JSONObject().put("title", album)).put("duration", 180));
    }

    private List<TidalClient.Track> seasons(long start, String artist, boolean opus) throws Exception {
        List<TidalClient.Track> tracks = new ArrayList<>();
        String[] rv = {"RV 269", "RV 315", "RV 293", "RV 297"};
        String[] movements = {"I. Allegro", "II. Largo", "III. Presto"};
        for (int i = 0; i < 4; i++) {
            String op = "Op. 8 No. " + (i + 1);
            String name = "Violin Concerto No. " + (i + 1) + " in E Major, " +
                    (opus ? op + ", " + rv[i] : rv[i] + ", " + op);
            for (int m = 0; m < 3; m++) {
                int n = i * 3 + m;
                tracks.add(track(start + n, name + ": " + movements[m], artist, "Vivaldi: The Four Seasons", n + 1));
            }
        }
        return tracks;
    }

    @Test public void linksBothNumbersWithoutChangingCatalogueOrAlbumKeys() throws Exception {
        ClassicalGuide guide = guide();
        List<TidalClient.Track> tracks = seasons(1, "Artist A", false);
        tracks.addAll(seasons(21, "Artist B", true));
        tracks.add(track(51, "Violin Concerto in F minor, Op. 8 No. 4: II. Largo", "Artist C", "Excerpts", 1));
        tracks.add(track(52, "Violin Concerto in F minor, Op. 8 No. 4: I. Allegro (Rehearsal)", "Artist D", "Studio", 1));
        ClassicalMeta.Catalogue cat = ClassicalMeta.buildCatalogueFromClassicalTracks(tracks);
        ClassicalGuide.Index library = new ClassicalGuide.Index(guide, cat);
        ClassicalGuide.Work winter = guide.cycles.get(0).parts.get(3);
        assertEquals(2, library.recordings(winter).size());
        assertEquals(4, library.count(winter));
        for (ClassicalMeta.WorkEntry source : library.recordings(winter)) {
            int size = source.performances.size();
            ClassicalMeta.WorkEntry display = library.display(source);
            assertEquals(source.key, display.key);
            assertSame(source.primaryTracks(), display.primaryTracks());
            assertEquals(4, display.performances.size());
            assertEquals(size, cat.workByKey.get(source.key).performances.size());
            int[] pair = library.initialPair(display, -1, -1, -1);
            ClassicalMeta.PerformanceEntry a = display.performances.get(pair[0]), b = display.performances.get(pair[1]);
            assertEquals(3, a.tracks.size());
            assertEquals(3, b.tracks.size());
            assertEquals(a.key, b.key);
            assertFalse(a.rehearsal() || b.rehearsal());
            assertNotEquals(library.selectionKey(a), library.selectionKey(b));
            assertNotEquals(library.sourceCode(a), library.sourceCode(b));
            assertEquals(3, new ClassicalMeta.MovementAlignment(a, b).matched);
            assertArrayEquals(new int[]{2, 0}, library.initialPair(display, 2, 0, 1));
        }
        List<ClassicalCycle.Edition> editions = library.cycles.get(guide.cycles.get(0));
        assertEquals(2, editions.size());
        for (ClassicalCycle.Edition edition : editions) {
            assertEquals(12, edition.tracks.size());
            assertEquals(12 * 180, edition.duration);
            for (int i = 0; i < 12; i++) {
                assertEquals(edition.first.sample().id + i, edition.tracks.get(i).id);
            }
        }
    }

    @Test public void incompleteMixedAmbiguousAndOutOfOrderCyclesAreNotPlayable() throws Exception {
        ClassicalGuide guide = guide();
        for (String bad : new String[]{"missing", "unknown", "artist", "release", "order", "repeat", "number"}) {
            List<TidalClient.Track> tracks = seasons(1, "Artist", true);
            TidalClient.Track last = tracks.get(11);
            switch (bad) {
                case "missing": tracks.remove(11); break;
                case "unknown": tracks.set(11, track(12, "Violin Concerto, Op. 8 No. 4: Allegro", "Artist", last.album, 12)); break;
                case "artist": tracks.set(11, track(12, last.title, "Other Artist", last.album, 12)); break;
                case "release": last.payload.put("recordingKey", "Other Release"); break;
                case "order": last.payload.put("trackNumber", 1); break;
                case "repeat": tracks.set(11, track(1, last.title, "Artist", last.album, 12)); break;
                case "number": tracks.set(11, track(12, "Violin Concerto No. 4 in F Minor, Op. 8: III. Presto", "Artist", last.album, 12)); break;
            }
            ClassicalMeta.Catalogue cat = ClassicalMeta.buildCatalogueFromClassicalTracks(tracks);
            assertTrue(bad, new ClassicalGuide.Index(guide, cat).cycles.isEmpty());
        }
    }

    @Test public void duplicateNonemptyTrackSetsAreShownOnce() throws Exception {
        ClassicalGuide guide = guide();
        ClassicalMeta.Catalogue cat = new ClassicalMeta.Catalogue();
        List<TidalClient.Track> tracks = seasons(1, "Artist", true).subList(0, 3);
        for (String title : Arrays.asList("RV 269", "Op. 8 No. 1")) {
            ClassicalMeta.WorkEntry w = new ClassicalMeta.WorkEntry(title, title, "vivaldi", "Vivaldi");
            ClassicalMeta.PerformanceEntry p = new ClassicalMeta.PerformanceEntry(title, "", "", "", "", 1, 0);
            p.tracks.addAll(tracks);
            if (cat.works.isEmpty()) Collections.reverse(p.tracks);
            w.performances.add(p);
            cat.works.add(w);
        }
        ClassicalGuide.Index index = new ClassicalGuide.Index(guide, cat);
        assertEquals(1, index.count(guide.cycles.get(0).parts.get(0)));
        assertSame(cat.works.get(1).primaryTracks(), index.display(cat.works.get(1)).primaryTracks());
    }

    @Test public void neverInfersOpusSubnumbersFromConcertoNamesOrPartialMatches() throws Exception {
        ClassicalGuide guide = guide();
        ClassicalMeta.Catalogue library = new ClassicalMeta.Catalogue();
        for (String title : new String[]{"Violin Concerto No. 1 in E major, Op. 8",
                "Violin Concerto No. 1, Op. 8 No. 10", "小提琴协奏曲 Op. 8 No. 1a", "La primavera",
                "RV 269, Op. 8 No. 1a", "Violin Concerto No. 1, RV 269, Op. 8 No. 2"}) {
            library.works.add(new ClassicalMeta.WorkEntry(title, title, "vivaldi", "Vivaldi"));
        }
        assertTrue(new ClassicalGuide.Index(guide, library).entries.isEmpty());
    }

    @Test public void translatedMovementNamesUseOriginalNumbersAndRejectConflicts() throws Exception {
        ClassicalGuide guide = guide();
        ClassicalMeta.Catalogue cat = new ClassicalMeta.Catalogue();
        ClassicalMeta.WorkEntry translated = new ClassicalMeta.WorkEntry("zh", "春", "vivaldi", "Vivaldi");
        ClassicalMeta.WorkEntry original = new ClassicalMeta.WorkEntry("en", "RV 269", "vivaldi", "Vivaldi");
        cat.works.add(translated);
        cat.works.add(original);
        ClassicalMeta.PerformanceEntry a = new ClassicalMeta.PerformanceEntry("a", "", "A", "", "", 1, 0);
        ClassicalMeta.PerformanceEntry b = new ClassicalMeta.PerformanceEntry("b", "", "B", "", "", 1, 0);
        translated.performances.add(a);
        original.performances.add(b);
        TidalClient.Track slow = track(1, "广板", "A", "四季", 2);
        slow.payload.put("orig_title", "Violin Concerto No. 1, Op. 8 No. 1: II. Largo");
        a.tracks.add(slow);
        a.movementLabels.add("广板");
        b.tracks.addAll(seasons(101, "B", false).subList(0, 3));
        b.movementLabels.addAll(Arrays.asList("I. Allegro", "II. Largo", "III. Allegro"));
        ClassicalGuide.Index library = new ClassicalGuide.Index(guide, cat);
        assertEquals("Op. 8 No. 1", library.sourceCode(a));
        assertEquals("RV 269", library.sourceCode(b));
        assertEquals(1, new ClassicalMeta.MovementAlignment(a, b).rightForLeft[0]);
        slow.payload.put("part", "I. Allegro");
        assertEquals(0, new ClassicalMeta.MovementAlignment(a, b).matched);
    }
}
