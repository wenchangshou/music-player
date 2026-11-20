package com.tidalgui.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class ListeningGuideTest {
    private static TidalClient.Track track(String title, String album, String genre) throws Exception {
        JSONObject data = new JSONObject().put("id", -1).put("title", title)
                .put("artist", new JSONObject().put("name", "Tom Hicks"))
                .put("album", new JSONObject().put("title", album));
        if (genre != null) data.put("genre", genre);
        return new TidalClient.Track(data);
    }

    private static TidalClient.Track by(String title, String artist, String album, String genre) throws Exception {
        JSONObject data = new JSONObject().put("id", -1).put("title", title)
                .put("artist", new JSONObject().put("name", artist)).put("album", new JSONObject().put("title", album));
        if (genre != null) data.put("genre", genre);
        return new TidalClient.Track(data);
    }

    @Test public void detectsClassicalFromEverythingTheTrackTells() throws Exception {
        assertTrue(ListeningGuide.isClassical(track("Nocturne", "Chopin", "古典 · 独奏键盘音乐")));
        assertTrue(ListeningGuide.isClassical(track("Spring", "Seasons", "Classical")));
        // NetEase / TIDAL tracks usually have no genre: composer, performer or form tell it.
        assertTrue(ListeningGuide.isClassical(by("Nocturne in E-Flat Major", "Tom Hicks", "Chopin: Nocturnes", null)));
        assertTrue(ListeningGuide.isClassical(by("Spring", "Berliner Philharmoniker", "Seasons", null)));
        assertTrue(ListeningGuide.isClassical(by("降E大调夜曲", "郎朗", "钢琴精选", null)));
        assertTrue(ListeningGuide.isClassical(by("Andante", "Kronos", "Black Angels", null)));
        assertTrue(ListeningGuide.isClassical(by("无题", "某乐手", "夜", null), "肖邦晚年所作，旋律如歌"));
        // A catalogue number is strong even under a pop genre; a form word alone is not.
        assertTrue(ListeningGuide.isClassical(track("Nocturne Op. 9", "x", "流行 · 流行摇滚")));
        assertFalse(ListeningGuide.isClassical(track("Nocturne", "x", "流行 · 流行摇滚")));
        assertFalse(ListeningGuide.isClassical(by("董小姐", "宋冬野", "安和桥北", null)));
        assertFalse(ListeningGuide.isClassical(by("Heat Waves", "Glass Animals", "Dreamland", null)));
        assertFalse(ListeningGuide.isClassical(null));
    }

    @Test public void recognisesPlaceholderLyrics() {
        // NetEase "pure music": only credits and a note.
        assertEquals("", ListeningGuide.placeholderText(
                "[00:00.000] 作曲 : Frédéric Chopin\n[00:01.000] 纯音乐，请欣赏", "", 270));
        // NetEase sometimes writes "[00:00.00-1]": still a time tag, and the credit is still dropped.
        assertEquals("", ListeningGuide.placeholderText("[00:00.00-1] 作曲 : Fryderyk Franciszek Chopin", "", 216));
        // A short introduction bunched at the start is kept as text.
        String intro = ListeningGuide.placeholderText("[ti:夜曲]\n[00:00.00]肖邦《降E大调夜曲》作于1830年\n"
                + "[00:00.50]是他最著名的夜曲之一\n[00:01.00]旋律如歌而略带忧伤", "", 270);
        assertEquals("肖邦《降E大调夜曲》作于1830年\n是他最著名的夜曲之一\n旋律如歌而略带忧伤", intro);
        // Many lines all within the first seconds are still an introduction.
        StringBuilder bunched = new StringBuilder();
        for (int i = 0; i < 10; i++) bunched.append(String.format("[00:%02d.00]介绍第%d行\n", i, i));
        assertNotNull(ListeningGuide.placeholderText(bunched.toString(), "", 300));
        // Real lyrics spread over the song.
        StringBuilder sung = new StringBuilder("[00:00.00] 作词 : 宋冬野\n");
        for (int i = 0; i < 12; i++) sung.append(String.format("[%02d:%02d.00]第%d句歌词\n", (10 + i * 15) / 60, (10 + i * 15) % 60, i));
        assertNull(ListeningGuide.placeholderText(sung.toString(), "", 240));
        // Untimed lyrics: real when long enough.
        assertNull(ListeningGuide.placeholderText("", "一\n二\n三\n四\n五\n六\n七\n八", 200));
        assertEquals("", ListeningGuide.placeholderText("", "纯音乐，请欣赏", 200));
        assertEquals("", ListeningGuide.placeholderText(null, null, 0));
    }

    @Test public void everySongGetsAGuidePromptFittingItsKind() throws Exception {
        String classical = ListeningGuide.prompt(by("Nocturne Op. 9 No. 2", "Tom Hicks", "Chopin", null), 270, "");
        assertTrue(classical.contains("曲式结构"));
        assertFalse(classical.contains("不要引用或改写歌词原文"));
        String song = ListeningGuide.prompt(by("董小姐", "宋冬野", "安和桥北", "民谣 · 城市民谣"), 312, "");
        assertTrue(song.contains("前奏、主歌"));
        assertTrue(song.contains("不要引用或改写歌词原文"));
        assertTrue(song.contains("这条录音时长：5:12（312 秒）"));
        String postRock = ListeningGuide.prompt(by("Hoppípolla", "Sigur Rós", "Takk", "后摇 · 氛围后摇"), 268, "");
        assertTrue(postRock.contains("纯器乐可用主题"));
    }

    @Test public void promptIncludesIntroduction() throws Exception {
        String prompt = ListeningGuide.prompt(by("Nocturne", "Tom Hicks", "Chopin", null), 270, "作于1830年");
        assertTrue(prompt.contains("曲目附带的介绍（仅供参考）：作于1830年"));
        assertFalse(ListeningGuide.prompt(by("Nocturne", "Tom Hicks", "Chopin", null), 270).contains("曲目附带的介绍"));
    }

    @Test public void readsTimestamps() {
        assertEquals(92, ListeningGuide.seconds("1:32"));
        assertEquals(92, ListeningGuide.seconds("01:32"));
        assertEquals(92, ListeningGuide.seconds("1:32.50"));
        assertEquals(92, ListeningGuide.seconds(92));
        assertEquals(92, ListeningGuide.seconds("92"));
        assertEquals(-1, ListeningGuide.seconds("约一分半"));
    }

    @Test public void lrcKeepsOrderedSegmentsInsideTheRecording() {
        String reply = "```json\n{\"work\":\"降B小调夜曲 Op.9 No.1（肖邦）\",\"overview\":\"慵懒如梦的夜晚独白\",\"segments\":["
                + "{\"t\":\"0:00\",\"title\":\"A 段\",\"text\":\"右手旋律[如]歌\"},"
                + "{\"t\":\"1:30\",\"title\":\"B 段\",\"text\":\"转入降D大调\"},"
                + "{\"t\":\"1:10\",\"title\":\"倒退\",\"text\":\"应被丢弃\"},"
                + "{\"t\":\"9:59\",\"title\":\"超时\",\"text\":\"应被丢弃\"},"
                + "{\"t\":\"3:40\",\"title\":\"再现\",\"text\":\"主题回归\"}]}\n```";
        String lrc = ListeningGuide.toLrc(reply, 342);
        assertTrue(lrc.startsWith("[00:00.00]✨ AI 聆听导览 · 降B小调夜曲 Op.9 No.1（肖邦）\n[00:00.00]慵懒如梦的夜晚独白\n"));
        assertTrue(lrc.contains("[00:00.00]【A 段】右手旋律 如 歌\n"));
        assertTrue(lrc.contains("[01:30.00]【B 段】转入降D大调\n"));
        assertTrue(lrc.contains("[03:40.00]【再现】主题回归\n"));
        assertFalse(lrc.contains("应被丢弃"));
    }

    @Test public void rejectsTooFewOrBrokenSegments() {
        assertNull(ListeningGuide.toLrc("{\"segments\":[{\"t\":\"0:00\",\"title\":\"全曲\",\"text\":\"一段\"}]}", 300));
        assertNull(ListeningGuide.toLrc("对不起，我不了解这首作品。", 300));
    }

    @Test public void longTextIsTrimmed() {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 80; i++) text.append('音');
        String lrc = ListeningGuide.toLrc("{\"segments\":[{\"t\":0,\"title\":\"甲\",\"text\":\"" + text + "\"},"
                + "{\"t\":60,\"title\":\"乙\",\"text\":\"短\"}]}", 0);
        assertTrue(lrc.contains("…\n[01:00.00]【乙】短"));
    }
}
