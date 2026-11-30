package com.tidalgui.player;

import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

public class ListeningRoomColorsTest {
    @After public void resetToDefaultDark() {
        ListeningRoomColors.apply(false);
    }

    @Test public void defaultsToDarkAndSwitchesCleanlyToLight() {
        ListeningRoomColors.apply(false);
        assertFalse(ListeningRoomColors.isLight());
        int darkBg = ListeningRoomColors.BG;
        int darkInk = ListeningRoomColors.INK;
        int darkAccent = ListeningRoomColors.ACCENT;
        assertEquals(0xff090c10, darkBg);

        ListeningRoomColors.apply(true);
        assertTrue(ListeningRoomColors.isLight());
        assertNotEquals(darkBg, ListeningRoomColors.BG);
        assertNotEquals(darkInk, ListeningRoomColors.INK);
        assertNotEquals(darkAccent, ListeningRoomColors.ACCENT);
        assertEquals(ListeningRoomColors.ACCENT, ListeningRoomColors.GOLD);
        assertEquals(0xfff6f7f9, ListeningRoomColors.BG);

        ListeningRoomColors.apply(false);
        assertFalse(ListeningRoomColors.isLight());
        assertEquals(darkBg, ListeningRoomColors.BG);
        assertEquals(darkInk, ListeningRoomColors.INK);
        assertEquals(darkAccent, ListeningRoomColors.ACCENT);
    }
}
