package io.github.brooswitminecraft.smoothslopes.qafixture.mixin;

import io.github.brooswitminecraft.smoothslopes.ChunkSmoothing;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Lets the fixture print the mod's own summary of its pending work. */
@Mixin(value = ChunkSmoothing.class, remap = false)
public interface ChunkSmoothingInvoker {
    @Invoker("pendingReport")
    static String pendingReport(ServerLevel level, int limit) {
        throw new AssertionError("replaced by Mixin");
    }
}
