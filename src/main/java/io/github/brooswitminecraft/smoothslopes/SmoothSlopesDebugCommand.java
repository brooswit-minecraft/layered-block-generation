package io.github.brooswitminecraft.smoothslopes;

import java.util.List;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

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
 *   <li>{@code /smoothslopes debug latency}: where fresh-chunk conversion time went in this
 *       dimension since the window began ({@link ConversionLatency}), plus long-tick stack counts
 *       ({@link LongTickStacks}) when sampling is on. {@code latency raw} prints the same figures
 *       as one {@code key=value} line for scripts.</li>
 *   <li>{@code /smoothslopes debug latency reset}: start a new window in this dimension (and a new
 *       stack window if sampling is on).</li>
 *   <li>{@code /smoothslopes debug latency stacks <ms>} / {@code stacks off}: sample the server
 *       thread's stack during every tick longer than {@code ms} ({@link LongTickSampler}).</li>
 * </ul>
 *
 * Each command acts only on the dimension it runs in, and holds end when that level unloads,
 * so nothing carries over to another dimension or to the next world opened.
 * With DEBUG logging on for this package, the server log then shows each held write being
 * deferred and later applied, with the readiness of every chunk it needed.
 */
final class SmoothSlopesDebugCommand {
    /** How many waiting transitions {@code status} lists by position. */
    private static final int STATUS_LIST_LIMIT = 5;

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
                        .then(Commands.literal("release").executes(SmoothSlopesDebugCommand::release))
                        .then(Commands.literal("status").executes(SmoothSlopesDebugCommand::status))
                        .then(Commands.literal("latency").executes(SmoothSlopesDebugCommand::latency)
                                .then(Commands.literal("raw").executes(SmoothSlopesDebugCommand::latencyRaw))
                                .then(Commands.literal("reset").executes(SmoothSlopesDebugCommand::latencyReset))
                                .then(Commands.literal("chunks").executes(SmoothSlopesDebugCommand::latencyChunks))
                                .then(Commands.literal("block")
                                        .then(Commands.argument("pos", BlockPosArgument.blockPos())
                                                .executes(SmoothSlopesDebugCommand::latencyBlock)))
                                .then(Commands.literal("watch")
                                        .then(Commands.argument("pos", BlockPosArgument.blockPos())
                                                .executes(SmoothSlopesDebugCommand::latencyWatch)))
                                .then(Commands.literal("stacks")
                                        .then(Commands.literal("off").executes(SmoothSlopesDebugCommand::stacksOff))
                                        .then(Commands.argument("ms", IntegerArgumentType.integer(51, 60_000))
                                                .executes(SmoothSlopesDebugCommand::stacksOn))))));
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
                + ChunkSmoothing.pendingReport(level, STATUS_LIST_LIMIT));
    }

    private static int latency(CommandContext<CommandSourceStack> context) {
        ServerLevel level = context.getSource().getLevel();
        ConversionLatency latency = ChunkSmoothing.latencyIfPresent(level);
        String figures = latency == null ? "no fresh chunk generated yet" : latency.summary(System.nanoTime());
        return report(context, level.dimension().location() + " conversion latency " + figures + stacksSummary());
    }

    private static int latencyRaw(CommandContext<CommandSourceStack> context) {
        ServerLevel level = context.getSource().getLevel();
        ConversionLatency latency = ChunkSmoothing.latencyIfPresent(level);
        StringBuilder raw = new StringBuilder("latency dimension=").append(level.dimension().location());
        if (latency != null) {
            raw.append(' ').append(latency.raw(System.nanoTime()));
        }
        raw.append(" stacks_threshold_ms=").append(LongTickSampler.running() ? LongTickSampler.thresholdMillis() : 0);
        if (LongTickSampler.running()) {
            LongTickSampler.stacks().values().forEach((key, value) -> raw.append(' ').append(key).append('=').append(value));
        }
        return report(context, raw.toString());
    }

    private static int latencyReset(CommandContext<CommandSourceStack> context) {
        ServerLevel level = context.getSource().getLevel();
        ChunkSmoothing.resetLatency(level);
        if (LongTickSampler.running()) {
            LongTickSampler.start(LongTickSampler.thresholdMillis());
        }
        return report(context, "Started a new conversion latency window in " + level.dimension().location()
                + "; chunks already in progress are not counted");
    }

    /**
     * Writes one server-log line per chunk this window tracked (see {@link ConversionLatency#chunkLines}),
     * between begin and end markers, and replies with the count only, so the list never has to fit
     * one RCON reply.
     */
    private static int latencyChunks(CommandContext<CommandSourceStack> context) {
        ServerLevel level = context.getSource().getLevel();
        ConversionLatency latency = ChunkSmoothing.latencyIfPresent(level);
        List<String> lines = latency == null ? List.of() : latency.chunkLines();
        SmoothSlopesMod.LOGGER.info("smoothslopes chunk-times begin " + lines.size());
        lines.forEach(line -> SmoothSlopesMod.LOGGER.info("smoothslopes chunk-time " + line));
        SmoothSlopesMod.LOGGER.info("smoothslopes chunk-times end");
        context.getSource().sendSuccess(() -> Component.literal("Logged " + lines.size() + " chunk times"), false);
        return 1;
    }

    /**
     * Reports the exact block state at a position if its chunk is already loaded, and
     * {@code not_loaded} otherwise; it never loads a chunk itself. The route harness uses it to read
     * the deep positive control before and after a clean restart on the same saved world.
     */
    private static int latencyBlock(CommandContext<CommandSourceStack> context) {
        ServerLevel level = context.getSource().getLevel();
        BlockPos pos = BlockPosArgument.getBlockPos(context, "pos");
        String state = level.isLoaded(pos) ? level.getBlockState(pos).toString().replace(' ', '_') : "not_loaded";
        return report(context, "block " + pos.getX() + "," + pos.getY() + "," + pos.getZ() + " state=" + state);
    }

    private static int latencyWatch(CommandContext<CommandSourceStack> context) {
        ServerLevel level = context.getSource().getLevel();
        BlockPos pos = BlockPosArgument.getBlockPos(context, "pos");
        ChunkSmoothing.latency(level).watch(pos.getX(), pos.getY(), pos.getZ());
        return report(context, "Watching " + pos.getX() + "," + pos.getY() + "," + pos.getZ()
                + " as this latency window's deep positive control");
    }

    private static int stacksOn(CommandContext<CommandSourceStack> context) {
        int ms = IntegerArgumentType.getInteger(context, "ms");
        LongTickSampler.start(ms);
        return report(context, "Sampling the server thread's stack during ticks longer than " + ms
                + " ms until /smoothslopes debug latency stacks off; the first "
                + LongTickSampler.LOGGED_TICKS_PER_WINDOW + " go to the server log");
    }

    private static int stacksOff(CommandContext<CommandSourceStack> context) {
        LongTickSampler.stop();
        return report(context, "Stopped long-tick stack sampling");
    }

    private static String stacksSummary() {
        if (!LongTickSampler.running()) {
            return "";
        }
        StringBuilder text = new StringBuilder("; long ticks over ").append(LongTickSampler.thresholdMillis()).append(" ms:");
        LongTickSampler.stacks().values().forEach((key, value) -> text.append(' ').append(key).append('=').append(value));
        return text.toString();
    }

    private static int report(CommandContext<CommandSourceStack> context, String message) {
        SmoothSlopesMod.LOGGER.info(message);
        context.getSource().sendSuccess(() -> Component.literal(message), true);
        return 1;
    }
}
