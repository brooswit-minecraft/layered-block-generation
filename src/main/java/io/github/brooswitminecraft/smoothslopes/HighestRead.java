package io.github.brooswitminecraft.smoothslopes;

import java.util.function.BooleanSupplier;

/**
 * The highest of a list of Y values, read under this tick's time limit. The first {@link #ALWAYS}
 * are read whatever the clock says, so a busy tick still learns something; past those, reading goes
 * on only while there is time. A list that couldn't be read to its end counts as reaching any height.
 * Free of Minecraft types.
 */
final class HighestRead {
    static final int NONE = Integer.MIN_VALUE;
    static final int UNREAD = Integer.MAX_VALUE;
    /** Far more than an ordinary chunk has queued. */
    static final int ALWAYS = 256;
    /** Past those, the clock is looked at once in so many. */
    private static final int BATCH = 64;

    private final BooleanSupplier timeRemains;
    private int highest = NONE;
    private int read;

    HighestRead(BooleanSupplier timeRemains) {
        this.timeRemains = timeRemains;
    }

    /** Asked before every read. */
    boolean mayRead() {
        if (highest == UNREAD) return false;
        if (read >= ALWAYS && read % BATCH == 0 && !timeRemains.getAsBoolean()) {
            highest = UNREAD;
            return false;
        }
        read++;
        return true;
    }

    void found(int y) {
        if (y > highest) highest = y;
    }

    int highest() {
        return highest;
    }
}
