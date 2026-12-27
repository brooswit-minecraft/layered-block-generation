package io.github.brooswitminecraft.smoothslopes;

/**
 * MINECRAFT-630 review: the mutable, per-level, per-tick remaining surface and interior write allotment
 * {@link ChunkSmoothing} actually shares across every chunk drained in the same tick. Previously a
 * bare {@code int[1]} decremented once per COLUMN; that undercounted a rising grass/snow column,
 * which calls {@code set} twice (the new layered cell, then the dirt/snow conversion underneath)
 * -- so the promised cap was never an actual limit on real block writes. This now tracks and
 * charges the REAL number of writes a column needs ({@link #canAfford}/{@link #consume}), and a
 * column whose own whole operation doesn't fit in what remains must be deferred completely intact
 * (no partial write, cursor unchanged) rather than split -- {@link #canAfford} is how a caller
 * checks that BEFORE performing any part of a multi-write operation.
 *
 * <p>Pure (no Minecraft types) and stateful -- unlike a free function, this is the actual object
 * instance {@link ChunkSmoothing} mutates in production, kept in its own class specifically so a
 * test can hold and drive the SAME instance (not reimplement its bookkeeping) to exercise the real
 * reset/consume policy without booting.
 *
 * <p>MINECRAFT-630 review (Zippy, comments 58273/58275): a fixed WRITE-COUNT cap alone does not
 * truthfully bound processing TIME -- the ticket's own original requirement -- when a coinstalled
 * mod's write hook (confirmed live: Sable's {@code LevelAccelerator.grabChunkFast} sampled
 * alongside {@code ChunkSmoothing.applySurfacePlan} in 13 server samples of a stalled tick) makes
 * each real {@code setBlock} far more expensive than assumed. {@link #timeRemains} adds a genuine
 * wall-clock ceiling alongside the existing count: once it elapses, no matter how much count
 * remains, further writes stop for this tick and resume on a later one -- the one thing that stays
 * true regardless of how expensive any given write turns out to be.
 *
 * <p>MINECRAFT-630 review (task-review-opus, found on 93da708 before any matching Zippy rerun):
 * that time ceiling alone could LIVELOCK, not merely slow down, a persistently busy tick -- {@code
 * beginTick} starts the deadline before the listener's own queue/lookup overhead runs, so if that
 * overhead alone consistently eats the whole ceiling before {@code stepSurfaceColumn} ever checks
 * it, EVERY tick finds time already expired before a single write is attempted, deferring forever
 * with zero progress (the same scenario recurring indefinitely, not just a slow one). {@link
 * #timeRemains} now also allows the exception that, as long as this shared tick-wide budget hasn't
 * written anything AT ALL yet this tick, time is treated as still remaining -- guaranteeing at
 * least one column's worth of real forward progress exists somewhere in the tick no matter how
 * busy it is, while every write AFTER that first one stays bounded by the ceiling exactly as
 * before.
 */
final class TickWriteBudget {
    private int remaining;
    private long deadlineNanos = Long.MAX_VALUE;
    private long readDeadlineNanos = Long.MAX_VALUE;
    private boolean consumedAnyThisTick;

    TickWriteBudget(int total) {
        this.remaining = total;
    }

    /** Resets this budget to {@code total} for a new tick, discarding whatever was left of the previous one, with no time ceiling. */
    void reset(int total) {
        this.remaining = total;
        this.deadlineNanos = Long.MAX_VALUE;
        this.readDeadlineNanos = Long.MAX_VALUE;
        this.consumedAnyThisTick = false;
    }

    /**
     * Resets this budget to {@code total}, AND to a wall-clock ceiling of {@code nowNanos +
     * timeBudgetNanos} -- see {@link #timeRemains}.
     */
    void reset(int total, long nowNanos, long timeBudgetNanos) {
        this.remaining = total;
        this.deadlineNanos = nowNanos + timeBudgetNanos;
        this.readDeadlineNanos = nowNanos + timeBudgetNanos / 2;
        this.consumedAnyThisTick = false;
    }

    /** @return whether a column needing exactly {@code cost} writes can be performed right now without exceeding what remains. */
    boolean canAfford(int cost) {
        return cost <= remaining;
    }

    /**
     * @return whether {@code nowNanos} is still within this budget's own time ceiling (always
     *         true after the no-ceiling {@link #reset(int)}) -- OR nothing has been written yet
     *         this tick at all, guaranteeing at least one column's own real forward progress
     *         regardless of how much upstream overhead already consumed before this was ever
     *         checked (see this class's own livelock note above).
     */
    boolean timeRemains(long nowNanos) {
        return nowNanos < deadlineNanos || !consumedAnyThisTick;
    }

    /** Charges {@code cost} writes against what remains. Callers must only call this after {@link #canAfford} confirmed it fits. */
    /**
     * @return whether read-only work (the cave scan) may read one more block at {@code nowNanos}.
     *         Reads use only the first half of this tick's time window, so batched reads can never
     *         take time the surface and underground writes need: a read stops batching as soon as
     *         half the window has passed, however much of it the writes used. There is no "nothing
     *         done yet" exception: a cave-scan step always reads its first block anyway, so past
     *         this point the scan falls back to one block per step, as before batching.
     */
    boolean readTimeRemains(long nowNanos) {
        return nowNanos < readDeadlineNanos;
    }

    void consume(int cost) {
        remaining -= cost;
        consumedAnyThisTick = true;
    }

    /** One ready interior transition attempts exactly one write. Abort leaves its sweep index intact. */
    ColumnSweep.StepOutcome tryInteriorWrite(long nowNanos, Runnable write) {
        if (!canAfford(1) || !timeRemains(nowNanos)) {
            return ColumnSweep.StepOutcome.ABORT;
        }
        write.run();
        consume(1);
        return ColumnSweep.StepOutcome.ADVANCE;
    }

    int remaining() {
        return remaining;
    }
}
