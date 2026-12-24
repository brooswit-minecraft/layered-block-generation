package io.github.brooswitminecraft.smoothslopes;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SectionScheduleTest {
    private static SectionSchedule.Section section(int x, int y, int z) {
        return new SectionSchedule.Section(x,y,z);
    }

    @Test void nearestVerticalAndHorizontalWorkBeatsGenerationOrder() {
        SectionSchedule work = new SectionSchedule();
        var far = section(9,4,9);
        var underground = section(0,-3,0);
        var surface = section(0,4,0);
        var near = section(1,4,0);
        for (var s : List.of(far, underground, near, surface, surface)) work.add(s);
        work.prioritize(List.of(surface));
        assertEquals(surface, work.poll());
        assertEquals(near, work.poll());
        assertEquals(underground, work.poll());
        assertEquals(far, work.poll());
        assertNull(work.poll());
    }

    @Test void movedPlayersReprioritizeExistingBacklogAndResumeNearest() {
        SectionSchedule work = new SectionSchedule();
        var high = section(-2,8,-2);
        var low = section(-2,-4,-2);
        var otherPlayer = section(100,3,100);
        work.prioritize(List.of(high));
        for (var s : List.of(low, high, otherPlayer)) work.add(s);
        assertEquals(high, work.poll());
        // Simulates unfinished work after one tick, now player has descended.
        work.add(high);
        work.prioritize(List.of(low, otherPlayer));
        assertEquals(low, work.poll());
        assertEquals(otherPlayer, work.poll());
        assertEquals(high, work.poll());
        assertTrue(work.isEmpty());
    }

    @Test void blockedNearSectionsYieldAndRecoverPriorityWhenReady() {
        SectionSchedule work = new SectionSchedule();
        var near = section(0,0,0);
        var far = section(4,0,0);
        work.prioritize(List.of(near));
        work.add(near); work.add(far);
        assertEquals(near, work.poll());
        work.retryAt(near, 4);
        work.advance(1);
        assertEquals(far, work.poll());
        assertNull(work.poll());
        assertFalse(work.isEmpty(), "blocked work must remain queued");
        work.advance(4);
        assertEquals(near, work.poll());
        assertTrue(work.isEmpty());
    }

    @Test void localCaveMatchingUsesPhysicalDepthNotUnrelatedOrdinal() {
        var floor = new UndergroundTransitionScan.Transition(false, -17);
        var neighboringFloor = new UndergroundTransitionScan.Transition(false, -16);
        var extraFarFloor = new UndergroundTransitionScan.Transition(false, 21);
        var closeWrongKind = new UndergroundTransitionScan.Transition(true, -17);
        var unrelated = new UndergroundTransitionScan.Transition(false, -22);
        assertEquals(-15, CaveTransitionMath.nearestOriented(List.of(extraFarFloor, closeWrongKind, neighboringFloor),
                floor.ceiling(), floor.topSolidY()));
        assertNull(CaveTransitionMath.nearestOriented(List.of(extraFarFloor, closeWrongKind, unrelated),
                floor.ceiling(), floor.topSolidY()));
    }
}
