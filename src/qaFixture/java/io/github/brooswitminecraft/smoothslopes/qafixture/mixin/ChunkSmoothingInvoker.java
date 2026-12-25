package io.github.brooswitminecraft.smoothslopes.qafixture.mixin;

import io.github.brooswitminecraft.smoothslopes.ChunkSmoothing;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Lets the fixture print the mod's own summary of its pending work. */
@Mixin(value = ChunkSmoothing.class, remap = false)
public interface ChunkSmoothingInvoker {
    @Invoker("pendingReport")
    static String pendingReport(ServerLevel level, int limit) {
        throw new AssertionError("replaced by Mixin");
    }
    @Invoker("borderNeighboursReady")
    static boolean borderNeighboursReady(ServerLevel level, ChunkPos pos, int dx, int dz) {
        throw new AssertionError("replaced by Mixin");
    }
    @Invoker("sableNeighbourReady")
    static boolean sableNeighbourReady(ServerLevel level, int chunkX, int chunkZ) {
        throw new AssertionError("replaced by Mixin");
    }
}
