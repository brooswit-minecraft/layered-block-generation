package io.github.brooswitminecraft.smoothslopes;

/**
 * The two disagreeing conventions {@link ChunkSmoothing}'s two source-specific {@code
 * groundHeight} overloads must each correct for before they agree with each other on the same
 * column's real topmost solid block -- pure Java (no Minecraft types), so it is directly
 * unit-testable. Confirmed against the exact installed NeoForge bytecode (MINECRAFT-630 review,
 * comment 58233): {@code LevelReader.getHeight(type, x, z)} returns {@code
 * chunk.getHeight(type, x & 15, z & 15) + 1} -- it adds back a one that {@code
 * ChunkAccess.getHeight} itself already subtracted from the raw {@code
 * Heightmap.getFirstAvailable}. Before this was pinned down, both of {@code ChunkSmoothing}'s
 * {@code groundHeight} overloads subtracted one from their own source's raw result, which left
 * the {@code ChunkAccess}-sourced one double-subtracted -- landing one block too low every time
 * (e.g. on the dirt a grass block sits on, not the grass block itself), silently misclassifying
 * real grassy surfaces as plain ones and skipping their layered-grass conversion.
 */
final class HeightmapConvention {
    private HeightmapConvention() {}

    /** @return the real topmost solid block's Y, from a {@code LevelReader.getHeight} result. */
    static int startYFromLevelHeight(int levelGetHeightResult) {
        return levelGetHeightResult - 1;
    }

    /** @return the real topmost solid block's Y, from a {@code ChunkAccess.getHeight} result -- already there, no further correction. */
    static int startYFromChunkHeight(int chunkGetHeightResult) {
        return chunkGetHeightResult;
    }
}
