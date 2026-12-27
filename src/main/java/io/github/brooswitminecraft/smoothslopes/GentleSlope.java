package io.github.brooswitminecraft.smoothslopes;

import java.util.Arrays;

/**
 * Pure maths for the surface of long, gentle hills, free of Minecraft types.
 *
 * <p>Natural terrain is stored as whole blocks, so a gentle hill is a staircase: wide flat
 * terraces with a one-block step between them. {@link SurfaceSmoother}'s 3x3 average only rounds
 * the step itself and leaves the terrace flat, which is a bump every few blocks. This class
 * instead treats each one-block step as a contour line at the half-block height between the two
 * terraces, and draws an even slope across the terrace from the step down on one side to the step
 * up on the other: a column a third of the way between them sits a third of the way up.
 *
 * <p>For every column: {@code M} is the median of its 3x3 heights (so a lone raised or sunken
 * block is not taken for a terrace), {@code down}/{@code up} are the distances, walked inside the
 * terrace, to the nearest column exactly one block lower/higher, and the height is
 * {@code M - 1/2 + down / (down + up)}. Both distances stop at {@link #FAR}: on a wide flat both
 * read {@code FAR} and the column stays exactly where it was. One 1-2-1 pass takes the crease off.
 * Next to a step of two blocks or more (a cliff, a ledge) the result is {@link SurfaceSmoother}'s
 * own 3x3 target, so those keep today's shape.
 *
 * <p>A column's result depends on nothing further than {@link #REACH} blocks away, so two chunks
 * that know the same natural heights get the same answer at their shared edge, whichever is done
 * first.
 */
final class GentleSlope {
    private GentleSlope() {}

    /** How far, in blocks, a column's result can depend on the natural heights around it. */
    static final int REACH = 10;
    /** Side of the height field {@link #targets} wants: a chunk plus {@link #REACH} on every side. */
    static final int FIELD = 16 + 2 * REACH;

    /** Distances are in tenths of a block, 10 straight and 14 diagonal; the edge of the next terrace is half a step away. */
    private static final int STRAIGHT = 10;
    private static final int DIAGONAL = 14;
    /** The furthest distance that still counts: 8.5 blocks. */
    static final int FAR = 85;
    private static final double MAX_SHIFT = 15.0 / 16.0;

    private static final int CELLS = FIELD * FIELD;
    private static final int[] STEP = {-FIELD - 1, -FIELD, -FIELD + 1, -1, 1, FIELD - 1, FIELD, FIELD + 1};
    private static final int[] COST = {DIAGONAL, STRAIGHT, DIAGONAL, STRAIGHT, STRAIGHT, DIAGONAL, STRAIGHT, DIAGONAL};

    /**
     * @param heights natural surface heights, {@code [(x + REACH) * FIELD + (z + REACH)]} for
     *                {@code x, z} in {@code -REACH .. 15 + REACH} around the chunk's own corner
     * @return the wanted surface height of the chunk's own columns, {@code [x * 16 + z]}, in whole
     *         sixteenths and never more than 15/16 from the natural height
     */
    static double[] targets(int[] heights) {
        if (heights.length != CELLS) {
            throw new IllegalArgumentException("expected " + CELLS + " heights, got " + heights.length);
        }
        double[] result = new double[16 * 16];
        if (isFlat(heights)) {
            Arrays.setAll(result, i -> heights[0]);
            return result;
        }
        int[] terrace = medians(heights);
        int[] down = distances(terrace, -1);
        int[] up = distances(terrace, 1);
        double[] slope = new double[CELLS];
        for (int x = REACH - 1; x <= REACH + 16; x++) {
            for (int z = REACH - 1; z <= REACH + 16; z++) {
                int i = x * FIELD + z;
                slope[i] = terrace[i] - 0.5 + down[i] / (double) (down[i] + up[i]);
            }
        }
        int[][] around = new int[3][3];
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int i = (x + REACH) * FIELD + z + REACH;
                result[x * 16 + z] = besideDrop(heights, i, around)
                        ? sixteenths(SurfaceSmoother.target(around))
                        : settle(slope, terrace[i], heights[i], i);
            }
        }
        return result;
    }

    /** The 18x18 heights of a chunk and its one-block border, padded outward to a full field. */
    static int[] padded(int[][] bordered) {
        int last = bordered.length - 1;
        int[] field = new int[CELLS];
        for (int x = 0; x < FIELD; x++) {
            for (int z = 0; z < FIELD; z++) {
                field[x * FIELD + z] = bordered[Math.clamp(x - REACH + 1, 0, last)][Math.clamp(z - REACH + 1, 0, last)];
            }
        }
        return field;
    }

    private static double settle(double[] slope, int terrace, int natural, int i) {
        double average = (4 * slope[i]
                + 2 * (slope[i - 1] + slope[i + 1] + slope[i - FIELD] + slope[i + FIELD])
                + slope[i - FIELD - 1] + slope[i - FIELD + 1] + slope[i + FIELD - 1] + slope[i + FIELD + 1]) / 16.0;
        double height = Math.clamp(average, terrace - 0.5, terrace + 0.5);
        return sixteenths(Math.clamp(height, natural - MAX_SHIFT, natural + MAX_SHIFT));
    }

    private static double sixteenths(double height) {
        return Math.floor(height * 16 + 0.5) / 16;
    }

    /** Fills {@code around} and tells whether any of the eight neighbours is two or more blocks off. */
    private static boolean besideDrop(int[] heights, int i, int[][] around) {
        boolean drop = false;
        for (int a = 0; a < 3; a++) {
            for (int b = 0; b < 3; b++) {
                int height = heights[i + (a - 1) * FIELD + b - 1];
                around[a][b] = height;
                drop |= Math.abs(height - heights[i]) >= 2;
            }
        }
        return drop;
    }

    private static boolean isFlat(int[] heights) {
        for (int height : heights) {
            if (height != heights[0]) return false;
        }
        return true;
    }

    /** The outermost ring has no full 3x3; {@link #REACH} is chosen so nothing ever looks there. */
    private static int[] medians(int[] heights) {
        int[] medians = new int[CELLS];
        Arrays.fill(medians, Integer.MIN_VALUE / 2);
        int[] window = new int[9];
        for (int x = 1; x < FIELD - 1; x++) {
            for (int z = 1; z < FIELD - 1; z++) {
                int i = x * FIELD + z;
                int count = 0;
                for (int a = -FIELD; a <= FIELD; a += FIELD) {
                    for (int b = -1; b <= 1; b++) {
                        int height = heights[i + a + b];
                        int at = count++;
                        while (at > 0 && window[at - 1] > height) {
                            window[at] = window[--at];
                        }
                        window[at] = height;
                    }
                }
                medians[i] = window[4];
            }
        }
        return medians;
    }

    /**
     * Shortest walk inside each terrace to a column {@code step} higher, capped at {@link #FAR}.
     * One queue per distance keeps this a single visit per column instead of repeated sweeps.
     */
    private static int[] distances(int[] terrace, int step) {
        int[] distance = new int[CELLS];
        Arrays.fill(distance, FAR);
        int[] next = new int[CELLS * 9]; // linked entries: (cell, entry behind it in the same queue)
        int[] cells = new int[next.length];
        int[] heads = new int[FAR];
        Arrays.fill(heads, -1);
        int used = 0;
        for (int x = 1; x < FIELD - 1; x++) {
            for (int z = 1; z < FIELD - 1; z++) {
                int i = x * FIELD + z;
                int nearest = FAR;
                for (int n = 0; n < 8; n++) {
                    if (terrace[i + STEP[n]] == terrace[i] + step) nearest = Math.min(nearest, COST[n] / 2);
                }
                if (nearest < FAR) {
                    distance[i] = nearest;
                    cells[used] = i;
                    next[used] = heads[nearest];
                    heads[nearest] = used++;
                }
            }
        }
        for (int d = 0; d < FAR; d++) {
            for (int entry = heads[d]; entry >= 0; entry = next[entry]) {
                int i = cells[entry];
                if (distance[i] != d) continue; // reached by a shorter walk already
                for (int n = 0; n < 8; n++) {
                    int to = i + STEP[n];
                    int through = d + COST[n];
                    if (terrace[to] == terrace[i] && through < distance[to]) {
                        distance[to] = through;
                        cells[used] = to;
                        next[used] = heads[through];
                        heads[through] = used++;
                    }
                }
            }
        }
        return distance;
    }
}
