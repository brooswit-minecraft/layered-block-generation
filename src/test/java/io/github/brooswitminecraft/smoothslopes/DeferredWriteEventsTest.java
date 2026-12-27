package io.github.brooswitminecraft.smoothslopes;

import org.junit.jupiter.api.Test;

import io.github.brooswitminecraft.smoothslopes.ColumnSweep.StepOutcome;
import io.github.brooswitminecraft.smoothslopes.DeferredWriteEvents.Event;
import io.github.brooswitminecraft.smoothslopes.DeferredWriteEvents.Write;

import static io.github.brooswitminecraft.smoothslopes.DeferredWriteEvents.classify;
import static io.github.brooswitminecraft.smoothslopes.DeferredWriteEvents.pendingAfter;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeferredWriteEventsTest {

    @Test
    void firstDeferralIsLoggedOnceAndRepeatsAreNot() {
        assertEquals(Event.DEFERRED, classify(false, StepOutcome.DEFER, Write.NONE));
        assertEquals(Event.NONE, classify(true, StepOutcome.DEFER, Write.NONE));
    }

    @Test
    void anAdvanceWithNoWriteIsNeverReportedAsAWrite() {
        // BLOCKED, UNCHANGED and fluid-blocked transitions all advance without writing.
        assertEquals(Event.RESOLVED_WITHOUT_WRITE, classify(true, StepOutcome.ADVANCE, Write.NONE));
    }

    @Test
    void onlyAWriteThatStuckCountsAsApplied() {
        assertEquals(Event.APPLIED, classify(true, StepOutcome.ADVANCE, Write.LANDED));
        assertEquals(Event.NOT_APPLIED, classify(true, StepOutcome.ADVANCE, Write.REJECTED));
    }

    @Test
    void transitionsThatWereNeverHeldBackAreNotLogged() {
        for (Write write : Write.values()) {
            assertEquals(Event.NONE, classify(false, StepOutcome.ADVANCE, write));
        }
    }

    @Test
    void budgetStopsAndFinishedLanesAreNotLogged() {
        assertEquals(Event.NONE, classify(true, StepOutcome.ABORT, Write.NONE));
        assertEquals(Event.NONE, classify(true, StepOutcome.DONE, Write.NONE));
    }

    @Test
    void aBudgetStopKeepsAHeldTransitionPendingAndAnythingElseClearsIt() {
        assertTrue(pendingAfter(false, StepOutcome.DEFER));
        assertTrue(pendingAfter(true, StepOutcome.DEFER));
        assertTrue(pendingAfter(true, StepOutcome.ABORT));
        assertFalse(pendingAfter(false, StepOutcome.ABORT));
        assertFalse(pendingAfter(true, StepOutcome.ADVANCE));
        assertFalse(pendingAfter(true, StepOutcome.DONE));
    }
}
