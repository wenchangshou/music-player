package com.tidalgui.player;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

public class ClassicalPerformerProfileTest {
    private static TidalClient.Track track(long id, String composer, String title, String album,
                                            String soloist, String conductor, String ensemble) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id).put("title", title)
                .put("composer", composer).put("conductor", conductor).put("ensemble", ensemble)
                .put("artist", new JSONObject().put("name", soloist))
                .put("album", new JSONObject().put("title", album)));
    }

    @Test public void collaboratorsMustShareAnEditionAndTappingOneSelectsThatExactRecording() throws Exception {
        String concerto = "Piano Concerto No. 20, K. 466: ";
        TidalClient.Track a = track(-1, "Mozart", concerto + "I. Allegro", "A", "Soloist", "First", "Ensemble A");
        TidalClient.Track a2 = track(-2, "Mozart", concerto + "II. Andante", "A", "Soloist", "First", "Ensemble A");
        TidalClient.Track b = track(-3, "Mozart", concerto + "I. Allegro", "B", "Soloist", "Second", "Ensemble B");
        TidalClient.Track unrelated = track(-4, "Mozart", concerto + "I. Allegro", "C", "Other", "Third", "Ensemble C");
        TidalClient.Track d = track(-5, "Beethoven", "Violin Concerto, Op. 61: I. Allegro", "B", "Soloist", "Second", "");
        ClassicalMeta.Catalogue cat = ClassicalMeta.buildCatalogueFromClassicalTracks(Arrays.asList(a, a2, b, unrelated, d));
        ClassicalMeta.PerformerEntry soloist = cat.performerByKey.get("soloist");
        ClassicalPerformerProfile profile = new ClassicalPerformerProfile(soloist);
        assertEquals(3, profile.recordingCount);
        assertEquals(4, profile.partners.size());
        assertEquals(2, profile.composers.size());
        assertEquals("mozart", profile.composers.get(0).key);
        assertEquals(2, profile.composers.get(0).recordings.size());
        ClassicalPerformerProfile.Group joint = profile.partners.get(0);
        assertSame(cat.performerByKey.get("second"), joint.partner);
        assertEquals(2, joint.recordings.size());
        assertSame(b, joint.recordings.get(0).performance.sample());
        assertSame(d, joint.recordings.get(1).performance.sample());
        for (ClassicalPerformerProfile.Group partner : profile.partners) {
            assertFalse(Arrays.asList("soloist", "other", "third", "ensemble c").contains(partner.key));
        }
        ClassicalMeta.WorkEntry work = joint.recordings.get(0).work;
        assertSame(a, work.recordingBy(soloist.key).sample());
        assertSame(b, ClassicalPerformerProfile.selected(work, soloist.key, b.id).sample());
        assertSame(a, ClassicalPerformerProfile.selected(work, soloist.key, unrelated.id).sample());
        assertSame(a, ClassicalPerformerProfile.selected(work, soloist.key, null).sample());
        assertSame(a, work.primaryTracks().get(0));
        assertNull(ClassicalPerformerProfile.selected(work, null, b.id));

        ClassicalPerformerProfile orchestra = new ClassicalPerformerProfile(cat.performerByKey.get("ensemble b"));
        assertEquals(1, orchestra.recordingCount);
        assertEquals(2, orchestra.partners.size());
        for (ClassicalPerformerProfile.Group partner : orchestra.partners) {
            assertSame(b, partner.recordings.get(0).performance.sample());
        }
    }

    @Test public void repeatedCreditAndDuplicateTrackSetDoNotInflateCounts() throws Exception {
        ClassicalMeta.PerformerEntry conductor = new ClassicalMeta.PerformerEntry("one", "One", "指挥");
        ClassicalMeta.PerformerEntry ensemble = new ClassicalMeta.PerformerEntry("two", "Two", "乐团");
        TidalClient.Track one = track(-1, "", "I. Allegro", "A", "", "", "");
        TidalClient.Track two = track(-2, "", "II. Largo", "A", "", "", "");
        for (int i = 0; i < 2; i++) {
            ClassicalMeta.WorkEntry work = new ClassicalMeta.WorkEntry("work" + i, "Movement", "other_classical", "其他古典作品");
            ClassicalMeta.PerformanceEntry performance = new ClassicalMeta.PerformanceEntry("p", "A", "", "", "", 0, 0);
            performance.contributors.addAll(Arrays.asList(conductor, ensemble, ensemble));
            performance.tracks.addAll(Arrays.asList(one, two));
            if (i == 1) Collections.reverse(performance.tracks);
            work.performances.add(performance);
            conductor.works.add(work);
        }
        ClassicalPerformerProfile profile = new ClassicalPerformerProfile(conductor);
        assertEquals(1, profile.recordingCount);
        assertTrue(profile.composers.isEmpty());
        assertEquals(1, profile.partners.size());
        assertSame(ensemble, profile.partners.get(0).partner);
        assertEquals(1, profile.partners.get(0).recordings.size());
    }

    @Test public void uncreditedWorkAndSoloRecordingNeverCreatePartners() throws Exception {
        TidalClient.Track solo = track(-1, "Bach", "Goldberg Variations, BWV 988: Aria", "Album", "Alone", "", "");
        ClassicalMeta.Catalogue cat = ClassicalMeta.buildCatalogueFromClassicalTracks(Collections.singletonList(solo));
        ClassicalPerformerProfile profile = new ClassicalPerformerProfile(cat.performerByKey.get("alone"));
        assertEquals(1, profile.recordingCount);
        assertTrue(profile.partners.isEmpty());
        assertEquals("bach", profile.composers.get(0).key);

        ClassicalMeta.PerformerEntry unrelated = new ClassicalMeta.PerformerEntry("absent", "Absent", "演绎");
        unrelated.works.addAll(cat.works);
        profile = new ClassicalPerformerProfile(unrelated);
        assertEquals(0, profile.recordingCount);
        assertTrue(profile.partners.isEmpty());
        assertTrue(profile.composers.isEmpty());
    }
}
