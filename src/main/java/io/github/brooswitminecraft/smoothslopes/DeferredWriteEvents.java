package io.github.brooswitminecraft.smoothslopes;

/**
 * Decides what the interior pass's debug log should say about a deep floor/ceiling transition
 * that was held back because a neighbouring chunk wasn't ready for Sable.
 *
 * <p>MINECRAFT-630 review (comment 4981211402): {@code ADVANCE} also covers transitions that
 * resolve with nothing to write (BLOCKED, UNCHANGED, or a fluid in the way), so an advance alone
 * must never be logged as a write. Only a write that actually ran and left the requested state in
 * the chunk counts as applied. Pure, so the decision is unit-tested without a server.
 */
final class DeferredWriteEvents {

    /** What one step did to a transition, as far as the log is concerned. */
    enum Event {
        /** Nothing worth logging: a routine step, a repeat deferral, or a budget stop. */
        NONE,
        /** First time this transition was held back for an unready neighbour. */
        DEFERRED,
        /** A held-back transition was written, and the chunk now holds the requested state. */
        APPLIED,
        /** A held-back transition's write ran, but the chunk didn't keep the requested state. */
        NOT_APPLIED,
        /** A held-back transition advanced with no write at all (it no longer needed one). */
        RESOLVED_WITHOUT_WRITE
    }

    /** Whether this step ran a write, and whether the requested state stuck. */
    enum Write { NONE, LANDED, REJECTED }

    private DeferredWriteEvents() {
    }

    /**
     * @param wasPending whether this transition was already held back before this step
     * @param outcome    what the step returned
     * @param write      the write this step actually ran, if any
     */
    static Event classify(boolean wasPending, ColumnSweep.StepOutcome outcome, Write write) {
        return switch (outcome) {
            case DEFER -> wasPending ? Event.NONE : Event.DEFERRED;
            case ADVANCE -> !wasPending ? Event.NONE : switch (write) {
                case NONE -> Event.RESOLVED_WITHOUT_WRITE;
                case LANDED -> Event.APPLIED;
                case REJECTED -> Event.NOT_APPLIED;
            };
            case ABORT, DONE -> Event.NONE;
        };
    }

    /** Whether the transition is still held back after this step. A budget stop keeps it held. */
    static boolean pendingAfter(boolean wasPending, ColumnSweep.StepOutcome outcome) {
        return outcome == ColumnSweep.StepOutcome.DEFER
                || (wasPending && outcome == ColumnSweep.StepOutcome.ABORT);
    }
}
