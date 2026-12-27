package io.github.brooswitminecraft.smoothslopes;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.github.brooswitminecraft.layeredslopes.LayeredBlock;

import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.ticks.ScheduledTick;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/**
 * Ground that is dry when its chunk generates and under a stream moments later, on real chunks: the
 * game's own ticks move the water, and the mod's own load and tick hooks do the smoothing.
 */
@GameTestHolder(SmoothSlopesMod.MODID)
@PrefixGameTestTemplate(false)
public final class StreamEdgeGameTests {
    private StreamEdgeGameTests() {}

    /**
     * Water runs down a hill whose steps are all due to be smoothed. Everything it ends up covering
     * stays as it generated and the water keeps its shape; all the rest comes out like the same
     * hill without water, which isn't delayed.
     */
    @GameTest(template = "flat_platform", timeoutTicks = 1200)
    public static void groundThatGetsWetIsLeftAlone(GameTestHelper helper) {
        Site dry = new Site(helper, 3000, 3000);
        Site stream = new Site(helper, 3020, 3000);
        helper.startSequence()
                .thenWaitUntil(() -> { dry.ready(); stream.ready(); })
                .thenExecute(() -> { dry.generate(); stream.generate(); stream.springs(); })
                .thenWaitUntil(() -> { dry.watch(); stream.watch(); dry.finished(); stream.finished(); })
                .thenExecute(() -> {
                    helper.assertTrue(dry.waited() < LiquidWait.LIMIT_TICKS / 2, "dry land must not wait, but took " + dry.waited() + " ticks");
                    helper.assertTrue(stream.waited() > 20 && stream.waited() < LiquidWait.LIMIT_TICKS,
                            "the stream comes to rest first, not the limit: " + stream.waited() + " ticks");
                    stream.compare(dry);
                    dry.release();
                    stream.release();
                }).thenSucceed();
    }

    /**
     * The server stops while the water is still on its way: the queue in memory is lost, and the
     * chunks go to disk and come back. In a batch of its own, because stopping a level drops the
     * waiting work of every other test in it too.
     */
    @GameTest(template = "flat_platform", timeoutTicks = 2400, batch = "streamEdgeRestart")
    public static void aRestartWhileAStreamFlowsEndsTheSame(GameTestHelper helper) {
        Site dry = new Site(helper, 3040, 3000);
        Site stream = new Site(helper, 3060, 3000);
        LevelChunk[] before = new LevelChunk[1];
        helper.startSequence()
                .thenWaitUntil(() -> { dry.ready(); stream.ready(); })
                .thenExecute(dry::generate)
                .thenWaitUntil(() -> { dry.watch(); dry.finished(); })
                .thenExecute(() -> { stream.generate(); stream.springs(); })
                .thenExecuteFor(12, stream::watch)
                .thenExecute(() -> {
                    int wet = stream.wetColumns();
                    helper.assertTrue(stream.firstWrite < 0 && stream.pending(), "nothing may be written while the water runs");
                    helper.assertTrue(wet > 8 && liquidMoves(stream::loaded, stream.pos, stream.base + 2),
                            "the stop must come while it runs, wet columns: " + wet);
                    before[0] = stream.chunk();
                    SmoothSlopesListener.onLevelUnload(new LevelEvent.Unload(stream.level));
                    helper.assertFalse(SmoothSlopesListener.hasWorkFor(stream.level, stream.pos), "a stop keeps nothing in memory");
                    stream.release();
                })
                .thenWaitUntil(() -> helper.assertFalse(ChunkSmoothing.mightBeLoaded(stream.level, stream.pos.x, stream.pos.z), "still unloading"))
                .thenExecute(() -> {
                    stream.load();
                    stream.began = stream.level.getGameTime();
                    stream.firstWrite = -1;
                    helper.assertTrue(stream.chunk() != before[0], "this must be the chunk read back from disk");
                    helper.assertTrue(stream.pending() && stream.changedColumns() == 0, "untouched, and still waiting for its surface");
                    helper.assertTrue(SmoothSlopesListener.hasWorkFor(stream.level, stream.pos), "it is picked up again");
                    helper.assertTrue(liquidMoves(stream::loaded, stream.pos, stream.base + 2), "and so is the water");
                })
                .thenWaitUntil(() -> { stream.watch(); stream.finished(); })
                .thenExecute(() -> {
                    helper.assertTrue(stream.waited() < LiquidWait.LIMIT_TICKS, "the stream comes to rest first, not the limit: " + stream.waited());
                    stream.compare(dry);
                    dry.release();
                    stream.release();
                }).thenSucceed();
    }

    /** Water that always has another tick to come holds its chunk for the limit, then the hill is smoothed. */
    @GameTest(template = "flat_platform", timeoutTicks = 1200)
    public static void liquidThatNeverRestsHoldsForTheLimitOnly(GameTestHelper helper) {
        Site restless = new Site(helper, 3080, 3000);
        BlockPos[] pool = new BlockPos[1];
        helper.startSequence()
                .thenWaitUntil(restless::ready)
                .thenExecute(() -> {
                    restless.generate();
                    pool[0] = restless.at(13, restless.hill(13) - 1, 8);
                    restless.level.setBlock(pool[0], Blocks.WATER.defaultBlockState(), 2);
                    restless.level.scheduleTick(pool[0], Fluids.FLOWING_WATER, 100_000);
                })
                .thenWaitUntil(() -> { restless.watch(); restless.finished(); })
                .thenExecute(() -> {
                    int waited = restless.waited();
                    helper.assertTrue(waited >= LiquidWait.LIMIT_TICKS && waited < LiquidWait.LIMIT_TICKS + 100,
                            "the wait must end at the limit, but took " + waited + " ticks");
                    helper.assertTrue(restless.changedColumns() > 50, "and the hill is smoothed, columns: " + restless.changedColumns());
                    helper.assertTrue(restless.level.getFluidState(pool[0]).isSource(), "the water stays");
                    restless.release();
                }).thenSucceed();
    }

    /**
     * What counts as liquid on its way: any that is queued, saved as queued or not started yet, in
     * this chunk or beside it, level with its ground or higher. Not a cave's, not one at rest, and a
     * neighbour that isn't loaded stays that way.
     */
    @GameTest(template = "flat_platform")
    public static void onlyLiquidThatCanReachTheSurfaceCounts(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        int y = level.getMinBuildHeight() + 40;
        ChunkPos pos = new ChunkPos(100_400, 100_400);
        ChunkPos corner = new ChunkPos(pos.x + 1, pos.z - 1);
        BlockPos inCorner = new BlockPos(corner.getMinBlockX() + 5, y, corner.getMinBlockZ() + 5);
        Map<ChunkPos, LevelChunk> loaded = new HashMap<>();
        ChunkSmoothing.LoadedChunks chunks = (x, z) -> loaded.get(new ChunkPos(x, z));
        for (boolean high : new boolean[] {true, false}) {
            BlockPos at = high ? inCorner : inCorner.below();
            String where = high ? "at the ground" : "below it";
            loaded.clear();
            loaded.put(pos, GentleSlopeGameTests.land(level, pos, (x, z) -> y));
            LevelChunk beside = GentleSlopeGameTests.land(level, corner, (x, z) -> y);
            GentleSlopeGameTests.set(beside, 5, at.getY(), 5, Blocks.WATER.defaultBlockState());
            loaded.put(corner, beside);
            helper.assertFalse(liquidMoves(chunks, pos, y), "water at rest " + where + " holds nothing");

            beside.addPackedPostProcess(ProtoChunk.packOffsetCoordinates(at), beside.getSectionIndex(at.getY()));
            helper.assertTrue(liquidMoves(chunks, pos, y) == high, "water that hasn't started yet, " + where);
            beside.getPostProcessing()[beside.getSectionIndex(at.getY())].clear();
            beside.addPackedPostProcess(ProtoChunk.packOffsetCoordinates(at.above(3)), beside.getSectionIndex(at.getY() + 3));
            helper.assertFalse(liquidMoves(chunks, pos, y), "anything else that hasn't started yet isn't liquid");
            beside.getPostProcessing()[beside.getSectionIndex(at.getY() + 3)].clear();

            beside.getFluidTicks().schedule(new ScheduledTick<>(Fluids.WATER, at, level.getGameTime() + 5, 0));
            helper.assertTrue(liquidMoves(chunks, pos, y) == high, "queued water " + where);
            loaded.put(corner, readBack(level, beside));
            helper.assertTrue(liquidMoves(chunks, pos, y) == high, "the same read back from a save, " + where);

            loaded.remove(corner);
            helper.assertFalse(liquidMoves(chunks, pos, y), "a neighbour that isn't loaded holds nothing");
            helper.assertFalse(level.hasChunk(corner.x, corner.z), "and isn't made to load");
        }
        helper.succeed();
    }

    /**
     * A finite-water mod can leave thousands of steps queued. They are read in place, in one chunk
     * once per tick for all the chunks beside it, and no further than the tick has time for; what
     * couldn't be read counts as moving, and {@link LiquidWait} ends that.
     */
    @GameTest(template = "flat_platform")
    public static void aCrowdedQueueIsReadOnceAndOnlyWhileThereIsTime(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        int y = level.getMinBuildHeight() + 40;
        ChunkPos pos = new ChunkPos(100_410, 100_410);
        for (boolean saved : new boolean[] {false, true}) {
            LevelChunk crowded = GentleSlopeGameTests.land(level, pos, (x, z) -> y);
            int queued = 0;
            for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) for (int down = 1; down <= 16; down++, queued++) {
                BlockPos at = new BlockPos(pos.getMinBlockX() + x, y - down, pos.getMinBlockZ() + z);
                crowded.getFluidTicks().schedule(new ScheduledTick<>(Fluids.WATER, at, level.getGameTime() + 5, queued));
            }
            if (saved) crowded = readBack(level, crowded);
            helper.assertTrue(crowded.getFluidTicks().count() == queued, "all of them are queued: " + crowded.getFluidTicks().count());
            LevelChunk chunk = crowded;
            int[] lookups = {0};
            int[] clock = {0};
            ChunkSmoothing.LoadedChunks chunks = (x, z) -> {
                if (x != pos.x || z != pos.z) return null;
                lookups[0]++;
                return chunk;
            };
            MovingLiquid moving = new MovingLiquid();
            for (int i = 0; i < 9; i++) {
                ChunkPos beside = new ChunkPos(pos.x + i / 3 - 1, pos.z + i % 3 - 1);
                helper.assertFalse(moving.reaches(chunks, beside, y, () -> { clock[0]++; return true; }), "all of it is below the ground");
                helper.assertTrue(moving.reaches(chunks, beside, y - 1, () -> { clock[0]++; return true; }), "and level with ground one lower");
            }
            helper.assertTrue(lookups[0] == 1, "one read serves all nine chunks, but took " + lookups[0]);
            helper.assertTrue(clock[0] >= (queued - HighestRead.ALWAYS) / 64, "the clock is watched all the way: " + clock[0]);

            moving.beginTick();
            clock[0] = 0;
            helper.assertTrue(moving.reaches(chunks, pos, y, () -> { clock[0]++; return false; }), "what there is no time to read counts as moving");
            helper.assertTrue(moving.reaches(chunks, pos, y, () -> { clock[0]++; return false; }) && clock[0] == 1 && lookups[0] == 2,
                    "and isn't tried again in the same tick: " + clock[0] + ", " + lookups[0]);
            moving.beginTick();
            helper.assertFalse(moving.reaches(chunks, pos, y, () -> true), "the next tick reads it afresh");
        }
        helper.succeed();
    }

    private static boolean liquidMoves(ChunkSmoothing.LoadedChunks chunks, ChunkPos pos, int lowest) {
        return new MovingLiquid().reaches(chunks, pos, lowest, () -> true);
    }

    /** The same chunk saved and loaded again. */
    private static LevelChunk readBack(ServerLevel level, LevelChunk chunk) {
        CompoundTag saved = ChunkSerializer.write(level, chunk);
        var read = ChunkSerializer.read(level, level.getPoiManager(), new RegionStorageInfo("test", level.dimension(), "chunk"), chunk.getPos(), saved);
        return ((ImposterProtoChunk) read).getWrapped();
    }

    /** A real chunk with its eight neighbours, far from everything else, and a 1:5 hill across it. */
    private static final class Site {
        final GameTestHelper helper;
        final ServerLevel level;
        final ChunkPos pos;
        int base;
        long began;
        long firstWrite = -1;
        private List<FluidState> waterBefore = List.of();

        Site(GameTestHelper helper, int chunkX, int chunkZ) {
            this.helper = helper;
            level = helper.getLevel();
            pos = new ChunkPos(chunkX, chunkZ);
            load();
        }

        void load() {
            forced(true);
        }

        void release() {
            forced(false);
        }

        private void forced(boolean on) {
            for (int i = 0; i < 9; i++) level.setChunkForced(pos.x + i / 3 - 1, pos.z + i % 3 - 1, on);
        }

        LevelChunk loaded(int x, int z) {
            return (LevelChunk) ChunkSmoothing.loadedChunkOrNull(level, x, z);
        }

        LevelChunk chunk() {
            return loaded(pos.x, pos.z);
        }

        boolean pending() {
            return SmoothSlopesAttachments.heightsOf(chunk()).pending();
        }

        /** Its own flat land has generated and is done with. */
        void ready() {
            for (int i = 0; i < 9; i++) {
                ChunkPos around = new ChunkPos(pos.x + i / 3 - 1, pos.z + i % 3 - 1);
                helper.assertTrue(loaded(around.x, around.z) != null && level.isPositionEntityTicking(around.getMiddleBlockPosition(0))
                        && !SmoothSlopesListener.hasWorkFor(level, around), "the test's land isn't ready yet at " + around);
            }
        }

        /** Two blocks above the flat land around it, one more every five blocks. */
        int hill(int dx) {
            return base + 2 + dx / 5;
        }

        BlockPos at(int dx, int y, int dz) {
            return new BlockPos(pos.getMinBlockX() + dx, y, pos.getMinBlockZ() + dz);
        }

        /** The hill appears and the chunk loads as one that has just been generated. */
        void generate() {
            base = SmoothSlopesAttachments.heightsOf(chunk()).ground(8, 8);
            for (int dx = 0; dx < 16; dx++) for (int dz = 0; dz < 16; dz++) for (int y = base; y < hill(dx); y++) {
                level.setBlock(at(dx, y, dz), Blocks.STONE.defaultBlockState(), 2 | 16);
            }
            SmoothSlopesListener.onChunkLoad(new ChunkEvent.Load(chunk(), true));
            began = level.getGameTime();
        }

        /** Near the top. After the heights are known, so that both hills have the very same ones. */
        void springs() {
            for (int dz = 4; dz < 12; dz++) level.setBlock(at(13, hill(13), dz), Blocks.WATER.defaultBlockState(), 2);
        }

        void watch() {
            if (firstWrite >= 0) return;
            if (changedColumns() > 0) firstWrite = level.getGameTime();
            else waterBefore = water();
        }

        void finished() {
            helper.assertTrue(!pending(), "the surface at " + pos + " isn't finished, columns changed: " + changedColumns());
        }

        int waited() {
            return (int) (firstWrite - began);
        }

        List<FluidState> water() {
            List<FluidState> water = new ArrayList<>();
            for (int dx = 0; dx < 16; dx++) for (int dz = 0; dz < 16; dz++) for (int y = base; y < base + 9; y++) {
                water.add(level.getFluidState(at(dx, y, dz)));
            }
            return water;
        }

        boolean wet(int dx, int dz) {
            return !level.getFluidState(at(dx, hill(dx), dz)).isEmpty();
        }

        /** The column's top block and the two above it. */
        List<BlockState> top(int dx, int dz) {
            int y = hill(dx);
            return List.of(level.getBlockState(at(dx, y - 1, dz)), level.getBlockState(at(dx, y, dz)), level.getBlockState(at(dx, y + 1, dz)));
        }

        boolean changed(int dx, int dz) {
            List<BlockState> top = top(dx, dz);
            return top.stream().anyMatch(state -> state.getBlock() instanceof LayeredBlock) || top.get(0).isAir();
        }

        int changedColumns() {
            int changed = 0;
            for (int dx = 0; dx < 16; dx++) for (int dz = 0; dz < 16; dz++) if (changed(dx, dz)) changed++;
            return changed;
        }

        int wetColumns() {
            int wet = 0;
            for (int dx = 0; dx < 16; dx++) for (int dz = 0; dz < 16; dz++) if (wet(dx, dz)) wet++;
            return wet;
        }

        void compare(Site dry) {
            int spared = 0;
            int smoothed = 0;
            for (int dx = 0; dx < 16; dx++) for (int dz = 0; dz < 16; dz++) {
                if (wet(dx, dz)) {
                    helper.assertFalse(changed(dx, dz), "changed under water at " + dx + "," + dz + ": " + top(dx, dz));
                    if (dry.changed(dx, dz)) spared++;
                } else {
                    helper.assertTrue(top(dx, dz).equals(dry.top(dx, dz)),
                            "dry ground at " + dx + "," + dz + " became " + top(dx, dz) + " instead of " + dry.top(dx, dz));
                    if (changed(dx, dz)) smoothed++;
                }
            }
            helper.assertTrue(water().equals(waterBefore), "the water must keep its shape");
            helper.assertTrue(spared > 20 && smoothed > 20, "the stream must cover some of the ground due to change and not all of it: "
                    + spared + " covered, " + smoothed + " smoothed");
            SmoothSlopesMod.LOGGER.info("Stream edge test at {}: {} columns under water left alone, {} dry ones smoothed, {} ticks waited",
                    pos, spared, smoothed, waited());
        }
    }
}
