package io.github.brooswitminecraft.smoothslopes;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The layer over grass or thin snow and the new ground under it are written together or not at all. */
class RaiseAndConvertTest {
    private record Cover(String material, int layers, boolean ceiling) {}

    @Test void removedCoverCancels() { checkAnswer(null, true, 0); }
    @Test void differentThicknessCancels() { checkAnswer(new Cover("grass", 4, false), true, 0); }
    @Test void differentAnchorCancels() { checkAnswer(new Cover("grass", 5, true), true, 0); }
    @Test void differentMaterialCancels() { checkAnswer(new Cover("stone", 5, false), true, 0); }
    @Test void waterReplacementCancels() { checkAnswer(new Cover("water", 0, false), true, 0); }
    @Test void lavaReplacementCancels() { checkAnswer(new Cover("lava", 0, false), true, 0); }
    @Test void replacedSourceCancels() { checkAnswer(new Cover("grass", 5, false), false, 0); }
    @Test void matchingCoverConvertsOnce() { checkAnswer(new Cover("grass", 5, false), true, 1); }

    @Test void oneWriteLeftWritesNothingUntilBothFit() {
        var budget = new TickWriteBudget(1);
        var sweep = new ColumnSweep(1, lane -> 1);
        int[] writes = { 0, 0 };
        ColumnSweep.Step step = (lane, index) -> SmoothColumnRules.raiseAndConvert(budget, () -> true,
                () -> writes[0]++, () -> true, () -> writes[1]++);
        assertFalse(sweep.tryStep(step));
        assertArrayEquals(new int[] {0, 0}, writes, "no layer over ground that must wait");
        assertEquals(1, budget.remaining());
        assertFalse(sweep.allDone());
        budget.reset(2);
        assertTrue(sweep.tryStep(step));
        assertArrayEquals(new int[] {1, 1}, writes);
        assertEquals(0, budget.remaining());
        assertTrue(sweep.allDone());
        assertFalse(sweep.tryStep(step));
    }

    @Test void anExpiredTickWritesNothing() {
        var budget = new TickWriteBudget(16);
        budget.reset(16, System.nanoTime() - 10, 1);
        budget.consume(1);
        assertEquals(ColumnSweep.StepOutcome.ABORT, SmoothColumnRules.raiseAndConvert(budget, () -> true,
                () -> fail("raised"), () -> true, () -> fail("converted")));
        assertEquals(15, budget.remaining());
    }

    /** Whatever another mod answers the first write with at once stays; the raise itself is never repeated. */
    private static void checkAnswer(Cover after, boolean sourceStillMatches, int expectedConversions) {
        var plan = SmoothColumnRules.plan(SmoothColumnRules.TopKind.GRASSY, true, true,
                101, new SurfaceSmoother.Cell(101, 5));
        assertEquals(SmoothColumnRules.Outcome.RISE_WITH_GRASS_CONVERSION, plan.outcome());
        Cover intended = new Cover("grass", plan.layers(), false);
        Cover[] above = { null };
        boolean[] sourceMatches = { true };
        boolean[] ready = { false };
        int[] raises = { 0 };
        int[] conversions = { 0 };
        var budget = new TickWriteBudget(3);
        var sweep = new ColumnSweep(1, lane -> 1);
        ColumnSweep.Step step = (lane, index) -> SmoothColumnRules.raiseAndConvert(budget, () -> ready[0],
                () -> {
                    raises[0]++;
                    above[0] = after;
                    sourceMatches[0] = sourceStillMatches;
                },
                () -> sourceMatches[0] && intended.equals(above[0]), () -> conversions[0]++);

        assertFalse(sweep.tryStep(step), "a neighbour is not ready");
        assertEquals(0, raises[0], "so not even the layer may be written");
        assertEquals(3, budget.remaining());
        ready[0] = true;
        assertTrue(sweep.tryStep(step));
        assertTrue(sweep.allDone());
        assertFalse(sweep.tryStep(step));
        assertEquals(1, raises[0], "the rise must never be replayed");
        assertEquals(expectedConversions, conversions[0], "conversions");
        assertEquals(2 - expectedConversions, budget.remaining());
        assertSame(after, above[0]);
    }
}
