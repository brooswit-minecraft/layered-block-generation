package io.github.brooswitminecraft.smoothslopes;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.tick.LevelTickEvent;

/**
 * MINECRAFT-619: the runtime, biome/dimension-agnostic hook for worldgen smoothing. A data-driven
 * biome modifier only ever reaches a biome a datapack explicitly tags (vanilla's own dimension
 * category tags, or whatever a mod's biomes carry) -- a custom/private dimension whose biomes
 * carry none of those tags would never get smoothed. {@link ChunkEvent.Load#isNewChunk()} fires
 * for literally every chunk the very first time it is generated, in every dimension, with no tag
 * involved at all, so this reaches those biomes too; it only ever returns {@code true} on the
 * logical server, so an existing chunk loaded from disk (vanilla or from before this mod was
 * installed) is never touched.
 *
 * <p>NeoForge's own {@code ChunkEvent.Load} javadoc warns that the chunk may not yet be promoted
 * to {@code ChunkStatus.FULL} when this fires, and that interacting with the level directly here
 * can deadlock chunk loading. So the actual smoothing ({@link ChunkSmoothing#smooth}) is deferred
 * one level tick: the chunk position is only queued on load, and drained on that level's
 * {@link LevelTickEvent.Post}.
 *
 * <p>MINECRAFT-619 live findings against the real queue/tick/chunk lifecycle, not just a single
 * boot:
 * <ul>
 * <li>Draining the entire queue in one tick re-creates exactly the unbounded-tick/watchdog risk
 * the ticket's own "prevent expensive repeat scanning" requirement warns against.
 * <li>A chunk bounded-queued for a later tick can unload again before its turn (pregeneration or
 * fast exploration faster than the per-tick cap). Calling {@link ChunkSmoothing#smooth} on it
 * anyway forces a reload from the main thread -- the exact blocking/watchdog path this listener
 * exists to avoid -- while simply dropping it would mean a genuinely new chunk is never smoothed
 * at all.
 * <li>Re-checking an unloaded position's readiness every tick (even bounded to a small number per
 * tick) is itself the "repeated per-tick spin" the ticket's requirement excludes: for a
 * pregenerator or fast explorer that outruns the per-tick cap and then moves on without
 * revisiting, positions accumulate without bound and get rechecked forever.
 * </ul>
 * This is solved by making the deferral event-driven rather than polled: an unloaded position
 * leaves the active {@link #drain}-ed queue entirely and sits in {@link #DEFERRED} -- costing
 * nothing on any tick -- until an ordinary (not necessarily {@code isNewChunk()}) {@code
 * ChunkEvent.Load} actually names that exact position again, at which point {@link #onChunkLoad}
 * moves it back onto the active queue for the next tick's bounded drain. {@link #onLevelUnload}
 * drops both a level's active queue and its deferred set when that level unloads (including
 * server shutdown), so nothing lingers referencing a level that no longer exists.
 */
public final class SmoothSlopesListener {
    /** How many queued chunks {@link #onLevelTick} actually smooths per level per tick. */
    static final int MAX_CHUNKS_PER_TICK = 16;
    /**
     * How many queued positions {@link #onLevelTick} even inspects (an active-queue poll plus a
     * readiness check) per level per tick, separate from {@link #MAX_CHUNKS_PER_TICK}. Without
     * this, a single tick whose active queue is entirely not-ready (e.g. a pregenerator that just
     * enqueued a huge burst, all of which unloaded again before this tick) would still poll and
     * park every one of them in that one tick, since parking a not-ready item (unlike smoothing a
     * ready one) never advances the processed count.
     */
    static final int MAX_CHUNKS_INSPECTED_PER_TICK = 64;

    /**
     * How many queued chunks {@code /smoothslopes debug latency} checks for FULL per level per tick,
     * independent of the queue (see {@link ConversionLatency#observeFull}). Measuring only.
     */
    static final int OBSERVE_FULL_PER_TICK = 128;

    private static final Map<ServerLevel, Deque<ChunkPos>> PENDING = new ConcurrentHashMap<>();
    private static final Map<ServerLevel, Set<ChunkPos>> DEFERRED = new ConcurrentHashMap<>();

    private SmoothSlopesListener() {}

    public static void onChunkLoad(ChunkEvent.Load event) {
        if (!(event.getLevel() instanceof ServerLevel serverLevel)) {
            return;
        }
        ChunkSmoothing.noteChunkLoad();
        ChunkPos pos = event.getChunk().getPos();
        if (event.isNewChunk()) {
            PENDING.computeIfAbsent(serverLevel, l -> new ArrayDeque<>()).add(pos);
            ChunkSmoothing.latency(serverLevel).queued(pos.toLong(), System.nanoTime());
            return;
        }
        // An ordinary reload: only relevant if this exact position was parked waiting for one --
        // reactivate it onto the active queue instead of ever having polled for it.
        Set<ChunkPos> deferred = DEFERRED.get(serverLevel);
        if (deferred != null && deferred.remove(pos)) {
            PENDING.computeIfAbsent(serverLevel, l -> new ArrayDeque<>()).add(pos);
        }
    }

    public static void onLevelTick(LevelTickEvent.Post event) {
        if (!(event.getLevel() instanceof ServerLevel serverLevel)) {
            return;
        }
        // Measuring only (see ConversionLatency): the time since this level's previous tick, and
        // this handler's own time, so a slow tick caused elsewhere is not blamed on smoothing.
        ConversionLatency latency = ChunkSmoothing.latencyIfPresent(serverLevel);
        long tickStart = System.nanoTime();
        if (latency != null) {
            latency.tickStarted(tickStart);
            // Measuring only: notes when queued chunks become FULL whether or not the queue below
            // reaches them this tick, so a backlog is not counted as generation time. Same
            // non-forcing, non-waiting lookup smoothing itself uses; a bounded number per tick.
            latency.observeFull(OBSERVE_FULL_PER_TICK,
                    chunk -> ChunkSmoothing.loadedChunkOrNull(serverLevel, ChunkPos.getX(chunk), ChunkPos.getZ(chunk)) != null,
                    tickStart);
        }
        Deque<ChunkPos> queue = PENDING.get(serverLevel);
        if (queue == null) {
            return;
        }
        boolean hadWork = !queue.isEmpty();
        Set<ChunkPos> deferred = DEFERRED.computeIfAbsent(serverLevel, l -> ConcurrentHashMap.newKeySet());
        // MINECRAFT-630 review: resets this level's shared surface/interior write budget ONCE per tick,
        // before draining -- every chunk drained below shares that one allotment, so the
        // aggregate cost of however many of them are ready this tick (up to MAX_CHUNKS_PER_TICK)
        // stays bounded, not just any one chunk's own share of it. See ChunkSmoothing.beginTick's
        // own doc.
        TickWriteBudget budget = ChunkSmoothing.beginTick(serverLevel);
        // MINECRAFT-630: ChunkSmoothing.smooth is itself now budgeted and resumable -- a chunk whose
        // underground pass isn't finished yet returns false and must wait for a genuinely LATER tick
        // to continue (not DEFERRED, which is only for a chunk that unloaded; see
        // drainWithDeferredResume for why it isn't simply re-added to this same active queue).
        //
        // MINECRAFT-630 review (comment 58239): this used to gate on serverLevel.hasChunk, which
        // internally forces/waits on FULL promotion AND treats "loaded but not yet FULL" the same
        // as "genuinely unloaded" -- a freshly generated chunk whose own Load event fired before
        // FULL (NeoForge explicitly permits this) could fail that check on its very first attempt
        // and get stranded in DEFERRED forever, since nothing reloads a chunk that never unloaded.
        // ChunkSmoothing.mightBeLoaded only asks "is this still a live position at all" -- "not
        // FULL yet" is left for smooth's own startChunk to retry on a later tick, the same way it
        // already retries any other not-done-yet chunk, never parked in DEFERRED for that reason.
        drainWithDeferredResume(queue, MAX_CHUNKS_PER_TICK, MAX_CHUNKS_INSPECTED_PER_TICK, budget, System::nanoTime,
                pos -> ChunkSmoothing.mightBeLoaded(serverLevel, pos.x, pos.z),
                pos -> ChunkSmoothing.smooth(serverLevel, pos),
                deferred::add);
        if (latency != null) {
            long tickEnd = System.nanoTime();
            boolean budgetSpent = !budget.canAfford(1) || !budget.timeRemains(tickEnd);
            latency.tickEnded(tickStart, tickEnd, queue.size(), deferred.size(), hadWork, budgetSpent);
        }
    }

    public static void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel serverLevel) {
            PENDING.remove(serverLevel);
            DEFERRED.remove(serverLevel);
            ChunkSmoothing.forgetLevel(serverLevel);
            DebugBorderHold.forget(serverLevel);
        }
    }

    /**
     * Pure queue-draining logic, free of Minecraft types so it is unit-testable without booting.
     * Removes items from the front of {@code queue}, in order, inspecting (polling plus a
     * readiness check) at most {@code maxInspected} of them this call: a ready one is processed
     * (at most {@code maxProcessed} of those); a not-ready one is handed to {@code defer} and
     * otherwise forgotten by this method entirely -- it is the caller's job (here,
     * {@link #onChunkLoad}) to ever bring it back, so an item that stays not-ready is never
     * re-inspected by a later {@code drain} call, unlike simply leaving it on the queue.
     * {@code maxInspected} matters separately from {@code maxProcessed} because parking a
     * not-ready item never advances the processed count: without its own bound, a single tick
     * whose queue is entirely not-ready (e.g. a pregenerator's burst that already unloaded again)
     * would still poll and park every one of them in that one tick.
     *
     * @return how many items were actually processed
     */
    static <T> int drain(Deque<T> queue, int maxProcessed, int maxInspected, Predicate<T> isReady, Consumer<T> action,
            Consumer<T> defer) {
        return drainWhile(queue, maxProcessed, maxInspected, isReady, item -> {
            action.accept(item);
            return true;
        }, defer);
    }

    private static <T> int drainWhile(Deque<T> queue, int maxProcessed, int maxInspected, Predicate<T> isReady,
            Predicate<T> processAndContinue, Consumer<T> defer) {
        int processed = 0;
        int inspected = 0;
        while (processed < maxProcessed && inspected < maxInspected) {
            T item = queue.poll();
            if (item == null) {
                break;
            }
            inspected++;
            if (isReady.test(item)) {
                processed++;
                if (!processAndContinue.test(item)) {
                    break;
                }
            } else {
                defer.accept(item);
            }
        }
        return processed;
    }

    /**
     * MINECRAFT-630 review: {@code step} may now be budgeted/resumable itself ({@link
     * ChunkSmoothing#smooth}, returning {@code false} for "not yet done"). A not-done item must
     * resume on a genuinely LATER call to this method -- modelling a later tick -- never within
     * THIS one: simply re-adding it to {@code queue} mid-drain would let it be polled
     * again immediately (if the active queue happens to be otherwise short enough), finishing an
     * arbitrarily long piece of work in a single tick after all, exactly the risk budgeting it
     * was for. Yield as soon as the shared write budget expires. Otherwise a fixed batch can
     * requeue in the same order forever, giving only its first chunk the late-tick exemption.
     *
     * @return how many items were actually processed (same meaning as {@link #drain}'s own return)
     */
    static <T> int drainWithDeferredResume(Deque<T> queue, int maxProcessed, int maxInspected,
            TickWriteBudget budget, LongSupplier now, Predicate<T> isReady, Function<T, Boolean> step, Consumer<T> defer) {
        List<T> resumeOnALaterCall = new ArrayList<>();
        int processed = drainWhile(queue, maxProcessed, maxInspected, isReady, item -> {
            int before = budget.remaining();
            boolean done = step.apply(item);
            boolean available = budget.canAfford(1) && budget.timeRemains(now.getAsLong());
            if (!done) {
                if (!available && before == budget.remaining()) {
                    // The deadline crossed during this chunk before it could write. Give it
                    // first turn next tick; returning false below prevents same-tick polling.
                    queue.addFirst(item);
                } else {
                    resumeOnALaterCall.add(item);
                }
            }
            return available;
        }, defer);
        queue.addAll(resumeOnALaterCall);
        return processed;
    }
}
