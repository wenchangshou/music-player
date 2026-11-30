package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.List;

public class QobuzClientTest {
    @Test public void idsDoNotCollideWithOtherSources() throws Exception {
        long id = QobuzClient.catalogueId(59954169);
        assertTrue(QobuzClient.owns(id));
        assertFalse(NeteaseClient.owns(id));
        assertFalse(QobuzClient.owns(NeteaseClient.catalogueId(59954169)));
        assertFalse(QobuzClient.owns(59954169));
        assertEquals(59954169, QobuzClient.nativeId(id));
        assertTrue("web remote must get the id back exactly", id <= (1L << 53) - 1);
        long legacy = (1L << 53) + 59954169;
        assertTrue(QobuzClient.owns(legacy));
        assertEquals(59954169, QobuzClient.nativeId(legacy));
    }

    @Test public void mapsAlbumTracks() throws Exception {
        JSONObject album = new JSONObject().put("id", "0634904032432").put("title", "OK Computer")
                .put("release_date_original", "1997-05-21")
                .put("artist", new JSONObject().put("name", "Radiohead"))
                .put("image", new JSONObject().put("large", "https://static.qobuz.com/images/covers/32/24/0634904032432_600.jpg"));
        JSONArray items = new JSONArray().put(new JSONObject().put("id", 5966783).put("title", "Paranoid Android")
                .put("version", "Remastered").put("duration", 383).put("track_number", 2).put("media_number", 1)
                .put("maximum_bit_depth", 24).put("maximum_sampling_rate", 96.0).put("hires", true)
                .put("performer", new JSONObject().put("name", "Radiohead")));
        List<TidalClient.Track> tracks = QobuzClient.tracks(items, album);
        TidalClient.Track t = tracks.get(0);
        assertTrue(t.isQobuz());
        assertFalse(t.needsTidal());
        assertEquals("Paranoid Android (Remastered)", t.title);
        assertEquals("Radiohead", t.artist);
        assertEquals("OK Computer", t.album);
        assertTrue(t.cover.endsWith("_600.jpg"));
        assertEquals(96000, t.payload.getInt("sampleRate"));
        assertEquals("1997", t.payload.getString("year"));
        assertEquals("0634904032432", t.payload.getString("qobuz_album"));
    }

    @Test public void mapsClassicalWorkAndRolesFromQobuz() throws Exception {
        JSONObject album = new JSONObject().put("id", "0028947905103").put("title", "Beethoven: Symphonies")
                .put("release_date_original", "1963-10-01")
                .put("label", new JSONObject().put("name", "Deutsche Grammophon"))
                .put("genre", new JSONObject().put("name", "Classical"));
        JSONArray items = new JSONArray().put(new JSONObject().put("id", 987654).put("title", "I. Allegro con brio")
                .put("work", "Symphony No. 5 in C minor, Op. 67")
                .put("composer", new JSONObject().put("name", "Ludwig van Beethoven"))
                .put("performers", "Herbert von Karajan, Conductor - Berliner Philharmoniker, Orchestra")
                .put("duration", 445).put("track_number", 1).put("media_number", 1)
                .put("maximum_bit_depth", 24).put("maximum_sampling_rate", 96.0).put("hires", true)
                .put("performer", new JSONObject().put("name", "Berliner Philharmoniker")));
        TidalClient.Track t = QobuzClient.tracks(items, album).get(0);
        assertEquals("Symphony No. 5 in C minor, Op. 67: I. Allegro con brio", t.title);
        assertEquals("Symphony No. 5 in C minor, Op. 67", t.payload.getString("work"));
        assertEquals("I. Allegro con brio", t.payload.getString("part"));
        assertEquals("Ludwig van Beethoven", t.payload.getString("composer"));
        assertEquals("Herbert von Karajan", t.payload.getString("conductor"));
        assertEquals("Berliner Philharmoniker", t.payload.getString("ensemble"));
        assertEquals("Deutsche Grammophon", t.payload.getString("label"));
    }

    @Test public void mapsCollections() throws Exception {
        JSONArray albums = new JSONArray().put(new JSONObject().put("id", "abc123").put("title", "Kind of Blue")
                .put("release_date_original", "1959-08-17").put("artist", new JSONObject().put("name", "Miles Davis"))
                .put("image", new JSONObject().put("large", "https://x/y_230.jpg")));
        TidalClient.Collection c = QobuzClient.collections(albums, TidalClient.Collection.Kind.ALBUM).get(0);
        assertEquals("qobuz:abc123", c.id);
        assertTrue(c.isQobuz());
        assertFalse(c.isNetease());
        assertEquals("Miles Davis · 1959", c.subtitle);
        assertEquals("https://x/y_600.jpg", c.cover);
        JSONArray artists = new JSONArray().put(new JSONObject().put("id", 42).put("name", "Bill Evans"));
        TidalClient.Collection a = QobuzClient.collections(artists, TidalClient.Collection.Kind.ARTIST).get(0);
        assertEquals("qobuz:42", a.id);
        assertEquals("abc123", QobuzClient.nativeCollection(c.id));
    }

    @Test public void signsLikeTheWebPlayer() {
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", QobuzClient.md5(""));
        assertEquals(27, QobuzClient.formatFor(DownloadTasks.HIGHEST));
        assertEquals(6, QobuzClient.formatFor(0));
        assertEquals(27, QobuzClient.formatFor(3));
        assertEquals(5, QobuzClient.formatFor(1));
    }

    @Test public void explainsBlockedNetwork() {
        assertTrue(QobuzClient.error(403, "<HTML><TITLE>Access Denied</TITLE>").getMessage().contains("出口 IP"));
        assertTrue(QobuzClient.error(401, "{\"message\":\"Invalid credentials\"}").getMessage().contains("Invalid credentials"));
    }

    @Test public void readsTheSignInRedirect() {
        assertEquals(null, QobuzClient.oauthCode("https://www.qobuz.com/signin/oauth?ext_app_id=1"));
        assertEquals(null, QobuzClient.oauthCode("https://play.qobuz.com/discover"));
        assertEquals(null, QobuzClient.oauthCode("https://play.qobuz.com.evil.example/discover?code_autorisation=x"));
        assertEquals("ab+c=", QobuzClient.oauthCode("https://play.qobuz.com/discover?lang=fr&code_autorisation=ab%2Bc%3D#x"));
    }
}
