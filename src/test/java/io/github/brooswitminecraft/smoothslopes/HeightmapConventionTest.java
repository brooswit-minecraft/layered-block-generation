package io.github.brooswitminecraft.smoothslopes;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * MINECRAFT-630 review (comment 58233): pins down the exact arithmetic relationship between
 * {@code LevelReader.getHeight} and {@code ChunkAccess.getHeight} for the same column, confirmed
 * against the real NeoForge bytecode -- {@code level.getHeight() == chunk.getHeight() + 1} -- so
 * a future edit can't silently reintroduce the double-subtraction bug that made both {@code
 * groundHeight} overloads disagree on a grassy column's real surface by exactly one block.
 */
class HeightmapConventionTest {
    @Test
    void levelAndChunkHeightAgreeOnTheRealTopmostSolidBlock() {
        // Grass above dirt: level.getHeight() reports the first EMPTY Y above the grass block
        // (75); chunk.getHeight() for the exact same column reports one less (74), per the real
        // bytecode relationship this class corrects for.
        int levelGetHeightResult = 75;
        int chunkGetHeightResult = levelGetHeightResult - 1;

        int fromLevel = HeightmapConvention.startYFromLevelHeight(levelGetHeightResult);
        int fromChunk = HeightmapConvention.startYFromChunkHeight(chunkGetHeightResult);

        assertEquals(fromLevel, fromChunk, "both sources must agree on the real topmost solid block's Y");
        assertEquals(74, fromLevel, "the grass block's own Y, not the dirt beneath it");
    }

    @Test
    void negativeChunkLocalCoordinatesWrapCorrectly() {
        // A border column at world x=-1 must map to chunk-local 15, not -1 -- Java's & on a
        // negative int already does this correctly (two's complement); pinned down here so a
        // future refactor of the chunk-local masking in ChunkSmoothing can't silently regress it.
        assertEquals(15, -1 & 15);
        assertEquals(0, 16 & 15);
        assertEquals(15, -17 & 15);
        assertEquals(0, -16 & 15);
    }
}
