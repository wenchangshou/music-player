package com.tidalgui.player;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class HomeFrameTest {
    @Test public void firstPaintAndBothLibrariesUseLatestRevisionOnce() {
        ArrayDeque<Runnable> frames = new ArrayDeque<>();
        List<Integer> painted = new ArrayList<>();
        int[] revision = {0};
        HomeFrame home = new HomeFrame(frames::add, () -> painted.add(revision[0]));
        home.request();
        revision[0] = 1;
        home.request();
        revision[0] = 2;
        home.request();
        assertTrue(painted.isEmpty());
        assertEquals(1, frames.size());
        frames.remove().run();
        assertEquals(Arrays.asList(2), painted);
    }

    @Test public void slowBindingStillPaintsAndLaterRevisionsScheduleAnotherFrame() {
        ArrayDeque<Runnable> frames = new ArrayDeque<>();
        int[] count = {0};
        HomeFrame home = new HomeFrame(frames::add, () -> count[0]++);
        home.request();
        frames.remove().run();
        assertEquals(1, count[0]);
        home.request();
        frames.remove().run();
        assertEquals(2, count[0]);
    }
}
