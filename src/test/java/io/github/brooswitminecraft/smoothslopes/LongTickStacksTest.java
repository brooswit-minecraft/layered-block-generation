package io.github.brooswitminecraft.smoothslopes;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.brooswitminecraft.smoothslopes.LongTickStacks.Category;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LongTickStacksTest {
    private static StackTraceElement frame(String cls, String method) {
        return new StackTraceElement(cls, method, null, -1);
    }

    private static final StackTraceElement PARK = frame("jdk.internal.misc.Unsafe", "park");
    private static final StackTraceElement MANAGED_BLOCK = frame("net.minecraft.util.thread.BlockableEventLoop", "managedBlock");
    private static final StackTraceElement GET_CHUNK = frame("net.minecraft.server.level.ServerChunkCache", "getChunk");
    private static final StackTraceElement SABLE = frame("dev.ryanhcode.sable.LevelAccelerator", "grabChunkFast");
    private static final StackTraceElement OUR_WRITE = frame("io.github.brooswitminecraft.smoothslopes.ChunkSmoothing", "setViaChunk");
    private static final StackTraceElement OUR_TICK = frame("io.github.brooswitminecraft.smoothslopes.SmoothSlopesListener", "onLevelTick");
    private static final StackTraceElement SERVER_TICK = frame("net.minecraft.server.MinecraftServer", "tickServer");

    @Test
    void aChunkWaitInsideOurWriteIsSmoothingWaitingOnAChunk() {
        StackTraceElement[] stack = {PARK, MANAGED_BLOCK, GET_CHUNK, SABLE, OUR_WRITE, OUR_TICK, SERVER_TICK};
        assertEquals(Category.SMOOTHING_WAITING_ON_CHUNK, LongTickStacks.classify(stack));
    }

    @Test
    void ourCodeWithoutAWaitIsPlainSmoothing() {
        StackTraceElement[] stack = {frame("net.minecraft.world.level.chunk.LevelChunk", "getBlockState"), OUR_WRITE, OUR_TICK, SERVER_TICK};
        assertEquals(Category.SMOOTHING, LongTickStacks.classify(stack));
    }

    @Test
    void aChunkWaitOutsideOurCodeIsNotBlamedOnSmoothing() {
        StackTraceElement[] stack = {PARK, MANAGED_BLOCK, GET_CHUNK,
                frame("net.minecraft.server.level.ServerPlayer", "doTick"), SERVER_TICK};
        assertEquals(Category.CHUNK_WAIT_OUTSIDE_SMOOTHING, LongTickStacks.classify(stack));
    }

    @Test
    void aWaitFurtherOutThanOurCodeIsNotInsideOurWrite() {
        // Our frame is innermost; the wait is a caller further out, so the thread was running our code, not waiting.
        StackTraceElement[] stack = {OUR_WRITE, GET_CHUNK, SERVER_TICK};
        assertEquals(Category.SMOOTHING, LongTickStacks.classify(stack));
    }

    @Test
    void terrainGenerationOnTheServerThreadIsWorldgen() {
        StackTraceElement[] stack = {frame("net.minecraft.world.level.levelgen.NoiseChunk", "fillSlice"), SERVER_TICK};
        assertEquals(Category.WORLDGEN, LongTickStacks.classify(stack));
        StackTraceElement[] ftf = {frame("dev.etcodehome.freeterraforged.Generator", "fill"), SERVER_TICK};
        assertEquals(Category.WORLDGEN, LongTickStacks.classify(ftf));
    }

    @Test
    void theSamplerItselfIsNotOurSmoothingCode() {
        StackTraceElement[] stack = {frame("io.github.brooswitminecraft.smoothslopes.LongTickSampler", "onServerTickPost"), SERVER_TICK};
        assertEquals(Category.OTHER, LongTickStacks.classify(stack));
    }

    @Test
    void theTopFramePrefersAModOverMinecraftAndTheJdk() {
        StackTraceElement[] stack = {PARK, frame("net.minecraft.world.level.material.FlowingFluid", "tick"),
                frame("traben.flowing_fluids.FFFluidUtils", "spread"), SERVER_TICK};
        assertEquals("traben.flowing_fluids/FFFluidUtils.spread", LongTickStacks.topModFrame(stack));
        StackTraceElement[] mixin = {frame("net.minecraft.world.level.chunk.LevelChunk", "handler$abc000$sable$onSetBlock"), SERVER_TICK};
        assertEquals("net.minecraft/LevelChunk.handler$abc000$sable$onSetBlock", LongTickStacks.topModFrame(mixin));
        StackTraceElement[] vanilla = {PARK, MANAGED_BLOCK, SERVER_TICK};
        assertEquals("net.minecraft/BlockableEventLoop.managedBlock", LongTickStacks.topModFrame(vanilla));
        assertEquals("jdk-only", LongTickStacks.topModFrame(new StackTraceElement[] {PARK}));
    }

    @Test
    void countsLongTicksAndSamplesByCategory() {
        LongTickStacks stacks = new LongTickStacks();
        stacks.addLongTick(400_000_000L, List.<StackTraceElement[]>of(
                new StackTraceElement[] {PARK, MANAGED_BLOCK, GET_CHUNK, SABLE, OUR_WRITE},
                new StackTraceElement[] {PARK, MANAGED_BLOCK, GET_CHUNK, SABLE, OUR_WRITE}));
        stacks.addLongTick(200_000_000L, List.<StackTraceElement[]>of(new StackTraceElement[] {SERVER_TICK}));
        Map<String, String> v = stacks.values();
        assertEquals("2", v.get("long_ticks"));
        assertEquals("0.6", v.get("long_tick_total_s"));
        assertEquals("400.0", v.get("long_tick_max_ms"));
        assertEquals("3", v.get("stack_samples"));
        assertEquals("2", v.get("stacks_smoothing_waiting_on_chunk"));
        assertEquals("1", v.get("stacks_other"));
        assertEquals("0", v.get("stacks_worldgen"));
        assertEquals("dev.ryanhcode/LevelAccelerator.grabChunkFastx2;net.minecraft/MinecraftServer.tickServerx1", v.get("stacks_top"));
    }
}
