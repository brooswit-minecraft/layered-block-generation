package io.github.brooswitminecraft.smoothslopes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import java.util.function.IntBinaryOperator;
import java.util.function.ToDoubleBiFunction;

import org.junit.jupiter.api.Test;

class GentleSlopeTest {
    private static final int CHUNKS = 4;
    private static final int SIZE = CHUNKS * 16;

    private static IntBinaryOperator hill(double rise) {
        return (x, z) -> (int) Math.floor(64.5 + x * rise);
    }

    /** Every chunk worked out on its own, from the natural heights around it alone. */
    private static double[][] smooth(IntBinaryOperator natural) {
        double[][] result = new double[SIZE][SIZE];
        for (int cx = 0; cx < CHUNKS; cx++) {
            for (int cz = 0; cz < CHUNKS; cz++) {
                double[] targets = chunk(natural, cx * 16, cz * 16);
                for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
                    result[cx * 16 + x][cz * 16 + z] = targets[x * 16 + z];
                }
            }
        }
        return result;
    }

    private static double[] chunk(IntBinaryOperator natural, int x0, int z0) {
        int[] field = new int[GentleSlope.FIELD * GentleSlope.FIELD];
        for (int i = 0; i < field.length; i++) {
            field[i] = natural.applyAsInt(x0 + i / GentleSlope.FIELD - GentleSlope.REACH, z0 + i % GentleSlope.FIELD - GentleSlope.REACH);
        }
        return GentleSlope.targets(field);
    }

    private static double[][] threeByThree(IntBinaryOperator natural) {
        double[][] result = new double[SIZE][SIZE];
        for (int x = 0; x < SIZE; x++) for (int z = 0; z < SIZE; z++) {
            int[][] around = new int[3][3];
            for (int a = 0; a < 3; a++) for (int b = 0; b < 3; b++) around[a][b] = natural.applyAsInt(x + a - 1, z + b - 1);
            result[x][z] = SurfaceSmoother.target(around);
        }
        return result;
    }

    private static double biggestStep(double[][] heights) {
        double biggest = 0;
        for (int x = 1; x < SIZE; x++) for (int z = 1; z < SIZE; z++) {
            biggest = Math.max(biggest, Math.max(Math.abs(heights[x][z] - heights[x - 1][z]),
                    Math.abs(heights[x][z] - heights[x][z - 1])));
        }
        return biggest;
    }

    /** Root mean square distance from the even slope, after taking out the constant offset. */
    private static double unevenness(double[][] heights, ToDoubleBiFunction<Integer, Integer> slope) {
        double sum = 0;
        double squares = 0;
        for (int x = 0; x < SIZE; x++) for (int z = 0; z < SIZE; z++) {
            double off = heights[x][z] - slope.applyAsDouble(x, z);
            sum += off;
            squares += off * off;
        }
        double mean = sum / (SIZE * SIZE);
        return Math.sqrt(squares / (SIZE * SIZE) - mean * mean);
    }

    @Test
    void aOneInFiveHillBecomesOneSlope() {
        double[][] before = threeByThree(hill(0.2));
        double[][] after = smooth(hill(0.2));
        assertEquals(0.5, biggestStep(before), 1e-9, "the 3x3 average leaves half-block jumps");
        assertTrue(biggestStep(after) <= 0.25, "biggest step " + biggestStep(after));
        assertTrue(unevenness(before, (x, z) -> x * 0.2) > 0.15);
        assertTrue(unevenness(after, (x, z) -> x * 0.2) < 0.025, "unevenness " + unevenness(after, (x, z) -> x * 0.2));
    }

    @Test
    void aOneInTenHillBecomesOneSlope() {
        double[][] before = threeByThree(hill(0.1));
        double[][] after = smooth(hill(0.1));
        assertEquals(0.5, biggestStep(before), 1e-9, "the 3x3 average leaves half-block jumps");
        assertTrue(biggestStep(after) <= 0.125, "biggest step " + biggestStep(after));
        assertTrue(unevenness(before, (x, z) -> x * 0.1) > 0.2);
        assertTrue(unevenness(after, (x, z) -> x * 0.1) < 0.025, "unevenness " + unevenness(after, (x, z) -> x * 0.1));
    }

    @Test
    void aHillAcrossTheGridIsEvenToo() {
        IntBinaryOperator diagonal = (x, z) -> (int) Math.floor(64.5 + (x + z) * 0.0707);
        double[][] after = smooth(diagonal);
        assertTrue(biggestStep(after) <= 0.1875, "biggest step " + biggestStep(after));
        assertTrue(unevenness(after, (x, z) -> (x + z) * 0.0707) < 0.05);
    }

    @Test
    void flatGroundStaysExactlyWhereItIs() {
        for (double height : chunk((x, z) -> 64, 0, 0)) assertEquals(64.0, height, 0);
    }

    @Test
    void aWideFlatStaysFlatAwayFromItsEdge() {
        // One step down at x = 4, one step up at x = 30: nothing within reach of the middle.
        IntBinaryOperator plain = (x, z) -> x < -24 ? 63 : x >= 30 ? 65 : 64;
        double[] targets = chunk(plain, 0, 0);
        for (double height : targets) assertEquals(64.0, height, 0);
    }

    @Test
    void besideACliffTheOldRoundingIsKept() {
        IntBinaryOperator cliff = (x, z) -> x < 8 ? 64 : 80;
        double[][] before = threeByThree(cliff);
        double[][] after = smooth(cliff);
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
            assertEquals(Math.floor(before[x][z] * 16 + 0.5) / 16, after[x][z], 1e-9, "column " + x + "," + z);
        }
        assertEquals(64.0, after[5][5], 0, "the flat at the foot of a cliff stays flat");
        assertEquals(80.0, after[11][5], 0, "and so does the top");
    }

    @Test
    void aLoneBlockDoesNotBendTheHillAroundIt() {
        IntBinaryOperator plain = hill(0.1);
        IntBinaryOperator speckled = (x, z) -> plain.applyAsInt(x, z) + (x == 23 && z == 23 ? 1 : 0);
        double[][] clean = smooth(plain);
        double[][] after = smooth(speckled);
        for (int x = 0; x < SIZE; x++) for (int z = 0; z < SIZE; z++) {
            if (Math.abs(x - 23) <= 1 && Math.abs(z - 23) <= 1) continue; // beside a two-block step the old rounding applies
            assertEquals(clean[x][z], after[x][z], 1e-9, "column " + x + "," + z);
        }
    }

    @Test
    void noColumnMovesAWholeBlock() {
        Random random = new Random(7);
        int[][] rough = new int[SIZE + 40][SIZE + 40];
        for (int[] row : rough) for (int i = 0; i < row.length; i++) row[i] = 60 + random.nextInt(4);
        double[][] after = smooth((x, z) -> rough[x + 20][z + 20]);
        for (int x = 0; x < SIZE; x++) for (int z = 0; z < SIZE; z++) {
            assertTrue(Math.abs(after[x][z] - rough[x + 20][z + 20]) <= 15.0 / 16.0);
            assertEquals(after[x][z] * 16, Math.rint(after[x][z] * 16), 0, "whole sixteenths only");
        }
    }

    /** What lies further away than a chunk is told about must not matter, or two chunks could disagree. */
    @Test
    void nothingBeyondTheKnownBorderChangesTheResult() {
        for (int seed = 0; seed < 40; seed++) {
            Random random = new Random(seed);
            double fx = random.nextDouble() * 0.2;
            double fz = random.nextDouble() * 0.2;
            IntBinaryOperator land = (x, z) -> (int) Math.floor(64 + 2.5 * Math.sin(x * fx) + 2.5 * Math.cos(z * fz));
            int reach = GentleSlope.REACH;
            // The same ground seen from chunks whose corner is one block further on every time: the
            // shared columns see different amounts of land beyond them.
            double[] whole = chunk(land, 0, 0);
            for (int shift = 1; shift < 16; shift += 7) {
                double[] shifted = chunk(land, shift, shift);
                for (int x = shift; x < 16; x++) for (int z = shift; z < 16; z++) {
                    assertEquals(whole[x * 16 + z], shifted[(x - shift) * 16 + z - shift], 0,
                            "seed " + seed + " column " + x + "," + z + " at reach " + reach);
                }
            }
        }
    }

    @Test
    void theOneBlockBorderIsPaddedOutward() {
        int[][] bordered = new int[18][18];
        for (int x = 0; x < 18; x++) for (int z = 0; z < 18; z++) bordered[x][z] = 100 * x + z;
        int[] field = GentleSlope.padded(bordered);
        int r = GentleSlope.REACH;
        assertEquals(0, field[0]);
        assertEquals(100 * 17 + 17, field[field.length - 1]);
        assertEquals(100 * 6 + 9, field[(5 + r) * GentleSlope.FIELD + 8 + r]);
    }
}
