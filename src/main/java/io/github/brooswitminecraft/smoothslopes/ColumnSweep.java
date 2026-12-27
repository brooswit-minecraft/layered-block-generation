package io.github.brooswitminecraft.smoothslopes;

import java.util.function.IntUnaryOperator;

/**
 * MINECRAFT-630 review (comment 58425/58426): the surface and underground/overhang passes each
 * hand-rolled an identical "round-robin sweep over independent lanes, each with its own ordered
 * steps, skip a lane whose current step reports its own dependency isn't ready yet and try a
 * different lane instead, mark a lane done once every one of its steps has advanced" loop (see
 * {@link ChunkSmoothing#stepSurfaceColumn} and {@link ChunkSmoothing#stepInteriorColumn}) --
 * reviewed as correct by inspection, but with no production-path regression actually exercising
 * THAT orchestration: the border predicates and {@link RoundRobinWork}'s own cursor mechanics
 * were each fast-tested in isolation, never the "pending deep write -> no write/no advance ->
 * other lanes still progress -> ready -> resumes and completes exactly once" sequence together,
 * through the real code.
 *
 * <p>Extracted here, pure (no Minecraft types, built directly on {@link RoundRobinWork}), so BOTH
 * passes now delegate their real orchestration to this ONE class -- a fast test exercising {@link
 * #tryStep} IS exercising the real production seam, not a parallel reimplementation that could
 * drift from it.
 */
final class ColumnSweep {
    /**
     * The outcome of attempting one lane's current step: {@code ADVANCE} (it succeeded, whether
     * or not anything was actually written -- move this lane to its next step, or mark it done if
     * that was its last one); {@code DEFER} (this lane's own dependency, e.g. a cross-chunk
     * neighbour, isn't ready -- leave it exactly where it is and try a different lane instead);
     * {@code ABORT} (a dependency SHARED across every lane, e.g. a tick-wide write budget, is
     * exhausted -- stop the whole sweep now, trying a different lane would not help); {@code
     * DONE} (skip every remaining step for this lane at once and mark it done now, e.g. a column
     * inside a structure's footprint, where no further step could ever do anything anyway).
     */
    enum StepOutcome { ADVANCE, DEFER, ABORT, DONE }

    @FunctionalInterface
    interface Step {
        StepOutcome run(int lane, int stepIndex);
    }

    private final RoundRobinWork lanes;
    private final int[] nextStep;
    private final IntUnaryOperator stepCount;

    /** @param stepCount how many ordered steps lane {@code i} has; may read state not yet populated at construction time, since it is only ever called lazily, per lane, as that lane is actually swept. */
    ColumnSweep(int laneCount, IntUnaryOperator stepCount) {
        this.lanes = new RoundRobinWork(laneCount);
        this.nextStep = new int[laneCount];
        this.stepCount = stepCount;
    }

    boolean allDone() {
        return lanes.allDone();
    }

    /** @return whether some lane made real progress this call; {@code false} means every pending lane is currently deferred, or an {@code ABORT} stopped the sweep, or nothing remains. */
    boolean tryStep(Step step) {
        int attempts = lanes.remainingCount();
        for (int attempt = 0; attempt < attempts; attempt++) {
            int lane = lanes.next();
            StepOutcome outcome = step.run(lane, nextStep[lane]);
            switch (outcome) {
                case ADVANCE -> {
                    nextStep[lane]++;
                    if (nextStep[lane] >= stepCount.applyAsInt(lane)) {
                        lanes.markDone(lane);
                    }
                    return true;
                }
                case DEFER -> {
                    continue;
                }
                case ABORT -> {
                    return false;
                }
                case DONE -> {
                    lanes.markDone(lane);
                    return true;
                }
            }
        }
        return false;
    }
}
