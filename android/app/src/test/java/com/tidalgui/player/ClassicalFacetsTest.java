package com.tidalgui.player;

import com.tidalgui.player.ClassicalFacets.Field;
import com.tidalgui.player.ClassicalPerformerProfile.Recording;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;

import static org.junit.Assert.*;

public class ClassicalFacetsTest {
    private static TidalClient.Track movement(int id, String work, String movement, boolean first) throws Exception {
        return new TidalClient.Track(new JSONObject()
                .put("id", -id).put("title", work + ": " + movement).put("composer", "Beethoven")
                .put("trackNumber", id).put("album", new JSONObject().put("title", first ? "Berlin" : "Vienna"))
                .put("artist", new JSONObject().put("name", "Soloist"))
                .put("conductor", first ? "Karajan" : "Bernstein")
                .put("ensemble", first ? "Berlin Philharmonic" : "Vienna Philharmonic")
                .put("year", first ? "1962" : "1983").put("label", first ? "DG" : "Decca")
                .put("codec", "FLAC").put("bit_depth", first ? 24 : 16).put("sample_rate", first ? 96000 : 44100));
    }

    private static final String FIFTH = "Symphony No. 5, Op. 67";

    private static ClassicalMeta.Catalogue catalogue() throws Exception {
        TidalClient.Track opening = movement(1, FIFTH, "I. Allegro", true);
        TidalClient.Track slow = movement(2, FIFTH, "II. Andante", true);
        slow.payload.put("pinyin", "beiduofen bdf");
        return ClassicalMeta.buildCatalogueFromClassicalTracks(Arrays.asList(
                slow, opening, movement(3, FIFTH, "I. Allegro", false)));
    }

    private static ClassicalFacets index(ClassicalMeta.Catalogue cat) {
        return new ClassicalFacets(cat, new ClassicalRelease.Index(cat, new ClassicalRelease.Directory()));
    }

    @Test public void allTermsMustBelongToOneRecordingAndReturnTheCompleteOrderedTake() throws Exception {
        ClassicalFacets search = index(catalogue());
        List<Recording> matches = search.find("贝多芬  OP67 andante bdf", null);
        assertEquals(1, matches.size());
        List<TidalClient.Track> tracks = matches.get(0).performance.tracks;
        assertEquals(2, tracks.size());
        assertEquals(-1, tracks.get(0).id);
        assertEquals(-2, tracks.get(1).id);
        assertEquals(2, search.find("ＢＥＥＴＨＯＶＥＮ Op. 67", null).size());
        assertEquals(1, search.find("beiduofen", null).size());
        assertTrue(search.find("Karajan Vienna", null).isEmpty());
        assertTrue(search.find("andante decca", null).isEmpty());
    }

    @Test public void countsIgnoreOwnSelectionsButRespectQueryAndOtherFields() throws Exception {
        ClassicalFacets search = index(catalogue());
        Map<Field, Set<String>> filters = new EnumMap<>(Field.class);
        filters.put(Field.CONDUCTOR, Collections.singleton("Karajan"));
        assertEquals(2, search.options(Field.CONDUCTOR, "", filters).size());
        assertEquals(Collections.singletonMap("DG", 1), search.options(Field.LABEL, "", filters));
        assertEquals(Collections.singletonMap("Berlin Philharmonic", 1), search.options(Field.ENSEMBLE, "", filters));
        assertEquals(Collections.singletonMap("1960 年代", 1), search.options(Field.DECADE, "", filters));
        assertEquals(Collections.singletonMap("Hi-Res", 1), search.options(Field.QUALITY, "", filters));
        assertEquals(Integer.valueOf(1), search.options(Field.PERFORMER, "", filters).get("Soloist"));
        assertEquals(Collections.singletonMap("贝多芬", 1), search.options(Field.COMPOSER, "", filters));
        assertEquals(Collections.singletonMap("古典主义", 1), search.options(Field.ERA, "", filters));
        assertEquals(Collections.singletonMap("交响曲", 1), search.options(Field.FORM, "", filters));
        filters.put(Field.QUALITY, Collections.singleton("无损"));
        assertTrue(search.find("", filters).isEmpty());
        assertEquals(Integer.valueOf(0), search.options(Field.CONDUCTOR, "", filters).get("Karajan"));
        filters.put(Field.CONDUCTOR, new HashSet<>(Arrays.asList("Karajan", "Bernstein")));
        assertEquals(1, search.find("", filters).size());
        filters.remove(Field.QUALITY);
        assertEquals(2, search.find("", filters).size());
        assertEquals(Collections.singletonMap("DG", 1), search.options(Field.LABEL, "Andante", filters));
        assertEquals(Integer.valueOf(1), search.options(Field.EDITION, "", filters).get("多乐章"));
        assertEquals(Integer.valueOf(2), search.options(Field.EDITION, "", filters).get("多版本"));
    }

    @Test public void catalogueNumbersHaveBoundariesAndSubnumbers() throws Exception {
        ClassicalFacets search = index(ClassicalMeta.buildCatalogueFromClassicalTracks(Arrays.asList(
                movement(1, "Sonata, Op. 670", "I. Allegro", true),
                movement(2, "Sonata, Op. 67 No. 1", "I. Adagio", false),
                movement(3, "Sonata, Op. 67 No. 12", "I. Andante", true),
                movement(4, "Concerto, K. 466", "I. Allegro", false))));
        assertEquals(2, search.find("op67", null).size());
        assertEquals(1, search.find("Op. 67, No. 1", null).size());
        assertEquals(1, search.find("KV466", null).size());
        assertTrue(search.find("K. 46", null).isEmpty());
    }

    @Test public void verifiedAliasesAndReleaseLabelsAreAttachedOnlyToMatchingRecordings() throws Exception {
        ClassicalMeta.Catalogue cat = catalogue();
        ClassicalArtist.Directory artists = ClassicalArtist.Directory.parse(
                "[{\"id\":\"karajan\",\"name\":\"卡拉扬\",\"latin\":\"Karajan\",\"role\":\"指挥\",\"aliases\":[\"卡爷\"]}]");
        ClassicalGuide guide = ClassicalGuide.parse("{\"composers\":[{\"key\":\"beethoven\",\"name\":\"贝多芬\","
                + "\"works\":[{\"title\":\"第五交响曲\",\"code\":\"Op. 67\",\"aliases\":[\"命运\"]}]}]}");
        ClassicalFacets search = new ClassicalFacets(cat, null, new ClassicalGuide.Index(guide, cat), artists::find);
        assertEquals(1, search.find("卡爷 命运", null).size());
        assertEquals(1, search.find("卡拉扬 第五交响曲", null).size());
        assertTrue(search.find("卡爷 Decca", null).isEmpty());
        TidalClient.Track track = movement(4, FIFTH, "I. Allegro", false);
        track.payload.remove("label");
        ClassicalMeta.Catalogue home = ClassicalMeta.buildCatalogueFromClassicalTracks(Collections.singletonList(track));
        ClassicalRelease.Directory directory = ClassicalRelease.Directory.parse("[{\"id\":\"abc\",\"album\":\"Vienna\","
                + "\"artists\":[\"Soloist\"],\"label\":\"Verified\",\"source\":\"https://example.org/album\"}]");
        ClassicalFacets second = new ClassicalFacets(home, new ClassicalRelease.Index(home, directory));
        assertEquals(Collections.singletonMap("Verified", 1), second.options(Field.LABEL, "", null));
        assertTrue(search.find("Verified", null).isEmpty());
    }

    @Test public void titleMatchBeatsAnAlbumAndRepeatedReferencesDoNotInflateCounts() throws Exception {
        ClassicalMeta.Catalogue cat = catalogue();
        TidalClient.Track title = movement(4, "Berlin Sonata, Op. 33", "I. Allegro", false);
        cat.works.addAll(ClassicalMeta.buildCatalogueFromClassicalTracks(Collections.singletonList(title)).works);
        cat.works.add(cat.works.get(0));
        ClassicalFacets search = index(cat);
        assertEquals(3, search.find(null, null).size());
        assertSame(title, search.find("Berlin", null).get(0).performance.sample());
        assertEquals(Integer.valueOf(1), search.options(Field.LABEL, "", null).get("DG"));
    }

    @Test public void cancellationIsObservableAndDoesNotPoisonTheSnapshot() throws Exception {
        ClassicalFacets search = index(catalogue());
        Thread.currentThread().interrupt();
        try {
            search.find("op67", null);
            fail("Expected cancellation");
        } catch (CancellationException expected) {
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertEquals(2, search.find("op67", null).size());
    }
}
