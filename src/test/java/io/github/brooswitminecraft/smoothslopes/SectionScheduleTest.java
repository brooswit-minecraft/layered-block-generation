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

    @Test void backgroundFinishesSurfaceLanesFirstButPlayerDistanceAlwaysWins() {
        SectionSchedule work = new SectionSchedule();
        var deep = section(0,-3,0);
        var surface = section(5,4,5);
        var otherSurface = section(6,4,5);
        work.addNew(deep,false);
        work.addNew(surface,true);
        work.addNew(otherSurface,true);
        assertEquals(surface, work.poll(), "background starts a surface lane before deep work");
        work.surfaceComplete(surface);
        work.add(surface);
        assertEquals(otherSurface, work.poll(), "another surface lane beats the first lane's caves");
        work.add(otherSurface);
        work.prioritize(List.of(deep));
        assertEquals(deep, work.poll(), "a player's nearby cave always beats distant surface lanes");
    }

    @Test void unfinishedEqualPrioritySectionCompletesBeforeOtherBackgroundWork() {
        SectionSchedule work = new SectionSchedule();
        var first = section(12,2,6);
        var second = section(0,0,0);
        work.add(first); work.add(second);
        assertEquals(first, work.poll());
        work.add(first); // unfinished at tick end
        assertEquals(first, work.poll());
        work.finish(first);
        assertEquals(second, work.poll());
        work.finish(second);
        assertTrue(work.isEmpty());
    }

    @Test void repeatedlyBlockedBackgroundSectionsYieldEqualPriorityOrder() {
        SectionSchedule work = new SectionSchedule();
        for (int i = 0; i < 80; i++) work.add(section(i,0,0));
        var ready = section(80,0,0);
        work.add(ready);
        boolean reached = false;
        for (int tick = 0; tick < 8 && !reached; tick++) {
            work.advance(tick);
            for (int n = 0; n < 16; n++) {
                var selected = work.poll();
                if (selected == null) break;
                if (selected.equals(ready)) {
                    reached = true;
                    work.finish(selected);
                    break;
                }
                work.retryAt(selected, tick + 4);
            }
        }
        assertTrue(reached, "80 repeatedly blocked peers must not monopolize the 16-per-tick drain");
    }

    @Test void backgroundBlockedSurfaceRetriesCannotStarveReadyCaveRetry() {
        SectionSchedule work = new SectionSchedule();
        for (int i = 0; i < 40; i++) {
            var surface = section(i,4,0);
            work.addNew(surface,true);
            assertEquals(surface, work.poll());
            work.retryAt(surface, 4);
        }
        var cave = section(100,-2,0);
        work.addNew(cave,false);
        assertEquals(cave, work.poll());
        work.retryAt(cave,4);
        for (int i = 200; i < 300; i++) work.add(section(i,0,0));
        boolean reached = false;
        for (int tick=4; tick<12 && !reached; tick++) {
            work.advance(tick);
            for (int n=0; n<SectionSchedule.MAX_VISITS; n++) {
                var next = work.poll();
                if (next == null) break;
                if (next.equals(cave)) { reached=true; work.finish(next); break; }
                if (next.y()==4) work.retryAt(next,tick+4);
                else work.finish(next);
            }
        }
        assertTrue(reached,"permanently unready surface edges cannot monopolize cave retry slots");
    }

    @Test void progressingRetryRetainsItsBoundedRetryLaneUntilComplete() {
        SectionSchedule work = new SectionSchedule();
        var resumed = section(0,0,0);
        work.add(resumed);
        assertEquals(resumed, work.poll());
        work.retryAt(resumed, 4);
        for (int i = 100; i < 300; i++) work.add(section(i,0,0));
        work.advance(4);
        assertEquals(resumed, work.poll());
        // The released section wrote a slice but did not finish. This used to put it
        // behind all 200 fresh sections, including on the next tick.
        work.add(resumed);
        work.advance(5);
        assertEquals(resumed, work.poll());
        work.add(resumed);
        work.advance(6);
        assertEquals(resumed, work.poll());
        work.finish(resumed);
        assertEquals(section(100,0,0), work.poll());
    }

    @Test void retryDoesNotWaitBehindFreshBacklogButCannotMonopolizeIt() {
        SectionSchedule work = new SectionSchedule();
        for (int i = 0; i < 12; i++) {
            var retry = section(i,0,0);
            work.add(retry);
            assertEquals(retry, work.poll());
            work.retryAt(retry, 4);
        }
        for (int i = 100; i < 300; i++) work.add(section(i,0,0));
        work.advance(4);
        for (int i = 0; i < 8; i++) assertTrue(work.poll().x() < 12);
        assertEquals(section(100,0,0), work.poll(), "fresh work retains half the budget");
        work.advance(5);
        assertTrue(work.poll().x() < 12, "remaining due retry runs next tick, not after 200 fresh sections");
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
