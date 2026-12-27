package io.github.brooswitminecraft.smoothslopes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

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
}
