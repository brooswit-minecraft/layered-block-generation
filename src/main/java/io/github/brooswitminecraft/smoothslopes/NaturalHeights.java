package io.github.brooswitminecraft.smoothslopes;

import java.util.function.IntBinaryOperator;

/**
 * One chunk's natural surface as it was generated, before this mod or a player changed any block.
 * Saved with the chunk (see {@link SmoothSlopesAttachments}), so both sides of a chunk edge work
 * from the same numbers however far apart in time they are smoothed, across restarts included.
 * Free of Minecraft types.
 */
final class NaturalHeights {
    static final int COLUMNS = 16 * 16;

    /** Heights are stored from this far below zero; Minecraft's own limits are -2032 and 2032. */
    private static final int OFFSET = 4096;
    private static final int BITS = 13;
    private static final int MASK = (1 << BITS) - 1;
    private static final int EDITED = 1 << (2 * BITS);
    private static final int HALF_RAISED = EDITED << 1;
    private static final int GROUND_KIND = 2 * BITS + 2;
    private static final int HALF = HALF_RAISED | 7 << GROUND_KIND;

    private final int[] columns;
    private boolean pending;

    /** @param pending whether this chunk's surface still has to be smoothed */
    NaturalHeights(int[] columns, boolean pending) {
        if (columns.length != COLUMNS) {
            throw new IllegalArgumentException("expected " + COLUMNS + " columns, got " + columns.length);
        }
        this.columns = columns;
        this.pending = pending;
    }

    /**
     * @param ground natural ground height of the column at (x, z)
     * @param level the height a neighbour should slope toward: {@code ground}, or the top of the
     *              liquid standing on it
     */
    static NaturalHeights capture(IntBinaryOperator ground, IntBinaryOperator level, boolean pending) {
        int[] columns = new int[COLUMNS];
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int height = ground.applyAsInt(x, z);
                int depth = Math.clamp(level.applyAsInt(x, z) - height, 0, MASK);
                columns[x * 16 + z] = (height + OFFSET & MASK) | depth << BITS;
            }
        }
        return new NaturalHeights(columns, pending);
    }

    /** The top of the natural ground, as {@link ChunkSmoothing} has always measured it. */
    int ground(int x, int z) {
        return (columns[x * 16 + z] & MASK) - OFFSET;
    }

    /**
     * {@link #ground}, or the top of the liquid over it. Shores slope toward the water's surface
     * and not toward the bed below it, or they would sink under the waterline.
     */
    int level(int x, int z) {
        return ground(x, z) + (columns[x * 16 + z] >> BITS & MASK);
    }

    /** Whether somebody built or dug at this column's surface before it was smoothed. */
    boolean edited(int x, int z) {
        return (columns[x * 16 + z] & EDITED) != 0;
    }

    /** @return whether this changed anything */
    boolean markEdited(int x, int y, int z) {
        if (!pending || edited(x, z) || Math.abs(y - ground(x, z)) > 2) {
            return false;
        }
        // An edit also ends a raise that is between its two writes: whatever stands there now is
        // somebody's own, even where it is the very same block again.
        columns[x * 16 + z] = columns[x * 16 + z] & ~HALF | EDITED;
        return true;
    }

    /**
     * Whether this column got its new layer while the grass or thin snow under that layer still
     * waits to be converted. Saved, because a restart between those two writes finds the layer in
     * place and could not tell this column from one that is finished.
     */
    boolean halfRaised(int x, int z) {
        return (columns[x * 16 + z] & HALF_RAISED) != 0;
    }

    /** Which ground stood under the new layer when it was written, see {@link #halfRaise}. */
    int halfRaisedGround(int x, int z) {
        return columns[x * 16 + z] >> GROUND_KIND & 7;
    }

    /** @param ground 0 to 7, telling apart the grounds that get converted */
    void halfRaise(int x, int z, int ground) {
        columns[x * 16 + z] = columns[x * 16 + z] & ~HALF | HALF_RAISED | (ground & 7) << GROUND_KIND;
    }

    void endHalfRaise(int x, int z) {
        columns[x * 16 + z] &= ~HALF;
    }

    boolean pending() {
        return pending;
    }

    void surfaceFinished() {
        pending = false;
    }

    int[] packed() {
        return columns.clone();
    }

    /**
     * The height field {@link GentleSlope#targets} wants for the middle chunk.
     *
     * @param chunks the 3x3 chunks around it, {@code [(dx + 1) * 3 + dz + 1]}
     */
    static int[] field(NaturalHeights[] chunks) {
        int[] field = new int[GentleSlope.FIELD * GentleSlope.FIELD];
        for (int i = 0; i < GentleSlope.FIELD; i++) {
            int x = i - GentleSlope.REACH;
            for (int j = 0; j < GentleSlope.FIELD; j++) {
                int z = j - GentleSlope.REACH;
                field[i * GentleSlope.FIELD + j] = chunks[((x >> 4) + 1) * 3 + (z >> 4) + 1].level(x & 15, z & 15);
            }
        }
        return field;
    }
}
