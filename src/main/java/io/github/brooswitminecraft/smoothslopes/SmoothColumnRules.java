package io.github.brooswitminecraft.smoothslopes;

import java.util.function.BooleanSupplier;
import java.util.function.IntPredicate;

import io.github.brooswitminecraft.layeredslopes.LayerMath;

/**
 * The pure decision for one column of worldgen smoothing, free of Minecraft types.
 * {@link ChunkSmoothing} reads the real blocks at a column into a {@link TopKind} and two
 * booleans, calls {@link #plan}, and turns the result back into actual block writes; this class
 * never touches a {@code BlockState}.
 */
public final class SmoothColumnRules {
    private SmoothColumnRules() {}

    /** What the column's top block is, as far as this decision cares. */
    public enum TopKind {
        /** No layered form at all (or not plain natural ground): the column is left untouched. */
        NONE,
        /** Grass, mycelium or podzol: a covered top turns to dirt when the surface rises over it. */
        GRASSY,
        /**
         * A thin vanilla snow layer: unlike every other kind, it is not already a full cube, so a rising
         * surface has to make it one first before adding a new cell on top of it.
         */
        SNOW,
        /** Anything else with a layered form (stone, dirt, a full snow block, ...). */
        PLAIN,
        /** A full bedrock seal may receive a decorative rise into air, but must never be thinned. */
        BEDROCK,
    }

    /** What happens to a column, and how full the moved cell ends up (0 when that's not meaningful). */
    public enum Outcome { BLOCKED, UNCHANGED, RISE, RISE_WITH_GRASS_CONVERSION, RISE_WITH_SNOW_CONVERSION, DROP_TO_EMPTY, DROP_TO_PARTIAL }

    public record Plan(Outcome outcome, int layers) {
        private static final Plan BLOCKED = new Plan(Outcome.BLOCKED, 0);
        private static final Plan UNCHANGED = new Plan(Outcome.UNCHANGED, 0);
    }

    /**
     * Raises a column whose ground changes under the new layer: both writes now, or neither.
     * A layer over ground that still waits for its own write must never be left for later, because a
     * save, a stop or somebody's shovel could then come between the two.
     *
     * @param stillFits whether both blocks are what the first write left; if not, the second is dropped
     */
    static ColumnSweep.StepOutcome raiseAndConvert(TickWriteBudget budget, BooleanSupplier ready,
            Runnable raise, BooleanSupplier stillFits, Runnable convert) {
        if (!budget.canAfford(2) || !budget.timeRemains(System.nanoTime())) {
            return ColumnSweep.StepOutcome.ABORT;
        }
        if (!ready.getAsBoolean()) {
            return ColumnSweep.StepOutcome.DEFER;
        }
        raise.run();
        budget.consume(1);
        if (stillFits.getAsBoolean()) {
            convert.run();
            budget.consume(1);
        }
        return ColumnSweep.StepOutcome.ADVANCE;
    }

    /** A floor needs support below; a ceiling needs both room below and support above. */
    static boolean canInspectTop(int topY, boolean ceiling, int minY, int maxY) {
        return topY > minY && topY < maxY && (!ceiling || topY + 1 < maxY);
    }

    /** An out-of-world destination is blocked; above the last legal cell there is no fluid. */
    static boolean layerBlocked(Outcome outcome, int topY, int openY, int minY, int maxY, IntPredicate wetAt) {
        int destination;
        switch (outcome) {
            case RISE, RISE_WITH_GRASS_CONVERSION, RISE_WITH_SNOW_CONVERSION -> destination = openY;
            case DROP_TO_PARTIAL -> destination = topY;
            default -> { return false; }
        }
        return destination < minY || destination >= maxY
                || (destination + 1 < maxY && wetAt.test(destination + 1));
    }

    /**
     * @param kind what the current top block is
     * @param coverIsAir whether the cell directly above the top block is air
     * @param belowOccludes whether the cell directly below the top block is solid enough to support it
     * @param surface the natural (pre-smoothing) surface height of this column
     * @param cell where {@link SurfaceSmoother} says the smoothed surface actually falls
     */
    public static Plan plan(TopKind kind, boolean coverIsAir, boolean belowOccludes, int surface, SurfaceSmoother.Cell cell) {
        if (kind == TopKind.NONE || !coverIsAir || !belowOccludes) {
            return Plan.BLOCKED;
        }
        if (cell.y() == surface - 1 && cell.layers() == LayerMath.MAX_LAYERS) {
            return Plan.UNCHANGED; // the surface did not move
        }
        if (cell.y() == surface && cell.layers() == 0) {
            return Plan.UNCHANGED;
        }
        if (cell.y() >= surface) {
            if (cell.layers() == 0) {
                return Plan.UNCHANGED;
            }
            Outcome outcome = switch (kind) {
                case GRASSY -> Outcome.RISE_WITH_GRASS_CONVERSION;
                case SNOW -> Outcome.RISE_WITH_SNOW_CONVERSION;
                default -> Outcome.RISE;
            };
            return new Plan(outcome, cell.layers());
        }
        if (kind == TopKind.BEDROCK) return Plan.BLOCKED;
        return cell.layers() == 0 ? new Plan(Outcome.DROP_TO_EMPTY, 0) : new Plan(Outcome.DROP_TO_PARTIAL, cell.layers());
    }
}
