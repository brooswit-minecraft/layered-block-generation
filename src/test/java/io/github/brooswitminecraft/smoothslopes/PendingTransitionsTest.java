package io.github.brooswitminecraft.smoothslopes;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.brooswitminecraft.smoothslopes.PendingTransitions.Pending;
import io.github.brooswitminecraft.smoothslopes.PendingTransitions.Phases;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PendingTransitionsTest {

    @Test
    void anEmptyLevelReportsNothingWaiting() {
        assertEquals("0 chunk(s) still smoothing (0 surface, 0 cave scan, 0 underground); "
                + "0 underground write(s) waiting for a neighbouring chunk, 0 at or below Y=0",
                PendingTransitions.report(new Phases(0, 0, 0), List.of(), 5));
    }

    @Test
    void countsDeepTransitionsAndListsTheLowestFirst() {
        List<Pending> pending = List.of(
                new Pending(10, 40, 3, false),
                new Pending(969, -180, 1055, false),
                new Pending(5, 0, 5, true),
                new Pending(7, -100, 7, true));
        String report = PendingTransitions.report(new Phases(1, 2, 3), pending, 2);
        assertTrue(report.startsWith("6 chunk(s) still smoothing (1 surface, 2 cave scan, 3 underground); "
                + "4 underground write(s) waiting for a neighbouring chunk, 3 at or below Y=0"), report);
        assertTrue(report.endsWith("; lowest: floor at 969 -180 1055, ceiling at 7 -100 7"), report);
    }

    @Test
    void theListIsCappedButTheCountsAreNot() {
        List<Pending> pending = List.of(
                new Pending(1, -10, 1, false), new Pending(2, -20, 2, false), new Pending(3, -30, 3, false));
        String report = PendingTransitions.report(new Phases(0, 0, 1), pending, 1);
        assertTrue(report.contains("3 underground write(s) waiting"), report);
        assertTrue(report.endsWith("; lowest: floor at 3 -30 3"), report);
    }
}
