package io.github.brooswitminecraft.smoothslopes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.IntPredicate;

import org.junit.jupiter.api.Test;

import io.github.brooswitminecraft.smoothslopes.HaloColumnScan.State;
import io.github.brooswitminecraft.smoothslopes.HaloColumnScan.StepOutcome;
import io.github.brooswitminecraft.smoothslopes.UndergroundTransitionScan.Transition;

/**
 * The cave scan's batched step ({@link HaloColumnScan#stepBatched}) must find exactly the floors and
 * ceilings the one-Y-per-step scan finds, however the column is cut into steps and whenever the
 * tick's read time runs out; it must never read past its own 16-block section in one step, must
 * always read at least one Y, and must never read a block once its chunk is no longer loaded.
 */
class HaloColumnBatchScanTest {
    private static final int MIN_Y = -256;
    private static final int MAX_Y = 320;

    @Test
    void batchedStepsFindExactlyTheSameTransitionsAsTheYByYScan() {
        Random random = new Random(630);
        for (int trial = 0; trial < 2000; trial++) {
            boolean[] solid = randomColumn(random);
            IntPredicate solidAt = y -> solid[y - MIN_Y];
            int startY = MIN_Y + random.nextInt(MAX_Y - MIN_Y);
            List<Transition> expected = UndergroundTransitionScan.scan(startY, MIN_Y, solidAt);

            // Read time runs out at random points, so steps are cut anywhere inside a section.
            double budgetChance = random.nextDouble();
            List<Transition> batched = runBatched(HaloColumnScan.start(startY, MIN_Y), solidAt,
                    () -> random.nextDouble() < budgetChance, null);
            assertEquals(expected, batched, "trial " + trial + " from Y " + startY);
        }
    }

    @Test
    void withTimeLeftAStepReadsDownToTheBottomOfItsOwnSectionAndNoFurther() {
        List<Integer> reads = new ArrayList<>();
        State state = HaloColumnScan.start(37, MIN_Y); // section 32..47
        StepOutcome outcome = HaloColumnScan.stepBatched(state, true, y -> {
            reads.add(y);
            return true;
        }, () -> true);
        assertEquals(List.of(37, 36, 35, 34, 33, 32), reads);
        assertNull(outcome.finished());
        assertEquals(31, outcome.next().y(), "the next step resumes at the first unread Y");
    }

    @Test
    void withNoTimeLeftAStepStillReadsExactlyOneY() {
        List<Integer> reads = new ArrayList<>();
        StepOutcome outcome = HaloColumnScan.stepBatched(HaloColumnScan.start(10, MIN_Y), true, y -> {
            reads.add(y);
            return true;
        }, () -> false);
        assertEquals(List.of(10), reads);
        assertEquals(9, outcome.next().y());
    }

    @Test
    void aStepStopsAtTheColumnFloorAndTheNextStepFinishes() {
        List<Integer> reads = new ArrayList<>();
        IntPredicate solidAt = y -> {
            reads.add(y);
            return y != 3;
        };
        StepOutcome first = HaloColumnScan.stepBatched(HaloColumnScan.start(5, 2), true, solidAt, () -> true);
        assertEquals(List.of(5, 4, 3, 2), reads, "never below the column's own floor");
        StepOutcome second = HaloColumnScan.stepBatched(first.next(), true, solidAt, () -> true);
        assertEquals(List.of(new Transition(true, 4), new Transition(false, 2)), second.finished());
        assertEquals(4, reads.size(), "finishing reads nothing more");
    }

    @Test
    void aNoLongerLoadedChunkIsNeverRead() {
        StepOutcome outcome = HaloColumnScan.stepBatched(HaloColumnScan.start(10, MIN_Y), false, y -> {
            fail("must never read a block once stillLoaded is false");
            return true;
        }, () -> true);
        assertEquals(List.of(), outcome.finished());
    }

    @Test
    void aDeepColumnNeedsAboutOneStepPerSectionInsteadOfOnePerY() {
        int[] steps = {0};
        boolean[] solid = new boolean[MAX_Y - MIN_Y + 1];
        java.util.Arrays.fill(solid, true);
        runBatched(HaloColumnScan.start(63, MIN_Y), y -> solid[y - MIN_Y], () -> true, steps);
        // 63 down to -256 is 320 Ys in 20 sections, plus the step that reports the finished column.
        assertEquals(21, steps[0]);
    }

    @Test
    void readsUseOnlyTheFirstHalfOfTheTickTimeWindow() {
        TickWriteBudget budget = new TickWriteBudget(16);
        budget.reset(16, 1_000L, 2_000_000L);
        assertTrue(budget.readTimeRemains(1_000L));
        assertTrue(budget.readTimeRemains(1_000L + 999_999L));
        assertFalse(budget.readTimeRemains(1_000L + 1_000_000L), "reads stop at half the window");
        assertTrue(budget.timeRemains(1_000L + 1_000_000L), "writes keep the rest of the window");
    }

    private static List<Transition> runBatched(State state, IntPredicate solidAt,
            java.util.function.BooleanSupplier readTimeRemains, int[] steps) {
        for (int guard = 0; guard < 100_000; guard++) {
            if (steps != null) {
                steps[0]++;
            }
            StepOutcome outcome = HaloColumnScan.stepBatched(state, true, solidAt, readTimeRemains);
            if (outcome.finished() != null) {
                return outcome.finished();
            }
            state = outcome.next();
        }
        throw new AssertionError("column never finished");
    }

    /** A column of runs, from long solid stretches to short alternating caves. */
    private static boolean[] randomColumn(Random random) {
        boolean[] solid = new boolean[MAX_Y - MIN_Y + 1];
        int i = 0;
        boolean current = true;
        while (i < solid.length) {
            int run = 1 + random.nextInt(random.nextBoolean() ? 3 : 40);
            for (int j = 0; j < run && i < solid.length; j++) {
                solid[i++] = current;
            }
            current = !current;
        }
        return solid;
    }
}
