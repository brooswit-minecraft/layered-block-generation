package io.github.brooswitminecraft.smoothslopes;

import java.util.Iterator;
import java.util.List;
import java.util.function.BooleanSupplier;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.shorts.ShortList;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.ScheduledTick;

/**
 * Where liquid still has a step to make: how high in each chunk. Neighbouring chunks ask about the
 * same ones, so an answer is kept for the rest of the tick, and each is read under the tick's own
 * time limit (see {@link HighestRead}). Reads lists the game keeps anyway; changes nothing.
 */
final class MovingLiquid {
    /** One tick's answers, by chunk. */
    private final Long2IntOpenHashMap thisTick = new Long2IntOpenHashMap();

    void beginTick() {
        thisTick.clear();
    }

    /**
     * Whether liquid in this chunk or one of the eight around it still has a step to make that could
     * reach ground at {@code lowest} or higher. Liquid never climbs, so springs in the caves below
     * don't count. A neighbour that is not loaded is neither asked for nor waited for here. More
     * than there is time to read counts as moving; the caller's own limit ends that wait.
     */
    boolean reaches(ChunkSmoothing.LoadedChunks chunks, ChunkPos pos, int lowest, BooleanSupplier timeRemains) {
        for (int i = 0; i < 9; i++) {
            int x = pos.x + i / 3 - 1;
            int z = pos.z + i % 3 - 1;
            long key = ChunkPos.asLong(x, z);
            int highest;
            if (thisTick.containsKey(key)) {
                highest = thisTick.get(key);
            } else {
                ChunkAccess chunk = chunks.orNull(x, z);
                if (chunk == null) continue;
                highest = highestIn(chunk, timeRemains);
                thisTick.put(key, highest);
            }
            if (highest >= lowest) return true;
        }
        return false;
    }

    private static int highestIn(ChunkAccess chunk, BooleanSupplier timeRemains) {
        HighestRead read = new HighestRead(timeRemains);
        if (chunk.getFluidTicks() instanceof LevelChunkTicks<Fluid> ticks && ticks.count() > 0) {
            // A chunk that hasn't ticked since it was generated or loaded keeps its queue apart.
            List<SavedTick<Fluid>> pending = ticks.pendingTicks;
            if (pending != null) {
                for (Iterator<SavedTick<Fluid>> all = pending.iterator(); all.hasNext() && read.mayRead();) {
                    read.found(all.next().pos().getY());
                }
            }
            for (Iterator<ScheduledTick<Fluid>> all = ticks.getAll().iterator(); all.hasNext() && read.mayRead();) {
                read.found(all.next().pos().getY());
            }
        }
        // Liquid that generated next to an opening: the game gives it its first push when the chunk starts ticking.
        ShortList[] sections = chunk.getPostProcessing();
        for (int i = sections.length - 1; i >= 0; i--) {
            if (sections[i] == null) continue;
            int sectionY = chunk.getSectionYFromSectionIndex(i);
            for (int j = 0; j < sections[i].size() && read.mayRead(); j++) {
                BlockPos at = ProtoChunk.unpackOffsetCoordinates(sections[i].getShort(j), sectionY, chunk.getPos());
                if (at.getY() > read.highest() && !chunk.getFluidState(at).isEmpty()) read.found(at.getY());
            }
        }
        return read.highest();
    }
}
