package io.github.brooswitminecraft.smoothslopes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.List;
import java.util.Random;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;

import org.junit.jupiter.api.Test;

import io.github.brooswitminecraft.smoothslopes.HaloColumnScan.Run;
import io.github.brooswitminecraft.smoothslopes.HaloColumnScan.State;
import io.github.brooswitminecraft.smoothslopes.HaloColumnScan.StepOutcome;
import io.github.brooswitminecraft.smoothslopes.UndergroundTransitionScan.Transition;

/**
 * Bounded read batching in the cave scan: a step may read down to the bottom of its section, is
 * charged to the tick's time budget, and stops and resumes mid-column without changing what is
 * found. The worst-case test pins down that reads past the tick's time ceiling never exceed one
 * per step, which is exactly what the scan did before batching.
 */
class HaloColumnBatchScanTest {
    private static final int SECTION = 16;
    private static final IntFunction<Run> NO_RUNS = y -> null;

    @Test
    void batchedStepsFindExactlyTheTransitionsOfTheYByYScanHoweverTheyAreCut() {
        Random random = new Random(1919);
        for (int trial = 0; trial < 1000; trial++) {
            int minY = -256 + SECTION * random.nextInt(13);
            int startY = minY + random.nextInt(420);
            boolean[] solid = randomColumn(random, minY, startY);
            IntPredicate solidAt = y -> solid[y - minY];
            IntFunction<Run> runs = random.nextBoolean() ? sectionRuns(solid, minY) : NO_RUNS;
            // The time budget runs out and comes back at random points, as it does across ticks.
            BooleanSupplier time = () -> random.nextInt(5) != 0;

            List<Transition> plain = UndergroundTransitionScan.scan(startY, minY, solidAt);
            List<Transition> batched = scan(HaloColumnScan.start(startY, minY), solidAt, runs, time, null);

            assertEquals(plain, batched, "trial " + trial);
        }
    }

    @Test
    void aStepStopsWhenTimeRunsOutAndResumesAtTheNextUnreadY() {
        boolean[] solid = new boolean[100];
        for (int i = 0; i < 100; i++) {
            solid[i] = i % 7 != 0; // a cave every 7 blocks, so no section is uniform
        }
        int[] reads = new int[1];
        IntPredicate solidAt = y -> {
            reads[0]++;
            return solid[y];
        };
        int[] allowed = {4}; // time for the first read plus four more
        BooleanSupplier time = () -> allowed[0]-- > 0;

        StepOutcome first = HaloColumnScan.stepBatched(HaloColumnScan.start(95, 0), true, solidAt, NO_RUNS, time);

        assertEquals(5, reads[0]);
        assertEquals(90, first.next().y());
        assertNull(first.finished());

        StepOutcome second = HaloColumnScan.stepBatched(first.next(), true, solidAt, NO_RUNS, () -> true);
        assertEquals(79, second.next().y(), "the resumed step reads on to the bottom of the section (80), not past it");
        assertEquals(16, reads[0]);
    }

    @Test
    void aStepNeverReadsPastItsSectionOrTheFloor() {
        Random random = new Random(7);
        for (int trial = 0; trial < 300; trial++) {
            int minY = -256 + random.nextInt(40);
            int startY = minY + random.nextInt(300);
            boolean[] solid = randomColumn(random, minY, startY);
            State state = HaloColumnScan.start(startY, minY);
            while (true) {
                int top = state.y();
                int floor = Math.max(minY, HaloColumnScan.sectionBottom(top));
                int[] lowestRead = {Integer.MAX_VALUE};
                int[] reads = {0};
                final int minYf = minY;
                StepOutcome outcome = HaloColumnScan.stepBatched(state, true, y -> {
                    reads[0]++;
                    lowestRead[0] = Math.min(lowestRead[0], y);
                    return solid[y - minYf];
                }, NO_RUNS, () -> true);
                if (outcome.finished() != null) {
                    break;
                }
                assertTrue(reads[0] >= 1 && reads[0] <= SECTION, "trial " + trial + " read " + reads[0]);
                assertTrue(lowestRead[0] >= floor, "trial " + trial + " read below the section or floor");
                state = outcome.next();
            }
        }
    }

    @Test
    void pastTheTimeCeilingEachStepReadsExactlyOneY() {
        boolean[] solid = new boolean[64];
        int[] reads = new int[1];
        StepOutcome outcome = HaloColumnScan.stepBatched(HaloColumnScan.start(63, 0), true, y -> {
            reads[0]++;
            return solid[y];
        }, NO_RUNS, () -> false);
        assertEquals(1, reads[0]);
        assertEquals(62, outcome.next().y());
    }

    @Test
    void aGoneChunkIsNeitherReadNorTimed() {
        StepOutcome outcome = HaloColumnScan.stepBatched(HaloColumnScan.start(40, 0), false,
                y -> fail("must not read a block"), y -> fail("must not read a section"),
                () -> fail("must not ask the clock"));
        assertEquals(List.of(), outcome.finished());
        assertNull(outcome.next());
    }

    @Test
    void worstCaseTickReadsNoMorePastTheCeilingThanOnePerStep() {
        // Worst case for the server thread: 16 chunks visited, 256 cave-scan steps each, every
        // section mixed, each read costing 1 microsecond against the 2 ms ceiling.
        long readNanos = 1_000;
        long[] clock = {0};
        TickWriteBudget budget = new TickWriteBudget(16);
        budget.reset(16, 0, 2_000_000);
        long readsBeforeCeiling = 0;
        long readsAfterCeiling = 0;
        long stepsAfterCeiling = 0;
        for (int chunk = 0; chunk < 16; chunk++) {
            boolean[] solid = new boolean[512];
            for (int i = 0; i < solid.length; i++) {
                solid[i] = i % 3 != 0;
            }
            State state = HaloColumnScan.start(511, 0);
            for (int step = 0; step < 256 && state != null; step++) {
                boolean pastCeiling = !budget.readTimeRemains(clock[0]);
                long[] reads = {0};
                StepOutcome outcome = HaloColumnScan.stepBatched(state, true, y -> {
                    reads[0]++;
                    clock[0] += readNanos;
                    return solid[y];
                }, NO_RUNS, () -> budget.readTimeRemains(clock[0]));
                if (pastCeiling) {
                    // One read, or none for the step that only closes a finished column.
                    assertTrue(reads[0] <= 1, "read " + reads[0] + " past the ceiling in one step");
                    stepsAfterCeiling++;
                    readsAfterCeiling += reads[0];
                } else {
                    readsBeforeCeiling += reads[0];
                }
                state = outcome.finished() == null ? outcome.next() : null;
            }
        }
        assertTrue(stepsAfterCeiling > 0, "the worst case must reach the ceiling");
        assertTrue(readsAfterCeiling <= stepsAfterCeiling, "at most one read per step past the ceiling, as before batching");
        // Before the ceiling, the last batch can run over by at most one read.
        assertTrue(readsBeforeCeiling <= 2_000 + SECTION, "read " + readsBeforeCeiling + " before the ceiling");
        // So the whole tick reads at most what the one-Y scan read (4096 = 16 x 256) plus the 2 ms of batching.
        assertTrue(readsBeforeCeiling + readsAfterCeiling <= 16 * 256 + 2_000 + SECTION);
    }

    @Test
    void readsHaveNoNothingWrittenYetExceptionToTheTimeCeiling() {
        TickWriteBudget budget = new TickWriteBudget(16);
        budget.reset(16, 0, 1_000);
        assertTrue(budget.readTimeRemains(999));
        assertFalse(budget.readTimeRemains(1_000));
        assertTrue(budget.timeRemains(5_000), "writes still get their first column with nothing written yet");
    }

    private static List<Transition> scan(State state, IntPredicate solidAt, IntFunction<Run> runs, BooleanSupplier time, int[] steps) {
        while (true) {
            StepOutcome outcome = HaloColumnScan.stepBatched(state, true, solidAt, runs, time);
            if (steps != null) {
                steps[0]++;
            }
            if (outcome.finished() != null) {
                return outcome.finished();
            }
            state = outcome.next();
        }
    }

    private static boolean[] randomColumn(Random random, int minY, int startY) {
        boolean[] solid = new boolean[startY - minY + 1];
        int y = minY;
        while (y <= startY) {
            boolean isSolid = random.nextInt(3) != 0;
            int length = isSolid ? 1 + random.nextInt(40) : 1 + random.nextInt(10);
            for (int i = 0; i < length && y <= startY; i++, y++) {
                solid[y - minY] = isSolid;
            }
        }
        return solid;
    }

    private static IntFunction<Run> sectionRuns(boolean[] solid, int minY) {
        return y -> {
            int bottom = Math.floorDiv(y, SECTION) * SECTION;
            boolean first = solid[Math.max(bottom, minY) - minY];
            for (int yy = Math.max(bottom, minY); yy < bottom + SECTION && yy - minY < solid.length; yy++) {
                if (solid[yy - minY] != first) {
                    return null;
                }
            }
            return new Run(y - bottom + 1, first);
        };
    }
}
