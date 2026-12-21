package com.tidalgui.player;

import static org.junit.Assert.*;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class SearchPinyinTest {
    private static TidalClient.Track song(long id, String alias) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id).put("title", "青花瓷")
                .put("artist", new JSONObject().put("name", "周杰伦"))
                .put("album", new JSONObject().put("title", "Album").put("id", 1))
                .put("orig_album", "Dvořák").put("pinyin", alias));
    }

    @Test public void aliasesFromServerRemainSearchableWithoutAndroidIcu() throws Exception {
        String key = LocalLibrary.mobileSearchKey(song(-1, "QINGHUACI qhc ZhouJieLun zjl"), false);
        for (String token : Arrays.asList("青花瓷", "周杰伦", "qinghuaci", "qhc", "zhoujielun", "zjl", "dvorak")) {
            assertTrue(token, key.contains(token));
        }
    }

    @Test public void albumAndArtistKeysRespectSeparateGroupLifetimes() throws Exception {
        TidalClient.Track first = song(-1, "firstalias");
        TidalClient.Track replacement = song(-1, "nextalias");
        for (int category : new int[]{1, 3}) {
            List<LocalLibrary.LocalGroup> old = group(first, category);
            List<LocalLibrary.LocalGroup> updated = group(replacement, category);
            assertEquals(old, LocalLibrary.matchingGroups(old, "FIRSTALIAS"));
            assertEquals(old, LocalLibrary.matchingGroups(old, "firstali"));
            assertTrue(LocalLibrary.matchingGroups(updated, "firstali").isEmpty());
            assertEquals(updated, LocalLibrary.matchingGroups(updated, "nextalias"));
        }
        List<LocalLibrary.LocalGroup> album = group(first, 1);
        assertEquals(album, LocalLibrary.matchingGroups(album, "Dvořák FIRSTALIAS"));
        assertTrue(LocalLibrary.matchingGroups(album, "Dvorak missing").isEmpty());
    }

    private static List<LocalLibrary.LocalGroup> group(TidalClient.Track track, int category) {
        LocalLibrary.LocalGroup group = LocalLibrary.groupFor(track, category);
        group.members.add(track);
        return Collections.singletonList(group);
    }

    @Test public void foldedLabelsAndSymbolsKeepOriginalMeaning() {
        assertTrue(SearchPinyin.hasHan("A中文"));
        assertFalse(SearchPinyin.hasHan("Édith Piaf"));
        assertEquals("dvorak", LocalLibrary.searchLabel("Ｄvořák"));
        assertEquals("100% _mix", LocalLibrary.searchLabel("100% _MIX"));
    }
}
