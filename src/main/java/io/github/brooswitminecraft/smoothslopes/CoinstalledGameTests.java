package io.github.brooswitminecraft.smoothslopes;

import java.util.Arrays;
import java.util.List;

import io.github.brooswitminecraft.layeredslopes.LayeredBlock;
import io.github.brooswitminecraft.layeredslopes.LayeredSlopesMod;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.BuiltinStructures;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/**
 * MINECRAFT-500 acceptance evidence: coinstalled runtime proof, not just compile-time, that Smooth
 * Slopes and Layered Slopes actually boot and interoperate together, and that
 * {@link SmoothMaterials} -- the actual boundary code {@link ChunkSmoothing} uses to consume
 * the extracted block API -- resolves to real, running {@link LayeredBlock} instances. Mirrors
 * Dynamic Terrain's own {@code CoinstalledGameTests} for the MINECRAFT-499 split.
 */
@GameTestHolder(SmoothSlopesMod.MODID)
@PrefixGameTestTemplate(false)
public final class CoinstalledGameTests {
    private CoinstalledGameTests() {}

    /** SmoothMaterials' vanilla-block lookups must resolve to Layered Slopes' real registered blocks. */
    @GameTest(template = "flat_platform")
    public static void smoothMaterialsResolvesToTheRealLayeredSlopesBlocks(GameTestHelper helper) {
        helper.assertTrue(SmoothMaterials.layeredFor(Blocks.DIRT) == LayeredSlopesMod.LAYERED_DIRT.get(),
                "SmoothMaterials.layeredFor(DIRT) must resolve to Layered Slopes' own LAYERED_DIRT");
        helper.assertTrue(SmoothMaterials.layeredFor(Blocks.GRASS_BLOCK) == LayeredSlopesMod.LAYERED_GRASS.get(),
                "SmoothMaterials.layeredFor(GRASS_BLOCK) must resolve to Layered Slopes' own LAYERED_GRASS");
        helper.assertTrue(SmoothMaterials.layeredFor(Blocks.STONE) == LayeredSlopesMod.LAYERED_STONE.get(),
                "SmoothMaterials.layeredFor(STONE) must resolve to Layered Slopes' own LAYERED_STONE");
        requestedMaterialsGoThroughRealSmoothing(helper);
        bedrockBoundaryAndSurfaceStaySafe(helper);
        helper.succeed();
    }

    /** Actual production interior transition on both anchors for each available new material. */
    private static void requestedMaterialsGoThroughRealSmoothing(GameTestHelper helper) {
        var level=helper.getLevel();BlockPos origin=helper.absolutePos(BlockPos.ZERO);ChunkPos pos=new ChunkPos(origin);
        int x0=pos.getMinBlockX(),z0=pos.getMinBlockZ(),dx=8,dz=8,x=x0+dx,z=z0+dz;
        var materials=java.util.Map.of(Blocks.SCULK,"layered_sculk",Blocks.WARPED_NYLIUM,"layered_warped_nylium",Blocks.CRIMSON_NYLIUM,"layered_crimson_nylium",Blocks.BASALT,"layered_basalt",Blocks.SOUL_SAND,"layered_soul_sand",Blocks.SOUL_SOIL,"layered_soul_soil",Blocks.GLOWSTONE,"layered_glowstone",Blocks.BEDROCK,"layered_bedrock");
        var protectedColumns=List.of(new StructureBounds(x0,z0,x-1,z0+15),new StructureBounds(x+1,z0,x0+15,z0+15),new StructureBounds(x,z0,x,z-1),new StructureBounds(x,z+1,x,z0+15));
        LevelChunk chunk=(LevelChunk)ChunkSmoothing.loadedChunkOrNull(level,pos.x,pos.z);
        for(var e:materials.entrySet()) {
            var expected=net.minecraft.core.registries.BuiltInRegistries.BLOCK.getOptional(net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("dynamicterrain",e.getValue())).orElse(null);
            var layered=SmoothMaterials.layeredFor(e.getKey());helper.assertTrue(layered==expected,"exact registered mapping for "+e.getKey());
            if(layered==null)continue; // deliberately compatible with the older compile-time core pin
            for(boolean ceiling:new boolean[]{false,true}) {
                int y=level.getMinBuildHeight()+30;BlockPos top=new BlockPos(x,y,z),open=ceiling?top.below():top.above(),support=ceiling?top.above():top.below();
                level.setBlock(top,e.getKey().defaultBlockState(),2);level.setBlock(open,Blocks.AIR.defaultBlockState(),2);level.setBlock(support,Blocks.STONE.defaultBlockState(),2);
                if(e.getKey()==Blocks.BEDROCK) {level.setBlock(top.east(),Blocks.BEDROCK.defaultBlockState(),2);level.setBlock(open.east(),Blocks.SCULK_CATALYST.defaultBlockState(),2);}
                var progress=new ChunkSmoothing.ChunkProgress(new int[18][18],protectedColumns);
                for(int hx=0;hx<18;hx++)for(int hz=0;hz<18;hz++)progress.halo[hx][hz]=List.of(new UndergroundTransitionScan.Transition(ceiling,y+(ceiling?-1:1)));
                progress.halo[dx+1][dz+1]=List.of(new UndergroundTransitionScan.Transition(ceiling,y));
                var budget=new TickWriteBudget(10);
                for(int i=0;i<300&&ChunkSmoothing.stepInteriorColumn(level,chunk,pos,progress,budget);i++){}
                var actual=level.getBlockState(open);
                helper.assertTrue(actual.is(layered)&&actual.getValue(LayeredBlock.ANCHOR)==(ceiling?io.github.brooswitminecraft.layeredslopes.Anchor.CEILING:io.github.brooswitminecraft.layeredslopes.Anchor.FLOOR),"real new material transition must write correct anchor: "+e.getKey()+" "+actual);
                if(e.getKey()==Blocks.BEDROCK) {
                    helper.assertTrue(level.getBlockState(top).is(Blocks.BEDROCK),"rise must retain the complete bedrock backing");
                    helper.assertTrue(level.getBlockState(top.east()).is(Blocks.BEDROCK)&&level.getBlockState(open.east()).is(Blocks.SCULK_CATALYST),"neighboring protected terrain/features stay untouched");
                    // Inverse neighbor heights demand a DROP; actual bedrock and open cell remain unchanged.
                    level.setBlock(open,Blocks.AIR.defaultBlockState(),2);
                    progress=new ChunkSmoothing.ChunkProgress(new int[18][18],protectedColumns);
                    for(int hx=0;hx<18;hx++)for(int hz=0;hz<18;hz++)progress.halo[hx][hz]=List.of(new UndergroundTransitionScan.Transition(ceiling,y+(ceiling?1:-1)));
                    progress.halo[dx+1][dz+1]=List.of(new UndergroundTransitionScan.Transition(ceiling,y));
                    budget=new TickWriteBudget(10);for(int i=0;i<300&&ChunkSmoothing.stepInteriorColumn(level,chunk,pos,progress,budget);i++){}
                    helper.assertTrue(level.getBlockState(top).is(Blocks.BEDROCK)&&level.getBlockState(open).isAir()&&budget.remaining()==10,"bedrock drop must never thin the full seal");
                }
                // A real feature occupying the open side must not be overwritten on a subsequent plan.
                level.setBlock(open,Blocks.SCULK_SENSOR.defaultBlockState(),2);
                progress=new ChunkSmoothing.ChunkProgress(new int[18][18],protectedColumns);
                for(int hx=0;hx<18;hx++)for(int hz=0;hz<18;hz++)progress.halo[hx][hz]=List.of(new UndergroundTransitionScan.Transition(ceiling,y+(ceiling?-1:1)));
                progress.halo[dx+1][dz+1]=List.of(new UndergroundTransitionScan.Transition(ceiling,y));
                budget=new TickWriteBudget(10);for(int i=0;i<300&&ChunkSmoothing.stepInteriorColumn(level,chunk,pos,progress,budget);i++){}
                helper.assertTrue(level.getBlockState(open).is(Blocks.SCULK_SENSOR),"feature must survive smoothing");
            }
        }
        for(var feature:List.of(Blocks.SCULK_SENSOR,Blocks.SCULK_CATALYST,Blocks.SCULK_SHRIEKER,Blocks.SCULK_VEIN))helper.assertTrue(SmoothMaterials.layeredFor(feature)==null,"unrequested feature must remain unmapped: "+feature);
    }

    /** Real surface plus absolute lower/upper world-boundary seals remain intact. */
    private static void bedrockBoundaryAndSurfaceStaySafe(GameTestHelper helper) {
        var level=helper.getLevel();var layered=SmoothMaterials.layeredFor(Blocks.BEDROCK);if(layered==null)return;
        ChunkPos pos=new ChunkPos(helper.absolutePos(BlockPos.ZERO));int x0=pos.getMinBlockX(),z0=pos.getMinBlockZ(),x=x0+8,z=z0+8;
        LevelChunk chunk=(LevelChunk)ChunkSmoothing.loadedChunkOrNull(level,pos.x,pos.z);
        var protectedColumns=List.of(new StructureBounds(x0,z0,x-1,z0+15),new StructureBounds(x+1,z0,x0+15,z0+15),new StructureBounds(x,z0,x,z-1),new StructureBounds(x,z+1,x,z0+15));
        for(int y:new int[]{level.getMinBuildHeight(),level.getMaxBuildHeight()-1,level.getMinBuildHeight()+40}) {
            boolean boundary=y==level.getMinBuildHeight()||y==level.getMaxBuildHeight()-1;
            boolean ceiling=y==level.getMaxBuildHeight()-1;
            BlockPos top=new BlockPos(x,y,z),open=ceiling?top.below():top.above();
            level.setBlock(top,Blocks.BEDROCK.defaultBlockState(),2);level.setBlock(open,Blocks.AIR.defaultBlockState(),2);
            if(!boundary)level.setBlock(top.below(),Blocks.STONE.defaultBlockState(),2);
            if(boundary) {
                var progress=new ChunkSmoothing.ChunkProgress(new int[18][18],protectedColumns);
                for(int hx=0;hx<18;hx++)for(int hz=0;hz<18;hz++)progress.halo[hx][hz]=List.of(new UndergroundTransitionScan.Transition(ceiling,y+(ceiling?-1:1)));
                progress.halo[9][9]=List.of(new UndergroundTransitionScan.Transition(ceiling,y));
                var budget=new TickWriteBudget(10);for(int i=0;i<300&&ChunkSmoothing.stepInteriorColumn(level,chunk,pos,progress,budget);i++){}
                helper.assertTrue(level.getBlockState(top).is(Blocks.BEDROCK)&&level.getBlockState(open).isAir()&&budget.remaining()==10,"absolute min/max bedrock seal never modified");
            }
            // Explicit surface path: natural-height rise and drop. For maximum height, an attempted rise is outside the world.
            for(int direction:new int[]{1,-1}) {
                if(y+1<level.getMaxBuildHeight())level.setBlock(top.above(),Blocks.AIR.defaultBlockState(),2);
                int[][] natural=new int[18][18];for(int[] row:natural)Arrays.fill(row,y+1+direction);natural[9][9]=y+1;
                var progress=new ChunkSmoothing.ChunkProgress(natural,protectedColumns);var budget=new TickWriteBudget(10);
                for(int i=0;i<300&&!progress.surfaceDone();i++)ChunkSmoothing.stepSurfaceColumn(level,chunk,pos,progress,budget);
                helper.assertTrue(level.getBlockState(top).is(Blocks.BEDROCK),"surface bedrock backing must stay full");
                if(!boundary&&direction==1)helper.assertTrue(level.getBlockState(top.above()).is(layered)&&budget.remaining()==9,"surface bedrock rise adds just one anchored layer");
                else helper.assertTrue(budget.remaining()==10,"boundary/drop cannot write any bedrock layer");
            }
        }
    }

    /**
     * MINECRAFT-619: pins down actual vanilla registry behaviour for {@code adjustBoundingBox},
     * which {@link ChunkSmoothing}'s own structure-footprint guard relies on, against the REAL
     * registered vanilla structures (not a fake/synthetic one) as a general regression check.
     */
    @GameTest(template = "flat_platform")
    public static void structureAdjustBoundingBoxVanillaBehaviorStaysAsExpected(GameTestHelper helper) {
        Registry<Structure> structures = helper.getLevel().registryAccess().registryOrThrow(Registries.STRUCTURE);
        Structure outpost = structures.getOrThrow(BuiltinStructures.PILLAGER_OUTPOST);
        Structure mineshaft = structures.getOrThrow(BuiltinStructures.MINESHAFT);

        BoundingBox piece = new BoundingBox(0, 0, 0, 3, 3, 3);
        BoundingBox outpostAdjusted = outpost.adjustBoundingBox(piece);
        BoundingBox mineshaftAdjusted = mineshaft.adjustBoundingBox(piece);

        helper.assertTrue(!outpostAdjusted.equals(piece),
                "a pillager outpost's real terrain adaptation must inflate a piece's own box, not leave it unchanged");
        helper.assertTrue(outpostAdjusted.minX() == piece.minX() - 12 && outpostAdjusted.maxX() == piece.maxX() + 12,
                "the real inflation must be exactly 12 blocks on each side, per Structure.adjustBoundingBox");
        helper.assertTrue(mineshaftAdjusted.equals(piece),
                "a mineshaft declares no terrain adaptation, so adjustBoundingBox must be a true no-op");
        helper.succeed();
    }

    /**
     * MINECRAFT-630 review: a production-path regression for the no-load-path fix. {@code
     * ChunkSmoothing.loadedChunkOrNull} is the exact method {@code stepHaloColumn} and {@code
     * startChunk}'s border reads now resolve a neighbour chunk through -- the earlier bug was a
     * {@code hasChunk} check followed by a SEPARATE, force-capable {@code level.getBlockState}/
     * {@code getChunk} call, which a pure unit test (no real level) cannot exercise at all. This
     * calls the real method, against a real {@link ServerLevel}, on a chunk coordinate this
     * GameTest world never touches, and proves it both returns {@code null} for a genuinely
     * unloaded chunk AND never forces that chunk to load as a side effect of merely checking --
     * the exact regression a forcing read (like the old {@code hasChunk}-then-{@code
     * getBlockState} pair) would fail.
     */
    @GameTest(template = "flat_platform")
    public static void loadedChunkOrNullNeverForcesAChunkToLoad(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        // Far enough from this GameTest's own tiny structure area that nothing in this boot --
        // worldgen, the structure's own placement, or anything else -- ever touches it.
        int farChunkX = 100_000;
        int farChunkZ = 100_000;
        helper.assertFalse(level.hasChunk(farChunkX, farChunkZ), "sanity: the far chunk must start unloaded");

        ChunkAccess result = ChunkSmoothing.loadedChunkOrNull(level, farChunkX, farChunkZ);

        helper.assertTrue(result == null, "loadedChunkOrNull must return null for a chunk that isn't loaded");
        helper.assertFalse(level.hasChunk(farChunkX, farChunkZ),
                "the far chunk must STILL be unloaded after the call -- checking it must never force it to load");
        helper.succeed();
    }

    /** The companion positive case: a chunk that IS loaded (this test's own structure chunk) must resolve to a real, readable reference. */
    @GameTest(template = "flat_platform")
    public static void loadedChunkOrNullResolvesAnAlreadyLoadedChunkToTheRealOne(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos origin = helper.absolutePos(BlockPos.ZERO);
        int chunkX = origin.getX() >> 4;
        int chunkZ = origin.getZ() >> 4;
        helper.assertTrue(level.hasChunk(chunkX, chunkZ), "sanity: this test's own structure chunk must already be loaded");

        ChunkAccess result = ChunkSmoothing.loadedChunkOrNull(level, chunkX, chunkZ);

        helper.assertTrue(result != null, "loadedChunkOrNull must resolve an already-loaded chunk, not return null");
        helper.assertTrue(result.getBlockState(origin).equals(level.getBlockState(origin)),
                "the resolved chunk must read the same real block state the level itself reports");
        helper.succeed();
    }

    /**
     * MINECRAFT-630 review (comment 58503/58504/58510): the string-only {@code ColumnSweepTest}
     * pins the general "revalidate before converting" pattern, but never executes the real
     * production decision in {@link ChunkSmoothing#stepSurfaceColumn} against real {@link
     * BlockState}s. This drives that exact method directly for a RISE_WITH_GRASS_CONVERSION
     * column: step 0 discovers the conversion and writes the rise layer; a REAL block then
     * replaces the real grass top before the deferred second write ever runs; the resumed step
     * must cancel the conversion -- preserving the replacement, not overwriting it -- while the
     * column still completes.
     */
    @GameTest(template = "flat_platform")
    public static void deferredGrassConversionPreservesARealReplacementInstead(GameTestHelper helper) {
        deferredConversionPreservesARealReplacement(helper, Blocks.GRASS_BLOCK.defaultBlockState());
    }

    /** The snow-conversion companion case for {@link #deferredGrassConversionPreservesARealReplacementInstead}. */
    @GameTest(template = "flat_platform")
    public static void deferredSnowConversionPreservesARealReplacementInstead(GameTestHelper helper) {
        deferredConversionPreservesARealReplacement(helper, Blocks.SNOW.defaultBlockState());
    }

    private static void deferredConversionPreservesARealReplacement(GameTestHelper helper, BlockState coveredTop) {
        ServerLevel level = helper.getLevel();
        BlockPos origin = helper.absolutePos(BlockPos.ZERO);
        ChunkPos pos = new ChunkPos(origin.getX() >> 4, origin.getZ() >> 4);
        // An interior column (at least two blocks from every edge), so Sable's own border-readiness guard never enters
        // into this test at all -- this is testing the SOURCE-STATE revalidation specifically.
        int dx = 8;
        int dz = 8;
        int x = pos.getMinBlockX() + dx;
        int z = pos.getMinBlockZ() + dz;
        int surfaceY = origin.getY() + 2;
        BlockPos top = new BlockPos(x, surfaceY - 1, z);

        // A real, hand-placed column: solid below, the covered top, open above -- regardless of
        // whatever this template's own terrain happens to be at this position.
        level.setBlock(top.below(), Blocks.STONE.defaultBlockState(), 2);
        level.setBlock(top, coveredTop, 2);
        level.setBlock(top.above(), Blocks.AIR.defaultBlockState(), 2);

        // A uniform natural-height window except this one column, 1 block lower than its
        // neighbours -- per SurfaceSmoother's own math this yields a RISE outcome with a partial
        // fill, which combined with the grass/snow top above gives exactly a *_CONVERSION outcome.
        int[][] natural = new int[18][18];
        for (int[] row : natural) {
            Arrays.fill(row, surfaceY + 1);
        }
        natural[dx + 1][dz + 1] = surfaceY;

        // Every other column in this chunk is structure-protected (free, no-op) so the very next
        // real work ChunkSmoothing.stepSurfaceColumn does is this one column, deterministically.
        int x0 = pos.getMinBlockX();
        int z0 = pos.getMinBlockZ();
        List<StructureBounds> structures = List.of(
                new StructureBounds(x0, z0, x - 1, z0 + 15),
                new StructureBounds(x + 1, z0, x0 + 15, z0 + 15),
                new StructureBounds(x, z0, x, z - 1),
                new StructureBounds(x, z + 1, x, z0 + 15));

        ChunkSmoothing.ChunkProgress progress = new ChunkSmoothing.ChunkProgress(natural, structures);
        TickWriteBudget budget = new TickWriteBudget(10);
        LevelChunk chunk = (LevelChunk) ChunkSmoothing.loadedChunkOrNull(level, pos.x, pos.z);
        helper.assertTrue(chunk != null, "sanity: this test's own structure chunk must already be loaded");

        int col = dx * 16 + dz;
        for (int i = 0; i <= col; i++) {
            ChunkSmoothing.stepSurfaceColumn(level, chunk, pos, progress, budget);
        }

        helper.assertTrue(level.getBlockState(top.above()).getBlock() instanceof LayeredBlock,
                "step 0 must have written the real rise layer above the real top block");
        helper.assertTrue(level.getBlockState(top).equals(coveredTop),
                "sanity: step 0 must not have touched top itself yet -- only top.above()");

        // A player or another mod replaces the real top block before the deferred second write runs.
        BlockState replacement = Blocks.OBSIDIAN.defaultBlockState();
        level.setBlock(top, replacement, 2);

        helper.assertTrue(progress.surfaceNeedsSecondWrite[col], "the rise must queue a conversion");
        int remaining = budget.remaining();
        // Protected columns still take turns. Drain them before asserting on the resumed lane.
        for (int i = 0; i < 256 && !progress.surfaceDone(); i++) {
            ChunkSmoothing.stepSurfaceColumn(level, chunk, pos, progress, budget);
        }
        helper.assertTrue(progress.surfaceDone(), "the pending conversion must finish, not defer");
        helper.assertTrue(budget.remaining() == remaining, "cancelling must not spend a write");
        helper.assertTrue(level.getBlockState(top).equals(replacement),
                "the real replacement must be preserved -- the stale conversion must never overwrite it");
        helper.succeed();
    }

    /**
     * MINECRAFT-630 live-QA follow-up: proves, against real blocks and the real interior-pass code
     * ({@link ChunkSmoothing#stepInteriorColumn} through {@code smoothTransition} and {@code
     * borderNeighboursReady}), that a deep cave-floor write on a chunk edge waits while a
     * neighbouring chunk isn't ready for Sable, writes nothing and spends nothing while it waits,
     * and then writes exactly once after the neighbour becomes ready.
     *
     * <p>The column is one block in from the -x edge (local x = 1). Sable reads two blocks out
     * from every write, so that column needs chunk x-1 even though its own face neighbours don't
     * leave the chunk; before {@link SableReach} it wasn't guarded at all. A GameTest can't control
     * when a real neighbour's ticket-level future completes, so this swaps {@link
     * ChunkSmoothing#neighbourReadiness} for the one synchronous call and restores it after.
     */
    @GameTest(template = "flat_platform")
    public static void deepBorderFloorWaitsForItsNeighbourThenWritesOnce(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos origin = helper.absolutePos(BlockPos.ZERO);
        ChunkPos pos = new ChunkPos(origin.getX() >> 4, origin.getZ() >> 4);
        int dx = 1;
        int dz = 8;
        int x = pos.getMinBlockX() + dx;
        int z = pos.getMinBlockZ() + dz;
        int floorY = level.getMinBuildHeight() + 8;
        BlockPos top = new BlockPos(x, floorY, z);
        BlockPos open = top.above();

        // A real deep cave floor: solid support and top, open space above.
        level.setBlock(top.below(), Blocks.STONE.defaultBlockState(), 2);
        level.setBlock(top, Blocks.STONE.defaultBlockState(), 2);
        level.setBlock(open, Blocks.AIR.defaultBlockState(), 2);
        level.setBlock(open.above(), Blocks.AIR.defaultBlockState(), 2);

        // Every surrounding floor one block higher, so the real smoothing math gives a partial RISE
        // into the open block above this floor.
        int x0 = pos.getMinBlockX();
        int z0 = pos.getMinBlockZ();
        List<StructureBounds> structures = List.of(
                new StructureBounds(x0, z0, x - 1, z0 + 15),
                new StructureBounds(x + 1, z0, x0 + 15, z0 + 15),
                new StructureBounds(x, z0, x, z - 1),
                new StructureBounds(x, z + 1, x, z0 + 15));
        ChunkSmoothing.ChunkProgress progress = new ChunkSmoothing.ChunkProgress(new int[18][18], structures);
        for (int hx = 0; hx < 18; hx++) {
            for (int hz = 0; hz < 18; hz++) {
                progress.halo[hx][hz] = List.of(new UndergroundTransitionScan.Transition(false, floorY + 1));
            }
        }
        progress.halo[dx + 1][dz + 1] = List.of(new UndergroundTransitionScan.Transition(false, floorY));

        LevelChunk chunk = (LevelChunk) ChunkSmoothing.loadedChunkOrNull(level, pos.x, pos.z);
        helper.assertTrue(chunk != null, "sanity: this test's own structure chunk must already be loaded");
        TickWriteBudget budget = new TickWriteBudget(10);

        int blockedX = pos.x - 1;
        int blockedZ = pos.z;
        boolean[] neighbourReady = {false};
        int[] askedAboutNeighbour = {0};
        List<ChunkSmoothing.AppliedWrite> writes = new java.util.ArrayList<>();
        java.util.function.Consumer<ChunkSmoothing.AppliedWrite> previousObserver = ChunkSmoothing.interiorWriteObserver;
        ChunkSmoothing.interiorWriteObserver = writes::add;
        ChunkSmoothing.NeighbourReadiness previous = ChunkSmoothing.neighbourReadiness;
        ChunkSmoothing.neighbourReadiness = (l, chunkX, chunkZ) -> {
            if (chunkX == blockedX && chunkZ == blockedZ) {
                askedAboutNeighbour[0]++;
                return neighbourReady[0];
            }
            return true;
        };
        try {
            // Protected columns finish; the edge column defers and the sweep stops.
            for (int i = 0; i < 300 && ChunkSmoothing.stepInteriorColumn(level, chunk, pos, progress, budget); i++) {
                // keep stepping
            }
            helper.assertTrue(askedAboutNeighbour[0] > 0,
                    "a write at local x = 1 must check chunk x-1, which Sable reads two blocks out");
            helper.assertFalse(progress.interiorWork.allDone(), "the edge floor must stay pending, not be skipped");
            helper.assertTrue(level.getBlockState(open).isAir(), "nothing may be written while the neighbour isn't ready");
            helper.assertTrue(budget.remaining() == 10, "a deferred write must not spend budget");
            helper.assertTrue(writes.isEmpty(), "no write may run while the neighbour isn't ready");
            helper.assertTrue(progress.deferredInterior.size() == 1
                            && progress.deferredInterior.values().iterator().next()
                                    .equals(new PendingTransitions.Pending(x, floorY, z, false)),
                    "the status report must see exactly this floor waiting, at its own position");

            // A later attempt with the neighbour still unavailable changes nothing.
            helper.assertFalse(ChunkSmoothing.stepInteriorColumn(level, chunk, pos, progress, budget),
                    "with only the blocked edge left, a step must report no progress");
            helper.assertTrue(level.getBlockState(open).isAir(), "still nothing written while the neighbour isn't ready");

            neighbourReady[0] = true;
            helper.assertTrue(ChunkSmoothing.stepInteriorColumn(level, chunk, pos, progress, budget),
                    "once the neighbour is ready the pending floor must write");
            BlockState written = level.getBlockState(open);
            helper.assertTrue(written.getBlock() instanceof LayeredBlock,
                    "the resumed write must place a real layered block above the floor");
            helper.assertTrue(progress.interiorWork.allDone(), "the floor's lane must complete after its one write");
            helper.assertTrue(progress.deferredInterior.isEmpty(), "a written floor must no longer be reported as waiting");
            helper.assertTrue(budget.remaining() == 9, "exactly one write must be spent");
            helper.assertTrue(writes.size() == 1, "exactly one write must actually run, not just a cursor advance");
            ChunkSmoothing.AppliedWrite applied = writes.get(0);
            helper.assertTrue(applied.pos().equals(open), "a floor RISE must write the open block above the floor");
            helper.assertTrue(applied.before().isAir() && applied.after().equals(written) && applied.landed(),
                    "the recorded write must go from air to the layered block the chunk now holds");

            helper.assertFalse(ChunkSmoothing.stepInteriorColumn(level, chunk, pos, progress, budget),
                    "nothing is left to do after the resumed write");
            helper.assertTrue(budget.remaining() == 9 && level.getBlockState(open).equals(written) && writes.size() == 1,
                    "the resumed write must happen exactly once");
        } finally {
            ChunkSmoothing.neighbourReadiness = previous;
            ChunkSmoothing.interiorWriteObserver = previousObserver;
        }
        helper.succeed();
    }
    /** An actual section scan must finish the nearby cave floor without reading/writing every
     * deeper cave in the chunk first. Both fixture floors use the normal real block path. */
    @GameTest(template = "flat_platform")
    public static void selectedSectionWritesItsCaveBeforeDeeperSection(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos origin = helper.absolutePos(BlockPos.ZERO);
        ChunkPos pos = new ChunkPos(origin.getX() >> 4, origin.getZ() >> 4);
        int x0 = pos.getMinBlockX(), z0 = pos.getMinBlockZ();
        int x = x0 + 8, z = z0 + 8;
        int minY = level.getMinBuildHeight();
        int high = minY + 40, low = minY + 24;
        for (int floor : new int[] {high, low}) {
            for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                int y = floor + (dx == 0 && dz == 0 ? 0 : 1);
                for (int clear = y - 3; clear <= y + 5; clear++)
                    level.setBlock(new BlockPos(x + dx, clear, z + dz), Blocks.AIR.defaultBlockState(), 2);
                level.setBlock(new BlockPos(x + dx, y - 2, z + dz), Blocks.STONE.defaultBlockState(), 2);
                level.setBlock(new BlockPos(x + dx, y - 1, z + dz), Blocks.STONE.defaultBlockState(), 2);
                level.setBlock(new BlockPos(x + dx, y, z + dz), Blocks.STONE.defaultBlockState(), 2);
            }
        }
        int[][] natural = new int[18][18];
        for (int[] row : natural) Arrays.fill(row, high + 20);
        List<StructureBounds> structures = List.of(
                new StructureBounds(x0, z0, x - 1, z0 + 15),
                new StructureBounds(x + 1, z0, x0 + 15, z0 + 15),
                new StructureBounds(x, z0, x, z - 1),
                new StructureBounds(x, z + 1, x, z0 + 15));
        int bottom = high & ~15;
        ChunkSmoothing.ChunkProgress selected = new ChunkSmoothing.ChunkProgress(natural, structures, bottom, bottom + 15);
        TickWriteBudget budget = new TickWriteBudget(100);
        for (int i = 0; i < 1800 && !selected.haloDone(); i++)
            ChunkSmoothing.stepHaloColumn(level, pos, selected, budget);
        helper.assertTrue(selected.haloDone(), "a single section and its small halo must complete without a full-height scan");
        var center = selected.halo[9][9];
        helper.assertTrue(center.stream().anyMatch(t -> !t.ceiling() && t.topSolidY() == high),
                "the chosen cave floor is discovered");
        helper.assertFalse(center.stream().anyMatch(t -> t.topSolidY() == low),
                "the deeper, separately scheduled floor is not read in this halo");
        LevelChunk chunk = (LevelChunk) ChunkSmoothing.loadedChunkOrNull(level, pos.x, pos.z);
        for (int i = 0; i < 300 && !selected.interiorWork.allDone(); i++)
            ChunkSmoothing.stepInteriorColumn(level, chunk, pos, selected, budget);
        helper.assertTrue(selected.interiorWork.allDone(), "the selected section completes");
        helper.assertTrue(level.getBlockState(new BlockPos(x, high + 1, z)).getBlock() instanceof LayeredBlock,
                "nearby floor is smoothed now using the real transition and block-write path");
        helper.assertTrue(level.getBlockState(new BlockPos(x, low + 1, z)).isAir(),
                "farther floor stays untouched until its own section gets its turn");
        helper.succeed();
    }
}
