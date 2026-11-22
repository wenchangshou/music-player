package com.tidalgui.player;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** 网易云翻译歌词按同一时间贴到原文下面。 */
public class NeteaseLyricsTest {
    @Test public void translationSharesTheOriginalTimestamp() {
        String original = "[00:18.00]hello\n[00:22.50]world";
        String translated = "[00:18.000]你好\n[00:22.500]世界";
        assertEquals("[00:18.00]hello\n[00:18.00]你好\n[00:22.50]world\n[00:22.50]世界",
                NeteaseClient.withTranslation(original, translated));
    }

    @Test public void repeatedChorusKeepsBothTimes() {
        String original = "[00:01.00][01:10.00]hello";
        String translated = "[00:01.000]你好";
        assertEquals("[00:01.00][01:10.00]hello\n[00:01.00][01:10.00]你好",
                NeteaseClient.withTranslation(original, translated));
    }

    @Test public void missingOrIdenticalTranslationStaysOriginal() {
        String original = "[00:01.00]hello\n[ar:歌手]";
        assertEquals(original, NeteaseClient.withTranslation(original, ""));
        assertEquals(original, NeteaseClient.withTranslation(original, null));
        assertEquals(original, NeteaseClient.withTranslation(original, "[00:01.00]hello"));
        assertEquals(original, NeteaseClient.withTranslation(original, "[00:09.00]落单的翻译"));
    }
}
