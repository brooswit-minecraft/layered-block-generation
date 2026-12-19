package io.github.brooswitminecraft.smoothslopes;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;

import io.github.brooswitminecraft.smoothslopes.UndergroundTransitionScan.StepResult;
import io.github.brooswitminecraft.smoothslopes.UndergroundTransitionScan.Transition;

/**
 * MINECRAFT-630 review (showstopper): a halo column's own scan can now span many
 * {@link ChunkSmoothing#smooth} calls -- many real ticks -- one Y examined at a time (see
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

    /**
     * Ys {@code y, y - 1, ..., y - length + 1} are all known to share one solidity, {@code solid}:
     * for example every Y of a chunk section whose palette holds only solid ground, or only
     * non-solid states. {@code length >= 1}.
     */
    record Run(int length, boolean solid) {}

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
     * Same as {@link #step(State, boolean, IntPredicate)}, but when {@code runAt} reports a uniform
     * {@link Run} starting at {@code state.y()} the whole run is consumed in this one call: only its
     * first Y can differ from the carried solidity, so only it can hold a transition, and every
     * later Y in the run would be examined with no result. The transitions found are exactly the
     * ones the Y-by-Y scan finds. A run is never followed past {@code minY}. {@code runAt} may
     * return {@code null} (nothing known, for example a section with both solid and open states),
     * and then this examines just the one Y. Like the plain step, nothing is read -- neither
     * {@code runAt} nor {@code solidAt} -- unless {@code stillLoaded} is true.
     */
    static StepOutcome step(State state, boolean stillLoaded, IntPredicate solidAt, IntFunction<Run> runAt) {
        if (!stillLoaded || state.y() < state.minY()) {
            return step(state, stillLoaded, solidAt);
        }
        Run run = runAt.apply(state.y());
        if (run == null || run.length() <= 1) {
            return step(state, true, solidAt);
        }
        int length = Math.min(run.length(), state.y() - state.minY() + 1);
        StepResult result = UndergroundTransitionScan.step(state.y(), state.prevSolid(), y -> run.solid());
        List<Transition> accumulated = state.accumulated();
        if (result.transition() != null) {
            accumulated.add(result.transition());
        }
        return new StepOutcome(new State(state.y() - length, state.minY(), run.solid(), accumulated), null);
    }

    /**
     * One cave-scan step with bounded read batching. A uniform section run (see {@link Run}) is
     * still taken whole. Otherwise the step reads Y by Y, exactly as {@link #step(State, boolean,
     * IntPredicate)} does, down to the bottom of the current 16-block section at most, and stops
     * early as soon as {@code readTimeRemains} says this tick's time is spent. The first Y is
     * always read, so a step never makes less progress than the one-Y step, and a step that stops
     * early, or at the section bottom, resumes on its next call at the next unread Y with the same
     * solidity carried over. So the transitions found are exactly the Y-by-Y scan's, however the
     * column is cut into steps.
     *
     * @param readTimeRemains asked before each read after the first; reads are charged to the
     *                        tick's time budget through it
     */
    static StepOutcome stepBatched(State state, boolean stillLoaded, IntPredicate solidAt, IntFunction<Run> runAt,
            BooleanSupplier readTimeRemains) {
        if (!stillLoaded || state.y() < state.minY()) {
            return step(state, stillLoaded, solidAt);
        }
        Run run = runAt.apply(state.y());
        if (run != null && run.length() > 1) {
            return step(state, true, solidAt, y -> run);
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
