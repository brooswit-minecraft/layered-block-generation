package io.github.brooswitminecraft.smoothslopes;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongPredicate;

/**
 * Measures where fresh-chunk layer conversion time goes, for {@code /smoothslopes debug latency}.
 * One instance per level. Pure (no Minecraft types, every time passed in), so it is unit-tested
 * without a server. Never changes what smoothing does; it only counts.
 *
 * <p>It separates four things a player sees as the same "layers show up late":
 * <ul>
 *   <li><b>Chunk generation</b>: how fast new chunks arrive at all ({@link #queued}), and how long a
 *       queued chunk waits before smoothing can start ({@link #notStarted} says why: its own chunk
 *       not FULL yet, or a referenced structure's chunk not loaded). The FULL time comes from
 *       {@link #observeFull}, checked every tick apart from the queue, so time an already-FULL chunk
 *       spends waiting for the queue counts as backlog, not generation.</li>
 *   <li><b>Queue backlog</b>: queue depth, the oldest chunk still waiting, how many ticks the shared
 *       per-tick write budget ran out, and how many writes each chunk needed.</li>
 *   <li><b>Synchronous loads</b>: chunk loads that fired on the server thread while one of our own
 *       block writes was running ({@link #loadDuringWrite}) and writes slower than
 *       {@link #SLOW_WRITE_NANOS}. A coinstalled mod that forces a load from its block-change hook
 *       (Sable) shows up here.</li>
 *   <li><b>Conversion time</b>: per chunk, the surface pass and the rest (cave scan and underground
 *       pass), and our own handler's time each tick against the whole tick's time, so a slow
 *       server caused by something else is not blamed on smoothing.</li>
 * </ul>
 *
 * <p>Memory is bounded: finished-chunk and per-tick samples keep only the newest
 * {@link #SAMPLE_LIMIT} / {@link #TICK_SAMPLE_LIMIT}, and at most {@link #IN_FLIGHT_LIMIT} chunks are
 * tracked at once (more are counted as untracked).
 */
final class ConversionLatency {
    static final int SAMPLE_LIMIT = 4096;
    /** One minute of ticks at 20 per second. */
    static final int TICK_SAMPLE_LIMIT = 1200;
    static final int IN_FLIGHT_LIMIT = 65_536;
    /** A single block write slower than this almost certainly waited on something (a chunk load). */
    static final long SLOW_WRITE_NANOS = 5_000_000L;
    /** A normal tick: 20 per second. */
    static final long TICK_NANOS = 50_000_000L;

    /** Why a queued chunk could not start smoothing on a visit. */
    enum NotStarted { OWN_CHUNK_NOT_FULL, STRUCTURE_REFERENCE_NOT_LOADED }

    /**
     * Why one structure reference could not be resolved on a visit: its start chunk has no holder
     * at all, or has one that is not FULL, split by whether that holder's STRUCTURE_STARTS stage
     * (where the start itself lives) can already be read without waiting.
     */
    enum UnresolvedReference { NO_HOLDER, STARTS_READABLE, STARTS_NOT_READABLE }

    /** Writes and found cave transitions below this Y count as deep coverage. */
    static final int DEEP_Y = -64;

    /**
     * What the interior pass did with a natural transition below {@link #DEEP_Y}. Counts are
     * events: a transition waiting on a neighbour or on the tick budget is counted on each visit.
     */
    enum DeepOutcome {
        CANNOT_INSPECT, NOT_LAYERABLE, BLOCKED, UNCHANGED, FLUID_OR_RANGE, WAITING_ON_NEIGHBOUR,
        WAITING_ON_BUDGET, WRITTEN, WRITE_DID_NOT_STICK
    }

    private static final int DEEP_EXAMPLE_LIMIT = 5;

    private static final class InFlight {
        final long queuedNanos;
        long fullNanos = -1;
        /** Whether {@link #fullNanos} came from {@link #observeFull}, independent of queue service. */
        boolean fullObserved;
        long firstVisitNanos = -1;
        long firstWriteNanos = -1;
        long startedNanos = -1;
        long surfaceDoneNanos = -1;
        long haloDoneNanos = -1;
        int writes;
        int visits;

        InFlight(long queuedNanos) {
            this.queuedNanos = queuedNanos;
        }
    }

    /** A ring of the newest samples. */
    static final class Samples {
        private final long[] values;
        private int next;
        private int size;

        Samples(int limit) {
            values = new long[limit];
        }

        void add(long value) {
            values[next] = value;
            next = (next + 1) % values.length;
            size = Math.min(size + 1, values.length);
        }

        int size() {
            return size;
        }

        long sum() {
            long sum = 0;
            for (int i = 0; i < size; i++) {
                sum += values[i];
            }
            return sum;
        }

        /** Nearest-rank percentile, 0 when empty. */
        long percentile(double p) {
            if (size == 0) {
                return 0;
            }
            long[] sorted = Arrays.copyOf(values, size);
            Arrays.sort(sorted);
            int rank = (int) Math.ceil(p / 100.0 * size);
            return sorted[Math.max(0, Math.min(size - 1, rank - 1))];
        }
    }

    private final long sinceNanos;
    private final Map<Long, InFlight> inFlight = new HashMap<>();

    private final Samples waitToStart = new Samples(SAMPLE_LIMIT);
    private final Samples surface = new Samples(SAMPLE_LIMIT);
    private final Samples underground = new Samples(SAMPLE_LIMIT);
    private final Samples haloScan = new Samples(SAMPLE_LIMIT);
    private final Samples interior = new Samples(SAMPLE_LIMIT);
    private final Samples visitsPerChunk = new Samples(SAMPLE_LIMIT);
    private int worldMinY = Integer.MIN_VALUE;
    /** Measurement-branch-only probe counts, reported as probe_<key>. */
    private final java.util.TreeMap<String, Long> probes = new java.util.TreeMap<>();
    private final Samples total = new Samples(SAMPLE_LIMIT);
    private final Samples writesPerChunk = new Samples(SAMPLE_LIMIT);
    private final Samples queuedToFull = new Samples(SAMPLE_LIMIT);
    private final Samples fullToFirstLayer = new Samples(SAMPLE_LIMIT);
    private final Samples fullToStable = new Samples(SAMPLE_LIMIT);
    private final Samples fullToFirstVisit = new Samples(SAMPLE_LIMIT);
    private final Samples queuedToFirstLayer = new Samples(SAMPLE_LIMIT);
    /** Tracked chunks whose FULL time is not known yet, checked a bounded number per tick. */
    private final ArrayDeque<Long> awaitingFull = new ArrayDeque<>();
    private long fullFromVisitOnly;

    private final Samples tickGap = new Samples(TICK_SAMPLE_LIMIT);
    private final Samples handler = new Samples(TICK_SAMPLE_LIMIT);

    private long queuedCount;
    private long startedCount;
    private long finishedCount;
    private long skippedCount;
    private long untrackedCount;
    private long firstQueuedNanos = -1;
    private long lastQueuedNanos = -1;
    private long ownNotFullRetries;
    private long structureRetries;

    private long ticks;
    private long ticksWithWork;
    private long ticksBudgetSpent;
    private long lastTickStartNanos = -1;
    private int queueNow;
    private int parkedNow;
    private int maxQueue;

    private long writes;
    private long writeNanos;
    private long maxWriteNanos;
    private long slowWrites;
    private long loadsDuringWrites;

    private long deepWrites;
    private int minWriteY = Integer.MAX_VALUE;
    private final Set<Long> chunksWithDeepWrites = new HashSet<>();
    private long transitionsFound;
    private long deepTransitionsFound;
    private final java.util.EnumMap<DeepOutcome, Long> deepOutcomes = new java.util.EnumMap<>(DeepOutcome.class);
    private final List<String> deepTransitionExamples = new ArrayList<>();
    private final List<String> deepWriteExamples = new ArrayList<>();
    private final Set<Long> chunksWithDeepTransitions = new HashSet<>();
    private long unresolvedNoHolder;
    /** One line per chunk finished in this window, for comparing completion sets across runs. */
    private final List<String> finishedChunks = new ArrayList<>();
    private final Set<Long> finishedChunkSet = new HashSet<>();
    /** A known position below {@link #DEEP_Y} watched as a positive control (see {@link #watch}). */
    private boolean watching;
    private int watchX, watchY, watchZ;
    private DeepOutcome watchLastOutcome;
    private boolean watchWritten;
    private long unresolvedStartsReadable;
    private long unresolvedStartsNotReadable;

    ConversionLatency(long nowNanos) {
        this.sinceNanos = nowNanos;
    }

    /** A freshly generated chunk was queued for smoothing. */
    void queued(long chunk, long nowNanos) {
        queuedCount++;
        if (firstQueuedNanos < 0) {
            firstQueuedNanos = nowNanos;
        }
        lastQueuedNanos = nowNanos;
        if (inFlight.containsKey(chunk)) {
            return;
        }
        if (inFlight.size() >= IN_FLIGHT_LIMIT) {
            untrackedCount++;
            return;
        }
        inFlight.put(chunk, new InFlight(nowNanos));
        awaitingFull.add(chunk);
    }

    /**
     * Checks up to {@code limit} tracked chunks whose FULL time is still unknown, oldest first, and
     * records {@code nowNanos} for each that {@code isFull} reports FULL. Called every tick from the
     * listener whether or not the smoothing queue reaches those chunks, so a chunk that is already
     * FULL but waiting behind the queue has that wait counted after FULL, not as generation time.
     * {@code isFull} must not force or wait on a load. Chunks not FULL yet go to the back.
     */
    void observeFull(int limit, LongPredicate isFull, long nowNanos) {
        int checked = 0;
        int pending = awaitingFull.size();
        while (checked < limit && pending-- > 0) {
            Long chunk = awaitingFull.poll();
            InFlight entry = inFlight.get(chunk);
            if (entry == null || entry.fullNanos >= 0) {
                continue; // finished, or its FULL time is already known
            }
            checked++;
            if (isFull.test(chunk)) {
                entry.fullNanos = nowNanos;
                entry.fullObserved = true;
            } else {
                awaitingFull.add(chunk);
            }
        }
    }

    /**
     * The smoothing queue's first visit that found this chunk generation-FULL (idempotent). The FULL
     * time normally comes earlier from {@link #observeFull}; this is only the fallback when no
     * observation landed first, and such chunks are counted as {@code full_from_visit_only}, since
     * their {@code queued_to_full} then includes any wait behind the queue.
     */
    void fullSeen(long chunk, long nowNanos) {
        InFlight entry = inFlight.get(chunk);
        if (entry == null) {
            return;
        }
        if (entry.firstVisitNanos < 0) {
            entry.firstVisitNanos = nowNanos;
        }
        if (entry.fullNanos < 0) {
            entry.fullNanos = nowNanos;
        }
    }

    /**
     * One of {@code chunk}'s own columns finished its cave scan with {@code found} transitions,
     * {@code deep} of them below {@link #DEEP_Y}.
     */
    void ownColumnScanned(long chunk, int found, int deep) {
        transitionsFound += found;
        deepTransitionsFound += deep;
        if (deep > 0 && chunksWithDeepTransitions.size() < IN_FLIGHT_LIMIT) {
            chunksWithDeepTransitions.add(chunk);
        }
    }

    /** A natural transition below {@link #DEEP_Y} was found at this position (first few kept as examples). */
    void deepTransitionFound(int x, int y, int z) {
        if (deepTransitionExamples.size() < DEEP_EXAMPLE_LIMIT) {
            deepTransitionExamples.add(x + "," + y + "," + z);
        }
    }

    /** The interior pass's outcome for a natural transition below {@link #DEEP_Y}. */
    void deepOutcome(DeepOutcome outcome, int x, int y, int z) {
        deepOutcomes.merge(outcome, 1L, Long::sum);
        if (watching && x == watchX && y == watchY && z == watchZ) {
            watchLastOutcome = outcome;
            watchWritten |= outcome == DeepOutcome.WRITTEN;
        }
        if (outcome == DeepOutcome.WRITTEN && deepWriteExamples.size() < DEEP_EXAMPLE_LIMIT) {
            deepWriteExamples.add(x + "," + y + "," + z);
        }
    }

    /**
     * Watches one known position as a positive control: {@code watch_outcome} then reports whether
     * the interior pass wrote it, and {@code watch_chunk} whether its chunk finished, so a run that
     * shows no deep writes can be told apart from one whose control chunk never got that far.
     */
    void watch(int x, int y, int z) {
        watching = true;
        watchX = x;
        watchY = y;
        watchZ = z;
        watchLastOutcome = null;
        watchWritten = false;
    }

    /**
     * Every chunk this window tracked, one line each: {@code done cx cz full_at_ms first_layer_ms
     * stable_ms done_at_ms} for finished chunks (times from the window start, first layer {@code -}
     * when the chunk wrote nothing) and {@code open cx cz started|waiting full_at_ms} for chunks
     * still in flight ({@code full_at_ms} is {@code -} when FULL was not seen yet).
     */
    List<String> chunkLines() {
        List<String> lines = new ArrayList<>(finishedChunks);
        inFlight.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
            InFlight entry = e.getValue();
            lines.add("open " + chunkX(e.getKey()) + " " + chunkZ(e.getKey()) + " "
                    + (entry.startedNanos >= 0 ? "started" : "waiting") + " "
                    + (entry.fullNanos >= 0 ? Long.toString((entry.fullNanos - sinceNanos) / 1_000_000L) : "-"));
        });
        return lines;
    }

    /** {@link net.minecraft.world.level.ChunkPos#asLong} keeps x in the low 32 bits and z in the high. */
    static int chunkX(long chunk) {
        return (int) chunk;
    }

    static int chunkZ(long chunk) {
        return (int) (chunk >>> 32);
    }

    /** A structure reference could not be resolved on this visit, for {@code why}. */
    void unresolvedReference(UnresolvedReference why) {
        switch (why) {
            case NO_HOLDER -> unresolvedNoHolder++;
            case STARTS_READABLE -> unresolvedStartsReadable++;
            case STARTS_NOT_READABLE -> unresolvedStartsNotReadable++;
        }
    }

    /** A visit found the chunk not ready to start. */
    void notStarted(long chunk, NotStarted reason) {
        if (reason == NotStarted.OWN_CHUNK_NOT_FULL) {
            ownNotFullRetries++;
        } else {
            structureRetries++;
        }
    }

    /** Smoothing started: heights and structures were read and the surface pass can begin. */
    void started(long chunk, long nowNanos) {
        InFlight entry = inFlight.get(chunk);
        if (entry == null || entry.startedNanos >= 0) {
            return;
        }
        entry.startedNanos = nowNanos;
        startedCount++;
    }

    /** The surface pass finished (idempotent). */
    void surfaceDone(long chunk, long nowNanos) {
        InFlight entry = inFlight.get(chunk);
        if (entry != null && entry.startedNanos >= 0 && entry.surfaceDoneNanos < 0) {
            entry.surfaceDoneNanos = nowNanos;
        }
    }

    /** The cave scan (halo pass) finished, so only interior writes remain (idempotent). */
    void haloDone(long chunk, long nowNanos) {
        InFlight entry = inFlight.get(chunk);
        if (entry != null && entry.startedNanos >= 0 && entry.haloDoneNanos < 0) {
            entry.haloDoneNanos = nowNanos;
        }
    }

    /** The queue gave a started chunk one more slice of work. */
    void visited(long chunk) {
        InFlight entry = inFlight.get(chunk);
        if (entry != null) {
            entry.visits++;
        }
    }

    /** Measurement-branch-only: counts one occurrence of {@code key}. */
    void probe(String key) {
        probes.merge(key, 1L, Long::sum);
    }

    /** The dimension's floor, so deep-coverage figures can be read against it. */
    void worldMinY(int minY) {
        worldMinY = minY;
    }

    /** Smoothing finished for this chunk, or was skipped because it is turned off. */
    void done(long chunk, long nowNanos) {
        InFlight entry = inFlight.remove(chunk);
        if (entry == null) {
            return;
        }
        if (entry.startedNanos < 0) {
            skippedCount++;
            return;
        }
        long surfaceEnd = entry.surfaceDoneNanos >= 0 ? entry.surfaceDoneNanos : nowNanos;
        finishedCount++;
        waitToStart.add(entry.startedNanos - entry.queuedNanos);
        surface.add(surfaceEnd - entry.startedNanos);
        underground.add(nowNanos - surfaceEnd);
        long haloEnd = entry.haloDoneNanos >= 0 ? entry.haloDoneNanos : nowNanos;
        haloScan.add(Math.max(0, haloEnd - surfaceEnd));
        interior.add(nowNanos - haloEnd);
        visitsPerChunk.add(entry.visits);
        total.add(nowNanos - entry.queuedNanos);
        writesPerChunk.add(entry.writes);
        long full = entry.fullNanos >= 0 ? entry.fullNanos : entry.startedNanos;
        if (!entry.fullObserved) {
            fullFromVisitOnly++;
        }
        queuedToFull.add(full - entry.queuedNanos);
        fullToStable.add(nowNanos - full);
        long firstVisit = entry.firstVisitNanos >= 0 ? entry.firstVisitNanos : entry.startedNanos;
        fullToFirstVisit.add(Math.max(0, firstVisit - full));
        if (entry.firstWriteNanos >= 0) {
            fullToFirstLayer.add(entry.firstWriteNanos - full);
            queuedToFirstLayer.add(entry.firstWriteNanos - entry.queuedNanos);
        }
        if (finishedChunks.size() < IN_FLIGHT_LIMIT) {
            finishedChunkSet.add(chunk);
            finishedChunks.add("done " + chunkX(chunk) + " " + chunkZ(chunk) + " " + (full - sinceNanos) / 1_000_000L + " "
                    + (entry.firstWriteNanos >= 0 ? Long.toString((entry.firstWriteNanos - full) / 1_000_000L) : "-") + " "
                    + (nowNanos - full) / 1_000_000L + " " + (nowNanos - sinceNanos) / 1_000_000L);
        }
    }

    /** One of our block writes at height {@code y} in {@code chunk}, finished at {@code endNanos}, took {@code nanos}. */
    void write(long chunk, int y, long endNanos, long nanos) {
        writes++;
        minWriteY = Math.min(minWriteY, y);
        if (y < DEEP_Y) {
            deepWrites++;
            if (chunksWithDeepWrites.size() < IN_FLIGHT_LIMIT) {
                chunksWithDeepWrites.add(chunk);
            }
        }
        writeNanos += nanos;
        maxWriteNanos = Math.max(maxWriteNanos, nanos);
        if (nanos >= SLOW_WRITE_NANOS) {
            slowWrites++;
        }
        InFlight entry = inFlight.get(chunk);
        if (entry != null) {
            entry.writes++;
            if (entry.firstWriteNanos < 0) {
                entry.firstWriteNanos = endNanos;
            }
        }
    }

    /** A chunk load fired on the server thread while one of our writes was running. */
    void loadDuringWrite() {
        loadsDuringWrites++;
    }

    /** Start of this level's smoothing handler for a tick. Records the time since the previous one. */
    void tickStarted(long nowNanos) {
        if (lastTickStartNanos >= 0) {
            tickGap.add(nowNanos - lastTickStartNanos);
        }
        lastTickStartNanos = nowNanos;
    }

    /**
     * End of the handler for a tick.
     *
     * @param hadWork     the active queue was not empty when the tick began
     * @param budgetSpent the shared write budget ran out (count or time) this tick
     */
    void tickEnded(long startNanos, long endNanos, int queueDepth, int parked, boolean hadWork, boolean budgetSpent) {
        ticks++;
        handler.add(endNanos - startNanos);
        queueNow = queueDepth;
        parkedNow = parked;
        maxQueue = Math.max(maxQueue, queueDepth + parked);
        if (hadWork) {
            ticksWithWork++;
            if (budgetSpent) {
                ticksBudgetSpent++;
            }
        }
    }

    int inFlightCount() {
        return inFlight.size();
    }

    /** Every figure, for {@code latency raw} and the CI probe: stable keys, plain numbers. */
    Map<String, String> values(long nowNanos) {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("window_s", seconds(nowNanos - sinceNanos));
        out.put("queued", Long.toString(queuedCount));
        out.put("arrival_per_s", arrivalPerSecond());
        out.put("started", Long.toString(startedCount));
        out.put("done", Long.toString(finishedCount));
        out.put("skipped", Long.toString(skippedCount));
        out.put("in_flight", Integer.toString(inFlight.size()));
        out.put("in_flight_not_started", Long.toString(notStartedInFlight()));
        out.put("untracked", Long.toString(untrackedCount));
        out.put("oldest_in_flight_s", seconds(oldestInFlightNanos(nowNanos)));
        out.put("queue", Integer.toString(queueNow));
        out.put("parked_unloaded", Integer.toString(parkedNow));
        out.put("max_queue", Integer.toString(maxQueue));
        out.put("retry_own_not_full", Long.toString(ownNotFullRetries));
        out.put("retry_structure_not_loaded", Long.toString(structureRetries));
        out.put("unresolved_ref_no_holder", Long.toString(unresolvedNoHolder));
        out.put("unresolved_ref_starts_readable", Long.toString(unresolvedStartsReadable));
        out.put("unresolved_ref_starts_not_readable", Long.toString(unresolvedStartsNotReadable));
        putPercentiles(out, "queued_to_full_ms", queuedToFull);
        out.put("full_from_visit_only", Long.toString(fullFromVisitOnly));
        putPercentiles(out, "full_to_first_visit_ms", fullToFirstVisit);
        putPercentiles(out, "full_to_first_layer_ms", fullToFirstLayer);
        putPercentiles(out, "queued_to_first_layer_ms", queuedToFirstLayer);
        putPercentiles(out, "full_to_stable_ms", fullToStable);
        out.put("chunks_with_layers", Integer.toString(fullToFirstLayer.size()));
        putPercentiles(out, "wait_to_start_ms", waitToStart);
        putPercentiles(out, "surface_ms", surface);
        putPercentiles(out, "underground_ms", underground);
        putPercentiles(out, "halo_scan_ms", haloScan);
        putPercentiles(out, "interior_ms", interior);
        out.put("visits_per_chunk_p50", Long.toString(visitsPerChunk.percentile(50)));
        out.put("visits_per_chunk_max", Long.toString(visitsPerChunk.percentile(100)));
        putPercentiles(out, "total_ms", total);
        out.put("writes_per_chunk_p50", Long.toString(writesPerChunk.percentile(50)));
        out.put("writes_per_chunk_max", Long.toString(writesPerChunk.percentile(100)));
        out.put("ticks", Long.toString(ticks));
        out.put("ticks_with_work", Long.toString(ticksWithWork));
        out.put("ticks_budget_spent", Long.toString(ticksBudgetSpent));
        putPercentiles(out, "tick_gap_ms", tickGap);
        putPercentiles(out, "handler_ms", handler);
        out.put("handler_share_pct", percent(handler.sum(), tickGap.sum()));
        out.put("tick_overrun_s", seconds(overrunNanos()));
        out.put("writes", Long.toString(writes));
        out.put("writes_per_tick", ticks == 0 ? "0" : format(writes / (double) ticks));
        out.put("write_avg_ms", writes == 0 ? "0" : millis(writeNanos / (double) writes));
        out.put("write_max_ms", millis(maxWriteNanos));
        out.put("slow_writes", Long.toString(slowWrites));
        out.put("loads_during_writes", Long.toString(loadsDuringWrites));
        out.put("deep_below_y", Integer.toString(DEEP_Y));
        probes.forEach((k, n) -> out.put("probe_" + k, Long.toString(n)));
        out.put("world_min_y", worldMinY == Integer.MIN_VALUE ? "unknown" : Integer.toString(worldMinY));
        out.put("transitions_found", Long.toString(transitionsFound));
        out.put("deep_transitions_found", Long.toString(deepTransitionsFound));
        out.put("chunks_with_deep_transitions", Integer.toString(chunksWithDeepTransitions.size()));
        out.put("deep_writes", Long.toString(deepWrites));
        out.put("chunks_with_deep_writes", Integer.toString(chunksWithDeepWrites.size()));
        out.put("min_write_y", writes == 0 ? "none" : Integer.toString(minWriteY));
        for (DeepOutcome outcome : DeepOutcome.values()) {
            out.put("deep_" + outcome.name().toLowerCase(java.util.Locale.ROOT), Long.toString(deepOutcomes.getOrDefault(outcome, 0L)));
        }
        out.put("deep_transition_examples", deepTransitionExamples.isEmpty() ? "none" : String.join(";", deepTransitionExamples));
        out.put("deep_write_examples", deepWriteExamples.isEmpty() ? "none" : String.join(";", deepWriteExamples));
        if (watching) {
            out.put("watch_pos", watchX + "," + watchY + "," + watchZ);
            out.put("watch_outcome", watchWritten ? "written"
                    : watchLastOutcome == null ? "none" : watchLastOutcome.name().toLowerCase(java.util.Locale.ROOT));
            long watchChunk = ((long) (watchX >> 4) & 0xFFFFFFFFL) | (((long) (watchZ >> 4) & 0xFFFFFFFFL) << 32);
            out.put("watch_chunk", finishedChunkSet.contains(watchChunk) ? "done"
                    : inFlight.containsKey(watchChunk) ? "in_flight" : "not_seen");
        }
        out.put("findings", String.join(",", findings()));
        return out;
    }

    /** {@link #values} as one {@code key=value} line. */
    String raw(long nowNanos) {
        StringBuilder text = new StringBuilder();
        for (Map.Entry<String, String> entry : values(nowNanos).entrySet()) {
            text.append(text.length() == 0 ? "" : " ").append(entry.getKey()).append('=').append(entry.getValue());
        }
        return text.toString();
    }

    /** A short readable summary for the chat. */
    String summary(long nowNanos) {
        Map<String, String> v = values(nowNanos);
        return "over " + v.get("window_s") + " s: " + v.get("queued") + " new chunk(s) (" + v.get("arrival_per_s")
                + "/s), " + v.get("done") + " done, " + v.get("in_flight") + " in flight (" + v.get("in_flight_not_started")
                + " not started, oldest " + v.get("oldest_in_flight_s") + " s); per chunk p50/p95 ms: wait to start "
                + v.get("wait_to_start_ms_p50") + "/" + v.get("wait_to_start_ms_p95") + ", surface "
                + v.get("surface_ms_p50") + "/" + v.get("surface_ms_p95") + ", underground "
                + v.get("underground_ms_p50") + "/" + v.get("underground_ms_p95") + ", total "
                + v.get("total_ms_p50") + "/" + v.get("total_ms_p95") + "; from FULL to first queue visit "
                + v.get("full_to_first_visit_ms_p50") + "/" + v.get("full_to_first_visit_ms_p95") + ", to first layer "
                + v.get("full_to_first_layer_ms_p50") + "/" + v.get("full_to_first_layer_ms_p95") + ", to stable "
                + v.get("full_to_stable_ms_p50") + "/" + v.get("full_to_stable_ms_p95") + "; " + v.get("writes_per_chunk_p50")
                + " writes per chunk (p50); write budget ran out on " + v.get("ticks_budget_spent") + " of "
                + v.get("ticks_with_work") + " busy ticks; tick p50/p95/max ms " + v.get("tick_gap_ms_p50") + "/"
                + v.get("tick_gap_ms_p95") + "/" + v.get("tick_gap_ms_max") + ", smoothing " + v.get("handler_share_pct")
                + "% of tick time; " + v.get("slow_writes") + " slow write(s), " + v.get("loads_during_writes")
                + " chunk load(s) during our writes; findings: " + v.get("findings");
    }

    /**
     * Which of the four causes the numbers point at, strongest evidence first. Each is a plain
     * threshold on what was measured, so it is a pointer to the figures, not a verdict:
     * <ul>
     *   <li>{@code sync-loads-in-writes}: any chunk load during our write, or any slow write.</li>
     *   <li>{@code server-stall-outside-smoothing}: ticks ran over 50 ms by at least 10x our own
     *       handler time, and the 95th-percentile tick took over 100 ms.</li>
     *   <li>{@code write-budget-backlog}: the shared write budget ran out on at least 80% of ticks
     *       with queued work.</li>
     *   <li>{@code waiting-for-chunk-readiness}: median time from queued to FULL exceeded median
     *       conversion (surface plus underground).</li>
     *   <li>{@code queue-wait-after-full}: median time from FULL to the queue's first visit exceeded
     *       median conversion, so already-FULL chunks waited behind other queued work.</li>
     * </ul>
     * {@code none} when no threshold is met.
     */
    List<String> findings() {
        List<String> found = new ArrayList<>();
        if (loadsDuringWrites > 0 || slowWrites > 0) {
            found.add("sync-loads-in-writes");
        }
        if (tickGap.percentile(95) > 2 * TICK_NANOS && overrunNanos() >= 10 * handler.sum()) {
            found.add("server-stall-outside-smoothing");
        }
        if (ticksWithWork > 0 && ticksBudgetSpent * 5 >= ticksWithWork * 4) {
            found.add("write-budget-backlog");
        }
        long conversion = surface.percentile(50) + underground.percentile(50);
        if (finishedCount > 0 && queuedToFull.percentile(50) > conversion) {
            found.add("waiting-for-chunk-readiness");
        }
        if (finishedCount > 0 && fullToFirstVisit.percentile(50) > conversion) {
            found.add("queue-wait-after-full");
        }
        if (found.isEmpty()) {
            found.add("none");
        }
        return found;
    }

    /** Time ticks ran past 50 ms, summed over the sampled ticks. */
    private long overrunNanos() {
        long overrun = 0;
        Samples gaps = tickGap;
        for (int i = 0; i < gaps.size(); i++) {
            overrun += Math.max(0, gaps.values[i] - TICK_NANOS);
        }
        return overrun;
    }

    private long notStartedInFlight() {
        return inFlight.values().stream().filter(e -> e.startedNanos < 0).count();
    }

    private long oldestInFlightNanos(long nowNanos) {
        long oldest = 0;
        for (InFlight entry : inFlight.values()) {
            oldest = Math.max(oldest, nowNanos - entry.queuedNanos);
        }
        return oldest;
    }

    private String arrivalPerSecond() {
        if (queuedCount < 2 || lastQueuedNanos <= firstQueuedNanos) {
            return "0";
        }
        return format((queuedCount - 1) / ((lastQueuedNanos - firstQueuedNanos) / 1e9));
    }

    private static void putPercentiles(Map<String, String> out, String key, Samples samples) {
        out.put(key + "_p50", millis(samples.percentile(50)));
        out.put(key + "_p95", millis(samples.percentile(95)));
        out.put(key + "_max", millis(samples.percentile(100)));
    }

    private static String percent(long part, long whole) {
        return whole <= 0 ? "0" : format(100.0 * part / whole);
    }

    private static String millis(double nanos) {
        return format(nanos / 1e6);
    }

    private static String seconds(long nanos) {
        return format(nanos / 1e9);
    }

    private static String format(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }
}
