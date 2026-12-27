package io.github.brooswitminecraft.smoothslopes;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Runs {@code supplier} and returns its result, except for an exceptional or cancelled {@link
 * CompletableFuture} completion encountered inside it -- that one case returns {@code null}
 * instead of propagating. Pure Java (no Minecraft types), so directly unit-testable.
 *
 * <p>The one production use is {@link ChunkSmoothing#loadedChunkOrNull} wrapping {@code
 * ChunkHolder.getChunkIfPresent(ChunkStatus)}, which internally calls {@code
 * CompletableFuture.getNow} and rethrows for those two outcomes exactly like {@code join()}
 * would -- a best-effort, non-forcing read has no business propagating a worldgen failure up
 * through an unrelated caller's tick.
 */
final class NonBlockingRead {
    private NonBlockingRead() {}

    static <T> T orNullOnExceptionalCompletion(Supplier<T> supplier) {
        try {
            return supplier.get();
        } catch (CancellationException | CompletionException e) {
            return null;
        }
    }

    /**
     * MINECRAFT-630 review (comment 58419): {@code future.isDone()} alone is true for THREE
     * different outcomes -- a genuine success, a normally-completed-but-UNSUCCESSFUL result (e.g.
     * Minecraft's own {@code ChunkResult.error(...)}, a real value, not an exception), and an
     * exceptionally-completed or cancelled future -- and only the first one means "ready." This
     * peeks {@code future} without blocking (via {@link #orNullOnExceptionalCompletion}, so the
     * second two never propagate), then applies {@code isSuccess} to decide whether the peeked
     * value is the genuine-success case specifically -- {@code pendingDefault} standing in for
     * "not done yet," which {@code isSuccess} must itself reject the same as a real failure value
     * (an incomplete future and a normally-completed failure are indistinguishable from the
     * caller's side once peeked, and both correctly mean "not ready" here).
     *
     * <p>Pure Java generics ({@code CompletableFuture} itself, no Minecraft types), so directly
     * unit-testable with a plain {@code CompletableFuture<String>} and string sentinels -- the
     * production caller ({@link ChunkSmoothing#sableNeighbourReady}) supplies a real {@code
     * CompletableFuture<ChunkResult<LevelChunk>>}, {@code ChunkResult.error(...)} as the pending
     * default, and {@code ChunkResult::isSuccess} as {@code isSuccess}.
     */
    static <T> boolean isReadyNonBlocking(CompletableFuture<T> future, T pendingDefault, Predicate<T> isSuccess) {
        T result = orNullOnExceptionalCompletion(() -> future.getNow(pendingDefault));
        return result != null && isSuccess.test(result);
    }
}
