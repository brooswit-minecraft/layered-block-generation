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
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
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

    // ---- fixtures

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
        ChunkPos pos = chunk.getPos();
        int x0 = pos.getMinBlockX();
        int z0 = pos.getMinBlockZ();
        int x = top.getX();
        int z = top.getZ();
        var progress = new ChunkSmoothing.ChunkProgress(natural(land), List.of(
                new StructureBounds(x0, z0, x - 1, z0 + 15), new StructureBounds(x + 1, z0, x0 + 15, z0 + 15),
                new StructureBounds(x, z0, x, z - 1), new StructureBounds(x, z + 1, x, z0 + 15)));
        return run(level, chunk, progress, writes);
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
        var progress = new ChunkSmoothing.ChunkProgress(natural(land), List.of(
                new StructureBounds(x0, z0, x0 + 15, z0 + 7), new StructureBounds(x0, z0 + 9, x0 + 15, z0 + 15),
                new StructureBounds(x0, z0 + 8, x0 + FIRST - 1, z0 + 8), new StructureBounds(x0 + LAST + 1, z0 + 8, x0 + 15, z0 + 8)));
        run(level, chunk, progress, 1000);
        if (!progress.surfaceDone()) throw new IllegalStateException("the surface pass did not finish");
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
