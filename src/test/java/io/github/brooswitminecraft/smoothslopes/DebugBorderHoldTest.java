package io.github.brooswitminecraft.smoothslopes;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DebugBorderHoldTest {
    // Stand-ins for two ServerLevels; holds are keyed by identity, like a real level.
    private final Object overworld = new Object();
    private final Object nether = new Object();

    @AfterEach
    void release() {
        DebugBorderHold.forget(overworld);
        DebugBorderHold.forget(nether);
    }

    @Test
    void nothingIsHeldByDefault() {
        assertFalse(DebugBorderHold.holds(overworld, 0, 0));
        assertFalse(DebugBorderHold.holds(overworld, -60, 66));
        assertEquals("nothing", DebugBorderHold.describe(overworld));
    }

    @Test
    void holdingOneChunkHoldsOnlyThatChunk() {
        DebugBorderHold.hold(overworld, 60, 66);
        assertTrue(DebugBorderHold.holds(overworld, 60, 66));
        assertFalse(DebugBorderHold.holds(overworld, 60, 65));
        assertFalse(DebugBorderHold.holds(overworld, 66, 60));
    }

    @Test
    void negativeCoordinatesDoNotCollide() {
        DebugBorderHold.hold(overworld, -1, -1);
        assertTrue(DebugBorderHold.holds(overworld, -1, -1));
        assertFalse(DebugBorderHold.holds(overworld, -1, 0));
        assertFalse(DebugBorderHold.holds(overworld, 0, -1));
    }

    @Test
    void holdAllHoldsEveryChunkAndReleaseEndsEveryHold() {
        DebugBorderHold.hold(overworld, 3, 4);
        DebugBorderHold.holdAll(overworld);
        assertTrue(DebugBorderHold.holds(overworld, 123, -456));
        assertEquals("every chunk", DebugBorderHold.describe(overworld));
        DebugBorderHold.release(overworld);
        assertFalse(DebugBorderHold.holds(overworld, 123, -456));
        assertFalse(DebugBorderHold.holds(overworld, 3, 4));
    }

    @Test
    void aHoldInOneLevelNeverAppliesToAnother() {
        DebugBorderHold.hold(overworld, 60, 66);
        DebugBorderHold.holdAll(nether);
        assertFalse(DebugBorderHold.holds(overworld, 0, 0), "nether's hold-all must not reach the overworld");
        assertTrue(DebugBorderHold.holds(nether, 0, 0));
        DebugBorderHold.release(nether);
        assertFalse(DebugBorderHold.holds(nether, 60, 66), "the overworld's chunk hold must not reach the nether");
        assertTrue(DebugBorderHold.holds(overworld, 60, 66), "releasing one level leaves the other's holds alone");
    }

    @Test
    void aWorldOpenedAfterSaveAndQuitStartsUnheld() {
        DebugBorderHold.holdAll(overworld);
        DebugBorderHold.hold(overworld, 60, 66);
        // Save and quit without releasing: the level unloads.
        DebugBorderHold.forget(overworld);
        assertFalse(DebugBorderHold.holds(overworld, 60, 66), "an unloaded level keeps nothing held");
        // The next world opened in the same process gets new level objects.
        Object nextOverworld = new Object();
        try {
            assertFalse(DebugBorderHold.holds(nextOverworld, 60, 66));
            assertFalse(DebugBorderHold.holds(nextOverworld, 0, 0));
            assertEquals("nothing", DebugBorderHold.describe(nextOverworld));
        } finally {
            DebugBorderHold.forget(nextOverworld);
        }
    }

    @Test
    void aNewLevelIsUnheldEvenIfTheOldOneWasNeverUnloaded() {
        DebugBorderHold.holdAll(overworld);
        Object nextOverworld = new Object();
        try {
            assertFalse(DebugBorderHold.holds(nextOverworld, 5, 5));
        } finally {
            DebugBorderHold.forget(nextOverworld);
        }
    }
}
