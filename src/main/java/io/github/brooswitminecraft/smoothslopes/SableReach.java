package io.github.brooswitminecraft.smoothslopes;

import java.util.ArrayList;
import java.util.List;

/**
 * Which neighbouring chunks a real block write at one column can make Sable 2.0.5 read.
 *
 * <p>Sable's {@code RapierPhysicsPipeline.handleBlockChange} calls {@code
 * VoxelNeighborhoodState.getState} for the changed block AND for each of its 6 face neighbours,
 * and each {@code getState} call reads that block's own 6 face neighbours through {@code
 * LevelAccelerator.grabChunkFast} (which falls back to a forcing {@code level.getChunk} on a miss).
 * So one write reads every block within Manhattan distance 2, not 1. A column at local x or z of
 * 1 or 14 therefore still reaches into the adjacent chunk, and a corner column (0/15 on both axes)
 * also reaches the diagonal chunk through a neighbour's neighbour. Guarding only columns 0 and 15,
 * and only the four face-adjacent chunks, left those reads unguarded.
 *
 * <p>Pure (no Minecraft types) so the reach table itself is fast-testable; {@link
 * ChunkSmoothing#borderNeighboursReady} is the one caller.
 */
final class SableReach {
    /** Manhattan distance, in blocks, of every read Sable makes for one block change. */
    static final int REACH = 2;

    record Offset(int x, int z) {}

    private static final List<List<Offset>> TABLE = buildTable();

    private SableReach() {}

    /**
     * @return the distinct neighbouring chunk offsets (never {@code (0, 0)}) that a write at local
     *         column {@code (dx, dz)} of a 16x16 chunk can make Sable read; empty for a column at
     *         least {@link #REACH} blocks from every edge.
     */
    static List<Offset> chunkOffsets(int dx, int dz) {
        if (dx < 0 || dx > 15 || dz < 0 || dz > 15) {
            throw new IllegalArgumentException("local column out of range: " + dx + ", " + dz);
        }
        return TABLE.get(dx * 16 + dz);
    }

    static List<Offset> compute(int dx, int dz) {
        List<Offset> out = new ArrayList<>();
        for (int a = -REACH; a <= REACH; a++) {
            for (int b = -REACH; b <= REACH; b++) {
                if (Math.abs(a) + Math.abs(b) > REACH) {
                    continue;
                }
                Offset offset = new Offset(Math.floorDiv(dx + a, 16), Math.floorDiv(dz + b, 16));
                if ((offset.x() != 0 || offset.z() != 0) && !out.contains(offset)) {
                    out.add(offset);
                }
            }
        }
        return List.copyOf(out);
    }

    private static List<List<Offset>> buildTable() {
        List<List<Offset>> table = new ArrayList<>(256);
        for (int dx = 0; dx < 16; dx++) {
            for (int dz = 0; dz < 16; dz++) {
                table.add(compute(dx, dz));
            }
        }
        return List.copyOf(table);
    }
}
