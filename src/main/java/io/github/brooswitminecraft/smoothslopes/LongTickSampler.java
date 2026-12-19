package io.github.brooswitminecraft.smoothslopes;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/**
 * Off unless an operator turns it on with {@code /smoothslopes debug latency stacks <ms>}. While on,
 * a background daemon thread watches the server thread; whenever a server tick has run longer than
 * the threshold, it takes the server thread's stack every {@link #SAMPLE_EVERY_NANOS} until that
 * tick ends (at most {@link #MAX_SAMPLES_PER_TICK} per tick). When the tick ends, its samples go to
 * {@link LongTickStacks} for the counts, and the first few long ticks' innermost frames go to the
 * server log, so the "long-tick stacks" evidence comes from the same run as the latency figures,
 * with no profiler attached. Reads only; it changes nothing on the server thread.
 */
final class LongTickSampler {
    static final long SAMPLE_EVERY_NANOS = 20_000_000L;
    static final int MAX_SAMPLES_PER_TICK = 50;
    /** How many long ticks per window are written to the log with their stacks. */
    static final int LOGGED_TICKS_PER_WINDOW = 10;
    private static final int LOGGED_FRAMES = 25;

    private static volatile long thresholdNanos = -1;
    private static volatile Thread serverThread;
    private static volatile long tickStartNanos = -1;
    private static volatile Thread watcher;
    private static final List<StackTraceElement[]> CURRENT = new ArrayList<>();
    private static LongTickStacks stacks = new LongTickStacks();
    private static int loggedThisWindow;

    private LongTickSampler() {
    }

    static synchronized void start(long thresholdMillis) {
        thresholdNanos = thresholdMillis * 1_000_000L;
        stacks = new LongTickStacks();
        loggedThisWindow = 0;
        if (watcher == null) {
            Thread thread = new Thread(LongTickSampler::watch, "smoothslopes-long-tick-sampler");
            thread.setDaemon(true);
            watcher = thread;
            thread.start();
        }
    }

    static synchronized void stop() {
        thresholdNanos = -1;
        Thread thread = watcher;
        watcher = null;
        if (thread != null) {
            thread.interrupt();
        }
    }

    static boolean running() {
        return thresholdNanos > 0;
    }

    static long thresholdMillis() {
        return thresholdNanos / 1_000_000L;
    }

    static synchronized LongTickStacks stacks() {
        return stacks;
    }

    static void onServerTickPre(ServerTickEvent.Pre event) {
        if (thresholdNanos <= 0) {
            return;
        }
        serverThread = Thread.currentThread();
        tickStartNanos = System.nanoTime();
    }

    static void onServerTickPost(ServerTickEvent.Post event) {
        long start = tickStartNanos;
        tickStartNanos = -1;
        if (thresholdNanos <= 0 || start < 0) {
            return;
        }
        long duration = System.nanoTime() - start;
        List<StackTraceElement[]> samples;
        synchronized (CURRENT) {
            samples = new ArrayList<>(CURRENT);
            CURRENT.clear();
        }
        if (duration < thresholdNanos) {
            return;
        }
        LongTickStacks window;
        boolean log;
        synchronized (LongTickSampler.class) {
            window = stacks;
            log = loggedThisWindow < LOGGED_TICKS_PER_WINDOW;
            if (log) {
                loggedThisWindow++;
            }
        }
        window.addLongTick(duration, samples);
        if (log) {
            logTick(duration, samples);
        }
    }

    static void onServerStopping(ServerStoppingEvent event) {
        stop();
    }

    private static void watch() {
        long lastSample = 0;
        long sampledTick = -1;
        int sampledThisTick = 0;
        while (watcher == Thread.currentThread()) {
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                return;
            }
            long start = tickStartNanos;
            Thread target = serverThread;
            long threshold = thresholdNanos;
            if (start < 0 || target == null || threshold <= 0) {
                continue;
            }
            long now = System.nanoTime();
            if (start != sampledTick) {
                sampledTick = start;
                sampledThisTick = 0;
            }
            if (now - start < threshold || now - lastSample < SAMPLE_EVERY_NANOS || sampledThisTick >= MAX_SAMPLES_PER_TICK) {
                continue;
            }
            StackTraceElement[] frames = target.getStackTrace();
            lastSample = now;
            if (tickStartNanos != start) {
                continue; // the tick ended while the stack was being taken: it belongs to no long tick
            }
            sampledThisTick++;
            synchronized (CURRENT) {
                CURRENT.add(frames);
            }
        }
    }

    private static void logTick(long duration, List<StackTraceElement[]> samples) {
        StringBuilder text = new StringBuilder(String.format(java.util.Locale.ROOT,
                "Long server tick %.1f ms, %d stack sample(s)", duration / 1e6, samples.size()));
        StackTraceElement[] previous = null;
        for (StackTraceElement[] sample : samples) {
            if (previous != null && Arrays.equals(previous, sample)) {
                continue;
            }
            previous = sample;
            text.append("\n  sample (").append(LongTickStacks.classify(sample)).append("):");
            for (int i = 0; i < Math.min(LOGGED_FRAMES, sample.length); i++) {
                text.append("\n    at ").append(sample[i]);
            }
        }
        SmoothSlopesMod.LOGGER.info(text.toString());
    }
}
