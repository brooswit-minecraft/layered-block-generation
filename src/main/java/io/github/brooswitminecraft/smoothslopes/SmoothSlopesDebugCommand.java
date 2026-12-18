package io.github.brooswitminecraft.smoothslopes;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

/**
 * Operator-only commands that drive {@link DebugBorderHold}, the live fixture for the underground
 * pass's border deferral:
 *
 * <ul>
 *   <li>{@code /smoothslopes debug hold <x> <z>}: hold the chunk containing block x, z.</li>
 *   <li>{@code /smoothslopes debug hold all}: hold every chunk.</li>
 *   <li>{@code /smoothslopes debug release}: end every hold, so held writes go through.</li>
 * </ul>
 *
 * With DEBUG logging on for this package, the server log then shows each held write being
 * deferred and later applied, with the readiness of every chunk it needed.
 */
final class SmoothSlopesDebugCommand {
    private SmoothSlopesDebugCommand() {
    }

    static void register(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal(SmoothSlopesMod.MODID)
                .requires(source -> source.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("debug")
                        .then(Commands.literal("hold")
                                .then(Commands.literal("all").executes(SmoothSlopesDebugCommand::holdAll))
                                .then(Commands.argument("x", IntegerArgumentType.integer())
                                        .then(Commands.argument("z", IntegerArgumentType.integer())
                                                .executes(SmoothSlopesDebugCommand::holdChunk))))
                        .then(Commands.literal("release").executes(SmoothSlopesDebugCommand::release))));
    }

    private static int holdAll(CommandContext<CommandSourceStack> context) {
        DebugBorderHold.holdAll();
        return report(context, "Holding every chunk for underground border writes until /smoothslopes debug release");
    }

    private static int holdChunk(CommandContext<CommandSourceStack> context) {
        int x = IntegerArgumentType.getInteger(context, "x");
        int z = IntegerArgumentType.getInteger(context, "z");
        int chunkX = x >> 4;
        int chunkZ = z >> 4;
        DebugBorderHold.hold(chunkX, chunkZ);
        return report(context, "Holding chunk " + chunkX + "," + chunkZ + " (blocks " + (chunkX << 4) + ".."
                + ((chunkX << 4) + 15) + ", " + (chunkZ << 4) + ".." + ((chunkZ << 4) + 15)
                + ") for underground border writes until /smoothslopes debug release");
    }

    private static int release(CommandContext<CommandSourceStack> context) {
        String was = DebugBorderHold.describe();
        DebugBorderHold.release();
        return report(context, "Released the hold on " + was + "; held underground border writes go through on the next ticks");
    }

    private static int report(CommandContext<CommandSourceStack> context, String message) {
        SmoothSlopesMod.LOGGER.info(message);
        context.getSource().sendSuccess(() -> Component.literal(message), true);
        return 1;
    }
}
