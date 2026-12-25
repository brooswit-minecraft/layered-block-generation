package io.github.brooswitminecraft.smoothslopes;

import java.util.function.BooleanSupplier;

/**
 * How long one new chunk's surface waits for liquid that is still on its way. A stream generates as
 * its spring alone and only flows once the chunk ticks, so ground it is about to cover looks dry at
 * first. The wait is per chunk and always ends: liquid that never comes to rest holds a surface for
 * {@link #LIMIT_TICKS} and no longer. Free of Minecraft types.
 */
final class LiquidWait {
    /** Ten seconds. */
    static final int LIMIT_TICKS = 200;

    private boolean started;
    private long since;
    private long askedAt;
    private boolean holds;

    /**
     * @param liquidMoves asked once per tick at most, and never again once the limit is reached
     * @return whether nothing of this surface may be written during this tick
     */
    boolean holds(long tick, BooleanSupplier liquidMoves) {
        if (!started) {
            since = tick;
        } else if (tick == askedAt) {
            return holds;
        }
        started = true;
        askedAt = tick;
        holds = tick - since < LIMIT_TICKS && liquidMoves.getAsBoolean();
        return holds;
    }

    /** The chunk was unloaded: its liquid stood still, so that time must not count. */
    void startOver() {
        started = false;
    }
}
