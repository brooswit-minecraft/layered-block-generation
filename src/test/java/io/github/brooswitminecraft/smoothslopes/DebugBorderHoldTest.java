package io.github.brooswitminecraft.smoothslopes;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DebugBorderHoldTest {

    @AfterEach
    void release() {
        DebugBorderHold.release();
    }

    @Test
    void nothingIsHeldByDefault() {
        assertFalse(DebugBorderHold.holds(0, 0));
        assertFalse(DebugBorderHold.holds(-60, 66));
        assertEquals("nothing", DebugBorderHold.describe());
    }

    @Test
    void holdingOneChunkHoldsOnlyThatChunk() {
        DebugBorderHold.hold(60, 66);
        assertTrue(DebugBorderHold.holds(60, 66));
        assertFalse(DebugBorderHold.holds(60, 65));
        assertFalse(DebugBorderHold.holds(66, 60));
    }

    @Test
    void negativeCoordinatesDoNotCollide() {
        DebugBorderHold.hold(-1, -1);
        assertTrue(DebugBorderHold.holds(-1, -1));
        assertFalse(DebugBorderHold.holds(-1, 0));
        assertFalse(DebugBorderHold.holds(0, -1));
    }

    @Test
    void holdAllHoldsEveryChunkAndReleaseEndsEveryHold() {
        DebugBorderHold.hold(3, 4);
        DebugBorderHold.holdAll();
        assertTrue(DebugBorderHold.holds(123, -456));
        assertEquals("every chunk", DebugBorderHold.describe());
        DebugBorderHold.release();
        assertFalse(DebugBorderHold.holds(123, -456));
        assertFalse(DebugBorderHold.holds(3, 4));
    }
}
