package io.github.brooswitminecraft.smoothslopes;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DeferredGrassCoverTest {
    private record Cover(String material, int layers, boolean ceiling) {}

    @Test void removedCoverCancels() { checkRetry(null, true, 0); }
    @Test void differentThicknessCancels() { checkRetry(new Cover("grass", 4, false), true, 0); }
    @Test void differentAnchorCancels() { checkRetry(new Cover("grass", 5, true), true, 0); }
    @Test void differentMaterialCancels() { checkRetry(new Cover("stone", 5, false), true, 0); }
    @Test void waterReplacementCancels() { checkRetry(new Cover("water", 0, false), true, 0); }
    @Test void lavaReplacementCancels() { checkRetry(new Cover("lava", 0, false), true, 0); }
    @Test void replacedSourceCancels() { checkRetry(new Cover("grass", 5, false), false, 0); }
    @Test void matchingCoverConvertsOnce() { checkRetry(new Cover("grass", 5, false), true, 1); }

    @Test void exhaustedBudgetRetriesAndRechecksCoverBeforeCharging() {
        var budget = new TickWriteBudget(0);
        var sweep = new ColumnSweep(1, lane -> 1);
        var intended = new Cover("grass", 5, false);
        Cover[] above = { intended };
        ColumnSweep.Step step = (lane, index) -> SmoothColumnRules.resumeGrassConversion(true,
                intended, above[0], budget, () -> true, () -> fail("stale dirt write"));
        assertFalse(sweep.tryStep(step));
        assertFalse(sweep.allDone());
        above[0] = null;
        budget.reset(1);
        assertTrue(sweep.tryStep(step));
        assertTrue(sweep.allDone());
        assertEquals(1, budget.remaining());
    }

    private static void checkRetry(Cover after, boolean sourceStillMatches, int expectedWrites) {
        var plan = SmoothColumnRules.plan(SmoothColumnRules.TopKind.GRASSY, true, true,
                101, new SurfaceSmoother.Cell(101, 5));
        assertEquals(SmoothColumnRules.Outcome.RISE_WITH_GRASS_CONVERSION, plan.outcome());
        Cover intended = new Cover("grass", plan.layers(), false);
        Cover[] above = { null };
        boolean[] sourceMatches = { true };
        boolean[] ready = { false };
        int[] dirtWrites = { 0 };
        var budget = new TickWriteBudget(2);
        var sweep = new ColumnSweep(1, lane -> 2);
        ColumnSweep.Step step = (lane, index) -> {
            if (index == 0) {
                above[0] = intended;
                budget.consume(1);
                return ColumnSweep.StepOutcome.ADVANCE;
            }
            return SmoothColumnRules.resumeGrassConversion(sourceMatches[0], intended, above[0],
                    budget, () -> ready[0], () -> dirtWrites[0]++);
        };

        assertTrue(sweep.tryStep(step));
        assertFalse(sweep.tryStep(step), "border readiness lost after rise");
        assertEquals(1, budget.remaining());
        above[0] = after;
        sourceMatches[0] = sourceStillMatches;
        ready[0] = true;
        assertTrue(sweep.tryStep(step));
        assertTrue(sweep.allDone());
        assertFalse(sweep.tryStep(step));
        assertEquals(expectedWrites, dirtWrites[0], "deferred dirt writes");
        assertEquals(1 - expectedWrites, budget.remaining());
        assertSame(after, above[0], "the rise must never be replayed");
    }
}
