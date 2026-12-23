package io.github.brooswitminecraft.smoothslopes;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SableReadinessTest {

    @Test
    void neitherSignalReadyIsNotReady() {
        assertFalse(SableReadiness.ready(false, false));
    }

    @Test
    void generationFullAloneWithTicketStillPendingIsNotReady() {
        // The exact gap the exact-head review found: generation complete but Sable's own
        // ticket-level fast path would still miss and fall back to its forcing load.
        assertFalse(SableReadiness.ready(true, false));
    }

    @Test
    void ticketFullAloneWithoutGenerationFullIsNotReady() {
        assertFalse(SableReadiness.ready(false, true));
    }

    @Test
    void bothSignalsReadyMeansReady() {
        assertTrue(SableReadiness.ready(true, true));
    }

    @Test
    void ticketCompletingLaterAfterGenerationFullTransitionsPendingToReady() {
        boolean generationFull = true;
        assertFalse(SableReadiness.ready(generationFull, false), "pending: ticket future not complete yet");
        assertTrue(SableReadiness.ready(generationFull, true), "ready: ticket future has since completed");
    }
}
