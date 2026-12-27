package io.github.brooswitminecraft.smoothslopes;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntBinaryOperator;

import io.github.brooswitminecraft.layeredslopes.LayeredBlock;
import io.github.brooswitminecraft.layeredslopes.LayeredSlopesMod;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.levelgen.Heightmap;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/** {@link GentleSlope} and {@link NaturalHeights} on real blocks, chunks and saved data. */
@GameTestHolder(SmoothSlopesMod.MODID)
@PrefixGameTestTemplate(false)
public final class GentleSlopeGameTests {
    private GentleSlopeGameTests() {}

    /** Local columns written to: far enough from the chunk's edge that no neighbour is involved. */
    private static final int FIRST = 3;
    private static final int LAST = 12;

    /**
     * Grass hills of 1 in 5 and 1 in 10 come out of the real surface pass without a step a wheel
     * would notice: the collision height never goes back down and never jumps by more than a
     * quarter block on the 1:5 hill, or an eighth on the 1:10 one. A cliff in the same place
     * keeps its height.
     */
    @GameTest(template = "flat_platform")
    public static void longHillsBecomeOneSlopeOfRealBlocks(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ChunkPos pos = new ChunkPos(helper.absolutePos(BlockPos.ZERO));
        LevelChunk chunk = (LevelChunk) ChunkSmoothing.loadedChunkOrNull(level, pos.x, pos.z);
        int base = level.getMinBuildHeight() + 40;
        withoutSavedHeights(chunk, () -> {
            for (double grade : new double[] {0.2, 0.1}) {
                IntBinaryOperator hill = (dx, dz) -> base + (int) Math.floor(0.5 + dx * grade);
                double[] heights = smoothStrip(level, chunk, hill, base);
                double most = 0;
                for (int i = 1; i < heights.length; i++) {
                    helper.assertTrue(heights[i] >= heights[i - 1], "a hill must not go down again: " + Arrays.toString(heights));
                    most = Math.max(most, heights[i] - heights[i - 1]);
                }
                helper.assertTrue(most <= (grade == 0.2 ? 0.25 : 0.125),
                        "biggest step on a hill of " + grade + " is " + most + ": " + Arrays.toString(heights));
                double climbed = heights[heights.length - 1] - heights[0];
                helper.assertTrue(Math.abs(climbed - grade * (LAST - FIRST)) <= 0.2,
                        "the hill must climb as much as before: " + Arrays.toString(heights));
            }
            double[] cliff = smoothStrip(level, chunk, (dx, dz) -> dx < 8 ? base : base + 6, base);
            helper.assertTrue(cliff[0] == base && cliff[3] == base && cliff[6] == base + 6 && cliff[9] == base + 6,
                    "the flats above and below a cliff stay flat: " + Arrays.toString(cliff));
            helper.assertTrue(cliff[5] - cliff[4] > 4, "and the cliff stays a cliff: " + Arrays.toString(cliff));
        });
        clearStrip(level, chunk, base);
        helper.succeed();
    }

    /**
     * Short grass makes way where the ground under it moves by a quarter block or more, in one go
     * with the ground's own write. It stays where the ground hardly moves, and with
     * {@code clearShortGrass} off; other plants always stay.
     */
    @GameTest(template = "flat_platform")
    public static void shortGrassMakesWayOnlyWhereTheGroundMoves(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ChunkPos pos = new ChunkPos(helper.absolutePos(BlockPos.ZERO));
        LevelChunk chunk = (LevelChunk) ChunkSmoothing.loadedChunkOrNull(level, pos.x, pos.z);
        BlockPos top = new BlockPos(pos.getMinBlockX() + 8, level.getMinBuildHeight() + 40, pos.getMinBlockZ() + 8);
        BlockState ground = Blocks.GRASS_BLOCK.defaultBlockState();
        BlockState grass = Blocks.SHORT_GRASS.defaultBlockState();
        int height = top.getY() + 1;
        IntBinaryOperator hollow = (dx, dz) -> dx == 8 && dz == 8 ? height : height + 1;
        IntBinaryOperator bump = (dx, dz) -> dx == 8 && dz == 8 ? height : height - 1;
        // The middle of a ten-block terrace on a 1:10 hill: right height already.
        IntBinaryOperator terrace = (dx, dz) -> dx < 4 ? height - 1 : dx > 12 ? height + 1 : height;
        withoutSavedHeights(chunk, () -> {
            column(level, top, ground, grass);
            helper.assertTrue(smoothColumn(level, chunk, top, hollow, 10) == 2, "a rise replaces the grass and covers its ground");
            helper.assertTrue(level.getBlockState(top.above()).is(LayeredSlopesMod.LAYERED_GRASS.get()),
                    "the layer goes where the grass stood, got " + level.getBlockState(top.above()));

            column(level, top, ground, grass);
            helper.assertTrue(smoothColumn(level, chunk, top, bump, 10) == 2, "a drop removes the grass and thins its ground");
            helper.assertTrue(level.getBlockState(top.above()).isAir() && level.getBlockState(top).getBlock() instanceof LayeredBlock,
                    "no tuft may float over a thinned block");

            column(level, top, ground, grass);
            helper.assertTrue(smoothColumn(level, chunk, top, bump, 1) == 0, "with one write left the column waits");
            helper.assertTrue(level.getBlockState(top).equals(ground) && level.getBlockState(top.above()).equals(grass),
                    "and is not left half done");

            column(level, top, ground, grass);
            helper.assertTrue(smoothColumn(level, chunk, top, terrace, 10) == 0
                    && level.getBlockState(top.above()).equals(grass), "grass on ground that stays put stays");

            for (IntBinaryOperator land : List.of(hollow, bump)) {
                for (BlockState plant : List.of(Blocks.POPPY.defaultBlockState(), Blocks.OAK_SAPLING.defaultBlockState())) {
                    column(level, top, ground, plant);
                    helper.assertTrue(smoothColumn(level, chunk, top, land, 10) == 0
                            && level.getBlockState(top.above()).equals(plant), plant + " must stay as it generated");
                }
                boolean before = SmoothSlopesConfig.CLEAR_SHORT_GRASS.get();
                SmoothSlopesConfig.CLEAR_SHORT_GRASS.set(false);
                try {
                    column(level, top, ground, grass);
                    helper.assertTrue(smoothColumn(level, chunk, top, land, 10) == 0
                            && level.getBlockState(top.above()).equals(grass), "the setting keeps every tuft");
                } finally {
                    SmoothSlopesConfig.CLEAR_SHORT_GRASS.set(before);
                }
            }
        });
        column(level, top, Blocks.AIR.defaultBlockState(), Blocks.AIR.defaultBlockState());
        helper.succeed();
    }

    /**
     * A block placed or broken at a surface that still waits for smoothing, through the game's own
     * events, keeps that column out of it.
     */
    @GameTest(template = "flat_platform")
    public static void groundSomebodyBuiltOnIsLeftAlone(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ChunkPos pos = new ChunkPos(helper.absolutePos(BlockPos.ZERO));
        LevelChunk chunk = (LevelChunk) ChunkSmoothing.loadedChunkOrNull(level, pos.x, pos.z);
        BlockPos top = new BlockPos(pos.getMinBlockX() + 8, level.getMinBuildHeight() + 40, pos.getMinBlockZ() + 8);
        BlockState ground = Blocks.STONE.defaultBlockState();
        int height = top.getY() + 1;
        withoutSavedHeights(chunk, () -> {
            for (boolean broken : new boolean[] {false, true}) {
                for (int direction : new int[] {1, -1}) {
                    IntBinaryOperator land = (dx, dz) -> dx == 8 && dz == 8 ? height : height + direction;
                    SmoothSlopesAttachments.save(chunk, NaturalHeights.capture((x, z) -> height, (x, z) -> height, true));
                    column(level, top, ground, Blocks.AIR.defaultBlockState());
                    if (broken) {
                        NeoForge.EVENT_BUS.post(new BlockEvent.BreakEvent(level, top.above(), Blocks.STONE.defaultBlockState(),
                                helper.makeMockPlayer(GameType.SURVIVAL)));
                    } else {
                        NeoForge.EVENT_BUS.post(new BlockEvent.EntityPlaceEvent(
                                BlockSnapshot.create(level.dimension(), level, top), ground, null));
                    }
                    helper.assertTrue(SmoothSlopesAttachments.heightsOf(chunk).edited(8, 8), "the edit must be noted");
                    helper.assertTrue(smoothColumn(level, chunk, top, land, 10) == 0 && level.getBlockState(top).equals(ground)
                            && level.getBlockState(top.above()).isAir(), "an edited column must stay as it was left");
                }
            }
        });
        column(level, top, Blocks.AIR.defaultBlockState(), Blocks.AIR.defaultBlockState());
        helper.succeed();
    }

    /**
     * What a server restart does: heights and the "still waiting" mark survive being written to the
     * chunk's own save data. A chunk whose surface was still waiting goes on with that surface
     * alone; a finished one, one from an older version, and any chunk with smoothing off do not.
     */
    @GameTest(template = "flat_platform")
    public static void aRestartResumesOnlyUnfinishedSurfaces(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        int y = level.getMinBuildHeight() + 40;
        // Never loaded into the level, so nothing real is smoothed here.
        LevelChunk generated = land(level, new ChunkPos(100_200, 100_200), (x, z) -> y + (x & 1));
        SmoothSlopesListener.onChunkLoad(new ChunkEvent.Load(generated, true));
        NaturalHeights first = SmoothSlopesAttachments.heightsOf(generated);
        helper.assertTrue(first != null && first.pending() && first.ground(1, 5) == y + 1 && first.ground(2, 5) == y,
                "a new chunk's natural heights are measured as it loads");
        helper.assertTrue(ChunkSmoothing.unfinishedSurface(level, generated).isEmpty(),
                "the run that generated it already has all of it queued");

        CompoundTag saved = generated.writeAttachmentsToNBT(level.registryAccess());
        helper.assertTrue(saved != null && !saved.isEmpty(), "the heights must be part of the chunk's save data");
        LevelChunk reloaded = land(level, new ChunkPos(100_201, 100_200), (x, z) -> y + (x & 1));
        reloaded.readAttachmentsFromNBT(level.registryAccess(), saved);
        NaturalHeights again = SmoothSlopesAttachments.heightsOf(reloaded);
        helper.assertTrue(again != null && again.pending() && Arrays.equals(again.packed(), first.packed()),
                "the same heights must come back");
        helper.assertTrue(ChunkSmoothing.unfinishedSurface(level, reloaded).equals(Set.of(y - 1 >> 4)),
                "only the section holding its natural surface is left to do");
        SmoothSlopesListener.onChunkLoad(new ChunkEvent.Load(reloaded, false));
        helper.assertTrue(SmoothSlopesListener.hasWorkFor(level, reloaded.getPos()), "and is queued again");

        LevelChunk finished = land(level, new ChunkPos(100_202, 100_200), (x, z) -> y);
        finished.readAttachmentsFromNBT(level.registryAccess(), saved);
        ChunkSmoothing.surfaceFinished(finished);
        LevelChunk older = land(level, new ChunkPos(100_203, 100_200), (x, z) -> y);
        for (LevelChunk chunk : List.of(finished, older)) {
            SmoothSlopesListener.onChunkLoad(new ChunkEvent.Load(chunk, false));
            helper.assertFalse(SmoothSlopesListener.hasWorkFor(level, chunk.getPos()),
                    "a chunk that is finished or from before this version is never smoothed again");
        }
        helper.assertTrue(SmoothSlopesAttachments.heightsOf(older) == null, "loading an old chunk changes nothing in it");
        helper.succeed();
    }

    /**
     * Two chunks side by side give one slope across their edge, whichever goes first and whatever
     * happened to the first one's blocks meanwhile. A neighbour that is not loaded is waited for
     * and stays unloaded; one from an older version is measured once and keeps its blocks.
     */
    @GameTest(template = "flat_platform")
    public static void chunkEdgesComeFromSavedNaturalHeights(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        int y = level.getMinBuildHeight() + 40;
        int x0 = 100_300;
        int z0 = 100_300;
        IntBinaryOperator hill = (x, z) -> y + Math.floorDiv(x - x0 * 16, 10);
        Map<ChunkPos, LevelChunk> loaded = new HashMap<>();
        for (int cx = 0; cx < 4; cx++) for (int cz = 0; cz < 3; cz++) {
            ChunkPos pos = new ChunkPos(x0 + cx, z0 + cz);
            LevelChunk chunk = land(level, pos, hill);
            boolean older = cx == 0;
            if (older) { // as an older version left it: its own layers on top, and nothing saved
                set(chunk, 4, y, 4, LayeredSlopesMod.LAYERED_STONE.get().defaultBlockState().setValue(LayeredBlock.LAYERS, 5));
                prime(chunk);
            } else {
                ChunkSmoothing.rememberNaturalHeights(level, chunk);
            }
            loaded.put(pos, chunk);
        }
        ChunkSmoothing.LoadedChunks chunks = (x, z) -> loaded.get(new ChunkPos(x, z));
        ChunkPos left = new ChunkPos(x0 + 1, z0 + 1);
        ChunkPos right = new ChunkPos(x0 + 2, z0 + 1);

        ChunkPos missing = new ChunkPos(x0 + 2, z0 + 2);
        LevelChunk late = loaded.remove(missing);
        ChunkSmoothing.ChunkPlan leftPlan = plan(loaded.get(left));
        helper.assertFalse(ChunkSmoothing.surfaceTargets(level, chunks, left, leftPlan), "an unloaded neighbour is waited for");
        helper.assertTrue(leftPlan.targets == null, "nothing may be decided without it");
        helper.assertFalse(level.hasChunk(missing.x, missing.z), "and it is not made to load");
        loaded.put(missing, late);
        helper.assertTrue(ChunkSmoothing.surfaceTargets(level, chunks, left, leftPlan), "once it is there the slope is known");

        LevelChunk old = loaded.get(new ChunkPos(x0, z0 + 1));
        NaturalHeights estimate = SmoothSlopesAttachments.heightsOf(old);
        helper.assertTrue(estimate != null && !estimate.pending(), "an older neighbour is measured once and never queued");
        helper.assertTrue(estimate.ground(4, 4) == y, "a layered top counts as the nearest whole block, got " + estimate.ground(4, 4));
        helper.assertTrue(old.getBlockState(new BlockPos(x0 * 16 + 4, y, (z0 + 1) * 16 + 4)).is(LayeredSlopesMod.LAYERED_STONE.get()),
                "its blocks stay as they are");

        // The left chunk is smoothed, built over and dug up before the right one gets its turn.
        LevelChunk leftChunk = loaded.get(left);
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) set(leftChunk, x, y + 5, z, Blocks.STONE.defaultBlockState());
        prime(leftChunk);
        ChunkSmoothing.ChunkPlan rightPlan = plan(loaded.get(right));
        helper.assertTrue(ChunkSmoothing.surfaceTargets(level, chunks, right, rightPlan), "every neighbour is there");
        ChunkSmoothing.ChunkPlan leftAgain = plan(leftChunk);
        ChunkSmoothing.surfaceTargets(level, chunks, left, leftAgain);
        helper.assertTrue(Arrays.equals(leftPlan.targets, leftAgain.targets), "changes to blocks do not change a chunk's slope");
        for (int z = 0; z < 16; z++) {
            double step = rightPlan.targets[z] - leftPlan.targets[15 * 16 + z];
            helper.assertTrue(step >= 0 && step <= 0.125, "the edge must be part of the slope, but it steps by " + step);
        }

        // A lake: its shore slopes toward the water, not the bed.
        LevelChunk lake = land(level, new ChunkPos(x0, z0 + 40), (x, z) -> y - 4);
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) for (int d = 4; d > 0; d--) {
            set(lake, x, y - d, z, Blocks.WATER.defaultBlockState());
        }
        prime(lake);
        ChunkSmoothing.rememberNaturalHeights(level, lake);
        NaturalHeights shore = SmoothSlopesAttachments.heightsOf(lake);
        helper.assertTrue(shore.ground(3, 3) == y - 4 && shore.level(3, 3) == y, "a lake counts as high as its water");
        helper.succeed();
    }

    /** One ground of each kind the surface pass treats differently, along a hill. */
    private static final BlockState[] GROUNDS = {
        Blocks.GRASS_BLOCK.defaultBlockState(), Blocks.SNOW.defaultBlockState(), Blocks.STONE.defaultBlockState(),
        Blocks.PODZOL.defaultBlockState(), Blocks.SNOW.defaultBlockState(), Blocks.GRASS_BLOCK.defaultBlockState()};

    /**
     * The server stops after any one of the surface pass's columns, the chunk goes through the
     * game's own save format, and a new run carries on: every block ends up as in a run nobody
     * stopped. No save ever holds a layer over grass or thin snow that was not converted yet, also
     * when a tick's writes run out right before the second of the two.
     */
    @GameTest(template = "flat_platform")
    public static void aStopAnywhereEndsLikeAnUninterruptedRun(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ChunkPos pos = new ChunkPos(helper.absolutePos(BlockPos.ZERO));
        LevelChunk chunk = (LevelChunk) ChunkSmoothing.loadedChunkOrNull(level, pos.x, pos.z);
        int base = level.getMinBuildHeight() + 40;
        withoutSavedHeights(chunk, () -> {
            int raisedGrass = 0;
            int raisedSnow = 0;
            for (int shift = 0; shift < 3; shift++) {
                int moved = shift;
                // 1 in 3, so that the grounds and the rises and drops meet in every combination.
                IntBinaryOperator hill = (dx, dz) -> base + Math.floorDiv(dx + moved, 3);
                mixedStrip(level, chunk, hill, base);
                finish(level, chunk, stripProgress(chunk, hill));
                List<BlockState> whole = strip(level, chunk, base);
                for (int perTick : new int[] {2, 3, 16}) {
                    boolean stopped = true;
                    for (int stop = 0; stopped; stop++) {
                        mixedStrip(level, chunk, hill, base);
                        var progress = stripProgress(chunk, hill);
                        stopped = columnsWritten(level, chunk, progress, stop, perTick) == stop && !progress.surfaceDone();
                        saveAndReload(level, chunk, base);
                        for (int dx = FIRST; dx <= LAST; dx++) {
                            BlockPos top = new BlockPos(pos.getMinBlockX() + dx, hill.applyAsInt(dx, 8) - 1, pos.getMinBlockZ() + 8);
                            boolean raised = level.getBlockState(top.above()).getBlock() instanceof LayeredBlock;
                            if (!raised || ground(dx).is(Blocks.STONE)) continue;
                            helper.assertFalse(level.getBlockState(top).equals(ground(dx)),
                                    "stop " + stop + " left a layer over " + ground(dx) + " at " + dx);
                            if (!stopped) continue;
                            if (ground(dx).is(Blocks.SNOW)) raisedSnow++;
                            else raisedGrass++;
                        }
                        finish(level, chunk, stripProgress(chunk, hill));
                        List<BlockState> resumed = strip(level, chunk, base);
                        helper.assertTrue(resumed.equals(whole), "stopped after " + stop + " columns with " + perTick + " writes a tick:\n"
                                + resumed + "\ninstead of\n" + whole);
                    }
                }
            }
            helper.assertTrue(raisedGrass > 0 && raisedSnow > 0,
                    "some stops must come after a raise with others still waiting: grass " + raisedGrass + ", snow " + raisedSnow);
        });
        clearStrip(level, chunk, base);
        helper.succeed();
    }

    /**
     * Grass and thin snow are raised whole or not at all, and whatever somebody does at such a
     * column stays: before its turn or after it, before a restart, after it or without one, at the
     * ground, at the layer or right beside them. That includes the same block put back, and
     * another height of the same snow.
     */
    @GameTest(template = "flat_platform")
    public static void aRaiseIsWholeAndEditsAroundItStay(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ChunkPos pos = new ChunkPos(helper.absolutePos(BlockPos.ZERO));
        LevelChunk chunk = (LevelChunk) ChunkSmoothing.loadedChunkOrNull(level, pos.x, pos.z);
        BlockPos top = new BlockPos(pos.getMinBlockX() + 8, level.getMinBuildHeight() + 40, pos.getMinBlockZ() + 8);
        int height = top.getY() + 1;
        IntBinaryOperator hollow = (dx, dz) -> dx == 8 && dz == 8 ? height : height + 1;
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState obsidian = Blocks.OBSIDIAN.defaultBlockState();
        BlockState thinSnow = Blocks.SNOW.defaultBlockState();
        withoutSavedHeights(chunk, () -> {
            for (BlockState ground : List.of(Blocks.GRASS_BLOCK.defaultBlockState(), Blocks.MYCELIUM.defaultBlockState(),
                    thinSnow, thinSnow.setValue(SnowLayerBlock.LAYERS, 3))) {
                waitsForItsNeighbour(helper, level, chunk, top.west(8), ground);
                var whole = waiting(helper, level, chunk, top, ground, hollow);
                helper.assertTrue(finish(level, chunk, whole) == 2, "two writes raise " + ground);
                BlockState under = level.getBlockState(top);
                BlockState layer = level.getBlockState(top.above());
                helper.assertTrue(!under.equals(ground) && layer.getBlock() instanceof LayeredBlock, "both of them, got " + under + " under " + layer);
                BlockState otherLayer = layer.setValue(LayeredBlock.LAYERS, layer.getValue(LayeredBlock.LAYERS) == 1 ? 2 : 1);
                Map<BlockPos, List<BlockState>> edits = new HashMap<>();
                edits.put(top, List.of(obsidian, air, ground, under, thinSnow, thinSnow.setValue(SnowLayerBlock.LAYERS, 5),
                        Blocks.GRASS_BLOCK.defaultBlockState(), Blocks.PODZOL.defaultBlockState()));
                edits.put(top.above(), List.of(obsidian, air, layer, otherLayer));
                edits.put(top.above(2), List.of(stone, air));
                edits.put(top.below(), List.of(obsidian, air));
                edits.forEach((where, states) -> {
                    for (BlockState edit : states) for (boolean raised : new boolean[] {false, true}) for (int when = 0; when < 3; when++) {
                        var progress = waiting(helper, level, chunk, top, ground, hollow);
                        if (raised) finish(level, chunk, progress);
                        if (when == 2) progress = restart(level, chunk, top, hollow);
                        level.setBlock(where, air, 2 | 16);
                        level.setBlock(where, edit, 2 | 16);
                        ChunkSmoothing.noteEdit(level, where);
                        if (when == 1) progress = restart(level, chunk, top, hollow);
                        List<BlockState> left = around(level, top);
                        int spent = finish(level, chunk, progress);
                        helper.assertTrue(spent == 0 && around(level, top).equals(left), edit + " at " + where.subtract(top) + " of " + ground
                                + " must stay (raised " + raised + ", case " + when + "): " + left + " became " + around(level, top));
                    }
                });
            }
        });
        column(level, top, air, air);
        column(level, top.west(8), air, air);
        helper.succeed();
    }

    // ---- fixtures

    private static BlockState ground(int dx) {
        return GROUNDS[dx % GROUNDS.length];
    }

    /** @return a run with one write left for {@code ground}, which needs two: nothing of it is written */
    private static ChunkSmoothing.ChunkProgress waiting(GameTestHelper helper, ServerLevel level, LevelChunk chunk, BlockPos top, BlockState ground, IntBinaryOperator land) {
        column(level, top, ground, Blocks.AIR.defaultBlockState());
        SmoothSlopesAttachments.save(chunk, NaturalHeights.capture(land, land, true));
        var progress = columnProgress(chunk, top, land);
        List<BlockState> before = around(level, top);
        helper.assertTrue(run(level, chunk, progress, 1) == 0 && !progress.surfaceDone() && around(level, top).equals(before),
                "with one write left " + ground + " must wait untouched, got " + around(level, top));
        return progress;
    }

    /** The same at a chunk's edge while the chunk beside it isn't ready. */
    private static void waitsForItsNeighbour(GameTestHelper helper, ServerLevel level, LevelChunk chunk, BlockPos edge, BlockState ground) {
        int height = edge.getY() + 1;
        IntBinaryOperator hollow = (dx, dz) -> dx == 0 && dz == 8 ? height : height + 1;
        column(level, edge, ground, Blocks.AIR.defaultBlockState());
        SmoothSlopesAttachments.save(chunk, NaturalHeights.capture(hollow, hollow, true));
        var progress = columnProgress(chunk, edge, hollow);
        List<BlockState> before = around(level, edge);
        var real = ChunkSmoothing.neighbourReadiness;
        try {
            ChunkSmoothing.neighbourReadiness = (l, x, z) -> false;
            helper.assertTrue(run(level, chunk, progress, 10) == 0 && !progress.surfaceDone() && around(level, edge).equals(before),
                    "beside an unready chunk " + ground + " must wait untouched, got " + around(level, edge));
            ChunkSmoothing.neighbourReadiness = (l, x, z) -> true;
            helper.assertTrue(run(level, chunk, progress, 10) == 2 && progress.surfaceDone() && !level.getBlockState(edge).equals(ground)
                    && level.getBlockState(edge.above()).getBlock() instanceof LayeredBlock, "and is raised whole once it is, got " + around(level, edge));
        } finally {
            ChunkSmoothing.neighbourReadiness = real;
        }
    }

    /** From the block under the ground to the second above the layer. */
    private static List<BlockState> around(ServerLevel level, BlockPos top) {
        return List.of(level.getBlockState(top.below()), level.getBlockState(top), level.getBlockState(top.above()),
                level.getBlockState(top.above(2)), level.getBlockState(top.above(3)));
    }

    private static ChunkSmoothing.ChunkProgress restart(ServerLevel level, LevelChunk chunk, BlockPos top, IntBinaryOperator land) {
        saveAndReload(level, chunk, top.getY());
        return columnProgress(chunk, top, land);
    }

    private static void mixedStrip(ServerLevel level, LevelChunk chunk, IntBinaryOperator land, int base) {
        clearStrip(level, chunk, base);
        for (int dx = FIRST; dx <= LAST; dx++) for (int y = base - 2; y < land.applyAsInt(dx, 8); y++) {
            boolean top = y == land.applyAsInt(dx, 8) - 1;
            level.setBlock(new BlockPos(chunk.getPos().getMinBlockX() + dx, y, chunk.getPos().getMinBlockZ() + 8),
                    top ? ground(dx) : Blocks.DIRT.defaultBlockState(), 2);
        }
        SmoothSlopesAttachments.save(chunk, NaturalHeights.capture(land, land, true));
    }

    /** Everything between the strip's lowest and highest block. */
    private static List<BlockState> strip(ServerLevel level, LevelChunk chunk, int base) {
        List<BlockState> states = new java.util.ArrayList<>();
        for (int dx = FIRST; dx <= LAST; dx++) for (int y = base - 3; y <= base + 9; y++) {
            states.add(chunk.getBlockState(new BlockPos(chunk.getPos().getMinBlockX() + dx, y, chunk.getPos().getMinBlockZ() + 8)));
        }
        return states;
    }

    /** Through the game's own chunk format and back. The live chunk goes on with the heights that came back. */
    private static void saveAndReload(ServerLevel level, LevelChunk chunk, int base) {
        CompoundTag saved = ChunkSerializer.write(level, chunk);
        var read = ChunkSerializer.read(level, level.getPoiManager(), new RegionStorageInfo("test", level.dimension(), "chunk"), chunk.getPos(), saved);
        LevelChunk reloaded = ((ImposterProtoChunk) read).getWrapped();
        if (!strip(level, reloaded, base).equals(strip(level, chunk, base))) throw new IllegalStateException("the blocks must come back as saved");
        SmoothSlopesAttachments.save(chunk, SmoothSlopesAttachments.heightsOf(reloaded));
    }

    /**
     * Works on, with {@code perTick} writes a tick, until {@code stop} columns are written.
     * {@code progress} is what a stopping server loses.
     *
     * @return the columns written, fewer when no more are left
     */
    private static int columnsWritten(ServerLevel level, LevelChunk chunk, ChunkSmoothing.ChunkProgress progress, int stop, int perTick) {
        var budget = new TickWriteBudget(perTick);
        int written = 0;
        for (int i = 0; i < 2000 && written < stop && !progress.surfaceDone(); i++) {
            int before = budget.remaining();
            if (!ChunkSmoothing.stepSurfaceColumn(level, chunk, chunk.getPos(), progress, budget)) budget.reset(perTick);
            else if (budget.remaining() < before) written++;
        }
        return written;
    }

    private static int finish(ServerLevel level, LevelChunk chunk, ChunkSmoothing.ChunkProgress progress) {
        int spent = run(level, chunk, progress, 1000);
        if (!progress.surfaceDone()) throw new IllegalStateException("the surface pass did not finish");
        return spent;
    }

    private static ChunkSmoothing.ChunkPlan plan(LevelChunk chunk) {
        NaturalHeights own = SmoothSlopesAttachments.heightsOf(chunk);
        int[][] natural = new int[18][18];
        for (int dx = 0; dx < 18; dx++) for (int dz = 0; dz < 18; dz++) {
            natural[dx][dz] = own.ground(Math.clamp(dx - 1, 0, 15), Math.clamp(dz - 1, 0, 15));
        }
        return new ChunkSmoothing.ChunkPlan(new ChunkSmoothing.ChunkProgress(natural, List.of()), false);
    }

    /** A chunk of plain stone that is not part of the level. {@code height} takes world columns. */
    private static LevelChunk land(ServerLevel level, ChunkPos pos, IntBinaryOperator height) {
        LevelChunk chunk = new LevelChunk(level, pos);
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
            int h = height.applyAsInt(pos.getMinBlockX() + x, pos.getMinBlockZ() + z);
            for (int y = level.getMinBuildHeight(); y < h; y++) set(chunk, x, y, z, Blocks.STONE.defaultBlockState());
        }
        prime(chunk);
        return chunk;
    }

    private static void set(LevelChunk chunk, int x, int y, int z, BlockState state) {
        chunk.getSection(chunk.getSectionIndex(y)).setBlockState(x, y & 15, z, state);
    }

    private static void prime(LevelChunk chunk) {
        Heightmap.primeHeightmaps(chunk, EnumSet.of(Heightmap.Types.OCEAN_FLOOR, Heightmap.Types.MOTION_BLOCKING));
    }

    /** The test's own chunk is a real, newly generated one; its real record is put back afterwards. */
    private static void withoutSavedHeights(LevelChunk chunk, Runnable test) {
        NaturalHeights before = SmoothSlopesAttachments.heightsOf(chunk);
        if (before == null) throw new IllegalStateException("a newly generated chunk must have its natural heights saved");
        SmoothSlopesAttachments.save(chunk, NaturalHeights.capture((x, z) -> 0, (x, z) -> 0, false));
        try {
            test.run();
        } finally {
            SmoothSlopesAttachments.save(chunk, before);
        }
    }

    private static void column(ServerLevel level, BlockPos top, BlockState ground, BlockState cover) {
        for (int dy = 2; dy >= -1; dy--) level.setBlock(top.above(dy), Blocks.AIR.defaultBlockState(), 2);
        if (ground.isAir()) return;
        level.setBlock(top.below(), Blocks.STONE.defaultBlockState(), 2);
        level.setBlock(top, ground, 2);
        level.setBlock(top.above(), cover, 2);
    }

    /** @return writes spent on the column at {@code top}; every other column is shielded */
    private static int smoothColumn(ServerLevel level, LevelChunk chunk, BlockPos top, IntBinaryOperator land, int writes) {
        return run(level, chunk, columnProgress(chunk, top, land), writes);
    }

    private static ChunkSmoothing.ChunkProgress columnProgress(LevelChunk chunk, BlockPos top, IntBinaryOperator land) {
        int x0 = chunk.getPos().getMinBlockX();
        int z0 = chunk.getPos().getMinBlockZ();
        int x = top.getX();
        int z = top.getZ();
        return new ChunkSmoothing.ChunkProgress(natural(land), List.of(
                new StructureBounds(x0, z0, x - 1, z0 + 15), new StructureBounds(x + 1, z0, x0 + 15, z0 + 15),
                new StructureBounds(x, z0, x, z - 1), new StructureBounds(x, z + 1, x, z0 + 15)));
    }

    private static ChunkSmoothing.ChunkProgress stripProgress(LevelChunk chunk, IntBinaryOperator land) {
        int x0 = chunk.getPos().getMinBlockX();
        int z0 = chunk.getPos().getMinBlockZ();
        return new ChunkSmoothing.ChunkProgress(natural(land), List.of(
                new StructureBounds(x0, z0, x0 + 15, z0 + 7), new StructureBounds(x0, z0 + 9, x0 + 15, z0 + 15),
                new StructureBounds(x0, z0 + 8, x0 + FIRST - 1, z0 + 8), new StructureBounds(x0 + LAST + 1, z0 + 8, x0 + 15, z0 + 8)));
    }

    private static int run(ServerLevel level, LevelChunk chunk, ChunkSmoothing.ChunkProgress progress, int writes) {
        var budget = new TickWriteBudget(writes);
        for (int i = 0; i < 800 && !progress.surfaceDone(); i++) {
            ChunkSmoothing.stepSurfaceColumn(level, chunk, chunk.getPos(), progress, budget);
        }
        return writes - budget.remaining();
    }

    private static int[][] natural(IntBinaryOperator land) {
        int[][] natural = new int[18][18];
        for (int dx = 0; dx < 18; dx++) for (int dz = 0; dz < 18; dz++) natural[dx][dz] = land.applyAsInt(dx - 1, dz - 1);
        return natural;
    }

    /** Builds a strip of grass land, smooths it and returns the height a wheel would roll over, column by column. */
    private static double[] smoothStrip(ServerLevel level, LevelChunk chunk, IntBinaryOperator land, int base) {
        clearStrip(level, chunk, base);
        int x0 = chunk.getPos().getMinBlockX();
        int z0 = chunk.getPos().getMinBlockZ();
        for (int dx = FIRST; dx <= LAST; dx++) for (int y = base - 2; y < land.applyAsInt(dx, 8); y++) {
            boolean top = y == land.applyAsInt(dx, 8) - 1;
            level.setBlock(new BlockPos(x0 + dx, y, z0 + 8), (top ? Blocks.GRASS_BLOCK : Blocks.DIRT).defaultBlockState(), 2);
        }
        finish(level, chunk, stripProgress(chunk, land));
        double[] heights = new double[LAST - FIRST + 1];
        for (int dx = FIRST; dx <= LAST; dx++) {
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x0 + dx, base + 9, z0 + 8);
            while (level.getBlockState(pos).getCollisionShape(level, pos).isEmpty()) pos.move(Direction.DOWN);
            heights[dx - FIRST] = pos.getY() + level.getBlockState(pos).getCollisionShape(level, pos).max(Direction.Axis.Y);
        }
        return heights;
    }

    private static void clearStrip(ServerLevel level, LevelChunk chunk, int base) {
        int x0 = chunk.getPos().getMinBlockX();
        int z0 = chunk.getPos().getMinBlockZ();
        for (int dx = FIRST; dx <= LAST; dx++) for (int y = base + 9; y >= base - 3; y--) {
            level.setBlock(new BlockPos(x0 + dx, y, z0 + 8), Blocks.AIR.defaultBlockState(), 2);
        }
    }
}
