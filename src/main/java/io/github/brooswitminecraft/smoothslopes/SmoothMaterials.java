package io.github.brooswitminecraft.smoothslopes;

import io.github.brooswitminecraft.layeredslopes.LayeredBlock;
import io.github.brooswitminecraft.layeredslopes.LayeredSlopesMod;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/**
 * Pairs each vanilla base block that can naturally generate at the surface with its layered
 * variant, so {@link ChunkSmoothing} knows which columns have a layered form to smooth into.
 * Worldgen-only, and deliberately narrower than Dynamic Terrain's own {@code LayeredMaterials}
 * (which this mod must not depend on, per the Layered-Block-Generation-runs-without-Dynamic-Terrain
 * boundary): no slab, group or disturbance mappings, since those only matter to the manual
 * grading tool and erosion, which stay in Dynamic Terrain. The base-block set mirrors Dynamic
 * Terrain's own registrations exactly, so nothing that was smoothable before this split stops
 * being smoothable after it.
 */
final class SmoothMaterials {
    private static final Map<Block, Supplier<? extends LayeredBlock>> LAYERED_BY_BASE = new HashMap<>();

    static {
        register(Blocks.DIRT, LayeredSlopesMod.LAYERED_DIRT);
        register(Blocks.SAND, LayeredSlopesMod.LAYERED_SAND);
        register(Blocks.GRAVEL, LayeredSlopesMod.LAYERED_GRAVEL);
        register(Blocks.STONE, LayeredSlopesMod.LAYERED_STONE);
        register(Blocks.COBBLESTONE, LayeredSlopesMod.LAYERED_COBBLESTONE);
        register(Blocks.SMOOTH_STONE, LayeredSlopesMod.LAYERED_SMOOTH_STONE);
        register(Blocks.DEEPSLATE, LayeredSlopesMod.LAYERED_DEEPSLATE);
        register(Blocks.COBBLED_DEEPSLATE, LayeredSlopesMod.LAYERED_COBBLED_DEEPSLATE);
        register(Blocks.TERRACOTTA, LayeredSlopesMod.LAYERED_TERRACOTTA);
        register(Blocks.RED_TERRACOTTA, LayeredSlopesMod.LAYERED_RED_TERRACOTTA);
        register(Blocks.ORANGE_TERRACOTTA, LayeredSlopesMod.LAYERED_ORANGE_TERRACOTTA);
        register(Blocks.YELLOW_TERRACOTTA, LayeredSlopesMod.LAYERED_YELLOW_TERRACOTTA);
        register(Blocks.BROWN_TERRACOTTA, LayeredSlopesMod.LAYERED_BROWN_TERRACOTTA);
        register(Blocks.WHITE_TERRACOTTA, LayeredSlopesMod.LAYERED_WHITE_TERRACOTTA);
        register(Blocks.LIGHT_GRAY_TERRACOTTA, LayeredSlopesMod.LAYERED_LIGHT_GRAY_TERRACOTTA);
        register(Blocks.MAGENTA_TERRACOTTA, LayeredSlopesMod.LAYERED_MAGENTA_TERRACOTTA);
        register(Blocks.LIGHT_BLUE_TERRACOTTA, LayeredSlopesMod.LAYERED_LIGHT_BLUE_TERRACOTTA);
        register(Blocks.LIME_TERRACOTTA, LayeredSlopesMod.LAYERED_LIME_TERRACOTTA);
        register(Blocks.PINK_TERRACOTTA, LayeredSlopesMod.LAYERED_PINK_TERRACOTTA);
        register(Blocks.GRAY_TERRACOTTA, LayeredSlopesMod.LAYERED_GRAY_TERRACOTTA);
        register(Blocks.CYAN_TERRACOTTA, LayeredSlopesMod.LAYERED_CYAN_TERRACOTTA);
        register(Blocks.PURPLE_TERRACOTTA, LayeredSlopesMod.LAYERED_PURPLE_TERRACOTTA);
        register(Blocks.BLUE_TERRACOTTA, LayeredSlopesMod.LAYERED_BLUE_TERRACOTTA);
        register(Blocks.GREEN_TERRACOTTA, LayeredSlopesMod.LAYERED_GREEN_TERRACOTTA);
        register(Blocks.BLACK_TERRACOTTA, LayeredSlopesMod.LAYERED_BLACK_TERRACOTTA);
        register(Blocks.RED_SAND, LayeredSlopesMod.LAYERED_RED_SAND);
        register(Blocks.ICE, LayeredSlopesMod.LAYERED_ICE);
        register(Blocks.PACKED_ICE, LayeredSlopesMod.LAYERED_PACKED_ICE);
        register(Blocks.SNOW_BLOCK, LayeredSlopesMod.LAYERED_SNOW_BLOCK);
        register(Blocks.COARSE_DIRT, LayeredSlopesMod.LAYERED_COARSE_DIRT);
        register(Blocks.PODZOL, LayeredSlopesMod.LAYERED_PODZOL);
        register(Blocks.MYCELIUM, LayeredSlopesMod.LAYERED_MYCELIUM);
        register(Blocks.MUD, LayeredSlopesMod.LAYERED_MUD);
        register(Blocks.CLAY, LayeredSlopesMod.LAYERED_CLAY);
        register(Blocks.SANDSTONE, LayeredSlopesMod.LAYERED_SANDSTONE);
        register(Blocks.RED_SANDSTONE, LayeredSlopesMod.LAYERED_RED_SANDSTONE);
        register(Blocks.TUFF, LayeredSlopesMod.LAYERED_TUFF);
        register(Blocks.ANDESITE, LayeredSlopesMod.LAYERED_ANDESITE);
        register(Blocks.GRANITE, LayeredSlopesMod.LAYERED_GRANITE);
        register(Blocks.DIORITE, LayeredSlopesMod.LAYERED_DIORITE);
        register(Blocks.NETHERRACK, LayeredSlopesMod.LAYERED_NETHERRACK);
        register(Blocks.BLACKSTONE, LayeredSlopesMod.LAYERED_BLACKSTONE);
        register(Blocks.GRASS_BLOCK, LayeredSlopesMod.LAYERED_GRASS);
        // MINECRAFT-619: End stone, now that Layered Blocks provides a layered variant (MINECRAFT-617),
        // so End terrain (surface and underground) smooths like every other registered material.
        register(Blocks.END_STONE, LayeredSlopesMod.LAYERED_END_STONE);
        // Soil blocks with a different top layer grade into plain layered dirt: the podzol or mycelium
        // top is lost with the first pull. Dynamic Terrain's own LayeredMaterials registers the same
        // mapping for its grading tool/erosion; mirrored here only for worldgen smoothing's own lookup.
        register(Blocks.ROOTED_DIRT, LayeredSlopesMod.LAYERED_DIRT);
        // Optional material registrations from newer Layered Blocks releases. Keep old pinned cores
        // compatible; the actual registered layer is discovered only when it exists at runtime.
        registerNewMaterial(Blocks.SCULK, "layered_sculk");
        registerNewMaterial(Blocks.WARPED_NYLIUM, "layered_warped_nylium");
        registerNewMaterial(Blocks.CRIMSON_NYLIUM, "layered_crimson_nylium");
        registerNewMaterial(Blocks.BASALT, "layered_basalt");
        registerNewMaterial(Blocks.SOUL_SAND, "layered_soul_sand");
        registerNewMaterial(Blocks.SOUL_SOIL, "layered_soul_soil");
        registerNewMaterial(Blocks.GLOWSTONE, "layered_glowstone");
        // Bedrock is restricted to rise-only by SmoothColumnRules; never thin the full backing.
        registerNewMaterial(Blocks.BEDROCK, "layered_bedrock");
    }

    private SmoothMaterials() {}

    private static void register(Block base, Supplier<? extends LayeredBlock> layered) {
        LAYERED_BY_BASE.put(base, layered);
    }

    private static void registerNewMaterial(Block base,String name) {
        register(base,()->BuiltInRegistries.BLOCK.getOptional(ResourceLocation.fromNamespaceAndPath("dynamicterrain",name))
                .filter(LayeredBlock.class::isInstance).map(LayeredBlock.class::cast).orElse(null));
    }

    /** The layered variant of a base block, or null if it has none. Used by both passes. */
    static LayeredBlock layeredFor(Block base) {
        Supplier<? extends LayeredBlock> layered = LAYERED_BY_BASE.get(base);
        return layered == null ? null : layered.get();
    }

    /**
     * {@link #layeredFor} for the open-sky surface pass, plus mossy cobblestone. On open ground
     * mossy cobblestone is the boulders of old growth taiga, which are terrain. Underground it is
     * the floor and walls of monster rooms, and those are placed as a feature, so
     * {@link StructureBounds} can't shield them the way it shields real structures. Keeping
     * mossy cobblestone out of {@link #layeredFor} keeps the underground pass off them.
     */
    static LayeredBlock surfaceLayeredFor(Block base) {
        return base == Blocks.MOSSY_COBBLESTONE ? LayeredSlopesMod.LAYERED_MOSSY_COBBLESTONE.get() : layeredFor(base);
    }
}
