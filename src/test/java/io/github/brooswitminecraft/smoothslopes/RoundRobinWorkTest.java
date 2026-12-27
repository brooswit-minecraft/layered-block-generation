package io.github.brooswitminecraft.smoothslopes;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RoundRobinWorkTest {

    @Test
    void aFreshCursorIsNotDoneAndEnumeratesEveryIndexExactlyOnceBeforeRepeating() {
        RoundRobinWork work = new RoundRobinWork(4);
        assertFalse(work.allDone());
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < 4; i++) {
            seen.add(work.next());
        }
        assertEquals(Set.of(0, 1, 2, 3), seen);
    }

    @Test
    void markingEveryIndexDoneMakesTheCursorAllDone() {
        RoundRobinWork work = new RoundRobinWork(3);
        work.markDone(0);
        work.markDone(1);
        work.markDone(2);
        assertTrue(work.allDone());
        assertEquals(-1, work.next());
    }

    @Test
    void anIndexNeverMarkedDoneIsFoundAgainOnALaterSweepInsteadOfBeingStuckOrSkippedForever() {
        // Simulates the exact border-column case: index 0's own write keeps being deferred (its
        // cross-chunk neighbour isn't ready), so the caller never marks it done, while every other
        // index DOES get marked done as soon as it is found.
        RoundRobinWork work = new RoundRobinWork(3);
        int first = work.next(); // 0 -- caller decides not to mark this done this round
        work.markDone(work.next()); // 1 -- caller's own dependency was ready, mark it done
        work.markDone(work.next()); // 2 -- same

        assertFalse(work.allDone(), "index 0 was never marked done, so work must not be all-done yet");

        boolean seenAgain = false;
        for (int i = 0; i < 3; i++) {
            if (work.next() == first) {
                seenAgain = true;
            }
        }
        assertTrue(seenAgain, "a never-marked-done index must still be found again on a later sweep -- eventual resume");
    }

    @Test
    void markingAnAlreadyDoneIndexAgainDoesNotDoubleCountRemaining() {
        RoundRobinWork work = new RoundRobinWork(2);
        work.markDone(0);
        work.markDone(0);
        work.markDone(1);
        assertTrue(work.allDone());
    }

    @Test
    void remainingCountTracksHowManyUnitsAreStillPending() {
        RoundRobinWork work = new RoundRobinWork(5);
        assertEquals(5, work.remainingCount());
        work.markDone(2);
        assertEquals(4, work.remainingCount());
    }
}
