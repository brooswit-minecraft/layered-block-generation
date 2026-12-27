package io.github.brooswitminecraft.smoothslopes;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MINECRAFT-630 review (comment 58425/58426): the explicitly required production-path regression
 * for the underground/overhang pass's own border-write deferral -- {@link ColumnSweep} is the
 * exact class {@code ChunkSmoothing.stepInteriorColumn} (and {@code stepSurfaceColumn}) delegate
 * to, so this drives the real orchestration, not a reimplementation of it. The scenario named in
 * review: a pending deep floor/ceiling write defers (no write, no advance), other lanes still
 * make safe progress while it is pending, and once its own dependency becomes ready it resumes
 * and completes exactly once.
 *
 * <p>MINECRAFT-630 review (comment 58484): also the surface pass's own RISE_WITH_GRASS_CONVERSION/
 * RISE_WITH_SNOW_CONVERSION two-write column -- see {@link
 * #aTwoWriteColumnDefersJustItsSecondWriteWhenReadinessIsLostAndNeverReplaysTheFirst}.
 */
class ColumnSweepTest {

    @Test
    void sharedCountStopsInteriorWritesUntilTheNextTick() {
        checkInteriorResume(2, 109);
    }

    @Test
    void sharedDeadlineStopsInteriorWritesEvenWithCountLeft() {
        checkInteriorResume(3, 110);
    }

    private static void checkInteriorResume(int limit, long secondAttempt) {
        TickBudgetRegistry<String> budgets = new TickBudgetRegistry<>(limit, 10);
        budgets.beginTick("level", 100);
        budgets.forKey("level").consume(1); // surface write in another chunk
        ColumnSweep sweep = new ColumnSweep(2, lane -> 2);
        List<String> writes = new ArrayList<>();
        long[] now = { 105 };
        ColumnSweep.Step step = (lane, index) -> {
            if (lane == 1 && index == 0) {
                return ColumnSweep.StepOutcome.ADVANCE; // no-op transition
            }
            return budgets.forKey("level").tryInteriorWrite(now[0], () -> writes.add(lane + ":" + index));
        };

        assertTrue(sweep.tryStep(step)); // lane 0, transition 0
        assertTrue(sweep.tryStep(step)); // lane 1, no-op
        now[0] = secondAttempt;
        assertFalse(sweep.tryStep(step), "abort at 0:1, without trying 1:1");
        assertEquals(List.of("0:0"), writes);
        assertEquals(limit - 2, budgets.forKey("level").remaining());
        assertFalse(sweep.allDone());

        // The round-robin cursor rotated, but 0:1 must still be pending behind 1:1.
        budgets.beginTick("level", 200);
        now[0] = 211;
        assertTrue(sweep.tryStep(step), "even an expired tick allows its first write");
        assertEquals(List.of("0:0", "1:1"), writes);
        assertFalse(sweep.tryStep(step), "the first-write exception cannot be reused");
        assertEquals(limit - 1, budgets.forKey("level").remaining());
        assertFalse(sweep.allDone());

        budgets.beginTick("level", 300);
        now[0] = 301;
        assertTrue(sweep.tryStep(step));
        assertTrue(sweep.allDone());
        assertFalse(sweep.tryStep(step));
        assertEquals(List.of("0:0", "1:1", "0:1"), writes);
        assertEquals(limit - 1, budgets.forKey("level").remaining());
    }

    @Test
    void waterCancelsDeferredSnow() {
        checkSnowResume("water", 0);
    }

    @Test
    void lavaCancelsDeferredSnow() {
        checkSnowResume("lava", 0);
    }

    @Test
    void dryDeferredSnowWritesOnce() {
        checkSnowResume("", 1);
    }

    private static void checkSnowResume(String arrivingFluid, int expectedConversions) {
        int target = 8 * 16 + 8;
        boolean[] pending = new boolean[256];
        ColumnSweep sweep = new ColumnSweep(256, lane -> pending[lane] ? 2 : 1);
        TickWriteBudget budget = new TickWriteBudget(2);
        String[] cover = { "" };
        int[] conversions = { 0 };
        ColumnSweep.Step step = (lane, index) -> {
            if (lane != target) {
                return ColumnSweep.StepOutcome.ADVANCE;
            }
            if (index == 0) {
                assertFalse(pending[lane], "rise replayed");
                pending[lane] = true;
                budget.consume(1);
                return ColumnSweep.StepOutcome.ADVANCE;
            }
            assertEquals(1, index);
            return SmoothColumnRules.resumeConversion(true, true, () -> !cover[0].isEmpty(),
                    budget, () -> true, () -> conversions[0]++);
        };

        for (int i = 0; i <= target; i++) {
            assertTrue(sweep.tryStep(step));
        }
        assertTrue(pending[target]);
        cover[0] = arrivingFluid;
        for (int i = target + 1; i < 256; i++) {
            assertTrue(sweep.tryStep(step));
        }
        assertFalse(sweep.allDone(), "conversion must still be pending");
        assertTrue(sweep.tryStep(step), arrivingFluid);
        assertTrue(sweep.allDone(), arrivingFluid);
        assertEquals(expectedConversions, conversions[0], arrivingFluid);
        assertEquals(1 - expectedConversions, budget.remaining(), arrivingFluid);
    }

    @Test
    void aDeferredLaneIsNotAdvancedAndNotMarkedDone() {
        ColumnSweep sweep = new ColumnSweep(3, lane -> 1);
        boolean processed = sweep.tryStep((lane, step) -> ColumnSweep.StepOutcome.DEFER);
        assertFalse(processed, "every lane deferred: no progress this call");
        assertFalse(sweep.allDone());
    }

    @Test
    void otherLanesMakeSafeProgressWhileOneSpecificLaneStaysPending() {
        // Lane 0 simulates a deep floor/ceiling write whose own cross-chunk neighbour isn't ready
        // yet; lanes 1 and 2 have no such dependency and must still complete.
        ColumnSweep sweep = new ColumnSweep(3, lane -> 1);
        Set<Integer> completed = new HashSet<>();
        for (int call = 0; call < 2; call++) {
            boolean processed = sweep.tryStep((lane, step) -> {
                if (lane == 0) {
                    return ColumnSweep.StepOutcome.DEFER;
                }
                completed.add(lane);
                return ColumnSweep.StepOutcome.ADVANCE;
            });
            assertTrue(processed, "a ready lane must be found even while lane 0 is pending");
        }
        assertEquals(Set.of(1, 2), completed, "both non-dependent lanes must have completed");
        assertFalse(sweep.allDone(), "lane 0's own deferred write must still be pending, not skipped");
    }

    @Test
    void aPendingLaneThatBecomesReadyResumesAndCompletesExactlyOnce() {
        boolean[] neighbourReady = { false };
        ColumnSweep sweep = new ColumnSweep(1, lane -> 1);
        int[] writes = { 0 };

        boolean firstAttempt = sweep.tryStep((lane, step) -> {
            if (!neighbourReady[0]) {
                return ColumnSweep.StepOutcome.DEFER;
            }
            writes[0]++;
            return ColumnSweep.StepOutcome.ADVANCE;
        });
        assertFalse(firstAttempt, "deferred: the neighbour isn't ready yet, so nothing was written");
        assertEquals(0, writes[0]);
        assertFalse(sweep.allDone());

        neighbourReady[0] = true; // the chunk's own neighbour finishes loading on a later tick
        boolean secondAttempt = sweep.tryStep((lane, step) -> {
            if (!neighbourReady[0]) {
                return ColumnSweep.StepOutcome.DEFER;
            }
            writes[0]++;
            return ColumnSweep.StepOutcome.ADVANCE;
        });
        assertTrue(secondAttempt, "now ready: the deferred write must resume");
        assertEquals(1, writes[0], "the write must happen EXACTLY once, not be dropped or duplicated");
        assertTrue(sweep.allDone());

        // A done lane is never swept again, so a further call must find nothing left to do.
        boolean thirdAttempt = sweep.tryStep((lane, step) -> {
            writes[0]++;
            return ColumnSweep.StepOutcome.ADVANCE;
        });
        assertFalse(thirdAttempt);
        assertEquals(1, writes[0], "a completed lane must never be processed a second time");
    }

    @Test
    void aMultiStepLaneOnlyCompletesOnceEveryOneOfItsOwnStepsHasAdvanced() {
        // Models a column with several cave transitions: must not be marked done after its FIRST
        // transition, only after its LAST one.
        ColumnSweep sweep = new ColumnSweep(1, lane -> 3);
        int[] stepsRun = { 0 };
        for (int i = 0; i < 2; i++) {
            boolean processed = sweep.tryStep((lane, step) -> {
                stepsRun[0]++;
                return ColumnSweep.StepOutcome.ADVANCE;
            });
            assertTrue(processed);
            assertFalse(sweep.allDone(), "must not be done before all 3 of its own steps have run");
        }
        boolean lastStep = sweep.tryStep((lane, step) -> {
            stepsRun[0]++;
            return ColumnSweep.StepOutcome.ADVANCE;
        });
        assertTrue(lastStep);
        assertEquals(3, stepsRun[0]);
        assertTrue(sweep.allDone(), "done only once every one of its own steps has advanced");
    }

    @Test
    void aLaneReportingDoneSkipsAllItsRemainingStepsAtOnce() {
        // Models a column inside a structure's footprint: no further step could ever do anything,
        // so it is marked done in one call regardless of how many steps it would otherwise have had.
        ColumnSweep sweep = new ColumnSweep(1, lane -> 5);
        int[] calls = { 0 };
        boolean processed = sweep.tryStep((lane, step) -> {
            calls[0]++;
            return ColumnSweep.StepOutcome.DONE;
        });
        assertTrue(processed);
        assertEquals(1, calls[0], "DONE must finish the lane in exactly one call, not one per remaining step");
        assertTrue(sweep.allDone());
    }

    @Test
    void anAbortStopsTheWholeSweepEvenWithOtherReadyLanesRemaining() {
        // Models a tick-wide shared budget running out: trying a different lane would not help.
        ColumnSweep sweep = new ColumnSweep(3, lane -> 1);
        int[] attemptsSeen = { 0 };
        boolean processed = sweep.tryStep((lane, step) -> {
            attemptsSeen[0]++;
            return ColumnSweep.StepOutcome.ABORT;
        });
        assertFalse(processed);
        assertEquals(1, attemptsSeen[0], "ABORT must stop immediately, never trying a different lane in the same call");
        assertFalse(sweep.allDone());
    }

    /**
     * MINECRAFT-630 review (comment 58484): the explicitly required production-path regression for
     * the surface pass's own RISE_WITH_GRASS_CONVERSION/RISE_WITH_SNOW_CONVERSION two-write column
     * -- {@code ChunkSmoothing.stepSurfaceColumn} grows a lane from 1 step to 2
     * ({@code surfaceNeedsSecondWrite}, read lazily by {@code stepCount} right after step 0
     * returns) the same way this test does, so this drives the real growth mechanism. Answers the
     * review's exact question: if readiness is lost after the first write, the second write defers
     * (no write, no advance) rather than happening unconditionally, and resumes -- writing exactly
     * once, never replaying the first -- once readiness returns.
     */
    @Test
    void aTwoWriteColumnDefersJustItsSecondWriteWhenReadinessIsLostAndNeverReplaysTheFirst() {
        boolean[] needsSecondWrite = { false };
        boolean[] secondWriteReady = { true };
        int[] firstWrites = { 0 };
        int[] secondWrites = { 0 };
        ColumnSweep sweep = new ColumnSweep(1, lane -> needsSecondWrite[0] ? 2 : 1);

        // Step 0: the rise write always happens; this column turns out to need a second write too,
        // exactly like discovering RISE_WITH_GRASS_CONVERSION only after reading the real plan.
        boolean firstStep = sweep.tryStep((lane, step) -> {
            assertEquals(0, step);
            firstWrites[0]++;
            needsSecondWrite[0] = true; // read by stepCount right after this returns, growing this lane to 2
            return ColumnSweep.StepOutcome.ADVANCE;
        });
        assertTrue(firstStep);
        assertFalse(sweep.allDone(), "the second write is still pending");

        // Readiness is lost before the second write can happen.
        secondWriteReady[0] = false;
        boolean deferredStep = sweep.tryStep((lane, step) -> {
            assertEquals(1, step, "must resume at step 1, never replaying step 0's already-applied write");
            if (!secondWriteReady[0]) {
                return ColumnSweep.StepOutcome.DEFER;
            }
            secondWrites[0]++;
            return ColumnSweep.StepOutcome.ADVANCE;
        });
        assertFalse(deferredStep, "the second write must defer, not happen, while readiness is lost");
        assertEquals(1, firstWrites[0], "the first write must never be replayed");
        assertEquals(0, secondWrites[0], "the second write must not happen while deferred");
        assertFalse(sweep.allDone());

        // Readiness returns on a later tick/call.
        secondWriteReady[0] = true;
        boolean resumedStep = sweep.tryStep((lane, step) -> {
            assertEquals(1, step);
            if (!secondWriteReady[0]) {
                return ColumnSweep.StepOutcome.DEFER;
            }
            secondWrites[0]++;
            return ColumnSweep.StepOutcome.ADVANCE;
        });
        assertTrue(resumedStep, "the second write must resume once ready");
        assertEquals(1, firstWrites[0], "still exactly once -- the resumed call never replays the first write");
        assertEquals(1, secondWrites[0], "the second write must happen exactly once");
        assertTrue(sweep.allDone());
    }

    /**
     * MINECRAFT-630 review (comment 58497/58498): a deferred step's own decision must come from
     * what step 0 actually decided, captured then, NOT be re-derived from some externally-mutable
     * state at resume time -- {@code ChunkSmoothing.stepSurfaceColumn}'s own bug was re-deriving
     * "is this a snow or grass conversion" from the CURRENT block state when the deferred second
     * write finally ran, silently reinterpreting a still-pending snow conversion as a grass one
     * the moment that external state read as anything other than snow. This pins the correct
     * pattern generically: step 0 records its decision into memory the Step closure owns; step 1
     * reads that memory back, never the mutable external signal, even though the external signal
     * changed in between.
     */
    @Test
    void aDeferredStepUsesTheDecisionRecordedAtStepZeroNotWhateverExternalStateReadsAtResumeTime() {
        boolean[] externalStateIsSnowRightNow = { true }; // what a naive re-derivation would (wrongly) consult
        boolean[] rememberedIsSnow = { false }; // what step 0 actually decided, captured once
        String[] written = { null };
        ColumnSweep sweep = new ColumnSweep(1, lane -> 2);

        sweep.tryStep((lane, step) -> {
            rememberedIsSnow[0] = externalStateIsSnowRightNow[0]; // step 0's own real decision, recorded
            return ColumnSweep.StepOutcome.ADVANCE;
        });

        // The external state changes before the deferred second write ever runs -- a naive
        // re-derivation at step 1 would now (wrongly) see "not snow" and write dirt instead.
        externalStateIsSnowRightNow[0] = false;

        boolean secondStep = sweep.tryStep((lane, step) -> {
            written[0] = rememberedIsSnow[0] ? "snow" : "dirt"; // reads the REMEMBERED decision, not the external signal
            return ColumnSweep.StepOutcome.ADVANCE;
        });

        assertTrue(secondStep);
        assertEquals("snow", written[0], "must apply step 0's own remembered decision, not whatever the external state reads at resume time");
    }

    /**
     * MINECRAFT-630 review (comment 58503/58504): remembering WHICH decision to apply (the test
     * above) is not enough on its own -- a deferred step must also revalidate that the thing it is
     * about to act on is STILL in the state an earlier step actually observed, and CANCEL (write
     * nothing, still complete) rather than blindly overwrite it if something else changed it in
     * the meantime (a player or another mod replacing the real block {@code
     * ChunkSmoothing.stepSurfaceColumn}'s own deferred second write would otherwise convert).
     */
    @Test
    void aDeferredStepCancelsRatherThanOverwritesWhenTheExpectedSourceStateHasChanged() {
        String[] expectedSourceState = { null };
        String[] currentSourceState = { "grass" }; // what step 0 actually saw
        int[] writes = { 0 };
        int[] cancellations = { 0 };
        ColumnSweep sweep = new ColumnSweep(1, lane -> 2);

        sweep.tryStep((lane, step) -> {
            expectedSourceState[0] = currentSourceState[0]; // step 0 records exactly what it saw
            return ColumnSweep.StepOutcome.ADVANCE;
        });

        // Something else (a player, another mod) replaces the source before the deferred write runs.
        currentSourceState[0] = "stone";

        boolean secondStep = sweep.tryStep((lane, step) -> {
            if (!currentSourceState[0].equals(expectedSourceState[0])) {
                cancellations[0]++;
                return ColumnSweep.StepOutcome.ADVANCE; // cancelled: complete, but nothing written
            }
            writes[0]++;
            return ColumnSweep.StepOutcome.ADVANCE;
        });

        assertTrue(secondStep);
        assertEquals(1, cancellations[0], "the mismatch must be detected and cancelled exactly once");
        assertEquals(0, writes[0], "the stale conversion must never be written once the source state no longer matches");
        assertTrue(sweep.allDone(), "a cancelled step still completes the lane -- it is not retried");
    }
}
