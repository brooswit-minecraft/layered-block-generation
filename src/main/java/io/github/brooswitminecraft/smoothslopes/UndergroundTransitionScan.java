package io.github.brooswitminecraft.smoothslopes;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;

/**
 * MINECRAFT-630: the pure core of {@link ChunkSmoothing}'s underground/overhang column scan, kept
 * free of Minecraft types (same pattern as {@link CaveTransitionMath}, {@link SmoothColumnRules},
 * {@link StructureBounds} and {@link StructureProtection}) so it is unit-testable without booting
 * -- referencing {@link ChunkSmoothing} itself from a test forces the JVM to load/verify every
 * Minecraft type it touches, which the fast unit-test run does not have on its classpath at all
 * (confirmed live: {@code NoClassDefFoundError} on a vanilla NeoForge class merely from calling an
 * unrelated static method on {@link ChunkSmoothing}).
 *
 * <p>Previously bounded by a surface-relative depth cutoff ({@code MAX_UNDERGROUND_DEPTH} = 48)
 * and a per-column transition-count cutoff ({@code MAX_UNDERGROUND_TRANSITIONS} = 6), both removed
 * so a deep cave's Nth floor/ceiling and a high detached mass's exposed underside are found
 * regardless of how far they sit from the generated surface. This scan stays bounded in actual
 * work anyway: it is one array walk no deeper than the dimension's own (finite) build height, over
 * blocks already loaded as part of the chunk being smoothed, so {@link ChunkSmoothing} needs no
 * extra time budget here -- the per-tick chunk budget it already has
 * ({@code SmoothSlopesListener.MAX_CHUNKS_PER_TICK}) is what bounds processing time.
 */
final class UndergroundTransitionScan {
    /** One exposed cave floor or ceiling transition: see {@link ChunkSmoothing.Transition}. */
    record Transition(boolean ceiling, int topSolidY) {}

    /**
     * The result of examining exactly one {@code y}: whether it's solid, and the {@link Transition}
     * found there relative to the previous {@code y}'s solidity, or {@code null} if it didn't flip.
     */
    record StepResult(boolean solid, Transition transition) {}

    private UndergroundTransitionScan() {}

    /**
     * Walks {@code y} downward from {@code startY} to {@code minY} (both inclusive), using
     * {@code solidAt} to test each one, and records a {@link Transition} every time solid/air
     * flips. {@code startY + 1} is always treated as solid ground, matching
     * {@link ChunkSmoothing}'s own {@code naturalSurface - 1} convention. Unbounded in both depth
     * and transition count: the caller supplies {@code minY} (the dimension's own
     * {@code getMinBuildHeight()}), and every transition found between {@code startY} and
     * {@code minY} is returned.
     */
    static List<Transition> scan(int startY, int minY, IntPredicate solidAt) {
        List<Transition> out = new ArrayList<>();
        boolean prevSolid = true; // startY + 1 is solid ground
        for (int y = startY; y >= minY; y--) {
            StepResult result = step(y, prevSolid, solidAt);
            if (result.transition() != null) {
                out.add(result.transition());
            }
            prevSolid = result.solid();
        }
        return out;
    }

    /**
     * MINECRAFT-630 review: the single-{@code Y} primitive {@link #scan} is built from, exposed
     * directly so a caller can walk a column one Y at a time across many calls (resuming at the
     * next Y, carrying {@code prevSolid} forward itself) instead of scanning an entire, potentially
     * very tall column in one call -- see {@link ChunkSmoothing}'s halo-scan resumption, which is
     * what actually needs this. {@code solidAt} is called exactly once per call, so it is safe to
     * use even when it has a cost or side effect (e.g. counting real block reads).
     */
    static StepResult step(int y, boolean prevSolid, IntPredicate solidAt) {
        boolean solid = solidAt.test(y);
        Transition transition = solid == prevSolid ? null
                : solid
                        ? new Transition(false, y) // air above, newly solid below: a floor
                        : new Transition(true, y + 1); // solid above, newly air below: a ceiling
        return new StepResult(solid, transition);
    }
}
