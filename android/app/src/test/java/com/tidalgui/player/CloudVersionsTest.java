package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class CloudVersionsTest {
    private static JSONObject recording(long id, String album, String label) throws Exception {
        return new JSONObject().put("id", id).put("title", "Synthetic").put("artist", "Fixture")
                .put("album", album).put("duration", 40).put("versionLabel", label);
    }

    private static JSONObject profile(long preferred) throws Exception {
        return new JSONObject().put("versionGroups", new JSONArray().put(
                new JSONObject().put("ids", new JSONArray("[-2,-1]")).put("preferredId", preferred)));
    }

    @Test public void readAndWriteAreSeparateAndOnlyNegativeServerIdsAreAllowed() throws Exception {
        JSONObject read = CloudVersions.request(-1, null);
        assertEquals("library", read.getString("op"));
        assertEquals("track-versions", read.getString("action"));
        assertFalse(read.has("preferred"));
        JSONObject write = CloudVersions.request(-2, true);
        assertEquals("preferred-version", write.getString("action"));
        assertEquals(-2, write.getLong("id"));
        assertTrue(write.getBoolean("preferred"));
        JSONObject clear = CloudVersions.request(-2, false);
        assertFalse(clear.getBoolean("preferred"));
        assertEquals(-2, clear.getLong("id"));
        assertThrows(IllegalArgumentException.class, () -> CloudVersions.request(0, true));
        assertThrows(IllegalArgumentException.class, () -> CloudVersions.request(42, null));
    }

    @Test public void pickerKeepsServerOrderAndExplicitSelectionSeparateFromPreference() throws Exception {
        JSONObject reply = new JSONObject().put("preferredId", -1).put("tracks", new JSONArray()
                .put(recording(-2, "Edition B", "24 bit")).put(recording(-1, "Edition A", "16 bit"))
                .put(recording(-2, "Edition B", "duplicate")).put(recording(55, "Unrelated", "")));
        CloudVersions.Group group = new CloudVersions.Group(reply, -2, null);
        assertEquals(-1, group.preferredId);
        assertEquals(2, group.choices.size());
        assertEquals("24 bit", group.choices.get(0).label);
        assertEquals(-2, group.choices.get(0).track.id);
        assertEquals("Edition B", group.choices.get(0).track.album);
        assertTrue(CloudPersonal.cloudTrack(group.choices.get(1).track));
        assertThrows(IOException.class, () -> new CloudVersions.Group(reply, -3, null));
        assertThrows(IOException.class, () -> new CloudVersions.Group(reply.put("preferredId", -7), -2, null));
    }

    @Test public void badgesOnlyIdentifyCloudVersionsInTheCurrentOrigin() throws Exception {
        CloudVersionSearch versions = CloudVersions.snapshot(profile(-2));
        assertNull(CloudVersions.snapshot(new JSONObject()));
        JSONObject song = recording(-2, "Edition B", "24 bit");
        assertEquals("", CloudVersions.badge(versions, new TidalClient.Track(song)));
        assertEquals("", CloudVersions.badge(versions, new TidalClient.Track(song.put(
                "webdav_url", "https://other.invalid/api/stream/-2"))));
        assertEquals("2 个版本 · 偏爱", CloudVersions.badge(versions, CloudPersonal.fromServer(song)));
        assertEquals("2 个版本", CloudVersions.badge(versions, CloudPersonal.fromServer(song.put("id", -1))));
        assertEquals("", CloudVersions.badge(versions, CloudPersonal.fromServer(song.put("id", -3))));
        assertEquals("", CloudVersions.badge(null, CloudPersonal.fromServer(song.put("id", -2))));
    }

    @Test public void suggestionsAvoidQueuedSiblingsAndCanFallBackWhenThePreferredEditionIsPaused() throws Exception {
        CloudVersionSearch versions = CloudVersions.snapshot(profile(-1));
        CloudPersonal.Feedback feedback = new CloudPersonal.Feedback(new JSONObject()
                .put("snoozedUntil", new JSONObject().put("-1", 200L)));
        TidalClient.Track a = CloudPersonal.fromServer(recording(-1, "Edition A", ""));
        TidalClient.Track b = CloudPersonal.fromServer(recording(-2, "Edition B", ""));
        TidalClient.Track other = CloudPersonal.fromServer(recording(-3, "Concert", ""));
        List<TidalClient.Track> songs = Arrays.asList(a, b, other);
        assertEquals(Arrays.asList(b, other), CloudVersions.recommendations(versions, feedback, songs,
                Collections.emptySet(), 199));
        assertEquals(Arrays.asList(a, other), CloudVersions.recommendations(versions, feedback, songs,
                Collections.emptySet(), 200));
        assertEquals(Collections.singletonList(other), CloudVersions.recommendations(versions, feedback, songs,
                Collections.singleton(-2L), 200));
        assertEquals(songs, CloudVersions.recommendations(null, feedback, songs, Collections.emptySet(), 200));
        assertEquals(3, songs.size());
    }
}
