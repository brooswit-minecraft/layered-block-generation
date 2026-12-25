package io.github.brooswitminecraft.smoothslopes;

import io.github.brooswitminecraft.layeredslopes.LayerMath;
import io.github.brooswitminecraft.layeredslopes.LayeredBlock;
import io.github.brooswitminecraft.layeredslopes.LayeredForm;
import io.github.brooswitminecraft.layeredslopes.LayeredMaterials;

import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/**
 * Which natural blocks {@link ChunkSmoothing} may turn into layers, and which layered block each becomes.
 * Both answers are data, so another mod's terrain can join without a change here:
 *
 * <ul>
 * <li><b>May it be smoothed?</b> This mod's own block tags, {@link #SMOOTHABLE} and
 *     {@link #SMOOTHABLE_SURFACE}. Having a layered form is not enough: slime and bricks have one too,
 *     and terrain smoothing must leave those alone.</li>
 * <li><b>What does it become?</b> Layered Blocks' shared list, through {@link LayeredMaterials#formOf}.</li>
 * </ul>
 *
 * <p>Tags and the shared list are loaded with the world's data, before its first chunk.
 */
final class SmoothMaterials {
    /** Smoothed on open ground and in caves. Bedrock is only ever added to, never thinned: see SmoothColumnRules. */
    static final TagKey<Block> SMOOTHABLE = tag("smoothable");

    /**
     * Smoothed on open ground: {@link #SMOOTHABLE} plus mossy cobblestone. On open ground
     * mossy cobblestone is the boulders of old growth taiga, which are terrain. Underground it is
     * the floor and walls of monster rooms, and those are placed as a feature, so
     * {@link StructureBounds} can't shield them the way it shields real structures. Keeping
     * mossy cobblestone out of {@link #SMOOTHABLE} keeps the underground pass off them.
     */
    static final TagKey<Block> SMOOTHABLE_SURFACE = tag("smoothable_surface");

    private SmoothMaterials() {}

    private static TagKey<Block> tag(String name) {
        return TagKey.create(Registries.BLOCK, ResourceLocation.fromNamespaceAndPath(SmoothSlopesMod.MODID, name));
    }

    /** What the underground pass turns {@code base} into, or null if it must leave it alone. */
    static LayeredBlock layeredFor(Block base) {
        return layeredFor(base, SMOOTHABLE);
    }

    /** What the open-sky surface pass turns {@code base} into, or null if it must leave it alone. */
    static LayeredBlock surfaceLayeredFor(Block base) {
        return layeredFor(base, SMOOTHABLE_SURFACE);
    }

    private static LayeredBlock layeredFor(Block base, TagKey<Block> allowed) {
        if (!base.defaultBlockState().is(allowed)) {
            return null;
        }
        // Rooted dirt has no layers of its own. Smoothing always turned it into plain dirt.
        Block material = base == Blocks.ROOTED_DIRT ? Blocks.DIRT : base;
        return LayeredMaterials.formOf(material.defaultBlockState())
                // Heights are counted in whole blocks here, so a block that is worth less than one can't take part.
                .filter(form -> form.layers() == LayerMath.MAX_LAYERS)
                .map(LayeredForm::block)
                .orElse(null);
    }
}
