package com.tidalgui.player;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

public class ClassicalArtistPickTest {
    private static final String SPRING = "vivaldi::cat:rv269";
    private static final String GOLDBERG = "bach::cat:bwv988";

    private static ClassicalArtistPick pick(String key, int movements) throws Exception {
        JSONObject data = new JSONObject().put("workKey", key).put("title", "Listen");
        if (movements != 0) data.put("movements", movements);
        return ClassicalArtistPick.parse(data);
    }

    private static TidalClient.Track track(long id, String title) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id).put("title", title));
    }

    private static ClassicalMeta.PerformanceEntry version(String key, String... titles) throws Exception {
        ClassicalMeta.PerformanceEntry result = new ClassicalMeta.PerformanceEntry(key, "Album", "Artist", "2000", "", 1, 0);
        for (int i = 0; i < titles.length; i++) {
            result.tracks.add(track(-1 - i, titles[i]));
            result.movementLabels.add("");
        }
        return result;
    }

    @Test public void selectionRequiresTheVisibleCreditedEditionAndExactSourceKey() throws Exception {
        ClassicalMeta.PerformerEntry artist = new ClassicalMeta.PerformerEntry("artist", "Artist", "指挥");
        ClassicalMeta.PerformerEntry guest = new ClassicalMeta.PerformerEntry("other", "Guest", "指挥");
        ClassicalMeta.WorkEntry work = new ClassicalMeta.WorkEntry(SPRING, "Spring", "vivaldi", "Vivaldi");
        artist.works.add(work);
        guest.works.add(work);
        String[] movement = {"I. Allegro", "II. Largo", "III. Allegro"};
        ClassicalMeta.PerformanceEntry unrelated = version("other", movement);
        unrelated.contributors.add(guest);
        ClassicalMeta.PerformanceEntry rehearsal = version("a\0rehearsal", movement);
        rehearsal.contributors.add(artist);
        ClassicalMeta.PerformanceEntry own = version("b", movement);
        own.contributors.add(artist);
        work.performances.addAll(Arrays.asList(unrelated, rehearsal, own));
        ClassicalPerformerProfile.Recording first = new ClassicalPerformerProfile.Recording(work, unrelated);
        ClassicalPerformerProfile.Recording demo = new ClassicalPerformerProfile.Recording(work, rehearsal);
        ClassicalPerformerProfile.Recording ownRow = new ClassicalPerformerProfile.Recording(work, own);
        ClassicalArtistPick pick = pick(SPRING, 3);
        assertNull(pick.select(artist, Arrays.asList(first, demo)));
        assertSame(ownRow, pick.select(artist, Arrays.asList(first, demo, ownRow)));
        assertNull(pick.select(guest, Collections.singletonList(ownRow)));
        assertNull(pick("vivaldi::cat:op8no1", 3).select(artist, Collections.singletonList(ownRow)));
        assertNull(pick("other::cat:rv269", 3).select(artist, Collections.singletonList(ownRow)));
        assertSame(unrelated, work.performances.get(0));
    }

    @Test public void numberedMovementsUseScoreNumbersNotAlbumPositions() throws Exception {
        ClassicalMeta.PerformanceEntry take = version("edition",
                "Violin Concerto No. 1, RV 269, Op. 8 No. 1: I. Allegro",
                "小提琴协奏曲", "Violin Concerto No. 1, RV 269: III. Danza pastorale");
        take.tracks.get(1).payload.put("orig_title", "Concerto No. 1, RV 269: II. Largo");
        for (int i = 0; i < 3; i++) take.tracks.get(i).payload.put("trackNumber", 17 + i);
        assertTrue(ClassicalArtistPick.complete(SPRING, take, 3));
        assertFalse(ClassicalArtistPick.complete(SPRING, take, 4));
        assertFalse(ClassicalArtistPick.complete("vivaldi::cat:rv297", take, 3));
        take.tracks.get(1).payload.put("part", "I. Allegro");
        assertFalse(ClassicalArtistPick.complete(SPRING, take, 3));
        assertTrue(ClassicalArtistPick.complete("beethoven::cat:op92",
                version("edition", "1. Poco sostenuto", "2. Allegretto", "3. Presto", "4. Allegro con brio"), 4));
    }

    @Test public void rejectsMissingOpenerRepeatedIdsConflictsAndUnidentifiedMovements() throws Exception {
        for (ClassicalMeta.PerformanceEntry bad : Arrays.asList(
                version("album", "II. Largo", "III. Presto"),
                version("album", "II. Largo", "III. Presto", "IV. Allegro"),
                version("album", "I. Allegro", "I. Allegro", "III. Presto"),
                version("album", "I. Allegro", "III. Presto", "II. Largo"),
                version("album", "I. Allegro", "Largo", "III. Presto"),
                version("album", "I. Allegro", "II. Largo (Rehearsal)", "III. Presto"),
                version("album", "I. Allegro", "RV 315: II. Largo", "III. Presto"),
                version("", "I. Allegro", "II. Largo", "III. Presto"))) {
            assertFalse(ClassicalArtistPick.complete(SPRING, bad, 3));
        }
        ClassicalMeta.PerformanceEntry bad = version("album", "I. Allegro", "II. Largo", "III. Presto");
        bad.tracks.set(2, track(-1, "III. Presto"));
        assertFalse(ClassicalArtistPick.complete(SPRING, bad, 3));
        bad.tracks.set(2, track(0, "III. Presto"));
        assertFalse(ClassicalArtistPick.complete(SPRING, bad, 3));
    }

    @Test public void goldbergNeedsOpeningAriaThirtyDistinctVariationsAndDaCapo() throws Exception {
        String[] titles = new String[32];
        titles[0] = "Aria";
        for (int i = 1; i <= 30; i++) titles[i] = "Variation " + i + " a 1 Clav. (1955 Version)";
        titles[31] = "Aria da capo (1955 Version)";
        ClassicalMeta.PerformanceEntry take = version("1955", titles);
        take.movementLabels.set(31, "咏叹调（返始）");
        take.movementLabels.set(2, "变奏 2");
        assertTrue(ClassicalArtistPick.complete(GOLDBERG, take, 32));
        take.tracks.set(3, track(-4, "Variation 2"));
        assertFalse(ClassicalArtistPick.complete(GOLDBERG, take, 32));
        titles[31] = "Aria";
        assertFalse(ClassicalArtistPick.complete(GOLDBERG, version("1955", titles), 32));
    }

    @Test public void unnumberedKeysRequireAnExactMatchAndNoCountIsAssumed() throws Exception {
        ClassicalMeta.PerformerEntry orchestra = new ClassicalMeta.PerformerEntry("orch", "Orchestra", "乐团");
        ClassicalMeta.WorkEntry work = new ClassicalMeta.WorkEntry("puccini::title:turandot", "Turandot", "puccini", "Puccini");
        orchestra.works.add(work);
        ClassicalMeta.PerformanceEntry take = version("album", "Act I: Introduction", "Act I: Chorus");
        take.contributors.add(orchestra);
        work.performances.add(take);
        ClassicalPerformerProfile profile = new ClassicalPerformerProfile(orchestra);
        assertSame(take, pick(work.key, 0).select(orchestra, profile.recordings).performance);
        assertNull(pick("puccini::title:turandot excerpt", 0).select(orchestra, profile.recordings));
        assertNull(pick("turandot", 0));
        assertNull(pick(work.key, -1));
        assertNull(ClassicalArtistPick.parse(null));
        assertFalse(ClassicalArtistPick.complete("chopin::cat:op28#no15",
                version("album", "Chopin: Op. 28: No. 14 in E Flat"), 0));
        assertTrue(ClassicalArtistPick.complete("chopin::cat:op28#no15",
                version("album", "Chopin: 24 Preludes, Op. 28: No. 15 in D-Flat Major"), 0));
    }
}
