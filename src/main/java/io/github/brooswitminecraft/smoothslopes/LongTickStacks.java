package io.github.brooswitminecraft.smoothslopes;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Sorts server-thread stack samples taken during long ticks (see {@link LongTickSampler}) into the
 * causes the conversion-latency investigation needs to tell apart, and keeps the counts. Pure
 * (plain {@link StackTraceElement}s in, strings out), so the sorting is unit-tested with made-up
 * stacks.
 *
 * <p>A sample's frames run innermost first ({@code [0]} is what the thread was doing right then),
 * as {@link Thread#getStackTrace} returns them. The categories, checked in this order:
 * <ul>
 *   <li>{@link Category#SMOOTHING_WAITING_ON_CHUNK}: inside Smooth Slopes, and further in, the
 *       thread is waiting for a chunk (a synchronous load). Sable's block-change hook forcing a
 *       neighbour chunk from our write lands here.</li>
 *   <li>{@link Category#SMOOTHING}: inside Smooth Slopes, not waiting for a chunk.</li>
 *   <li>{@link Category#CHUNK_WAIT_OUTSIDE_SMOOTHING}: waiting for a chunk, not from our code
 *       (player movement, another mod, spawn).</li>
 *   <li>{@link Category#WORLDGEN}: generating terrain on the server thread.</li>
 *   <li>{@link Category#OTHER}: anything else; {@link #topModFrames} names what it was.</li>
 * </ul>
 */
final class LongTickStacks {
    enum Category { SMOOTHING_WAITING_ON_CHUNK, SMOOTHING, CHUNK_WAIT_OUTSIDE_SMOOTHING, WORLDGEN, OTHER }

    private static final String OWN_PACKAGE = "io.github.brooswitminecraft.smoothslopes.";

    /** Frames that mean the server thread is blocked until a chunk is available. */
    private static final String[][] CHUNK_WAIT_FRAMES = {
        {"net.minecraft.server.level.ServerChunkCache", "getChunk"},
        {"net.minecraft.server.level.ServerChunkCache", "getChunkBlocking"},
        {"net.minecraft.server.level.ServerChunkCache", "getChunkFutureMainThread"},
        {"net.minecraft.util.thread.BlockableEventLoop", "managedBlock"},
    };

    /** Package or class-name pieces that mean terrain generation. */
    private static final String[] WORLDGEN_MARKERS = {
        "net.minecraft.world.level.levelgen.", "net.minecraft.world.level.chunk.status.ChunkStatusTasks",
        "net.minecraft.world.level.chunk.ChunkGenerator", "terraforged",
    };

    private final Map<Category, Long> counts = new EnumMap<>(Category.class);
    private final Map<String, Long> modFrames = new HashMap<>();
    private long longTicks;
    private long longTickNanos;
    private long maxLongTickNanos;
    private long samples;

    static Category classify(StackTraceElement[] frames) {
        int own = -1;
        int wait = -1;
        boolean worldgen = false;
        for (int i = 0; i < frames.length; i++) {
            String cls = frames[i].getClassName();
            if (own < 0 && cls.startsWith(OWN_PACKAGE) && !cls.startsWith(OWN_PACKAGE + "LongTick")) {
                own = i;
            }
            if (wait < 0 && isChunkWait(frames[i])) {
                wait = i;
            }
            if (!worldgen && isWorldgen(cls)) {
                worldgen = true;
            }
        }
        if (own >= 0) {
            return wait >= 0 && wait < own ? Category.SMOOTHING_WAITING_ON_CHUNK : Category.SMOOTHING;
        }
        if (wait >= 0) {
            return Category.CHUNK_WAIT_OUTSIDE_SMOOTHING;
        }
        return worldgen ? Category.WORLDGEN : Category.OTHER;
    }

    /**
     * What the "other" bucket was doing: the innermost frame from a mod (a class outside the JDK,
     * Minecraft and its libraries, or a mixin handler method injected into a Minecraft class, whose
     * name carries {@code $}), else the innermost Minecraft frame, as
     * {@code first.second/SimpleName.method} (see {@link #shortClass}).
     */
    static String topModFrame(StackTraceElement[] frames) {
        String firstMinecraft = null;
        for (StackTraceElement frame : frames) {
            String cls = frame.getClassName();
            if (isLibrary(cls)) {
                continue;
            }
            boolean minecraft = cls.startsWith("net.minecraft.");
            if (!minecraft || frame.getMethodName().contains("$")) {
                return shortClass(cls) + "." + frame.getMethodName();
            }
            if (firstMinecraft == null) {
                firstMinecraft = shortClass(cls) + "." + frame.getMethodName();
            }
        }
        return firstMinecraft != null ? firstMinecraft : "jdk-only";
    }

    private static boolean isLibrary(String cls) {
        return cls.startsWith("java.") || cls.startsWith("jdk.") || cls.startsWith("sun.") || cls.startsWith("com.mojang.")
                || cls.startsWith("it.unimi.") || cls.startsWith("com.google.") || cls.startsWith("org.spongepowered.")
                || cls.startsWith("net.neoforged.bus.");
    }

    /** {@code first.second/SimpleName}: the owning project's top two package pieces and the class. */
    private static String shortClass(String cls) {
        String[] parts = cls.split("\\.");
        String simple = parts[parts.length - 1];
        return parts.length >= 3 ? parts[0] + "." + parts[1] + "/" + simple : simple;
    }

    private static boolean isChunkWait(StackTraceElement frame) {
        for (String[] wait : CHUNK_WAIT_FRAMES) {
            if (frame.getClassName().equals(wait[0]) && frame.getMethodName().equals(wait[1])) {
                return true;
            }
        }
        return false;
    }

    private static boolean isWorldgen(String cls) {
        String lower = cls.toLowerCase(Locale.ROOT);
        for (String marker : WORLDGEN_MARKERS) {
            if (lower.contains(marker.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /** One long tick that lasted {@code nanos}, with the samples taken while it ran. */
    synchronized void addLongTick(long nanos, List<StackTraceElement[]> tickSamples) {
        longTicks++;
        longTickNanos += nanos;
        maxLongTickNanos = Math.max(maxLongTickNanos, nanos);
        for (StackTraceElement[] sample : tickSamples) {
            samples++;
            counts.merge(classify(sample), 1L, Long::sum);
            modFrames.merge(topModFrame(sample), 1L, Long::sum);
        }
    }

    /** The {@code limit} most common innermost frames across every sample, most common first. */
    synchronized List<String> topModFrames(int limit) {
        List<Map.Entry<String, Long>> entries = new ArrayList<>(modFrames.entrySet());
        entries.sort(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder()).thenComparing(Map.Entry.comparingByKey()));
        List<String> top = new ArrayList<>();
        for (int i = 0; i < Math.min(limit, entries.size()); i++) {
            top.add(entries.get(i).getKey() + "x" + entries.get(i).getValue());
        }
        return top;
    }

    synchronized Map<String, String> values() {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("long_ticks", Long.toString(longTicks));
        out.put("long_tick_total_s", String.format(Locale.ROOT, "%.1f", longTickNanos / 1e9));
        out.put("long_tick_max_ms", String.format(Locale.ROOT, "%.1f", maxLongTickNanos / 1e6));
        out.put("stack_samples", Long.toString(samples));
        for (Category category : Category.values()) {
            out.put("stacks_" + category.name().toLowerCase(Locale.ROOT), Long.toString(counts.getOrDefault(category, 0L)));
        }
        out.put("stacks_top", String.join(";", topModFrames(5)).replace(' ', '_'));
        return out;
    }
}
