package io.github.brooswitminecraft.smoothslopes;

/**
 * MINECRAFT-630 review (comment 58414/58415): pure decision logic for whether a cross-chunk
 * neighbour is "ready" for Sable 2.0.5's own {@code VoxelNeighborhoodState} check to resolve
 * through ITS OWN fast path ({@code LevelAccelerator.grabChunkFast}) rather than falling back to a
 * forcing/blocking chunk load. {@code grabChunkFast} succeeds only when its own ticket-level-driven
 * {@code ChunkHolder.getFullChunkFuture()} has already completed -- a chunk being
 * GENERATION-complete (this mod's own stable "is this chunk safe for US to read" signal, see
 * {@link ChunkSmoothing#loadedChunkOrNull}) is a DIFFERENT condition, and ticket-level completion
 * can lag behind generation completion indefinitely under ticket churn. Both signals must hold
 * before this mod treats a border neighbour as safe to write past.
 *
 * <p>Extracted pure (no Minecraft types) specifically so the pending-then-ready transition itself
 * -- the exact gap the exact-head review found -- is directly, fast-testable: {@link
 * ChunkSmoothing#sableNeighbourReady} is the one caller, supplying the two Minecraft-derived
 * booleans this decides between.
 */
final class SableReadiness {
    private SableReadiness() {}

    static boolean ready(boolean generationFull, boolean ticketFullComplete) {
        return generationFull && ticketFullComplete;
    }
}
