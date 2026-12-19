package io.github.brooswitminecraft.smoothslopes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.List;
import java.util.Random;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;

import org.junit.jupiter.api.Test;

import io.github.brooswitminecraft.smoothslopes.HaloColumnScan.Run;
import io.github.brooswitminecraft.smoothslopes.HaloColumnScan.State;
import io.github.brooswitminecraft.smoothslopes.HaloColumnScan.StepOutcome;
import io.github.brooswitminecraft.smoothslopes.UndergroundTransitionScan.Transition;

/**
 * The underground pass's halo scan skips a whole section in one step when the section holds only
 * solid ground or only open states. These tests pin down that it still finds exactly the
 * transitions the Y-by-Y scan finds, never reads past the floor, never reads anything once its
 * chunk is gone, and takes far fewer steps through solid rock.
 */
class HaloColumnRunScanTest {
    private static final int SECTION = 16;

    @Test
    void sectionRunsFindExactlyTheTransitionsOfTheYByYScan() {
        Random random = new Random(630);
        for (int trial = 0; trial < 500; trial++) {
            int minY = -256 + SECTION * random.nextInt(8);
            int startY = minY + random.nextInt(400);
            boolean[] solid = randomColumn(random, minY, startY);
            IntPredicate solidAt = y -> solid[y - minY];

            List<Transition> plain = UndergroundTransitionScan.scan(startY, minY, solidAt);
            List<Transition> withRuns = scan(HaloColumnScan.start(startY, minY), solidAt, sectionRuns(solid, minY));

            assertEquals(plain, withRuns, "trial " + trial);
        }
    }

    @Test
    void aSolidColumnTakesOneStepPerSectionNotPerY() {
        int minY = -256;
        int startY = 95; // 352 Ys
        boolean[] solid = new boolean[startY - minY + 1];
        java.util.Arrays.fill(solid, true);

        int[] steps = new int[1];
        List<Transition> found = scan(HaloColumnScan.start(startY, minY), y -> solid[y - minY], sectionRuns(solid, minY), steps);

        assertEquals(List.of(), found);
        assertTrue(steps[0] <= 352 / SECTION + 2, "took " + steps[0] + " steps");
    }

    @Test
    void aRunLongerThanWhatIsLeftStopsAtTheFloor() {
        // The probe claims a 16-Y solid run, but only 3 Ys remain above minY: the scan must finish,
        // not step below the floor, and the one transition is the ceiling above the open gap.
        State state = HaloColumnScan.start(2, 0);
        StepOutcome first = HaloColumnScan.step(state, true, y -> false, y -> new Run(16, false));
        assertEquals(-1, first.next().y());
        StepOutcome done = HaloColumnScan.step(first.next(), true, y -> fail("past the floor"), y -> fail("past the floor"));
        assertEquals(List.of(new Transition(true, 3)), done.finished());
    }

    @Test
    void nothingIsReadOnceTheColumnsChunkIsGone() {
        State state = HaloColumnScan.start(40, 0);
        StepOutcome outcome = HaloColumnScan.step(state, false,
                y -> fail("must not read a block"), y -> fail("must not read a section"));
        assertEquals(List.of(), outcome.finished());
        assertNull(outcome.next());
    }

    @Test
    void anUnknownSectionFallsBackToOneY() {
        State state = HaloColumnScan.start(40, 0);
        StepOutcome outcome = HaloColumnScan.step(state, true, y -> true, y -> null);
        assertEquals(39, outcome.next().y());
    }

    private static boolean[] randomColumn(Random random, int minY, int startY) {
        boolean[] solid = new boolean[startY - minY + 1];
        int y = minY;
        while (y <= startY) {
            // Mostly long solid stretches with occasional caves, like real terrain below the surface.
            boolean isSolid = random.nextInt(4) != 0;
            int length = isSolid ? 1 + random.nextInt(60) : 1 + random.nextInt(12);
            for (int i = 0; i < length && y <= startY; i++, y++) {
                solid[y - minY] = isSolid;
            }
        }
        return solid;
    }

    /** What a chunk's sections would report: a uniform section's remaining Ys, else unknown. */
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

    private static List<Transition> scan(State state, IntPredicate solidAt, IntFunction<Run> runAt) {
        return scan(state, solidAt, runAt, new int[1]);
    }

    private static List<Transition> scan(State state, IntPredicate solidAt, IntFunction<Run> runAt, int[] steps) {
        while (true) {
            StepOutcome outcome = HaloColumnScan.step(state, true, solidAt, runAt);
            steps[0]++;
            if (outcome.finished() != null) {
                return outcome.finished();
            }
            state = outcome.next();
            if (steps[0] > 100_000) {
                throw new AssertionError("never finished");
            }
        }
    }
}
