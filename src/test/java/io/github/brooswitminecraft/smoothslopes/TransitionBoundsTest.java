package io.github.brooswitminecraft.smoothslopes;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TransitionBoundsTest {
    private static final int MIN = -256, MAX = 192;

    @Test void riseIntoLastCellDoesNotReadExclusiveCeiling() {
        int[][] heights = {{MAX, MAX, MAX}, {MAX, MAX - 1, MAX}, {MAX, MAX, MAX}};
        var plan = SmoothColumnRules.plan(SmoothColumnRules.TopKind.PLAIN, true, true, MAX - 1,
                SurfaceSmoother.cellOf(SurfaceSmoother.target(heights)));
        assertEquals(SmoothColumnRules.Outcome.RISE, plan.outcome());
        assertFalse(SmoothColumnRules.layerBlocked(plan.outcome(), MAX - 2, MAX - 1, MIN, MAX,
                y -> fail("out-of-bounds fluid probe at " + y)));
    }

    @Test void partialAtLastCellDoesNotReadExclusiveCeiling() {
        assertTrue(SmoothColumnRules.canInspectTop(MAX - 1, false, MIN, MAX));
        assertFalse(SmoothColumnRules.layerBlocked(SmoothColumnRules.Outcome.DROP_TO_PARTIAL,
                MAX - 1, MAX, MIN, MAX, y -> fail("out-of-bounds fluid probe at " + y)));
    }

    @Test void emptyColumnAndUnsupportedBoundaryTransitionsAreSkipped() {
        assertFalse(SmoothColumnRules.canInspectTop(HeightmapConvention.startYFromLevelHeight(MIN), false, MIN, MAX));
        var floor = UndergroundTransitionScan.step(MIN, false, y -> true).transition();
        var ceiling = UndergroundTransitionScan.step(MAX - 2, true, y -> false).transition();
        for (var t : java.util.List.of(floor, ceiling)) {
            assertFalse(SmoothColumnRules.canInspectTop(t.topSolidY(), t.ceiling(), MIN, MAX));
        }
    }

    @Test void outsideDestinationsRejectedBeforeProbing() {
        for (int open : new int[]{MIN - 1, MAX}) {
            assertTrue(SmoothColumnRules.layerBlocked(SmoothColumnRules.Outcome.RISE,
                    open < MIN ? MIN : MAX - 1, open, MIN, MAX, y -> fail("unexpected read")));
        }
    }

    @Test void ceilingMayRiseIntoLowestCellAndChecksFluidWorldUp() {
        var t = UndergroundTransitionScan.step(MIN, true, y -> false).transition();
        assertTrue(SmoothColumnRules.canInspectTop(t.topSolidY(), t.ceiling(), MIN, MAX));
        int open = CaveTransitionMath.orient(CaveTransitionMath.orient(t.topSolidY(), true) + 1, true);
        assertEquals(MIN, open);
        assertFalse(SmoothColumnRules.layerBlocked(SmoothColumnRules.Outcome.RISE,
                t.topSolidY(), open, MIN, MAX, y -> { assertEquals(MIN + 1, y); return false; }));
    }

    @Test void sectionBoundaryIsNotDimensionBoundary() {
        int bottom = -128;
        assertTrue(SmoothColumnRules.canInspectTop(bottom, false, MIN, MAX));
        assertTrue(SmoothColumnRules.canInspectTop(bottom, true, MIN, MAX));
        assertTrue(SmoothColumnRules.layerBlocked(SmoothColumnRules.Outcome.RISE,
                bottom - 2, bottom - 1, MIN, MAX, y -> y == bottom));
        assertTrue(SmoothColumnRules.layerBlocked(SmoothColumnRules.Outcome.RISE,
                MAX - 3, MAX - 2, MIN, MAX, y -> y == MAX - 1));
    }
}
