package com.tidalgui.player;

import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class PageHistoryTest {
    private final PageHistory history = new PageHistory();

    @Test public void settingsAndDownloadsReturnToTheirEntryPoint() {
        history.visit(Page.SOURCES, Page.SETTINGS, false);
        history.visit(Page.SETTINGS, Page.DOWNLOADS, false);
        assertEquals(Page.SOURCES, history.destination(Page.DOWNLOADS, false));
        assertEquals(Page.SETTINGS, history.back());
        assertEquals(Page.SOURCES, history.back());
    }

    @Test public void openingPlayerFromItsQueueDoesNotCreateABackLoop() {
        history.visit(Page.SEARCH, Page.COLLECTION, false);
        history.visit(Page.COLLECTION, Page.PLAYER, false);
        history.visit(Page.PLAYER, Page.QUEUE, false);
        history.visit(Page.QUEUE, Page.PLAYER, false);
        assertEquals(Page.SEARCH, history.destination(Page.PLAYER, false));
        assertEquals(Page.COLLECTION, history.back());
        assertEquals(Page.SEARCH, history.back());
    }

    @Test public void openingAlbumFromHomeAndSwitchingTabsHaveDifferentBackPaths() {
        history.visitDetail(Page.HOME, Page.LOCAL);
        assertEquals(Page.HOME, history.destination(Page.LOCAL, false));
        assertEquals(Page.HOME, history.backTo(Page.LOCAL));
        assertEquals(Page.LOCAL, history.backTo(Page.LOCAL));
        history.visit(Page.SOURCES, Page.SMB, false);
        history.visit(Page.SMB, Page.LOCAL, false);
        assertEquals(Page.LOCAL, history.destination(Page.LOCAL, false));
        assertEquals(Page.HOME, history.back());
    }

    @Test public void pureLocalSettingsOwnsItsDetailPages() {
        history.visit(Page.SEARCH, Page.SETTINGS, true);
        history.visit(Page.SETTINGS, Page.CONNECTIONS, true);
        assertEquals(Page.SETTINGS, history.destination(Page.CONNECTIONS, true));
        assertEquals(Page.SETTINGS, history.back());
        assertEquals(Page.HOME, history.back());
    }
}
