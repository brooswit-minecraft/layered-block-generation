package io.github.brooswitminecraft.smoothslopes;

import java.util.Set;
import java.util.HashSet;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SableReachTest {

    private static Set<SableReach.Offset> offsets(int dx, int dz) {
        return new HashSet<>(SableReach.chunkOffsets(dx, dz));
    }

    private static SableReach.Offset o(int x, int z) {
        return new SableReach.Offset(x, z);
    }

    @Test
    void columnsTwoOrMoreFromEveryEdgeNeedNoNeighbour() {
        for (int dx = 2; dx <= 13; dx++) {
            for (int dz = 2; dz <= 13; dz++) {
                assertTrue(SableReach.chunkOffsets(dx, dz).isEmpty(), dx + "," + dz);
            }
        }
    }

    @Test
    void secondColumnInStillReachesTheAdjacentChunk() {
        // Sable reads the neighbour at x=0 and then that neighbour's own neighbour at x=-1.
        assertEquals(Set.of(o(-1, 0)), offsets(1, 7));
        assertEquals(Set.of(o(1, 0)), offsets(14, 7));
        assertEquals(Set.of(o(0, -1)), offsets(7, 1));
        assertEquals(Set.of(o(0, 1)), offsets(7, 14));
    }

    @Test
    void edgeColumnsReachTheAdjacentChunk() {
        assertEquals(Set.of(o(-1, 0)), offsets(0, 7));
        assertEquals(Set.of(o(1, 0)), offsets(15, 7));
        assertEquals(Set.of(o(0, -1)), offsets(7, 0));
        assertEquals(Set.of(o(0, 1)), offsets(7, 15));
    }

    @Test
    void cornerColumnsAlsoReachTheDiagonalChunk() {
        assertEquals(Set.of(o(-1, 0), o(0, -1), o(-1, -1)), offsets(0, 0));
        assertEquals(Set.of(o(1, 0), o(0, 1), o(1, 1)), offsets(15, 15));
        assertEquals(Set.of(o(-1, 0), o(0, 1), o(-1, 1)), offsets(0, 15));
        assertEquals(Set.of(o(1, 0), o(0, -1), o(1, -1)), offsets(15, 0));
    }

    @Test
    void nearCornerColumnsReachBothSidesButNotTheDiagonal() {
        assertEquals(Set.of(o(-1, 0), o(0, -1)), offsets(1, 0));
        assertEquals(Set.of(o(-1, 0), o(0, -1)), offsets(0, 1));
        assertEquals(Set.of(o(-1, 0), o(0, -1)), offsets(1, 1));
        assertEquals(Set.of(o(1, 0), o(0, 1)), offsets(14, 14));
    }

    @Test
    void tableMatchesDirectComputationAndNeverListsTheChunkItself() {
        for (int dx = 0; dx < 16; dx++) {
            for (int dz = 0; dz < 16; dz++) {
                assertEquals(SableReach.compute(dx, dz), SableReach.chunkOffsets(dx, dz));
                assertTrue(!SableReach.chunkOffsets(dx, dz).contains(o(0, 0)));
            }
        }
    }

    @Test
    void outOfRangeColumnIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> SableReach.chunkOffsets(16, 0));
        assertThrows(IllegalArgumentException.class, () -> SableReach.chunkOffsets(0, -1));
    }
}
