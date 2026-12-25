package io.github.brooswitminecraft.smoothslopes.qafixture;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.logging.LogUtils;

import io.github.brooswitminecraft.smoothslopes.qafixture.mixin.ChunkSmoothingInvoker;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import org.slf4j.Logger;

/**
 * Operator-only commands that drive {@link DebugBorderHold}, the live fixture for the underground
 * pass's border deferral:
 *
 * <ul>
 *   <li>{@code /smoothslopes debug hold <x> <z>}: hold the chunk containing block x, z.</li>
 *   <li>{@code /smoothslopes debug hold all}: hold every chunk.</li>
 *   <li>{@code /smoothslopes debug release}: end every hold in this dimension, so held writes go through.</li>
 *   <li>{@code /smoothslopes debug status}: what is held, how many chunks are in each pass, and how
 *       many underground writes are waiting for a neighbouring chunk, with the lowest listed.</li>
 * </ul>
 *
 * Each command acts only on the dimension it runs in, and holds end when that level unloads,
 * so nothing carries over to another dimension or to the next world opened.
 * With DEBUG logging on for {@code io.github.brooswitminecraft.smoothslopes}, the server log then shows each held write being
 * deferred and later applied, with the readiness of every chunk it needed.
 */
final class SmoothSlopesDebugCommand {
    private static final Logger LOGGER = LogUtils.getLogger();

    /** How many waiting transitions {@code status} lists by position. */
    private static final int STATUS_LIST_LIMIT = 5;

    private SmoothSlopesDebugCommand() {
    }

    static void register(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("smoothslopes")
                .requires(source -> source.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("debug")
                        .then(Commands.literal("hold")
                                .then(Commands.literal("all").executes(SmoothSlopesDebugCommand::holdAll))
                                .then(Commands.argument("x", IntegerArgumentType.integer())
                                        .then(Commands.argument("z", IntegerArgumentType.integer())
                                                .executes(SmoothSlopesDebugCommand::holdChunk))))
                        .then(Commands.literal("release").executes(SmoothSlopesDebugCommand::release))
                        .then(Commands.literal("status").executes(SmoothSlopesDebugCommand::status))
                        .then(Commands.literal("cohort")
                                .then(Commands.argument("minX", IntegerArgumentType.integer())
                                .then(Commands.argument("minZ", IntegerArgumentType.integer())
                                .then(Commands.argument("maxX", IntegerArgumentType.integer())
                                .then(Commands.argument("maxZ", IntegerArgumentType.integer())
                                        .executes(SmoothSlopesDebugCommand::cohort))))))));
    }

    private static int holdAll(CommandContext<CommandSourceStack> context) {
        ServerLevel level = context.getSource().getLevel();
        DebugBorderHold.holdAll(level);
        return report(context, "Holding every chunk in " + level.dimension().location()
                + " for underground border writes until /smoothslopes debug release");
    }

    private static int holdChunk(CommandContext<CommandSourceStack> context) {
        int x = IntegerArgumentType.getInteger(context, "x");
        int z = IntegerArgumentType.getInteger(context, "z");
        int chunkX = x >> 4;
        int chunkZ = z >> 4;
        ServerLevel level = context.getSource().getLevel();
        DebugBorderHold.hold(level, chunkX, chunkZ);
        return report(context, "Holding chunk " + chunkX + "," + chunkZ + " in " + level.dimension().location() + " (blocks " + (chunkX << 4) + ".."
                + ((chunkX << 4) + 15) + ", " + (chunkZ << 4) + ".." + ((chunkZ << 4) + 15)
                + ") for underground border writes until /smoothslopes debug release");
    }

    private static int release(CommandContext<CommandSourceStack> context) {
        ServerLevel level = context.getSource().getLevel();
        String was = DebugBorderHold.describe(level);
        DebugBorderHold.release(level);
        return report(context, "Released the hold on " + was + " in " + level.dimension().location()
                + "; held underground border writes go through on the next ticks");
    }

    private static int status(CommandContext<CommandSourceStack> context) {
        ServerLevel level = context.getSource().getLevel();
        return report(context, level.dimension().location() + ": holding " + DebugBorderHold.describe(level) + "; "
                + ChunkSmoothingInvoker.pendingReport(level, STATUS_LIST_LIMIT));
    }

    /** One response (not a duplicate log line) for the CI console oracle. */
    private static int cohort(CommandContext<CommandSourceStack> context) {
        var counts = DebugBorderHold.cohort(context.getSource().getLevel(),
                IntegerArgumentType.getInteger(context, "minX"), IntegerArgumentType.getInteger(context, "minZ"),
                IntegerArgumentType.getInteger(context, "maxX"), IntegerArgumentType.getInteger(context, "maxZ"));
        context.getSource().sendSuccess(() -> Component.literal("QA cohort held=" + counts.held()
                + " early=" + counts.early() + " landed=" + counts.landed() + " released=" + counts.released()), false);
        return 1;
    }

    private static int report(CommandContext<CommandSourceStack> context, String message) {
        LOGGER.info(message);
        context.getSource().sendSuccess(() -> Component.literal(message), true);
        return 1;
    }
}
