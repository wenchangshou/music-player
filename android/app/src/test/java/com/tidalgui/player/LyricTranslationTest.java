package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.junit.Test;

public class LyricTranslationTest {
    private static final String ENGLISH = "[ti:Yesterday]\n[00:01.00]作词：Lennon\n[00:05.34]Yesterday, all my troubles seemed so far away\n"
            + "[00:11.00]Now it looks as though they're here to stay\n[00:16.00]Oh, I believe in yesterday\n[00:22.00]Suddenly\n";

    @Test public void foreignLyricsNeedATranslation() {
        assertTrue(LyricTranslation.needs(ENGLISH));
        assertTrue(LyricTranslation.foreign("君の名は"));
        assertTrue(LyricTranslation.foreign("사랑해"));
        assertFalse(LyricTranslation.foreign("故事的小黄花"));
        assertFalse(LyricTranslation.needs("[00:01.00]故事的小黄花\n[00:05.00]从出生那年就飘着\n[00:09.00]童年的荡秋千\n[00:13.00]随记忆一直晃到现在\n"));
    }

    @Test public void alreadyBilingualLyricsAreLeftAlone() {
        String both = ENGLISH.replace("[00:05.34]Yesterday, all my troubles seemed so far away\n",
                "[00:05.34]Yesterday, all my troubles seemed so far away\n[00:05.34]昨天，烦恼似乎遥不可及\n")
                .replace("[00:11.00]Now it looks as though they're here to stay\n",
                        "[00:11.00]Now it looks as though they're here to stay\n[00:11.00]如今它们似乎不肯离去\n");
        assertFalse(LyricTranslation.needs(both));
    }

    @Test public void translationGoesUnderEachLineOnItsTimestamp() {
        Map<String, String> zh = new HashMap<>();
        zh.put(LyricTranslation.key("Oh, I believe in yesterday"), "哦，我相信昨天");
        zh.put(LyricTranslation.key("Suddenly"), "突然间");
        String out = LyricTranslation.apply(ENGLISH, zh);
        assertTrue(out, out.contains("[00:16.00]Oh, I believe in yesterday\n[00:16.00]哦，我相信昨天\n"));
        assertTrue(out.contains("[00:22.00]Suddenly\n[00:22.00]突然间\n"));
        assertFalse("credits are not translated", out.contains("[00:01.00]作词：Lennon\n[00:01.00]"));
    }
}
