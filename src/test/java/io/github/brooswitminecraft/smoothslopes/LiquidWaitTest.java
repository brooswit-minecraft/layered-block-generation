package io.github.brooswitminecraft.smoothslopes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LiquidWaitTest {
    @Test
    void aDrySurfaceIsNeverHeld() {
        LiquidWait wait = new LiquidWait();
        for (long tick = 50; tick < 60; tick++) assertFalse(wait.holds(tick, () -> false));
    }

    @Test
    void holdsUntilTheLiquidRestsAndAgainWhenMoreArrives() {
        LiquidWait wait = new LiquidWait();
        assertTrue(wait.holds(0, () -> true));
        assertTrue(wait.holds(80, () -> true));
        assertFalse(wait.holds(84, () -> false));
        assertTrue(wait.holds(90, () -> true));
        assertFalse(wait.holds(LiquidWait.LIMIT_TICKS, () -> true), "but all of it together stays inside one limit");
    }

    @Test
    void liquidThatNeverRestsHoldsForTheLimitAndNoLonger() {
        LiquidWait wait = new LiquidWait();
        long start = 1_000_000;
        int[] asked = {0};
        int held = 0;
        for (long tick = start; tick < start + 10 * LiquidWait.LIMIT_TICKS; tick++) {
            if (wait.holds(tick, () -> ++asked[0] > 0)) held++;
        }
        assertEquals(LiquidWait.LIMIT_TICKS, held);
        assertEquals(LiquidWait.LIMIT_TICKS, asked[0], "nothing is looked up any more after the limit");
    }

    @Test
    void severalSectionsOfOneChunkAskOncePerTick() {
        LiquidWait wait = new LiquidWait();
        int[] asked = {0};
        for (int section = 0; section < 5; section++) assertTrue(wait.holds(7, () -> ++asked[0] > 0));
        assertEquals(1, asked[0]);
    }

    @Test
    void timeSpentUnloadedDoesNotCount() {
        LiquidWait wait = new LiquidWait();
        assertTrue(wait.holds(0, () -> true));
        wait.startOver();
        assertTrue(wait.holds(72_000, () -> true), "the stream stood still while the chunk was away");
        assertTrue(wait.holds(72_000 + LiquidWait.LIMIT_TICKS - 1, () -> true));
        assertFalse(wait.holds(72_000 + LiquidWait.LIMIT_TICKS, () -> true));
    }
}
