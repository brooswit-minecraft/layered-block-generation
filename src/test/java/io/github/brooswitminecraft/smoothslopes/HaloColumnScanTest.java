package io.github.brooswitminecraft.smoothslopes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.brooswitminecraft.smoothslopes.HaloColumnScan.State;
import io.github.brooswitminecraft.smoothslopes.HaloColumnScan.StepOutcome;
import io.github.brooswitminecraft.smoothslopes.UndergroundTransitionScan.Transition;

/**
 * MINECRAFT-630 review (showstopper): a border halo column's neighbour chunk, confirmed loaded
 * only when that column's scan started, could unload again before its next Y-slice (each slice
 * may land on a different tick) -- reading it anyway forces the forbidden synchronous
 * server-level chunk load. These tests pin down that {@link HaloColumnScan#step} re-checks
 * {@code stillLoaded} on every call, never touches {@code solidAt} when it's false, and that the
 * rest of a chunk's work still eventually finishes around an abandoned column.
 *
 * <p>MINECRAFT-630 review (follow-up showstopper): {@code ChunkSmoothing.stepHaloColumn} used to
 * special-case an INTERIOR column (the chunk actually being smoothed) as "trivially always
 * loaded," skipping the recheck entirely for it -- live JFR evidence showed a synchronous stall
 * reached from exactly that call site. {@link HaloColumnScan} itself makes no such distinction at
 * all: {@link #everyColumnMustRecheckStillLoadedNoMatterHowItWasLoadedBefore} pins down that its
 * API gives a caller no way to skip the recheck for ANY column, border or interior -- the fix is
 * in {@code ChunkSmoothing}'s own call site (it must compute {@code stillLoaded} fresh every step
 * for every column now, not just border ones), but this is the structural guarantee that
 * regression can't quietly come back through this class.
 */
class HaloColumnScanTest {
    @Test
    void aLoadedColumnScansNormallyToCompletion() {
        State state = HaloColumnScan.start(10, 5);
        List<Transition> found = runToCompletion(state, always -> true, y -> y == 5);
        assertEquals(List.of(new Transition(true, 11), new Transition(false, 5)), found);
    }

    @Test
    void aNeighbourUnloadingBetweenSlicesAbandonsTheColumnWithoutEverReadingABlock() {
        // Starts loaded, scans a couple of Ys, then the neighbour unloads before the next slice.
        State state = HaloColumnScan.start(10, 0);
        boolean[] stillLoaded = {true};
        StepOutcome first = HaloColumnScan.step(state, stillLoaded[0], y -> true);
        assertNull(first.finished(), "must not finish yet");
        state = first.next();

        // The neighbour unloads now, between this slice and the next.
        stillLoaded[0] = false;
        StepOutcome afterUnload = HaloColumnScan.step(state, stillLoaded[0], y -> {
            fail("must never read a block once stillLoaded is false");
            return true;
        });
        assertEquals(List.of(), afterUnload.finished(), "an abandoned column contributes no transitions, same as never having started");
        assertNull(afterUnload.next());
    }

    @Test
    void anAbandonedColumnsOwnChunkStillEventuallyFinishesTheRestOfItsWork() {
        // Models ChunkSmoothing's own usage: one column abandoned mid-scan must not prevent the
        // chunk's OTHER work (here, a second independent column) from completing normally.
        State abandonedColumn = HaloColumnScan.start(5, 0);
        HaloColumnScan.step(abandonedColumn, true, y -> false); // one slice while still loaded
        StepOutcome abandoned = HaloColumnScan.step(abandonedColumn, false, y -> {
            fail("must never read a block once stillLoaded is false");
            return true;
        });
        assertTrue(abandoned.finished() != null, "the abandoned column itself must still finish (empty), not hang");

        State otherColumn = HaloColumnScan.start(20, 0);
        List<Transition> otherResult = runToCompletion(otherColumn, always -> true, y -> y == 3);
        assertFalse(otherResult.isEmpty(), "an unrelated column's own work is unaffected by another column's abandonment");
    }

    @Test
    void everyColumnMustRecheckStillLoadedNoMatterHowItWasLoadedBefore() {
        // Models what used to be the "interior" case: the column's own chunk is the one actually
        // being smoothed, loaded for every earlier step -- then, on a later step (still the same
        // column, same State instance, nothing about it marked "border" anywhere in this API),
        // its chunk is gone. There is no parameter, flag, or overload here that lets a caller skip
        // passing a freshly-computed stillLoaded for this step; the only way to get a no-op
        // abandonment instead of a read is to pass false, exactly like any other column.
        State state = HaloColumnScan.start(10, 0);
        for (int i = 0; i < 3; i++) {
            StepOutcome outcome = HaloColumnScan.step(state, true, y -> true);
            assertNull(outcome.finished(), "must not finish yet");
            state = outcome.next();
        }
        StepOutcome afterItsOwnChunkUnloaded = HaloColumnScan.step(state, false, y -> {
            fail("must never read a block once stillLoaded is false, regardless of border/interior history");
            return true;
        });
        assertEquals(List.of(), afterItsOwnChunkUnloaded.finished());
    }

    private static List<Transition> runToCompletion(State state, java.util.function.Predicate<Void> alwaysLoaded,
            java.util.function.IntPredicate solidAt) {
        int steps = 0;
        while (true) {
            StepOutcome outcome = HaloColumnScan.step(state, alwaysLoaded.test(null), solidAt);
            if (outcome.finished() != null) {
                return outcome.finished();
            }
            state = outcome.next();
            steps++;
            if (steps > 10_000) {
                throw new AssertionError("never finished");
            }
        }
    }
}
