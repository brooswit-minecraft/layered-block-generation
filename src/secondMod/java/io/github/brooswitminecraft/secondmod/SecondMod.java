package io.github.brooswitminecraft.secondmod;

import java.util.List;

import io.github.brooswitminecraft.layeredslopes.GravityLayeredBlock;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.registries.DeferredRegister;

/**
 * Another mod with its own ground, for scripts/check_second_mod.py. It knows Layered Blocks but not
 * Layered Block Generation: whether its ground is smoothed is said only by the JSON files beside it.
 * Its blocks behave exactly like stone and layered stone, so its world can be compared with one of stone.
 */
@Mod(SecondMod.MODID)
public final class SecondMod {
    static final String MODID = "secondmod";

    private static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(MODID);

    static {
        for (String material : List.of("ash", "slag", "dust")) {
            BLOCKS.registerSimpleBlock(material + "_block", BlockBehaviour.Properties.ofFullCopy(Blocks.STONE));
            BLOCKS.registerBlock("layered_" + material, GravityLayeredBlock::new,
                    BlockBehaviour.Properties.ofFullCopy(Blocks.STONE).noOcclusion());
        }
    }

    public SecondMod(IEventBus modEventBus) {
        BLOCKS.register(modEventBus);
    }
}
