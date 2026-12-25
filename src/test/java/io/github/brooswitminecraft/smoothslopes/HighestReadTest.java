package io.github.brooswitminecraft.smoothslopes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class HighestReadTest {
    @Test
    void anEmptyListReachesNothing() {
        assertEquals(HighestRead.NONE, new HighestRead(() -> true).highest());
    }

    @Test
    void anOrdinaryListIsReadWholeWithoutAskingTheClock() {
        HighestRead read = new HighestRead(() -> { throw new AssertionError("asked"); });
        for (int y = 0; y < HighestRead.ALWAYS; y++) {
            assertTrue(read.mayRead());
            read.found(y == 7 ? 90 : -y);
        }
        assertEquals(90, read.highest());
    }

    @Test
    void aLongListWithNoTimeLeftStopsThereAndCountsAsReachingAnyHeight() {
        int[] asked = {0};
        HighestRead read = new HighestRead(() -> { asked[0]++; return false; });
        for (int i = 0; i < HighestRead.ALWAYS; i++) assertTrue(read.mayRead());
        read.found(-20);
        assertFalse(read.mayRead());
        assertFalse(read.mayRead(), "and stays stopped, whatever list is next");
        assertEquals(1, asked[0]);
        assertEquals(HighestRead.UNREAD, read.highest());
    }

    @Test
    void aLongListStopsWithinOneBatchOfTheTimeRunningOut() {
        int[] left = {4};
        HighestRead read = new HighestRead(() -> left[0]-- > 0);
        int entries = 0;
        while (read.mayRead()) entries++;
        assertEquals(HighestRead.ALWAYS + 4 * 64, entries);
    }
}
