package io.github.brooswitminecraft.smoothslopes;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.IntPredicate;

import io.github.brooswitminecraft.smoothslopes.UndergroundTransitionScan.StepResult;
import io.github.brooswitminecraft.smoothslopes.UndergroundTransitionScan.Transition;

/**
 * MINECRAFT-630 review (showstopper): a halo column's own scan can now span many
 * {@link ChunkSmoothing#smoothSection} calls -- many real ticks -- one Y examined at a time (see
 * {@link UndergroundTransitionScan#step}). A BORDER halo column's neighbour chunk, confirmed
 * loaded only at the moment that column's scan STARTED, can unload again before the column's next
 * Y-slice; reading it anyway would force the exact synchronous server-level chunk load this mod's
 * whole {@code hasChunk}-gating discipline exists to prevent (see {@link ChunkSmoothing}'s own
 * {@code set} method doc for the live watchdog crash that caused this discipline). This is the
 * pure, no-boot-testable state machine that fixes it: every resumed step re-checks {@code
 * stillLoaded} BEFORE touching {@code solidAt} at all, and abandons the column (as if its
 * neighbour had never been loaded -- the same "contributes no transitions" policy
 * {@link CaveTransitionMath#neighborOrDefault} already applies to a column that was never started)
 * rather than ever reading past a readiness check that just failed.
 */
final class HaloColumnScan {
    /** A column's resumable scan state: the next Y to examine, the floor to stop at, the carried solidity, and transitions found so far. */
    record State(int y, int minY, boolean prevSolid, List<Transition> accumulated) {}

    /** The result of one {@link #step}: either {@code next} (not finished) or {@code finished} (the column's final transition list) is set, never both. */
    record StepOutcome(State next, List<Transition> finished) {}

    private HaloColumnScan() {}

    /** Starts a new column's scan: {@code startY + 1} is the natural ground itself, matching {@link UndergroundTransitionScan}'s own convention. */
    static State start(int startY, int minY) {
        return new State(startY, minY, true, new ArrayList<>());
    }

    /**
     * Advances {@code state} by exactly one Y -- or abandons/finishes it -- without ever calling
     * {@code solidAt} unless {@code stillLoaded} is true for this step:
     * <ul>
     * <li>{@code !stillLoaded}: abandoned. The neighbour this column depends on is no longer
     * loaded; returns an empty transition list (same policy as never having started) and does not
     * read {@code solidAt} at all.
     * <li>{@code state.y() < state.minY()}: finished normally; returns everything accumulated.
     * <li>otherwise: examines exactly this one {@code y} via {@link UndergroundTransitionScan#step}
     * and returns the advanced state.
     * </ul>
     */
    static StepOutcome step(State state, boolean stillLoaded, IntPredicate solidAt) {
        if (!stillLoaded) {
            return new StepOutcome(null, List.of());
        }
        if (state.y() < state.minY()) {
            return new StepOutcome(null, state.accumulated());
        }
        StepResult result = UndergroundTransitionScan.step(state.y(), state.prevSolid(), solidAt);
        List<Transition> accumulated = state.accumulated();
        if (result.transition() != null) {
            accumulated.add(result.transition());
        }
        return new StepOutcome(new State(state.y() - 1, state.minY(), result.solid(), accumulated), null);
    }

    /**
     * One cave-scan step with bounded read batching. It reads Y by Y, exactly as {@link #step}
     * does, down to the bottom of the current 16-block section at most, and stops early as soon as
     * {@code readTimeRemains} says this tick's read time is spent. The first Y is always read, so a
     * step never makes less progress than a one-Y step. A step that stops early, or at the section
     * bottom, resumes on its next call at the next unread Y with the same solidity carried over, so
     * the transitions found are exactly the Y-by-Y scan's however the column is cut into steps.
     * {@code stillLoaded} is checked once per step, before any read: every read of the step goes
     * through the same already-resolved chunk within one call, so nothing can unload in between.
     *
     * @param readTimeRemains asked before each read after the first; this is how reads are
     *                        charged to the tick's time budget
     */
    static StepOutcome stepBatched(State state, boolean stillLoaded, IntPredicate solidAt, BooleanSupplier readTimeRemains) {
        if (!stillLoaded || state.y() < state.minY()) {
            return step(state, stillLoaded, solidAt);
        }
        int lowest = Math.max(state.minY(), sectionBottom(state.y()));
        StepOutcome outcome = step(state, true, solidAt);
        while (outcome.finished() == null) {
            State next = outcome.next();
            if (next.y() < lowest || !readTimeRemains.getAsBoolean()) {
                return outcome;
            }
            outcome = step(next, true, solidAt);
        }
        return outcome;
    }

    /** The lowest Y of the 16-block section holding {@code y}. */
    static int sectionBottom(int y) {
        return y - Math.floorMod(y, 16);
    }
}
