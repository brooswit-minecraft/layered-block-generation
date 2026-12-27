package io.github.brooswitminecraft.smoothslopes;

import io.github.brooswitminecraft.layeredslopes.LayeredBlock;
import io.github.brooswitminecraft.layeredslopes.LayeredSlopesMod;

import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;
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
        helper.succeed();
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
}
