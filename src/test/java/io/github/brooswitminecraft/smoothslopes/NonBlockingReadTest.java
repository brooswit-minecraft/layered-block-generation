package io.github.brooswitminecraft.smoothslopes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import org.junit.jupiter.api.Test;

/**
 * MINECRAFT-630 review (comment 58239): {@code ChunkSmoothing.loadedChunkOrNull} must never
 * propagate a chunk-read's own exceptional/cancelled completion into an unrelated caller's tick.
 * These pin down that {@link NonBlockingRead#orNullOnExceptionalCompletion} treats success,
 * absence (a plain {@code null} result, no exception), exceptional completion, and cancellation
 * correctly -- success and absence pass through unchanged, the other two become {@code null}
 * instead of propagating.
 */
class NonBlockingReadTest {
    @Test
    void returnsTheSupplierResultOnSuccess() {
        assertEquals("ready", NonBlockingRead.orNullOnExceptionalCompletion(() -> "ready"));
    }

    @Test
    void returnsNullWhenTheSupplierItselfReturnsNull() {
        // The "not present yet, but no exception" case -- CompletableFuture.getNow's own ordinary
        // behaviour for an incomplete future, which this helper must not confuse with the two
        // exceptional cases below.
        assertNull(NonBlockingRead.orNullOnExceptionalCompletion(() -> null));
    }

    @Test
    void returnsNullInsteadOfPropagatingAnExceptionalCompletion() {
        CompletableFuture<String> future = new CompletableFuture<>();
        future.completeExceptionally(new RuntimeException("load failed"));
        assertNull(NonBlockingRead.orNullOnExceptionalCompletion(() -> future.getNow("absent")));
    }

    @Test
    void returnsNullInsteadOfPropagatingACancellation() {
        CompletableFuture<String> future = new CompletableFuture<>();
        future.cancel(false);
        assertNull(NonBlockingRead.orNullOnExceptionalCompletion(() -> future.getNow("absent")));
    }

    @Test
    void anAlreadyThrownCancellationExceptionIsNotConfusedWithACancelledFuture() {
        // Sanity on the exact exception type getNow raises for a cancelled future, so the catch
        // clause in orNullOnExceptionalCompletion is pinned to the real type, not merely
        // RuntimeException.
        CompletableFuture<String> future = new CompletableFuture<>();
        future.cancel(false);
        try {
            future.getNow("absent");
            throw new AssertionError("expected CancellationException");
        } catch (CancellationException expected) {
            // exactly what orNullOnExceptionalCompletion must itself catch
        }
    }

    /**
     * MINECRAFT-630 review (comment 58419): {@link NonBlockingRead#isReadyNonBlocking} is the
     * exact production seam {@code ChunkSmoothing.sableNeighbourReady} calls to decide whether
     * Sable's own ticket-level future ({@code ChunkHolder.getFullChunkFuture()}) has reached a
     * genuine SUCCESS, not merely {@code isDone()} -- which is also true for a normally-completed
     * failure value, an exceptional completion, or a cancellation. These drive it with a real
     * {@code CompletableFuture<String>} and plain string sentinels, distinguishing all three
     * "not ready" cases from the one "ready" case, and confirm the pending case eventually
     * resumes once the future genuinely completes with success.
     */
    @Test
    void aPendingFutureIsNotReady() {
        CompletableFuture<String> future = new CompletableFuture<>();
        assertFalse(NonBlockingRead.isReadyNonBlocking(future, "pending", "success"::equals));
    }

    @Test
    void aFutureCompletedWithANonSuccessValueIsNotReady() {
        // The "isDone() but not successful" case isDone() alone would wrongly call ready.
        CompletableFuture<String> future = CompletableFuture.completedFuture("error");
        assertFalse(NonBlockingRead.isReadyNonBlocking(future, "pending", "success"::equals));
    }

    @Test
    void aFutureCompletedWithTheSuccessValueIsReady() {
        CompletableFuture<String> future = CompletableFuture.completedFuture("success");
        assertTrue(NonBlockingRead.isReadyNonBlocking(future, "pending", "success"::equals));
    }

    @Test
    void anExceptionallyCompletedFutureIsNotReady() {
        CompletableFuture<String> future = new CompletableFuture<>();
        future.completeExceptionally(new RuntimeException("load failed"));
        assertFalse(NonBlockingRead.isReadyNonBlocking(future, "pending", s -> true));
    }

    @Test
    void aCancelledFutureIsNotReady() {
        CompletableFuture<String> future = new CompletableFuture<>();
        future.cancel(false);
        assertFalse(NonBlockingRead.isReadyNonBlocking(future, "pending", s -> true));
    }

    @Test
    void aPendingFutureThatLaterCompletesWithSuccessEventuallyBecomesReady() {
        CompletableFuture<String> future = new CompletableFuture<>();
        assertFalse(NonBlockingRead.isReadyNonBlocking(future, "pending", "success"::equals), "pending: not ready yet");
        future.complete("success");
        assertTrue(NonBlockingRead.isReadyNonBlocking(future, "pending", "success"::equals), "ready: the future has since completed with success");
    }
}
