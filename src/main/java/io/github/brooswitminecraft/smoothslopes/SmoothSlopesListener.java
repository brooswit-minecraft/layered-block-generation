package io.github.brooswitminecraft.smoothslopes;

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
import net.minecraft.world.level.levelgen.Heightmap;
import net.neoforged.neoforge.event.level.BlockEvent;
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
 * can deadlock chunk loading. So the actual smoothing ({@link ChunkSmoothing#smoothSection}) is deferred
 * one level tick: the chunk's 16-cube sections are queued on load, and drained on that level's
 * {@link LevelTickEvent.Post}. Each tick ranks pending sections by nearest current player in all
 * three dimensions; an unfinished section retains its spatial priority instead of going behind
 * a faraway newly generated chunk. With no player, complete likely-surface lanes before the rest of background work.
 *
 * <p>MINECRAFT-619 live findings against the real queue/tick/chunk lifecycle, not just a single
 * boot:
 * <ul>
 * <li>Draining the entire queue in one tick re-creates exactly the unbounded-tick/watchdog risk
 * the ticket's own "prevent expensive repeat scanning" requirement warns against.
 * <li>A chunk bounded-queued for a later tick can unload again before its turn (pregeneration or
 * fast exploration faster than the per-tick cap). Calling {@link ChunkSmoothing#smoothSection} on it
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
    /** How many ready sections {@link #onLevelTick} visits per level per tick. */
    static final int MAX_CHUNKS_PER_TICK = SectionSchedule.MAX_VISITS;
    /**
     * How many queued positions {@link #onLevelTick} even inspects (an active-queue poll plus a
     * readiness check) per level per tick, separate from {@link #MAX_CHUNKS_PER_TICK}. Without
     * this, a single tick whose active queue is entirely not-ready (e.g. a pregenerator that just
     * enqueued a huge burst, all of which unloaded again before this tick) would still poll and
     * park every one of them in that one tick, since parking a not-ready item (unlike smoothing a
     * ready one) never advances the processed count.
     */
    static final int MAX_CHUNKS_INSPECTED_PER_TICK = 64;

    private static final Map<ServerLevel, SectionSchedule> PENDING = new ConcurrentHashMap<>();
    private static final Map<ServerLevel, Map<ChunkPos, Set<SectionSchedule.Section>>> DEFERRED = new ConcurrentHashMap<>();

    private SmoothSlopesListener() {}

    public static void onChunkLoad(ChunkEvent.Load event) {
        if (!(event.getLevel() instanceof ServerLevel serverLevel)) {
            return;
        }
        ChunkPos pos = event.getChunk().getPos();
        SectionSchedule queue = PENDING.computeIfAbsent(serverLevel, l -> new SectionSchedule());
        Map<ChunkPos, Set<SectionSchedule.Section>> waiting = DEFERRED.get(serverLevel);
        Set<SectionSchedule.Section> returning = waiting == null ? null : waiting.remove(pos);
        Set<Integer> unfinished = Set.of();
        if (SmoothSlopesConfig.WORLDGEN_SMOOTHING.get()) {
            if (event.isNewChunk()) ChunkSmoothing.rememberNaturalHeights(serverLevel, event.getChunk());
            else unfinished = ChunkSmoothing.unfinishedSurface(serverLevel, event.getChunk());
        } else {
            ChunkSmoothing.surfaceFinished(event.getChunk());
        }
        // A chunk saved before its new surface was smoothed goes on where it stopped: its natural
        // surface only. An existing chunk without such a record is never queued.
        for (int y : unfinished) queue.addNew(new SectionSchedule.Section(pos.x, y, pos.z), true);
        if (!event.isNewChunk() && returning == null) return;

        // Only the event's own chunk is read; never ask the level for a neighbour or wait on FULL.
        // OCEAN_FLOOR is the ordinary post-generation heightmap. A foliage/log canopy may be
        // above natural ground, so also hint the immediately lower 16-block section.
        Set<Integer> surfaceHints = new java.util.HashSet<>();
        for (int dx = 0; dx < 16; dx++) for (int dz = 0; dz < 16; dz++) {
            int y = event.getChunk().getHeight(Heightmap.Types.OCEAN_FLOOR, dx, dz) >> 4;
            surfaceHints.add(y);
            surfaceHints.add(y - 1);
        }
        if (event.isNewChunk()) {
            for (int y = serverLevel.getMaxSection() - 1; y >= serverLevel.getMinSection(); y--) {
                queue.addNew(new SectionSchedule.Section(pos.x, y, pos.z), surfaceHints.contains(y));
            }
        }
        if (returning != null)
            returning.forEach(section -> queue.addNew(section, surfaceHints.contains(section.y())));
    }

    public static void onBlockPlaced(BlockEvent.EntityPlaceEvent event) {
        if (event.getLevel() instanceof ServerLevel level) ChunkSmoothing.noteEdit(level, event.getPos());
    }

    public static void onBlockBroken(BlockEvent.BreakEvent event) {
        if (event.getLevel() instanceof ServerLevel level) ChunkSmoothing.noteEdit(level, event.getPos());
    }

    /** Whether this chunk has smoothing queued or parked. For tests: an existing chunk never has. */
    static boolean hasWorkFor(ServerLevel level, ChunkPos pos) {
        SectionSchedule queue = PENDING.get(level);
        Map<ChunkPos, Set<SectionSchedule.Section>> parked = DEFERRED.get(level);
        return (queue != null && queue.hasWorkFor(pos.x, pos.z)) || (parked != null && parked.containsKey(pos));
    }

    public static void onLevelTick(LevelTickEvent.Post event) {
        if (!(event.getLevel() instanceof ServerLevel serverLevel)) return;
        SectionSchedule queue = PENDING.get(serverLevel);
        if (queue == null || queue.isEmpty()) return;
        TickWriteBudget budget = ChunkSmoothing.beginTick(serverLevel);
        long tick = serverLevel.getGameTime();
        queue.advance(tick);
        boolean background = serverLevel.players().isEmpty();
        queue.prioritize(serverLevel.players().stream()
                .map(player -> new SectionSchedule.Section(player.blockPosition().getX() >> 4,
                        player.blockPosition().getY() >> 4, player.blockPosition().getZ() >> 4)).toList());
        Map<ChunkPos, Set<SectionSchedule.Section>> deferred = DEFERRED.computeIfAbsent(serverLevel,
                l -> new ConcurrentHashMap<>());
        List<SectionSchedule.Section> later = new ArrayList<>();
        int processed = 0;
        for (int inspected = 0; inspected < MAX_CHUNKS_INSPECTED_PER_TICK && processed < MAX_CHUNKS_PER_TICK; inspected++) {
            SectionSchedule.Section section = queue.poll();
            if (section == null) break;
            ChunkPos pos = new ChunkPos(section.x(), section.z());
            if (!ChunkSmoothing.mightBeLoaded(serverLevel, pos.x, pos.z)) {
                deferred.computeIfAbsent(pos, ignored -> ConcurrentHashMap.newKeySet()).add(section);
                ChunkSmoothing.parked(serverLevel, pos);
                queue.finish(section);
                continue;
            }
            processed++;
            ChunkSmoothing.SectionResult result = ChunkSmoothing.smoothSection(serverLevel, section,
                    background && queue.isBackgroundSurface(section));
            boolean budgetLeft = budget.canAfford(1) && budget.timeRemains(System.nanoTime());
            if (result == ChunkSmoothing.SectionResult.DONE) {
                queue.finish(section);
            } else if (result == ChunkSmoothing.SectionResult.SURFACE_FINISHED) {
                queue.surfaceComplete(section);
                later.add(section);
            } else if (result == ChunkSmoothing.SectionResult.BLOCKED && budgetLeft) {
                queue.retryAt(section, tick + 4);
            } else if (result != ChunkSmoothing.SectionResult.DONE) {
                later.add(section);
            }
            if (!budgetLeft) break;
        }
        // A section can be visited only once per tick; unfinished nearest work retains priority
        // next tick, while temporarily blocked sections don't prevent another ready section.
        later.forEach(queue::add);
    }

    public static void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel serverLevel) {
            PENDING.remove(serverLevel);
            DEFERRED.remove(serverLevel);
            ChunkSmoothing.forgetLevel(serverLevel);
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
     * ChunkSmoothing#smoothSection}, returning {@code false} for "not yet done"). A not-done item must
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
