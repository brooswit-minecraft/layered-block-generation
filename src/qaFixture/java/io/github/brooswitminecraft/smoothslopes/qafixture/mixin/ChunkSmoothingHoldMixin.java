package io.github.brooswitminecraft.smoothslopes.qafixture.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.brooswitminecraft.smoothslopes.ChunkSmoothing;
import io.github.brooswitminecraft.smoothslopes.qafixture.DebugBorderHold;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Applies {@link DebugBorderHold} to the underground pass only, on top of the mod's own check. */
@Mixin(value = ChunkSmoothing.class, remap = false)
abstract class ChunkSmoothingHoldMixin {
    @WrapOperation(method = "smoothTransition", at = @At(value = "INVOKE",
            target = "Lio/github/brooswitminecraft/smoothslopes/ChunkSmoothing;borderNeighboursReady(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/ChunkPos;II)Z"))
    private static boolean waitForHeldNeighbours(ServerLevel level, ChunkPos pos, int dx, int dz,
            Operation<Boolean> original) {
        return !DebugBorderHold.holdsNeighbour(level, pos.x, pos.z, dx, dz) && original.call(level, pos, dx, dz);
    }

    /** Marks a held chunk in the mod's own debug log lines. */
    @Inject(method = "chunkReadiness", at = @At("RETURN"), cancellable = true)
    private static void describeHold(ServerLevel level, int chunkX, int chunkZ, CallbackInfoReturnable<String> info) {
        if (DebugBorderHold.holds(level, chunkX, chunkZ)) {
            info.setReturnValue(info.getReturnValue() + ", held by the QA fixture");
        }
    }
    /** Observe genuine landed writes and distinguish artificial holds from real unavailable neighbors. */
    @Inject(method = "observeDeferredEvent", at = @At("HEAD"))
    private static void observeDeferredEvent(ServerLevel level, ChunkPos pos, int dx, int dz,
            int x, int y, int z, boolean ceiling, String event, CallbackInfo info) {
        boolean held = "DEFERRED".equals(event) && DebugBorderHold.holdsNeighbour(level, pos.x, pos.z, dx, dz);
        boolean ready = held && ChunkSmoothingInvoker.sableNeighbourReady(level, pos.x, pos.z)
                && ChunkSmoothingInvoker.borderNeighboursReady(level, pos, dx, dz);
        DebugBorderHold.observe(level, x, y, z, ceiling, event, held, ready);
    }
}
