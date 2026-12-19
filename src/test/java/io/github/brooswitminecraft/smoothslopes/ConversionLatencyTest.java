package io.github.brooswitminecraft.smoothslopes;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConversionLatencyTest {
    private static final long MS = 1_000_000L;

    @Test
    void routeTimingsStartAtFullAndSplitFirstLayerFromStable() {
        ConversionLatency latency = new ConversionLatency(0);
        latency.queued(1L, 0);
        latency.notStarted(1L, ConversionLatency.NotStarted.OWN_CHUNK_NOT_FULL);
        latency.fullSeen(1L, 100 * MS);
        latency.notStarted(1L, ConversionLatency.NotStarted.STRUCTURE_REFERENCE_NOT_LOADED);
        latency.started(1L, 150 * MS);
        latency.write(1L, 64, 400 * MS, MS);
        latency.write(1L, 64, 900 * MS, MS);
        latency.surfaceDone(1L, 1000 * MS);
        latency.done(1L, 3000 * MS);

        Map<String, String> v = latency.values(3000 * MS);
        assertEquals("100.0", v.get("queued_to_full_ms_p50"));
        assertEquals("300.0", v.get("full_to_first_layer_ms_p50"), "first write 400 ms minus FULL at 100 ms");
        assertEquals("2900.0", v.get("full_to_stable_ms_p50"));
        assertEquals("150.0", v.get("wait_to_start_ms_p50"));
        assertEquals("850.0", v.get("surface_ms_p50"));
        assertEquals("2000.0", v.get("underground_ms_p50"));
        assertEquals("2", v.get("writes_per_chunk_p50"));
        assertEquals("1", v.get("retry_own_not_full"));
        assertEquals("1", v.get("retry_structure_not_loaded"));
        assertEquals("1", v.get("chunks_with_layers"));
        assertEquals("0", v.get("in_flight"));
    }

    @Test
    void aFullChunkDelayedBeforeItsFirstVisitCountsThatWaitAfterFull() {
        // Review on PR #8: FULL used to be stamped only when the queue first visited the chunk, so
        // a backlog in front of an already-FULL chunk looked like generation time.
        ConversionLatency latency = new ConversionLatency(0);
        latency.queued(5L, 0);
        latency.observeFull(128, chunk -> false, 50 * MS); // not FULL yet
        latency.observeFull(128, chunk -> chunk == 5L, 100 * MS); // FULL, but the queue has not reached it
        latency.fullSeen(5L, 5000 * MS); // first queue visit, 4.9 s later
        latency.started(5L, 5000 * MS);
        latency.write(5L, 64, 6000 * MS, MS);
        latency.surfaceDone(5L, 6500 * MS);
        latency.done(5L, 7000 * MS);

        Map<String, String> v = latency.values(7000 * MS);
        assertEquals("100.0", v.get("queued_to_full_ms_p50"), "generation, not the queue wait");
        assertEquals("4900.0", v.get("full_to_first_visit_ms_p50"));
        assertEquals("5900.0", v.get("full_to_first_layer_ms_p50"), "includes the wait behind the queue");
        assertEquals("6000.0", v.get("queued_to_first_layer_ms_p50"));
        assertEquals("6900.0", v.get("full_to_stable_ms_p50"));
        assertEquals("0", v.get("full_from_visit_only"));
        assertTrue(latency.findings().contains("queue-wait-after-full"));
        assertFalse(latency.findings().contains("waiting-for-chunk-readiness"));
    }

    @Test
    void aFullTimeOnlyFromTheQueueVisitIsCountedAsSuch() {
        ConversionLatency latency = new ConversionLatency(0);
        latency.queued(6L, 0);
        latency.fullSeen(6L, 300 * MS);
        latency.started(6L, 300 * MS);
        latency.done(6L, 400 * MS);
        Map<String, String> v = latency.values(400 * MS);
        assertEquals("1", v.get("full_from_visit_only"));
        assertEquals("300.0", v.get("queued_to_full_ms_p50"));
        assertEquals("0.0", v.get("full_to_first_visit_ms_p50"));
    }

    @Test
    void observingFullChecksAtMostTheLimitAndKeepsTheRestForLater() {
        ConversionLatency latency = new ConversionLatency(0);
        for (long chunk = 1; chunk <= 5; chunk++) {
            latency.queued(chunk, 0);
        }
        List<Long> checked = new java.util.ArrayList<>();
        latency.observeFull(2, chunk -> {
            checked.add(chunk);
            return chunk == 1L;
        }, 10 * MS);
        assertEquals(List.of(1L, 2L), checked);
        checked.clear();
        latency.observeFull(10, chunk -> {
            checked.add(chunk);
            return true;
        }, 20 * MS);
        assertEquals(List.of(3L, 4L, 5L, 2L), checked, "chunk 1 is already FULL; chunk 2 went to the back");
        checked.clear();
        latency.done(3L, 30 * MS); // finished chunks drop out
        latency.observeFull(10, chunk -> {
            checked.add(chunk);
            return true;
        }, 40 * MS);
        assertEquals(List.of(), checked);
    }

    @Test
    void aChunkThatNeverWritesHasNoFirstLayerSample() {
        ConversionLatency latency = new ConversionLatency(0);
        latency.queued(7L, 0);
        latency.fullSeen(7L, 10 * MS);
        latency.started(7L, 10 * MS);
        latency.done(7L, 20 * MS);
        Map<String, String> v = latency.values(20 * MS);
        assertEquals("0", v.get("chunks_with_layers"));
        assertEquals("10.0", v.get("full_to_stable_ms_p50"));
    }

    @Test
    void smoothingTurnedOffCountsAsSkippedNotDone() {
        ConversionLatency latency = new ConversionLatency(0);
        latency.queued(3L, 0);
        latency.done(3L, 5 * MS);
        Map<String, String> v = latency.values(5 * MS);
        assertEquals("1", v.get("skipped"));
        assertEquals("0", v.get("done"));
    }

    @Test
    void inFlightReportsNotStartedAndOldest() {
        ConversionLatency latency = new ConversionLatency(0);
        latency.queued(1L, 0);
        latency.queued(2L, 2000 * MS);
        latency.started(2L, 2100 * MS);
        Map<String, String> v = latency.values(5000 * MS);
        assertEquals("2", v.get("in_flight"));
        assertEquals("1", v.get("in_flight_not_started"));
        assertEquals("5.0", v.get("oldest_in_flight_s"));
        assertEquals("0.5", v.get("arrival_per_s"));
    }

    @Test
    void aLoadDuringOurWriteOrASlowWriteFlagsSynchronousLoads() {
        ConversionLatency latency = new ConversionLatency(0);
        latency.write(1L, 64, MS, MS);
        assertFalse(latency.findings().contains("sync-loads-in-writes"));
        latency.loadDuringWrite();
        assertTrue(latency.findings().contains("sync-loads-in-writes"));

        ConversionLatency slow = new ConversionLatency(0);
        slow.write(1L, 64, 0, ConversionLatency.SLOW_WRITE_NANOS);
        assertEquals("1", slow.values(0).get("slow_writes"));
        assertTrue(slow.findings().contains("sync-loads-in-writes"));
    }

    @Test
    void longTicksThatSmoothingBarelyUsedPointOutsideSmoothing() {
        ConversionLatency latency = new ConversionLatency(0);
        long t = 0;
        for (int i = 0; i < 20; i++) {
            latency.tickStarted(t);
            latency.tickEnded(t, t + MS, 0, 0, false, false);
            t += 500 * MS; // every tick took 500 ms, our handler 1 ms of it
        }
        latency.tickStarted(t);
        Map<String, String> v = latency.values(t);
        assertEquals("500.0", v.get("tick_gap_ms_p95"));
        assertTrue(latency.findings().contains("server-stall-outside-smoothing"), latency.findings().toString());
    }

    @Test
    void longTicksSpentInOurHandlerAreNotBlamedElsewhere() {
        ConversionLatency latency = new ConversionLatency(0);
        long t = 0;
        for (int i = 0; i < 20; i++) {
            latency.tickStarted(t);
            latency.tickEnded(t, t + 400 * MS, 0, 0, false, false);
            t += 500 * MS;
        }
        latency.tickStarted(t);
        assertFalse(latency.findings().contains("server-stall-outside-smoothing"), latency.findings().toString());
    }

    @Test
    void theBudgetRunningOutOnMostBusyTicksIsABacklog() {
        ConversionLatency latency = new ConversionLatency(0);
        for (int i = 0; i < 10; i++) {
            latency.tickEnded(0, MS, 30, 0, true, i < 8);
        }
        latency.tickEnded(0, MS, 0, 0, false, false); // an idle tick does not count against the share
        assertEquals(List.of("write-budget-backlog"), latency.findings());
        assertEquals("30", latency.values(0).get("max_queue"));
    }

    @Test
    void waitingLongerToStartThanToConvertPointsAtReadiness() {
        ConversionLatency latency = new ConversionLatency(0);
        latency.queued(1L, 0);
        latency.fullSeen(1L, 5000 * MS);
        latency.started(1L, 5000 * MS);
        latency.surfaceDone(1L, 5100 * MS);
        latency.done(1L, 5200 * MS);
        assertTrue(latency.findings().contains("waiting-for-chunk-readiness"));
    }

    @Test
    void nothingMeasuredMeansNoFinding() {
        assertEquals(List.of("none"), new ConversionLatency(0).findings());
    }

    @Test
    void writesToAChunkNotBeingTrackedStillCount() {
        ConversionLatency latency = new ConversionLatency(0);
        latency.write(99L, 64, MS, 2 * MS);
        Map<String, String> v = latency.values(MS);
        assertEquals("1", v.get("writes"));
        assertEquals("2.0", v.get("write_max_ms"));
    }

    @Test
    void rawIsOneLineOfKeyValuePairs() {
        String raw = new ConversionLatency(0).raw(0);
        assertFalse(raw.contains("\n"));
        assertTrue(raw.startsWith("window_s=0.0 queued=0 "), raw);
        assertTrue(raw.endsWith(" findings=none"), raw);
    }

    @Test
    void samplesKeepOnlyTheNewestAndUseNearestRank() {
        ConversionLatency.Samples samples = new ConversionLatency.Samples(3);
        samples.add(100);
        samples.add(1);
        samples.add(2);
        samples.add(3); // pushes out 100
        assertEquals(3, samples.size());
        assertEquals(3, samples.percentile(100));
        assertEquals(2, samples.percentile(50));
        assertEquals(6, samples.sum());
        assertEquals(0, new ConversionLatency.Samples(4).percentile(50));
    }

    @Test
    void trackingIsBoundedAndTheRestIsCountedAsUntracked() {
        ConversionLatency latency = new ConversionLatency(0);
        for (long chunk = 0; chunk <= ConversionLatency.IN_FLIGHT_LIMIT; chunk++) {
            latency.queued(chunk, 0);
        }
        assertEquals(ConversionLatency.IN_FLIGHT_LIMIT, latency.inFlightCount());
        assertEquals("1", latency.values(0).get("untracked"));
    }

    @Test
    void deepCoverageCountsOnlyWritesAndTransitionsBelowTheDeepLine() {
        ConversionLatency latency = new ConversionLatency(0);
        latency.queued(1L, 0);
        latency.queued(2L, 0);
        latency.write(1L, 70, MS, MS);
        latency.write(1L, ConversionLatency.DEEP_Y, 2 * MS, MS); // exactly on the line: not deep
        latency.write(2L, -169, 3 * MS, MS);
        latency.write(2L, -100, 4 * MS, MS);
        latency.ownColumnScanned(1L, 3, 0);
        latency.ownColumnScanned(2L, 5, 2);

        Map<String, String> v = latency.values(5 * MS);
        assertEquals("2", v.get("deep_writes"));
        assertEquals("1", v.get("chunks_with_deep_writes"));
        assertEquals("-169", v.get("min_write_y"));
        assertEquals("8", v.get("transitions_found"));
        assertEquals("2", v.get("deep_transitions_found"));
        assertEquals("1", v.get("chunks_with_deep_transitions"));
        assertEquals("-64", v.get("deep_below_y"));
    }

    @Test
    void noWritesReportsNoMinimumWriteHeight() {
        assertEquals("none", new ConversionLatency(0).values(MS).get("min_write_y"));
    }

    @Test
    void unresolvedReferencesAreSplitByWhatTheStartChunkOffers() {
        ConversionLatency latency = new ConversionLatency(0);
        latency.unresolvedReference(ConversionLatency.UnresolvedReference.NO_HOLDER);
        latency.unresolvedReference(ConversionLatency.UnresolvedReference.NO_HOLDER);
        latency.unresolvedReference(ConversionLatency.UnresolvedReference.STARTS_READABLE);
        latency.unresolvedReference(ConversionLatency.UnresolvedReference.STARTS_NOT_READABLE);

        Map<String, String> v = latency.values(MS);
        assertEquals("2", v.get("unresolved_ref_no_holder"));
        assertEquals("1", v.get("unresolved_ref_starts_readable"));
        assertEquals("1", v.get("unresolved_ref_starts_not_readable"));
    }

    @Test
    void theUndergroundTimeSplitsIntoCaveScanAndInteriorWrites() {
        ConversionLatency latency = new ConversionLatency(0);
        latency.queued(1L, 0);
        latency.started(1L, 100 * MS);
        latency.visited(1L);
        latency.surfaceDone(1L, 100 * MS);
        latency.visited(1L);
        latency.haloDone(1L, 3100 * MS);
        latency.visited(1L);
        latency.done(1L, 4100 * MS);
        latency.worldMinY(-64);

        Map<String, String> v = latency.values(5000 * MS);
        assertEquals("3000.0", v.get("halo_scan_ms_p50"));
        assertEquals("1000.0", v.get("interior_ms_p50"));
        assertEquals("4000.0", v.get("underground_ms_p50"));
        assertEquals("3", v.get("visits_per_chunk_p50"));
        assertEquals("-64", v.get("world_min_y"));
    }

    @Test
    void deepOutcomesAreCountedWithTheirFirstPositions() {
        ConversionLatency latency = new ConversionLatency(0);
        latency.deepTransitionFound(10, -120, 20);
        latency.deepOutcome(ConversionLatency.DeepOutcome.WAITING_ON_NEIGHBOUR, 10, -120, 20);
        latency.deepOutcome(ConversionLatency.DeepOutcome.WAITING_ON_NEIGHBOUR, 10, -120, 20);
        latency.deepOutcome(ConversionLatency.DeepOutcome.WRITTEN, 10, -120, 20);
        latency.deepOutcome(ConversionLatency.DeepOutcome.NOT_LAYERABLE, 11, -200, 20);

        Map<String, String> v = latency.values(MS);
        assertEquals("2", v.get("deep_waiting_on_neighbour"));
        assertEquals("1", v.get("deep_written"));
        assertEquals("1", v.get("deep_not_layerable"));
        assertEquals("0", v.get("deep_write_did_not_stick"));
        assertEquals("10,-120,20", v.get("deep_transition_examples"));
        assertEquals("10,-120,20", v.get("deep_write_examples"));
    }

    @Test
    void noDeepTransitionsReadsAsNone() {
        Map<String, String> v = new ConversionLatency(0).values(MS);
        assertEquals("none", v.get("deep_transition_examples"));
        assertEquals("none", v.get("deep_write_examples"));
        assertEquals("0", v.get("deep_written"));
    }

    @Test
    void chunkLinesListFinishedAndOpenChunksWithTheirCoordinates() {
        ConversionLatency latency = new ConversionLatency(1000 * MS);
        long finished = (3L & 0xFFFFFFFFL) | ((-2L & 0xFFFFFFFFL) << 32);
        long started = (5L & 0xFFFFFFFFL) | ((7L & 0xFFFFFFFFL) << 32);
        long waiting = 9L;
        latency.queued(finished, 1000 * MS);
        latency.fullSeen(finished, 1100 * MS);
        latency.started(finished, 1100 * MS);
        latency.write(finished, -100, 1400 * MS, MS);
        latency.done(finished, 2000 * MS);
        latency.queued(started, 1000 * MS);
        latency.fullSeen(started, 1200 * MS);
        latency.started(started, 1200 * MS);
        latency.queued(waiting, 1000 * MS);

        assertEquals(List.of("done 3 -2 100 300 900 1000", "open 9 0 waiting -", "open 5 7 started 200"),
                latency.chunkLines());
    }

    @Test
    void aFinishedChunkThatWroteNothingHasNoFirstLayerTime() {
        ConversionLatency latency = new ConversionLatency(0);
        latency.queued(1L, 0);
        latency.fullSeen(1L, 10 * MS);
        latency.started(1L, 10 * MS);
        latency.done(1L, 50 * MS);
        assertEquals(List.of("done 1 0 10 - 40 50"), latency.chunkLines());
    }

    @Test
    void theWatchedControlReportsItsOutcomeAndWhetherItsChunkFinished() {
        ConversionLatency latency = new ConversionLatency(0);
        assertFalse(latency.values(0).containsKey("watch_outcome"), "nothing reported until a position is watched");
        latency.watch(4378, -225, 71);
        long chunk = (273L & 0xFFFFFFFFL) | ((4L & 0xFFFFFFFFL) << 32);
        Map<String, String> before = latency.values(0);
        assertEquals("4378,-225,71", before.get("watch_pos"));
        assertEquals("none", before.get("watch_outcome"));
        assertEquals("not_seen", before.get("watch_chunk"));

        latency.queued(chunk, 0);
        latency.started(chunk, 0);
        latency.deepOutcome(ConversionLatency.DeepOutcome.WAITING_ON_BUDGET, 4378, -225, 71);
        latency.deepOutcome(ConversionLatency.DeepOutcome.WRITTEN, 4378, -224, 71);
        assertEquals("waiting_on_budget", latency.values(0).get("watch_outcome"), "a neighbouring write is not the control");
        assertEquals("in_flight", latency.values(0).get("watch_chunk"));

        latency.deepOutcome(ConversionLatency.DeepOutcome.WRITTEN, 4378, -225, 71);
        latency.deepOutcome(ConversionLatency.DeepOutcome.UNCHANGED, 4378, -225, 71);
        latency.done(chunk, 0);
        assertEquals("written", latency.values(0).get("watch_outcome"), "written once stays written");
        assertEquals("done", latency.values(0).get("watch_chunk"));
    }
}
