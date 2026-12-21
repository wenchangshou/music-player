package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;

import static org.junit.Assert.*;

public class ClassicalArtistTest {
    private static JSONObject profile(String id, String name, String latin, String role, String... aliases) throws Exception {
        return new JSONObject().put("id", id).put("name", name).put("latin", latin)
                .put("role", role).put("aliases", new JSONArray(aliases));
    }

    private static ClassicalMeta.PerformerEntry credit(String key, String display) {
        return new ClassicalMeta.PerformerEntry(key, display, "演绎");
    }

    @Test public void identifiesFullNamesAndExplicitAliasesWithoutRewritingLibraryKeys() throws Exception {
        JSONObject row = profile("yoyo_ma", "马友友", "Yo-Yo Ma", "大提琴", "馬友友", "Ma, Yo-Yo");
        ClassicalArtist.Directory directory = ClassicalArtist.Directory.parse(new JSONArray().put(row).toString());
        ClassicalMeta.PerformerEntry performer = credit("ma, yo-yo", "Local display name");
        ClassicalArtist person = directory.find(performer);
        assertEquals("ma, yo-yo", performer.key);
        assertEquals("Local display name", performer.name);
        assertEquals("大提琴", person.role);
        assertSame(person, directory.find(credit("unknown", "Yo Yo Ma")));
        assertSame(person, directory.find(credit("unknown", "马友友")));
        assertSame(person, directory.find(credit("馬友友", "Unknown")));
        assertTrue(person.matchesToken("友友"));
        assertTrue(person.matchesToken("yoyo"));
        assertFalse(person.matchesToken(""));
        assertNull(directory.find(credit("ma", "Ma")));
        assertNull(directory.find(credit("yo-yo ma & guests", "Yo-Yo Ma & Guests")));
        assertTrue(person.imagePath.isEmpty());
    }

    @Test public void rejectsAmbiguousAliasesAndDisagreeingFullNames() throws Exception {
        JSONArray data = new JSONArray()
                .put(profile("first", "甲", "Éva Test", "钢琴", "Shared"))
                .put(profile("second", "乙", "Eva Other", "指挥", "Shared"));
        ClassicalArtist.Directory directory = ClassicalArtist.Directory.parse(data.toString());
        assertNull(directory.find(credit("shared", "Shared")));
        assertNull(directory.find(credit("eva test", "乙")));
        assertEquals("first", directory.find(credit("eva test", "ÉVA TEST")).id);
        assertNull(directory.find(credit("unknown", "未收录")));
    }

    @Test public void orchestraRetainsHallCaptionLicenseAndPngFormat() throws Exception {
        JSONObject image = new JSONObject().put("ext", "png").put("subject", "音乐厅")
                .put("credit", "摄影者，2005").put("license", "CC BY-SA 3.0")
                .put("url", "https://commons.wikimedia.org/wiki/File:Example.png")
                .put("licenseUrl", "https://creativecommons.org/licenses/by-sa/3.0/").put("position", 22);
        JSONObject row = profile("example_orchestra", "示例乐团", "Example Orchestra", "乐团", "Example Ensemble")
                .put("image", image).put("years", "1882 年成立").put("origin", "德国")
                .put("bio", "乐团介绍").put("listen", "关注声部交接").put("source", "https://example.org/history");
        ClassicalArtist artist = ClassicalArtist.Directory.parse(new JSONArray().put(row).toString())
                .find(credit("example ensemble", "Example Ensemble"));
        assertTrue(artist.orchestra());
        assertEquals("1882 年成立", artist.years);
        assertEquals("乐团介绍", artist.bio);
        assertEquals("关注声部交接", artist.listen);
        assertEquals("classical/portraits/artist_example_orchestra.png", artist.imagePath);
        assertEquals("音乐厅", artist.subject);
        assertEquals(22, artist.position);
        assertEquals("摄影者，2005", artist.credit);
        assertEquals("CC BY-SA 3.0", artist.license);
        assertEquals(image.getString("url"), artist.imageSource);
        assertEquals(image.getString("licenseUrl"), artist.licenseUrl);
        assertEquals(row.getString("source"), artist.source);
    }

    @Test public void defaultsToJpegAndRejectsNonWebLinks() throws Exception {
        JSONObject row = profile("violinist", "甲", "First", "小提琴").put("source", "file:///tmp/test")
                .put("image", new JSONObject().put("position", 180).put("url", "content://images/1")
                        .put("licenseUrl", "invalid"));
        ClassicalArtist artist = ClassicalArtist.Directory.parse(new JSONArray().put(row).toString())
                .find(credit("first", "First"));
        assertEquals("classical/portraits/artist_violinist.jpg", artist.imagePath);
        assertEquals(100, artist.position);
        assertTrue(artist.source.isEmpty());
        assertTrue(artist.imageSource.isEmpty());
        assertTrue(artist.licenseUrl.isEmpty());
    }

    @Test public void composerCreditsAreOptionalAndPreserveExistingPortraitPositions() throws Exception {
        JSONObject row = new JSONObject().put("key", "composer").put("name", "作曲家").put("portraitY", 38);
        ClassicalGuide.Composer plain = new ClassicalGuide.Composer(row);
        assertEquals(38, plain.portraitY);
        assertTrue(plain.source.isEmpty());
        assertTrue(plain.imageSource.isEmpty());
        assertTrue(plain.licenseUrl.isEmpty());
        row.put("source", "https://example.org/composer").put("image", new JSONObject()
                .put("url", "https://commons.wikimedia.org/wiki/File:Example.jpg")
                .put("position", 16).put("credit", "作者").put("license", "CC BY 4.0")
                .put("licenseUrl", "https://creativecommons.org/licenses/by/4.0/"));
        ClassicalGuide.Composer composer = new ClassicalGuide.Composer(row);
        assertEquals(16, composer.portraitY);
        assertEquals("https://example.org/composer", composer.source);
        assertEquals("作者", composer.imageCredit);
        assertEquals("CC BY 4.0", composer.imageLicense);
        assertEquals("https://commons.wikimedia.org/wiki/File:Example.jpg", composer.imageSource);
        assertEquals("https://creativecommons.org/licenses/by/4.0/", composer.licenseUrl);
    }

    @Test public void bundledProfilesMatchTheirLibraryAliasesAndIncludeAttributionForLocalImages() throws Exception {
        File assets = new File("src/main/assets");
        String json;
        try (FileInputStream input = new FileInputStream(new File(assets, "classical/artists.json"))) {
            json = TidalClient.readText(input, 2 * 1024 * 1024);
        }
        JSONArray entries = new JSONArray(json);
        assertTrue(entries.length() > 0);
        ClassicalArtist.Directory directory = ClassicalArtist.Directory.parse(json);
        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.getJSONObject(i);
            String id = item.getString("id");
            ClassicalArtist profile = directory.find(credit(item.getString("latin"), item.getString("name")));
            assertNotNull(id, profile);
            assertEquals(id, profile.id);
            assertFalse(id, profile.source.isEmpty());
            assertFalse(id, profile.bio.isEmpty());
            assertFalse(id, profile.listen.isEmpty());
            JSONObject pick = item.optJSONObject("pick");
            if (pick != null) {
                assertNotNull(id, profile.pick);
                assertEquals(pick.getString("workKey"), profile.pick.workKey);
                assertEquals(pick.getString("title"), profile.pick.title);
                assertEquals(pick.optInt("movements"), profile.pick.movements);
            }
            JSONArray aliases = item.optJSONArray("aliases");
            for (int j = 0; aliases != null && j < aliases.length(); j++) {
                String alias = aliases.getString(j);
                assertSame(alias, profile, directory.find(credit(alias, alias)));
            }
            if (item.optJSONObject("image") == null) continue;
            assertTrue(id, new File(assets, profile.imagePath).isFile());
            assertFalse(id, profile.credit.isEmpty());
            assertFalse(id, profile.imageSource.isEmpty());
            assertFalse(id, profile.license.isEmpty());
            assertFalse(id, profile.licenseUrl.isEmpty());
        }
    }
}
