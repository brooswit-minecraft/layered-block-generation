package io.github.brooswitminecraft.smoothslopes;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The per-key (one {@code ServerLevel} in production), per-tick {@link TickWriteBudget} lifecycle
 * {@link ChunkSmoothing#beginTick} and {@link ChunkSmoothing#continueChunk} actually delegate to:
 * {@link #beginTick} resets (or creates) the ONE shared instance for a key once per tick; {@link
 * #forKey} is how every chunk drained that same tick looks up that SAME instance to charge against
 * -- never a fresh one, and never reset more than once per tick regardless of how many chunks
 * share it.
 *
 * <p>Generic and pure (no Minecraft types) specifically so a fast, no-boot test can drive this
 * EXACT reset/lookup seam directly (with a plain key, e.g. a {@code String} standing in for a
 * {@code ServerLevel}) rather than reimplementing it -- {@link ChunkSmoothing} itself cannot be
 * referenced from that test module at all (confirmed live: linking it pulls in Minecraft types the
 * module's classpath doesn't have). MINECRAFT-630 review (Wroos Bit, comment 58309): a prior
 * regression drove a manually-constructed {@link TickWriteBudget} directly, which could stay green
 * even if production stopped resetting once per tick, reset once per CHUNK instead, or swapped
 * instances -- extracting this seam closes that gap.
 */
final class TickBudgetRegistry<K> {
    private final Map<K, TickWriteBudget> budgets = new ConcurrentHashMap<>();
    private final int totalWrites;
    private final long timeBudgetNanos;

    TickBudgetRegistry(int totalWrites, long timeBudgetNanos) {
        this.totalWrites = totalWrites;
        this.timeBudgetNanos = timeBudgetNanos;
    }

    /** Resets (creating first if needed) {@code key}'s own shared budget for a new tick -- call exactly once per key per tick. */
    void beginTick(K key, long nowNanos) {
        budgets.computeIfAbsent(key, k -> new TickWriteBudget(totalWrites)).reset(totalWrites, nowNanos, timeBudgetNanos);
    }

    /** @return the SAME instance {@link #beginTick} reset for {@code key} this tick (creating one, unreset, if {@link #beginTick} was never called for it). */
    TickWriteBudget forKey(K key) {
        return budgets.computeIfAbsent(key, k -> new TickWriteBudget(totalWrites));
    }

    /** Drops {@code key}'s own budget entirely, e.g. on level unload. */
    void forget(K key) {
        budgets.remove(key);
    }
}
