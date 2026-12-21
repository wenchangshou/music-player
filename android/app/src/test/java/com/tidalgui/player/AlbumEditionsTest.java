package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;

public final class AlbumEditionsTest {
    private static TidalClient.Collection tidalAlbum(String id, String title, String version, String artist,
                                                     String date, String audioQuality, String[] tags,
                                                     String[] modes, int tracks, boolean explicit) throws Exception {
        JSONObject data = new JSONObject()
                .put("id", id)
                .put("title", title)
                .put("releaseDate", date)
                .put("artist", new JSONObject().put("name", artist))
                .put("audioQuality", audioQuality)
                .put("numberOfTracks", tracks)
                .put("explicit", explicit);
        if (version != null) data.put("version", version);
        if (tags != null) {
            JSONArray a = new JSONArray();
            for (String t : tags) a.put(t);
            data.put("mediaMetadata", new JSONObject().put("tags", a));
        }
        if (modes != null) {
            JSONArray a = new JSONArray();
            for (String m : modes) a.put(m);
            data.put("audioModes", a);
        }
        return new TidalClient.Collection(data, TidalClient.Collection.Kind.ALBUM);
    }

    @Test
    public void collapsesLowHighMaxAtmosIntoOneAlbumAndPreservesDistinctReleases() throws Exception {
        List<TidalClient.Collection> raw = Arrays.asList(
                tidalAlbum("103", "Random Access Memories", null, "Daft Punk", "2013-05-17", "HIGH", null, null, 13, false),
                tidalAlbum("102", "Random Access Memories", null, "Daft Punk", "2013-05-17", "LOSSLESS", new String[]{"LOSSLESS"}, null, 13, false),
                tidalAlbum("101", "Random Access Memories", null, "Daft Punk", "2013-05-17", "HI_RES_LOSSLESS", new String[]{"HIRES_LOSSLESS", "LOSSLESS"}, null, 13, false),
                tidalAlbum("104", "Random Access Memories (Dolby Atmos)", null, "Daft Punk", "2013-05-17", "", null, new String[]{"DOLBY_ATMOS"}, 13, false),
                tidalAlbum("201", "Random Access Memories (Deluxe Edition)", null, "Daft Punk", "2013-05-17", "LOSSLESS", new String[]{"LOSSLESS"}, null, 16, false),
                tidalAlbum("202", "Random Access Memories (Live)", null, "Daft Punk", "2013-05-17", "LOSSLESS", new String[]{"LOSSLESS"}, null, 13, false)
        );
        List<TidalClient.Collection> out = AlbumEditions.collapse(raw);
        assertEquals(3, out.size());
        TidalClient.Collection main = out.get(0);
        assertEquals("101", main.id);
        assertEquals("Max", main.qualityLabel);
        assertEquals(4, main.editions.size());
        assertEquals("Max / High / Low / Dolby Atmos", main.specSummary);
        assertEquals("101", AlbumEditions.pickForStrategy(main, AlbumEditions.STRATEGY_MAX).id);
        assertEquals("102", AlbumEditions.pickForStrategy(main, AlbumEditions.STRATEGY_HIGH).id);
        assertEquals("103", AlbumEditions.pickForStrategy(main, AlbumEditions.STRATEGY_LOW).id);
        assertEquals("201", out.get(1).id);
        assertEquals("202", out.get(2).id);
    }

    @Test
    public void collapsesQobuzResolutionsByBitDepthAndSampleRate() throws Exception {
        JSONArray items = new JSONArray()
                .put(new JSONObject().put("id", "cd1").put("title", "Kind of Blue")
                        .put("artist", new JSONObject().put("name", "Miles Davis"))
                        .put("release_date_original", "1959-08-17")
                        .put("maximum_bit_depth", 16).put("maximum_sampling_rate", 44.1).put("tracks_count", 5))
                .put(new JSONObject().put("id", "hr96").put("title", "Kind of Blue")
                        .put("artist", new JSONObject().put("name", "Miles Davis"))
                        .put("release_date_original", "1959-08-17")
                        .put("maximum_bit_depth", 24).put("maximum_sampling_rate", 96.0).put("hires", true).put("tracks_count", 5))
                .put(new JSONObject().put("id", "hr192").put("title", "Kind of Blue")
                        .put("artist", new JSONObject().put("name", "Miles Davis"))
                        .put("release_date_original", "1959-08-17")
                        .put("maximum_bit_depth", 24).put("maximum_sampling_rate", 192.0).put("hires", true).put("tracks_count", 5));
        List<TidalClient.Collection> out = QobuzClient.collections(items, TidalClient.Collection.Kind.ALBUM);
        assertEquals(1, out.size());
        assertEquals("qobuz:hr192", out.get(0).id);
        assertEquals(3, out.get(0).editions.size());
        assertEquals("Hi-Res 24/192k", out.get(0).editions.get(0).qualityLabel);
        assertEquals("Hi-Res 24/96k", out.get(0).editions.get(1).qualityLabel);
        assertEquals("CD 16/44.1k", out.get(0).editions.get(2).qualityLabel);
    }
}
