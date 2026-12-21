package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class ClassicalReleaseTest {
    private static final String ALBUM = "Beethoven: 9 Symphonies";
    private static final String ARTIST = "Berliner Philharmoniker";

    private static JSONObject entry(String id, String artist) throws Exception {
        return new JSONObject().put("id", id).put("album", ALBUM)
                .put("artists", new JSONArray().put(artist))
                .put("label", "DG").put("recorded", "1975–1977")
                .put("source", "https://example.org/album")
                .put("recordedSource", "https://example.org/sessions").put("note", "留意木管声部。");
    }

    private static ClassicalRelease.Directory directory(JSONObject... entries) throws Exception {
        return ClassicalRelease.Directory.parse(new JSONArray(entries).toString());
    }

    private static TidalClient.Track track(long id, String title, String artist, String album) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id).put("title", title)
                .put("composer", "Ludwig van Beethoven").put("trackNumber", id)
                .put("artist", new JSONObject().put("name", artist))
                .put("album", new JSONObject().put("title", album)));
    }

    private static TidalClient.Track movement(int n) throws Exception {
        return track(n, "Symphony No. 5, Op. 67: " + (n == 1 ? "I. Allegro" : "II. Andante"), ARTIST, ALBUM);
    }

    @Test public void requiresExactOriginalAlbumAndOneEntireArtistField() throws Exception {
        ClassicalRelease.Directory dir = directory(entry("a", ARTIST));
        TidalClient.Track translated = track(1, "第一乐章", "柏林爱乐", "贝多芬交响曲全集");
        translated.payload.put("orig_album", ALBUM).put("orig_artist", ARTIST);
        ClassicalRelease disc = dir.match(translated);
        assertEquals("a", disc.id);
        assertEquals("留意木管声部。", disc.note);
        assertEquals("https://example.org/sessions", disc.recordedSource);
        assertEquals("贝多芬交响曲全集", translated.album);
        translated.payload.put("orig_artist", ARTIST + ", Soloist");
        assertNull(dir.match(translated));
        translated.payload.put("album_artist", ARTIST);
        assertSame(disc, dir.match(translated));
        translated.payload.put("origAlbumArtist", "Other orchestra");
        assertNull(dir.match(translated));
        translated.payload.put("orig_album_artist", ARTIST);
        assertSame(disc, dir.match(translated));
        translated.payload.put("orig_album", ALBUM + " (Highlights)");
        assertNull(dir.match(translated));

        TidalClient.Track displayOnly = movement(1);
        displayOnly.payload.put("orig_artist", "Other orchestra");
        assertNull(dir.match(displayOnly));
        displayOnly.payload.put("albumArtist", ARTIST);
        assertSame(disc, dir.match(displayOnly));
        displayOnly.payload.put("origAlbum", "Original album");
        assertNull(dir.match(displayOnly));
    }

    @Test public void strictOptionalYearsAndMarkersSeparateSameTitleReissues() throws Exception {
        ClassicalRelease.Directory dir = directory(entry("early", ARTIST).put("yearTag", "-")
                        .put("titleMarker", "(Recorded 197"),
                entry("later", ARTIST).put("yearTag", "2014").put("recorded", "1961–1962"));
        TidalClient.Track early = movement(1);
        assertNull(dir.match(early));
        early.payload.put("orig_title", "I. Allegro (Recorded 1977)");
        assertEquals("early", dir.match(early).id);
        assertFalse(early.payload.has("year"));
        TidalClient.Track later = track(2, "II. Andante (Recorded 1976)", ARTIST, ALBUM);
        assertEquals("early", dir.match(later).id);
        later.payload.put("year", "2014-01-01");
        assertNull(dir.match(later));
        later.payload.put("year", 2014);
        assertEquals("later", dir.match(later).id);
        assertNull(dir.match(Arrays.asList(early, later)));
        assertNull(dir.match(Collections.<TidalClient.Track>emptyList()));
    }

    @Test public void rejectsAmbiguityEvenWhenOneCandidateHasMatchingYearOrLabel() throws Exception {
        TidalClient.Track track = movement(1);
        track.payload.put("album_artist", "Soloist").put("year", "2014").put("label", "DG");
        JSONObject first = entry("a", ARTIST).put("yearTag", "2014");
        JSONObject second = entry("b", "Soloist").put("label", "Other");
        assertNull(directory(first, second).match(track));
        assertNull(directory(first, entry("b", ARTIST)).match(track));
        assertNull(directory(first, entry("a", "Soloist")).match(track));
        assertNull(directory(second).match(track));
        assertEquals("DG", track.payload.getString("label"));
        assertEquals("2014", track.payload.getString("year"));
    }

    @Test public void allMovementsMustIdentifyTheSameReleaseAndTagsRemainUntouched() throws Exception {
        ClassicalRelease.Directory dir = directory(entry("a", ARTIST));
        TidalClient.Track first = movement(1), second = movement(2);
        first.payload.put("year", "2014").put("label", "dg");
        second.payload.put("year", "2014");
        ClassicalMeta.Catalogue cat = ClassicalMeta.buildCatalogueFromClassicalTracks(Arrays.asList(first, second));
        ClassicalMeta.PerformanceEntry take = cat.works.get(0).performances.get(0);
        assertEquals(2, take.tracks.size());
        ClassicalRelease.Index index = new ClassicalRelease.Index(cat, dir);
        assertSame(dir.match(take), index.matches.get(take));
        assertEquals("dg · 录音 1975–1977 · 标签年份 2014", index.summary(take));
        assertEquals(Collections.singletonList("dg"), index.labels);
        assertSame(take, index.byLabel.get("dg").get(0).performance);
        assertEquals("2014", take.year);
        assertEquals("dg", take.label);
        assertFalse(second.payload.has("label"));
        second.payload.put("orig_artist", "Soloist");
        assertNull(dir.match(take));
        second.payload.put("orig_artist", ARTIST).put("label", "Different");
        assertNull(dir.match(take));
    }

    @Test public void labelsBrowseVerifiedAndTaggedRecordingsAndSkipUnverifiedOnes() throws Exception {
        ClassicalRelease.Directory dir = directory(entry("a", ARTIST));
        TidalClient.Track verified = movement(1);
        TidalClient.Track tagged = track(2, verified.title, "Other", "Other edition");
        tagged.payload.put("label", "Local label").put("year", "1990");
        TidalClient.Track missing = track(3, verified.title, "Unknown", "No tags");
        ClassicalMeta.Catalogue cat = ClassicalMeta.buildCatalogueFromClassicalTracks(Arrays.asList(verified, tagged, missing));
        ClassicalRelease.Index index = new ClassicalRelease.Index(cat, dir);
        assertEquals(Arrays.asList("DG", "Local label"), index.labels);
        assertEquals(1, index.matches.size());
        ClassicalMeta.PerformanceEntry take = index.byLabel.get("DG").get(0).performance;
        assertEquals("", take.label);
        assertEquals("", take.year);
        assertEquals("DG · 录音 1975–1977", index.summary(take));
        assertEquals("Local label · 标签年份 1990", index.summary(index.byLabel.get("Local label").get(0).performance));
    }

    @Test public void contradictoryTagsAndMixedRawAlbumsAreNotInheritedByTheRecordingHeader() throws Exception {
        ClassicalRelease.Directory dir = directory(entry("a", ARTIST));
        for (String field : new String[]{"label", "year", "orig_album"}) {
            TidalClient.Track first = movement(1), second = movement(2);
            first.payload.put("year", "2014").put("label", "DG");
            second.payload.put(field, "different");
            ClassicalMeta.Catalogue cat = ClassicalMeta.buildCatalogueFromClassicalTracks(Arrays.asList(first, second));
            ClassicalMeta.PerformanceEntry take = cat.works.get(0).performances.get(0);
            assertEquals("", take.label);
            assertEquals("", take.year);
            assertNull(dir.match(take));
            assertTrue(new ClassicalRelease.Index(cat, dir).byLabel.isEmpty());
            assertEquals("DG", first.payload.getString("label"));
        }
    }

    @Test public void splitsVerifiedNamesakesWithoutChangingTheWorkKeyOrUnrelatedRecordingKeys() throws Exception {
        ClassicalRelease.Directory dir = directory(entry("early", ARTIST).put("yearTag", "-")
                        .put("titleMarker", "(Recorded 197"),
                entry("later", ARTIST).put("yearTag", "2014").put("recorded", "1961–1962"));
        TidalClient.Track early = movement(1), later = movement(2), unverified = movement(3);
        early.payload.put("orig_title", early.title + " (Recorded 1976)");
        later.payload.put("year", "2014");
        ClassicalMeta.Catalogue single = ClassicalMeta.buildCatalogueFromClassicalTracks(
                Collections.singletonList(early), dir);
        assertEquals(LocalLibrary.groupFor(early, 1).key, single.albums.get(0).key);
        ClassicalMeta.WorkEntry original = single.works.get(0);
        assertEquals(ALBUM.toLowerCase(java.util.Locale.ROOT), original.performances.get(0).key);

        ClassicalMeta.Catalogue cat = ClassicalMeta.buildCatalogueFromClassicalTracks(
                Arrays.asList(later, early, unverified), dir);
        assertEquals(1, cat.works.size());
        assertEquals(original.key, cat.works.get(0).key);
        assertEquals(3, cat.works.get(0).performances.size());
        assertEquals(3, cat.albums.size());
        for (LocalLibrary.LocalGroup album : cat.albums) {
            assertEquals(ALBUM, album.label);
            assertTrue(ClassicalRelease.splitAlbum(album.key));
            assertEquals(1, album.members.size());
        }
        for (ClassicalMeta.PerformanceEntry take : cat.works.get(0).performances) {
            assertEquals(ALBUM, take.album);
            assertEquals(1, take.tracks.size());
            if (take.sample() == unverified) assertNull(dir.match(take));
            else assertEquals(take.sample() == early ? "early" : "later", dir.match(take).id);
        }
        assertEquals(2, new ClassicalRelease.Index(cat, dir).byLabel.get("DG").size());
    }

    @Test public void keepsRehearsalFlagAfterSplittingAndRefusesToInferFromOneEdition() throws Exception {
        ClassicalRelease.Directory dir = directory(entry("a", ARTIST), entry("b", "Other"));
        TidalClient.Track first = movement(1);
        TidalClient.Track unknown = track(2, first.title, "Unknown", ALBUM);
        assertTrue(dir.editionSuffixes(Arrays.asList(first, unknown)).isEmpty());
        TidalClient.Track other = track(3, first.title + " (Rehearsal)", "Other", ALBUM);
        ClassicalMeta.Catalogue cat = ClassicalMeta.buildCatalogueFromClassicalTracks(Arrays.asList(first, other), dir);
        assertEquals(2, cat.albums.size());
        boolean found = false;
        for (ClassicalMeta.WorkEntry work : cat.works) {
            for (ClassicalMeta.PerformanceEntry take : work.performances) {
                if (take.sample() == other) {
                    found = true;
                    assertTrue(take.rehearsal());
                    assertEquals("b", dir.match(take).id);
                }
            }
        }
        assertTrue(found);
    }

    @Test public void acceptsOnlySecurePublicSourceLinks() throws Exception {
        TidalClient.Track track = movement(1);
        for (String address : new String[]{"javascript:alert(1)", "https://user@example.org", "http://example.org"}) {
            assertNull(directory(entry("a", ARTIST).put("source", address)).match(track));
            assertEquals("", directory(entry("a", ARTIST).put("recordedSource", address)).match(track).recordedSource);
        }
    }
}
