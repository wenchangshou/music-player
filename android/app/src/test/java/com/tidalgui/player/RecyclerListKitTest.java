package com.tidalgui.player;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class RecyclerListKitTest {

    @Test
    public void stagePositionMathMapsHeaderBodyAndFooter() {
        // Header + 10 body items + Footer = 12 items
        assertEquals(12, RecyclerListKit.SectionMath.totalCount(true, 10, true));
        assertTrue(RecyclerListKit.SectionMath.isHeader(0, true));
        assertFalse(RecyclerListKit.SectionMath.isHeader(1, true));
        assertFalse(RecyclerListKit.SectionMath.isFooter(10, true, 10, true));
        assertTrue(RecyclerListKit.SectionMath.isFooter(11, true, 10, true));
        assertEquals(0, RecyclerListKit.SectionMath.toBodyIndex(1, true));
        assertEquals(9, RecyclerListKit.SectionMath.toBodyIndex(10, true));
        assertEquals(1, RecyclerListKit.SectionMath.toAdapterPos(0, true));
        assertEquals(10, RecyclerListKit.SectionMath.toAdapterPos(9, true));

        // Without header or footer
        assertEquals(5, RecyclerListKit.SectionMath.totalCount(false, 5, false));
        assertFalse(RecyclerListKit.SectionMath.isHeader(0, false));
        assertFalse(RecyclerListKit.SectionMath.isFooter(4, false, 5, false));
        assertEquals(0, RecyclerListKit.SectionMath.toBodyIndex(0, false));
        assertEquals(3, RecyclerListKit.SectionMath.toAdapterPos(3, false));
    }

    @Test
    public void sectionPlanInterleavesHeadersAndMapsO1JumpPositions() {
        String[] keys = {"A", "A", "B", "C", "C", "C"};
        RecyclerListKit.SectionMath.SectionPlan plan = RecyclerListKit.SectionMath.buildSectionPlan(keys);

        // 3 section headers (A, B, C) + 6 group items = 9 rows:
        // [0:H(A), 1:G(0), 2:G(1), 3:H(B), 4:G(2), 5:H(C), 6:G(3), 7:G(4), 8:G(5)]
        assertEquals(9, plan.count());
        assertEquals(RecyclerListKit.SectionMath.ENTRY_SECTION, plan.types[0]);
        assertEquals("A", plan.labels[0]);
        assertEquals(RecyclerListKit.SectionMath.ENTRY_ITEM, plan.types[1]);
        assertEquals(0, plan.groupIndices[1]);
        assertEquals(RecyclerListKit.SectionMath.ENTRY_ITEM, plan.types[2]);
        assertEquals(1, plan.groupIndices[2]);

        assertEquals(RecyclerListKit.SectionMath.ENTRY_SECTION, plan.types[3]);
        assertEquals("B", plan.labels[3]);
        assertEquals(RecyclerListKit.SectionMath.ENTRY_ITEM, plan.types[4]);
        assertEquals(2, plan.groupIndices[4]);

        assertEquals(RecyclerListKit.SectionMath.ENTRY_SECTION, plan.types[5]);
        assertEquals("C", plan.labels[5]);
        assertEquals(5, plan.groupIndices[8]);

        // Index rail jumping to first group of each letter lands directly on its section heading
        assertEquals(0, plan.jumpPosition(0));
        assertEquals(2, plan.jumpPosition(1));
        assertEquals(3, plan.jumpPosition(2));
        assertEquals(5, plan.jumpPosition(3));
        assertEquals(8, plan.jumpPosition(5));
        // Clamped out-of-range jumps never crash
        assertEquals(0, plan.jumpPosition(-4));
        assertEquals(8, plan.jumpPosition(999));
    }

    @Test
    public void gridSpacingGivesEqualColumnWidthAndExactInnerGaps() {
        int span = 3;
        int gap = 18;
        int col0Sum = RecyclerListKit.SectionMath.gridLeftInset(0, span, gap)
                + RecyclerListKit.SectionMath.gridRightInset(0, span, gap);
        int col1Sum = RecyclerListKit.SectionMath.gridLeftInset(1, span, gap)
                + RecyclerListKit.SectionMath.gridRightInset(1, span, gap);
        int col2Sum = RecyclerListKit.SectionMath.gridLeftInset(2, span, gap)
                + RecyclerListKit.SectionMath.gridRightInset(2, span, gap);

        // Every column has identical total horizontal inset -> identical card width
        assertEquals(col0Sum, col1Sum);
        assertEquals(col1Sum, col2Sum);
        // Outer edges are flush with parent padding
        assertEquals(0, RecyclerListKit.SectionMath.gridLeftInset(0, span, gap));
        assertEquals(0, RecyclerListKit.SectionMath.gridRightInset(2, span, gap));
        // Inner gap between adjacent columns equals exact gap
        assertEquals(gap, RecyclerListKit.SectionMath.gridRightInset(0, span, gap)
                + RecyclerListKit.SectionMath.gridLeftInset(1, span, gap));
        assertEquals(gap, RecyclerListKit.SectionMath.gridRightInset(1, span, gap)
                + RecyclerListKit.SectionMath.gridLeftInset(2, span, gap));
    }

    @Test
    public void discHeadersAppearOnlyOnTransitionsAndScrollPosTracksTopState() {
        assertFalse(RecyclerListKit.SectionMath.showDiscHeader(0, 0, 0));
        assertTrue(RecyclerListKit.SectionMath.showDiscHeader(0, 1, 0));
        assertFalse(RecyclerListKit.SectionMath.showDiscHeader(1, 1, 1));
        assertTrue(RecyclerListKit.SectionMath.showDiscHeader(12, 2, 1));

        assertTrue(RecyclerListKit.ScrollPos.scrollView(0).isAtTop());
        assertFalse(RecyclerListKit.ScrollPos.scrollView(120).isAtTop());
        assertTrue(RecyclerListKit.ScrollPos.recycler(0, 0).isAtTop());
        assertFalse(RecyclerListKit.ScrollPos.recycler(0, -24).isAtTop());
        assertFalse(RecyclerListKit.ScrollPos.recycler(15, 0).isAtTop());
    }

    @Test
    public void libraryRowsSafeHeightNeverOverflows24BitMeasureSpec() {
        assertEquals(0, LibraryRows.safeTotalHeight(0, 100));
        assertEquals(0, LibraryRows.safeTotalHeight(200, 0));
        assertEquals(20_000, LibraryRows.safeTotalHeight(200, 100));
        // 100,000 rows * 400 px = 40,000,000 > 16,777,215 -> clamped cleanly without wrapping
        assertEquals(LibraryRows.MAX_MEASURED_HEIGHT, LibraryRows.safeTotalHeight(400, 100_000));
        // Even int-overflowing product clamps safely instead of wrapping negative
        assertEquals(LibraryRows.MAX_MEASURED_HEIGHT, LibraryRows.safeTotalHeight(100_000, 100_000));
    }
}
