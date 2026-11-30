package com.tidalgui.player;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class AiNotesPlainTest {
    @Test public void tablesBecomeListLines() {
        String table = "【亮点曲目】\n| 曲目 | Hi-Fi 品味重点 | |---|---| | C.C.S. Logbook | 听渐强层次 | | Prognoz | 低频收束 |";
        assertEquals("【亮点曲目】\n· C.C.S. Logbook：听渐强层次\n· Prognoz：低频收束", AiNotes.plain(table));
    }

    @Test public void markdownMarksAreDropped() {
        assertEquals("唱片档案\n· **年代** 不再加粗".replace("**", ""), AiNotes.plain("### 唱片档案\n- **年代** 不再加粗"));
    }
}
