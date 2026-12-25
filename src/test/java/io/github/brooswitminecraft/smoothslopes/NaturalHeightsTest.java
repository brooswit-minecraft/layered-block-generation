package io.github.brooswitminecraft.smoothslopes;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class NaturalHeightsTest {
    @Test
    void heightsSurviveBeingPacked() {
        NaturalHeights heights = NaturalHeights.capture((x, z) -> -2032 + x * 270 + z, (x, z) -> -2032 + x * 270 + z + (x == 3 ? 40 : 0), true);
        NaturalHeights again = new NaturalHeights(heights.packed(), heights.pending());
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
            assertEquals(-2032 + x * 270 + z, again.ground(x, z));
            assertEquals(again.ground(x, z) + (x == 3 ? 40 : 0), again.level(x, z));
            assertFalse(again.edited(x, z));
        }
        assertTrue(again.pending());
        again.surfaceFinished();
        assertFalse(again.pending());
        assertThrows(IllegalArgumentException.class, () -> new NaturalHeights(new int[255], true));
    }

    @Test
    void onlyAnEditAtAWaitingSurfaceIsRemembered() {
        NaturalHeights heights = NaturalHeights.capture((x, z) -> 64, (x, z) -> 70, true);
        assertFalse(heights.markEdited(4, 30, 5), "deep below");
        assertTrue(heights.markEdited(4, 63, 5), "the top block itself");
        assertFalse(heights.markEdited(4, 64, 5), "already known");
        assertTrue(heights.edited(4, 5));
        assertFalse(heights.edited(5, 4));
        assertEquals(64, heights.ground(4, 5));
        assertEquals(70, heights.level(4, 5));
        assertTrue(new NaturalHeights(heights.packed(), true).edited(4, 5), "and saved");
        heights.surfaceFinished();
        assertFalse(heights.markEdited(9, 63, 9), "finished land is never touched again, so there is nothing to note");
    }

    @Test
    void aHalfRaisedColumnIsSavedAndChangesNothingElse() {
        NaturalHeights heights = NaturalHeights.capture((x, z) -> 64, (x, z) -> 70, true);
        int[] before = heights.packed();
        for (int ground = 0; ground < 8; ground++) {
            heights.halfRaise(4, 5, ground);
            NaturalHeights again = new NaturalHeights(heights.packed(), true);
            assertTrue(again.halfRaised(4, 5) && !again.edited(4, 5));
            assertEquals(ground, again.halfRaisedGround(4, 5));
            assertFalse(again.halfRaised(5, 4));
            assertEquals(64, again.ground(4, 5));
            assertEquals(70, again.level(4, 5));
        }
        heights.endHalfRaise(4, 5);
        assertArrayEquals(before, heights.packed());
    }

    @Test
    void anEditEndsAHalfRaise() {
        NaturalHeights heights = NaturalHeights.capture((x, z) -> 64, (x, z) -> 70, true);
        heights.halfRaise(4, 5, 7);
        assertFalse(heights.markEdited(4, 61, 5), "deep below");
        assertTrue(heights.halfRaised(4, 5));
        assertTrue(heights.markEdited(4, 64, 5), "the new layer itself");
        assertTrue(heights.edited(4, 5) && !heights.halfRaised(4, 5));
        assertEquals(0, heights.halfRaisedGround(4, 5));
        assertEquals(64, heights.ground(4, 5));
        assertEquals(70, heights.level(4, 5));
    }

    /** Both chunks beside an edge must see the same land, each from its own nine records. */
    @Test
    void neighbouringChunksGiveOneSlopeAcrossTheirEdge() {
        NaturalHeights[][] land = new NaturalHeights[4][3];
        for (int cx = 0; cx < 4; cx++) for (int cz = 0; cz < 3; cz++) {
            int x0 = cx * 16;
            land[cx][cz] = NaturalHeights.capture((x, z) -> (int) Math.floor((x0 + x) * 0.1 + 64), (x, z) -> (int) Math.floor((x0 + x) * 0.1 + 64), true);
        }
        double last = Double.NaN;
        for (int cx = 1; cx <= 2; cx++) {
            NaturalHeights[] around = new NaturalHeights[9];
            for (int i = 0; i < 9; i++) around[i] = land[cx + i / 3 - 1][i % 3];
            double[] targets = GentleSlope.targets(NaturalHeights.field(around));
            for (int x = 0; x < 16; x++) {
                double height = targets[x * 16 + 7];
                if (!Double.isNaN(last)) {
                    assertTrue(height >= last && height - last <= 0.125, "step of " + (height - last) + " at " + (cx * 16 + x));
                }
                last = height;
            }
        }
    }

    @Test
    void aShoreSlopesTowardTheWaterNotTheBedBelowIt() {
        // Ground at 63 beside a lake: its bed lies at 55, its surface at 63.
        NaturalHeights shore = NaturalHeights.capture((x, z) -> x < 8 ? 55 : 63, (x, z) -> 63, true);
        NaturalHeights[] around = new NaturalHeights[9];
        java.util.Arrays.fill(around, shore);
        double[] targets = GentleSlope.targets(NaturalHeights.field(around));
        for (int x = 8; x < 16; x++) assertEquals(63.0, targets[x * 16 + 8], 0, "dry ground must not sink below the waterline");
    }
}
