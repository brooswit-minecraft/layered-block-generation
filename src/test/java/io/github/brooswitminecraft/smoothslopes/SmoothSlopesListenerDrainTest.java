package io.github.brooswitminecraft.smoothslopes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

/**
 * MINECRAFT-619 live findings against the real queue/tick/chunk lifecycle, not just a single
 * boot:
 * <ul>
 * <li>{@link SmoothSlopesListener#onLevelTick} must never drain its whole per-level queue in one
 * tick -- pregeneration/fast exploration can enqueue arbitrarily many chunks between ticks, and
 * processing all of them synchronously recreates the exact ServerHangWatchdog risk an earlier
 * version actually hit.
 * <li>A queued position whose chunk unloads again before its turn must be neither processed
 * (forces a reload from the main thread -- the same blocking risk) nor dropped (a genuinely new
 * chunk would never be smoothed, since a later ordinary reload is not {@code isNewChunk()}).
 * <li>Simply leaving an unloaded position on the active queue to be re-checked every tick is
 * itself the "repeated per-tick spin" the ticket excludes -- for a pregenerator or fast explorer
 * outrunning the per-tick cap and never revisiting, positions accumulate without bound and get
 * rechecked forever. The deferral must be event-driven: an unloaded position is parked and costs
 * nothing on any later tick, reactivated only by an actual reload event naming that exact
 * position.
 * <li>John review: parking alone is not enough -- since parking a not-ready item never advances
 * the processed count, an active queue that is entirely not-ready (e.g. a pregenerator's burst
 * that already unloaded again before the very first tick saw it) would still have every one of
 * its items polled and parked in that single tick. How many items are even inspected (polled plus
 * readiness-checked) per tick must itself be bounded, separately from how many are processed.
 * </ul>
 * This exercises {@link SmoothSlopesListener#drain} directly against a plain queue, a fake
 * readiness predicate and a fake "park it" sink, with no Minecraft types involved at all.
 */
class SmoothSlopesListenerDrainTest {
    @Test
    void sustainedSurfaceWritesCannotStarveAnInteriorTransitionOnLateTicks() {
        checkCaveTurn(16, 0);
    }

    @Test
    void sustainedSurfaceWritesCannotStarveAnInteriorTransitionAtTheCountCap() {
        checkCaveTurn(1, Long.MAX_VALUE);
    }

    private static void checkCaveTurn(int writes, long duration) {
        int cap = SmoothSlopesListener.MAX_CHUNKS_PER_TICK;
        Deque<Integer> queue = new ArrayDeque<>();
        for (int i = 0; i < 2 * cap; i++) {
            queue.add(i);
        }
        int cave = queue.size() - 1;
        ColumnSweep sweep = new ColumnSweep(1, lane -> 1);
        TickBudgetRegistry<String> registry = new TickBudgetRegistry<>(writes, duration);
        List<Integer> served = new ArrayList<>();
        for (int tick = 0; tick <= cave; tick++) {
            registry.beginTick("level", 0);
            TickWriteBudget budget = registry.forKey("level");
            SmoothSlopesListener.drainWithDeferredResume(queue, cap, SmoothSlopesListener.MAX_CHUNKS_INSPECTED_PER_TICK,
                    budget, () -> 1, item -> true, item -> {
                        if (item == cave) {
                            sweep.tryStep((lane, index) -> budget.tryInteriorWrite(1, () -> served.add(item)));
                            return sweep.allDone();
                        }
                        if (budget.canAfford(1) && budget.timeRemains(1)) {
                            budget.consume(1);
                            served.add(item);
                        }
                        return false; // continuous surface work, never finishes
                    }, item -> { throw new AssertionError("ready chunk parked"); });
            assertEquals(tick + 1, served.size(), "exactly one write per tick");
        }
        assertTrue(sweep.allDone(), "the cave must write within one queue rotation");
        assertEquals(cave + 1, new HashSet<>(served).size(), "every chunk wrote exactly once");
        assertEquals(cave, queue.size());
        assertFalse(queue.contains(cave));
    }

    @Test
    void deadlineCrossedInsideCaveStepKeepsItsTurnWithoutSameTickRetry() {
        Deque<String> queue = new ArrayDeque<>(List.of("surface", "cave", "other"));
        TickWriteBudget budget = new TickWriteBudget(16);
        ColumnSweep cave = new ColumnSweep(1, lane -> 1);
        List<String> writes = new ArrayList<>();
        long[] now = { 1 };
        Function<String, Boolean> step = item -> {
            if (item.equals("cave")) {
                now[0] = 10;
                cave.tryStep((lane, index) -> budget.tryInteriorWrite(now[0], () -> writes.add(item)));
                return cave.allDone();
            }
            writes.add(item);
            budget.consume(1);
            return false;
        };
        budget.reset(16, 0, 10);
        assertEquals(2, SmoothSlopesListener.drainWithDeferredResume(queue, 16, 64, budget, () -> now[0],
                item -> true, step, item -> { throw new AssertionError(item); }));
        assertEquals(List.of("surface"), writes);
        assertEquals(List.of("cave", "other", "surface"), List.copyOf(queue));
        budget.reset(16, 0, 10);
        assertEquals(1, SmoothSlopesListener.drainWithDeferredResume(queue, 16, 64, budget, () -> now[0],
                item -> true, step, item -> { throw new AssertionError(item); }));
        assertEquals(List.of("surface", "cave"), writes);
        assertEquals(List.of("other", "surface"), List.copyOf(queue));
    }

    @Test
    void processesAtMostTheProcessingBoundWhenMoreReadyWorkIsQueued() {
        Deque<Integer> queue = new ArrayDeque<>(List.of(1, 2, 3, 4, 5));
        List<Integer> processed = new ArrayList<>();
        List<Integer> deferred = new ArrayList<>();

        int count = SmoothSlopesListener.drain(queue, 3, 100, always -> true, processed::add, deferred::add);

        assertEquals(3, count);
        assertEquals(List.of(1, 2, 3), processed);
        assertEquals(List.of(4, 5), new ArrayList<>(queue), "the remainder must stay queued, not be dropped");
        assertEquals(List.of(), deferred);
    }

    @Test
    void processesEverythingWhenFewerThanTheBoundIsQueued() {
        Deque<Integer> queue = new ArrayDeque<>(List.of(1, 2));
        List<Integer> processed = new ArrayList<>();

        int count = SmoothSlopesListener.drain(queue, 16, 64, always -> true, processed::add, item -> {
            throw new AssertionError("nothing should be deferred here");
        });

        assertEquals(2, count);
        assertEquals(List.of(1, 2), processed);
        assertEquals(List.of(), new ArrayList<>(queue));
    }

    @Test
    void anEmptyQueueProcessesNothing() {
        Deque<Integer> queue = new ArrayDeque<>();
        List<Integer> processed = new ArrayList<>();

        int count = SmoothSlopesListener.drain(queue, 16, 64, always -> true, processed::add, item -> {
            throw new AssertionError("nothing should be deferred here");
        });

        assertEquals(0, count);
        assertEquals(List.of(), processed);
    }

    @Test
    void repeatedBoundedCallsEventuallyDrainAQueueLargerThanTheBound() {
        Deque<Integer> queue = new ArrayDeque<>();
        for (int i = 0; i < 40; i++) {
            queue.add(i);
        }
        List<Integer> processed = new ArrayList<>();

        int calls = 0;
        while (!queue.isEmpty()) {
            SmoothSlopesListener.drain(queue, SmoothSlopesListener.MAX_CHUNKS_PER_TICK,
                    SmoothSlopesListener.MAX_CHUNKS_INSPECTED_PER_TICK, always -> true, processed::add,
                    item -> { throw new AssertionError("nothing should be deferred here"); });
            calls++;
            if (calls > 100) {
                throw new AssertionError("drain never emptied the queue");
            }
        }
        assertEquals(40, processed.size());
    }

    @Test
    void aNotReadyItemIsParkedInsteadOfProcessedOrLeftOnTheQueue() {
        Deque<Integer> queue = new ArrayDeque<>(List.of(1, 2, 3));
        Set<Integer> notReadyYet = Set.of(2);
        List<Integer> processed = new ArrayList<>();
        List<Integer> deferred = new ArrayList<>();

        int count = SmoothSlopesListener.drain(queue, 16, 64, item -> !notReadyYet.contains(item), processed::add,
                deferred::add);

        assertEquals(2, count);
        assertEquals(List.of(1, 3), processed, "only the ready items were processed");
        assertEquals(List.of(2), deferred, "the not-ready item was handed off to be parked, not processed");
        assertTrue(queue.isEmpty(), "the not-ready item must leave the active queue entirely, not stay on it");
    }

    @Test
    void aParkedPositionCostsNothingOnEveryLaterTickUntilAnActualReloadReactivatesIt() {
        // The whole point of event-driven deferral: once something is parked, draining the
        // (now-empty) active queue on many subsequent ticks must never re-inspect it at all --
        // only an explicit reactivation (modelling an actual ChunkEvent.Load for that position)
        // puts it back on the active queue for the next drain.
        Deque<Integer> queue = new ArrayDeque<>(List.of(1, 2, 3));
        Set<Integer> parked = new HashSet<>();
        List<Integer> processed = new ArrayList<>();
        List<Integer> readinessChecks = new ArrayList<>();

        SmoothSlopesListener.drain(queue, 16, 64, item -> {
            readinessChecks.add(item);
            return item != 2;
        }, processed::add, parked::add);

        assertEquals(List.of(1, 3), processed);
        assertEquals(Set.of(2), parked);
        assertTrue(queue.isEmpty());
        int checksAfterFirstTick = readinessChecks.size();

        // Many later ticks drain an empty active queue: 2 is parked, not on the queue, so it is
        // never inspected again -- the fix for the unbounded "re-polled every tick forever".
        for (int tick = 0; tick < 50; tick++) {
            SmoothSlopesListener.drain(queue, 16, 64, item -> {
                readinessChecks.add(item);
                return true;
            }, processed::add, parked::add);
        }
        assertEquals(checksAfterFirstTick, readinessChecks.size(), "a parked item must never be re-inspected while still parked");

        // An actual reload event for position 2 reactivates it onto the active queue.
        if (parked.remove(2)) {
            queue.add(2);
        }
        SmoothSlopesListener.drain(queue, 16, 64, item -> true, processed::add, parked::add);

        assertEquals(List.of(1, 3, 2), processed, "2 was processed exactly once, only after its reactivation");
        assertTrue(parked.isEmpty());
        assertTrue(queue.isEmpty());
    }

    @Test
    void anAllUnloadedBacklogStopsAtTheInspectionBoundInsteadOfDrainingInOneTick() {
        // John review: parking a not-ready item never advances the processed count, so without
        // its own bound, an entirely-not-ready active queue (e.g. a pregenerator's burst that
        // already unloaded again before this tick saw any of it) would still have every single
        // one of its items polled and parked in one tick. Inspection must stop at
        // MAX_CHUNKS_INSPECTED_PER_TICK regardless of how large the backlog is or how few (here,
        // zero) items are actually ready.
        Deque<Integer> queue = new ArrayDeque<>();
        for (int i = 0; i < 1000; i++) {
            queue.add(i);
        }
        List<Integer> processed = new ArrayList<>();
        List<Integer> parked = new ArrayList<>();

        int count = SmoothSlopesListener.drain(queue, SmoothSlopesListener.MAX_CHUNKS_PER_TICK,
                SmoothSlopesListener.MAX_CHUNKS_INSPECTED_PER_TICK, always -> false, processed::add, parked::add);

        assertEquals(0, count, "nothing was ready to process");
        assertEquals(SmoothSlopesListener.MAX_CHUNKS_INSPECTED_PER_TICK, parked.size(),
                "exactly the inspection bound's worth was polled and parked this tick");
        assertEquals(1000 - SmoothSlopesListener.MAX_CHUNKS_INSPECTED_PER_TICK, queue.size(),
                "the rest of the backlog is untouched, left on the active queue for a later tick");
    }

    /**
     * MINECRAFT-630 review: {@code step} (standing in for {@link ChunkSmoothing#smooth}) is itself
     * now budgeted/resumable -- it can return {@code false} ("not yet done") and needs to be called
     * again. {@link SmoothSlopesListener#drainWithDeferredResume} is what guarantees that "again"
     * means a genuinely later call (modelling a later tick), never a second call to {@code step}
     * for the same item within the one {@link SmoothSlopesListener#drain} pass that started it --
     * these two tests are the yield and eventual-completion properties that matters for.
     */
    @Test
    void aNotDoneItemIsNeverResumedWithinTheSameDrainCallThatStartedIt() {
        Deque<Integer> queue = new ArrayDeque<>(List.of(1));
        Map<Integer, Integer> slicesLeft = new HashMap<>(Map.of(1, 5));
        List<Integer> stepCalls = new ArrayList<>();
        Function<Integer, Boolean> step = item -> {
            stepCalls.add(item);
            int remaining = slicesLeft.merge(item, -1, Integer::sum);
            return remaining <= 0;
        };

        // maxProcessed/maxInspected (16/64) are both far larger than the 1 queued item, so if this
        // were a bug like plain drain() with a same-queue re-add, the not-done item would simply be
        // polled again and again until it finished -- all inside this one call.
        int processed = SmoothSlopesListener.drainWithDeferredResume(queue, 16, 64,
                new TickWriteBudget(16), () -> 0, always -> true, step,
                item -> { throw new AssertionError("nothing should be deferred here"); });

        assertEquals(1, stepCalls.size(), "a not-done item must be stepped at most once per call, never re-polled in the same call");
        assertEquals(1, processed, "the item IS counted as processed this call, even though its own work isn't finished");
        assertEquals(List.of(1), new ArrayList<>(queue), "the unfinished item must requeue for a LATER call, not vanish");
    }

    @Test
    void repeatedLaterCallsEventuallyFinishAMultiSliceItem() {
        Deque<Integer> queue = new ArrayDeque<>(List.of(1));
        int[] slicesLeft = {5};
        List<Integer> stepCalls = new ArrayList<>();
        Function<Integer, Boolean> step = item -> {
            stepCalls.add(item);
            slicesLeft[0]--;
            return slicesLeft[0] <= 0;
        };

        int ticks = 0;
        while (!queue.isEmpty()) {
            SmoothSlopesListener.drainWithDeferredResume(queue, 16, 64,
                    new TickWriteBudget(16), () -> 0, always -> true, step,
                    item -> { throw new AssertionError("nothing should be deferred here"); });
            ticks++;
            if (ticks > 100) {
                throw new AssertionError("never finished");
            }
        }
        assertEquals(5, ticks, "exactly one slice of this single pending item's work per tick");
        assertEquals(5, stepCalls.size());
    }

    @Test
    void independentItemsEachResumeAtTheirOwnPaceWithoutStarvingOrDroppingEachOther() {
        Deque<Integer> queue = new ArrayDeque<>(List.of(1, 2, 3));
        Map<Integer, Integer> slicesLeft = new HashMap<>(Map.of(1, 1, 2, 3, 3, 2));
        List<Integer> finishedInOrder = new ArrayList<>();
        Function<Integer, Boolean> step = item -> {
            int remaining = slicesLeft.merge(item, -1, Integer::sum);
            boolean done = remaining <= 0;
            if (done) {
                finishedInOrder.add(item);
            }
            return done;
        };

        int ticks = 0;
        while (!queue.isEmpty()) {
            SmoothSlopesListener.drainWithDeferredResume(queue, 16, 64,
                    new TickWriteBudget(16), () -> 0, always -> true, step,
                    item -> { throw new AssertionError("nothing should be deferred here"); });
            ticks++;
            if (ticks > 100) {
                throw new AssertionError("never finished");
            }
        }
        assertEquals(List.of(1, 3, 2), finishedInOrder, "1 finishes after its only slice, 3 after its 2nd, 2 after its 3rd");
        assertEquals(3, ticks, "bounded by the slowest item's own slice count");
    }
}
