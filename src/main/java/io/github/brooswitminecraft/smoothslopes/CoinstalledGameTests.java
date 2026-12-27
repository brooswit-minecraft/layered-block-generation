package io.github.brooswitminecraft.smoothslopes;

import java.util.Arrays;
import java.util.List;

import io.github.brooswitminecraft.layeredslopes.LayeredBlock;
import io.github.brooswitminecraft.layeredslopes.LayeredMaterials;
import io.github.brooswitminecraft.layeredslopes.LayeredSlopesMod;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.BuiltinStructures;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.neoforged.neoforge.event.level.ChunkEvent;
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
        onlyListedBlocksAreSmoothed(helper);
        requestedMaterialsGoThroughRealSmoothing(helper);
        bedrockBoundaryAndSurfaceStaySafe(helper);
        helper.succeed();
    }

    /** Every block terrain smoothing changes, by the name it shares with its layers. Two more don't share one: see the test. */
    private static final String SMOOTHED = "dirt sand gravel stone cobblestone smooth_stone deepslate cobbled_deepslate terracotta "
            + "red_terracotta orange_terracotta yellow_terracotta brown_terracotta white_terracotta "
            + "light_gray_terracotta magenta_terracotta light_blue_terracotta lime_terracotta pink_terracotta "
            + "gray_terracotta cyan_terracotta purple_terracotta blue_terracotta green_terracotta black_terracotta "
            + "red_sand ice packed_ice snow_block coarse_dirt podzol mycelium mud clay sandstone red_sandstone tuff "
            + "andesite granite diorite netherrack blackstone end_stone sculk warped_nylium crimson_nylium basalt "
            + "soul_sand soul_soil glowstone bedrock";

    /**
     * Looks at every block in the game. The blocks smoothing changes, and what each becomes, are now data
     * (this mod's tags and Layered Blocks' shared list), so a stray entry in either would show up here.
     */
    private static void onlyListedBlocksAreSmoothed(GameTestHelper helper) {
        var expected = new java.util.HashMap<Block, Block>();
        for (String name : SMOOTHED.split(" "))
            expected.put(block("minecraft", name), block(LayeredSlopesMod.LEGACY_NAMESPACE, "layered_" + name));
        expected.put(Blocks.GRASS_BLOCK, LayeredSlopesMod.LAYERED_GRASS.get());
        expected.put(Blocks.ROOTED_DIRT, LayeredSlopesMod.LAYERED_DIRT.get());
        for (Block block : BuiltInRegistries.BLOCK) {
            Block underground = SmoothMaterials.layeredFor(block);
            Block surface = SmoothMaterials.surfaceLayeredFor(block);
            helper.assertTrue(underground == expected.get(block),
                    block + " must become " + expected.get(block) + " in caves, not " + underground);
            Block onSurface = block == Blocks.MOSSY_COBBLESTONE ? LayeredSlopesMod.LAYERED_MOSSY_COBBLESTONE.get() : expected.get(block);
            helper.assertTrue(surface == onSurface, block + " must become " + onSurface + " on open ground, not " + surface);
        }
        // These have layers in the shared list, and smoothing must still leave them alone.
        for (Block block : List.of(Blocks.CALCITE, Blocks.MOSS_BLOCK, Blocks.STONE_BRICKS, Blocks.DIRT_PATH))
            helper.assertTrue(LayeredMaterials.formOf(block.defaultBlockState()).isPresent()
                    && SmoothMaterials.surfaceLayeredFor(block) == null, block + " has layers but isn't terrain to smooth");
    }

    private static Block block(String namespace, String name) {
        return BuiltInRegistries.BLOCK.getOptional(ResourceLocation.fromNamespaceAndPath(namespace, name))
                .orElseThrow(() -> new IllegalStateException("no block " + namespace + ":" + name));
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
            helper.assertTrue(layered!=null,"the oldest accepted Layered Blocks has layers for "+e.getKey());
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
     * MINECRAFT-630 review (comment 58503/58504/58510): drives {@link
     * ChunkSmoothing#stepSurfaceColumn} against real {@link BlockState}s for a
     * RISE_WITH_GRASS_CONVERSION column. With one write left the column is deferred with nothing of
     * it written; a REAL block then replaces the real grass top; the column's later turn must
     * preserve the replacement, not overwrite it, while the column still completes.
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
        TickWriteBudget budget = new TickWriteBudget(1);
        LevelChunk chunk = (LevelChunk) ChunkSmoothing.loadedChunkOrNull(level, pos.x, pos.z);
        helper.assertTrue(chunk != null, "sanity: this test's own structure chunk must already be loaded");

        for (int i = 0; i < 600; i++) {
            ChunkSmoothing.stepSurfaceColumn(level, chunk, pos, progress, budget);
        }
        helper.assertTrue(!progress.surfaceDone() && budget.remaining() == 1, "the conversion must wait for two writes");
        helper.assertTrue(level.getBlockState(top.above()).isAir() && level.getBlockState(top).equals(coveredTop),
                "a waiting column must have neither of its two writes");

        // A player or another mod replaces the real top block before the column's turn.
        BlockState replacement = Blocks.OBSIDIAN.defaultBlockState();
        level.setBlock(top, replacement, 2);

        budget.reset(10);
        int remaining = budget.remaining();
        for (int i = 0; i < 256 && !progress.surfaceDone(); i++) {
            ChunkSmoothing.stepSurfaceColumn(level, chunk, pos, progress, budget);
        }
        helper.assertTrue(progress.surfaceDone(), "the pending column must finish, not defer");
        helper.assertTrue(budget.remaining() == remaining, "cancelling must not spend a write");
        helper.assertTrue(level.getBlockState(top).equals(replacement),
                "the real replacement must be preserved -- a stale conversion must never overwrite it");
        helper.assertTrue(level.getBlockState(top.above()).isAir(), "and no layer may be left over it");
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

    /**
     * Podzol and mossy cobblestone ground both turn into layers of their own material through the
     * real surface pass: one block below its neighbours the column rises, one above it drops.
     * Ground that carries a plant or sits under water keeps its full block.
     */
    @GameTest(template = "flat_platform")
    public static void podzolAndMossyBouldersSmoothOnOpenGround(GameTestHelper helper) {
        var column = new SurfaceColumn(helper);
        var expected = java.util.Map.of(
                Blocks.PODZOL, LayeredSlopesMod.LAYERED_PODZOL.get(),
                Blocks.MOSSY_COBBLESTONE, LayeredSlopesMod.LAYERED_MOSSY_COBBLESTONE.get());
        for (var entry : expected.entrySet()) {
            BlockState ground = entry.getKey().defaultBlockState();
            // Podzol that gets covered turns to dirt, as grass does; stone keeps its own block.
            BlockState covered = ground.is(Blocks.PODZOL) ? Blocks.DIRT.defaultBlockState() : ground;

            column.reset(ground, Blocks.AIR.defaultBlockState(), Blocks.AIR.defaultBlockState());
            column.smooth(1, List.of());
            helper.assertTrue(column.above().is(entry.getValue()) && column.above().getValue(LayeredBlock.LAYERS) < 16,
                    "a rise must add a partial layer of the same material on " + ground + ", got " + column.above());
            helper.assertTrue(column.top().equals(covered), "the covered block must be " + covered + ", got " + column.top());

            column.reset(ground, Blocks.AIR.defaultBlockState(), Blocks.AIR.defaultBlockState());
            column.smooth(-1, List.of());
            helper.assertTrue(column.top().is(entry.getValue()) && column.top().getValue(LayeredBlock.LAYERS) < 16,
                    "a drop must thin " + ground + " to a partial layer of the same material, got " + column.top());
            helper.assertTrue(column.above().isAir(), "a drop must not add anything above");

            for (int direction : new int[] {1, -1}) {
                for (BlockState cover : List.of(Blocks.FERN.defaultBlockState(), Blocks.WATER.defaultBlockState())) {
                    column.reset(ground, cover, Blocks.AIR.defaultBlockState());
                    column.smooth(direction, List.of());
                    helper.assertTrue(column.top().equals(ground) && column.above().equals(cover),
                            ground + " under " + cover + " must stay as it generated");
                }
            }
            column.reset(ground, Blocks.AIR.defaultBlockState(), Blocks.WATER.defaultBlockState());
            column.smooth(1, List.of());
            helper.assertTrue(column.top().equals(ground) && column.above().isAir(),
                    "a rise on " + ground + " must not put a layer straight under water");
        }
        column.clear();
        helper.succeed();
    }

    /**
     * Mossy cobblestone that somebody or something built stays whole: inside a structure's
     * footprint, on a cave floor or ceiling (monster rooms), and in every chunk that already
     * existed, which is where player builds and old worlds are.
     */
    @GameTest(template = "flat_platform")
    public static void builtMossyCobblestoneStaysWhole(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockState mossy = Blocks.MOSSY_COBBLESTONE.defaultBlockState();
        var column = new SurfaceColumn(helper);
        for (int direction : new int[] {1, -1}) {
            column.reset(mossy, Blocks.AIR.defaultBlockState(), Blocks.AIR.defaultBlockState());
            column.smooth(direction, List.of(new StructureBounds(column.x, column.z, column.x, column.z)));
            helper.assertTrue(column.top().equals(mossy) && column.above().isAir(),
                    "mossy cobblestone inside a structure footprint must not be smoothed");
        }

        helper.assertTrue(SmoothMaterials.layeredFor(Blocks.MOSSY_COBBLESTONE) == null,
                "the underground pass must have no layer for mossy cobblestone");
        for (boolean ceiling : new boolean[] {false, true}) {
            column.reset(mossy, Blocks.AIR.defaultBlockState(), Blocks.AIR.defaultBlockState());
            int y = column.top.getY();
            BlockPos open = ceiling ? column.top.below() : column.top.above();
            if (ceiling) {
                level.setBlock(open, Blocks.AIR.defaultBlockState(), 2);
                level.setBlock(column.top.above(), Blocks.STONE.defaultBlockState(), 2);
            }
            for (int direction : new int[] {1, -1}) {
                var progress = new ChunkSmoothing.ChunkProgress(new int[18][18], column.others);
                for (var row : progress.halo)
                    Arrays.fill(row, List.of(new UndergroundTransitionScan.Transition(ceiling, y + direction)));
                progress.halo[9][9] = List.of(new UndergroundTransitionScan.Transition(ceiling, y));
                var budget = new TickWriteBudget(10);
                for (int i = 0; i < 600 && !progress.interiorWork.allDone(); i++)
                    ChunkSmoothing.stepInteriorColumn(level, column.chunk, column.pos, progress, budget);
                helper.assertTrue(progress.interiorWork.allDone() && budget.remaining() == 10,
                        "the underground pass must finish without spending a write");
                helper.assertTrue(column.top().equals(mossy) && level.getBlockState(open).isAir(),
                        "a mossy cobblestone cave " + (ceiling ? "ceiling" : "floor") + " must stay whole");
            }
        }
        column.clear();

        // The same event for the same chunk: read back from disk it queues nothing, newly
        // generated it does. Never loaded into the level, so nothing real is smoothed here.
        LevelChunk far = new LevelChunk(level, new ChunkPos(100_100, 100_100));
        SmoothSlopesListener.onChunkLoad(new ChunkEvent.Load(far, false));
        helper.assertFalse(SmoothSlopesListener.hasWorkFor(level, far.getPos()),
                "a chunk that already existed must never be queued for smoothing");
        SmoothSlopesListener.onChunkLoad(new ChunkEvent.Load(far, true));
        helper.assertTrue(SmoothSlopesListener.hasWorkFor(level, far.getPos()),
                "sanity: a newly generated chunk is queued");
        helper.succeed();
    }

    /** One hand-placed column for the real surface pass; every other column in its chunk is shielded. */
    private static final class SurfaceColumn {
        final ServerLevel level;
        final ChunkPos pos;
        final LevelChunk chunk;
        final int x;
        final int z;
        final BlockPos top;
        final List<StructureBounds> others;

        SurfaceColumn(GameTestHelper helper) {
            level = helper.getLevel();
            pos = new ChunkPos(helper.absolutePos(BlockPos.ZERO));
            chunk = (LevelChunk) ChunkSmoothing.loadedChunkOrNull(level, pos.x, pos.z);
            int x0 = pos.getMinBlockX();
            int z0 = pos.getMinBlockZ();
            x = x0 + 8;
            z = z0 + 8;
            top = new BlockPos(x, level.getMinBuildHeight() + 40, z);
            others = List.of(
                    new StructureBounds(x0, z0, x - 1, z0 + 15),
                    new StructureBounds(x + 1, z0, x0 + 15, z0 + 15),
                    new StructureBounds(x, z0, x, z - 1),
                    new StructureBounds(x, z + 1, x, z0 + 15));
        }

        BlockState top() { return level.getBlockState(top); }

        BlockState above() { return level.getBlockState(top.above()); }

        void reset(BlockState ground, BlockState cover, BlockState overCover) {
            clear();
            level.setBlock(top.below(), Blocks.STONE.defaultBlockState(), 2);
            level.setBlock(top, ground, 2);
            level.setBlock(top.above(), cover, 2);
            level.setBlock(top.above(2), overCover, 2);
        }

        void clear() {
            for (int dy = 2; dy >= -1; dy--) level.setBlock(top.above(dy), Blocks.AIR.defaultBlockState(), 2);
        }

        /** Runs the surface pass with every neighbour {@code direction} blocks above this column. */
        void smooth(int direction, List<StructureBounds> extra) {
            int[][] natural = new int[18][18];
            for (int[] row : natural) Arrays.fill(row, top.getY() + 1 + direction);
            natural[9][9] = top.getY() + 1;
            List<StructureBounds> structures = new java.util.ArrayList<>(others);
            structures.addAll(extra);
            var progress = new ChunkSmoothing.ChunkProgress(natural, structures);
            var budget = new TickWriteBudget(10);
            for (int i = 0; i < 600 && !progress.surfaceDone(); i++)
                ChunkSmoothing.stepSurfaceColumn(level, chunk, pos, progress, budget);
            if (!progress.surfaceDone()) throw new IllegalStateException("the surface pass did not finish");
        }
    }
}
