package io.github.brooswitminecraft.smoothslopes;

import io.github.brooswitminecraft.smoothslopes.UndergroundTransitionScan.Transition;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MINECRAFT-630 regressions pinned on current main: the underground pass reaches the full
 * dimension height (no 48-block depth cap, no 6-transition cap) and stays inside each dimension's
 * own build bounds, including nonstandard minimum heights, both very deep and above zero.
 */
class FullHeightRegressionTest {

    /** Every Y the scan asks about, so a test can prove it never probed out of bounds. */
    private static List<Transition> scanRecording(int startY, int minY, IntPredicate solid, List<Integer> probed) {
        return UndergroundTransitionScan.scan(startY, minY, y -> {
            probed.add(y);
            return solid.test(y);
        });
    }

    @Test
    void deepFloorFromTheLiveSableCheckIsFoundInAnExtendedHeightWorld() {
        // The reviewer's live run deferred and then applied a floor at Y=-169 in a world whose
        // minimum height sits below vanilla's -64. A surface at Y=80 puts it 249 blocks down.
        int minY = -256, surface = 80, floor = -169;
        List<Integer> probed = new ArrayList<>();
        List<Transition> found = scanRecording(surface, minY, y -> y == surface || y <= floor, probed);
        assertTrue(found.contains(new Transition(false, floor)), "deep floor must be found: " + found);
        assertEquals(minY, probed.stream().min(Integer::compareTo).orElseThrow());
    }

    @Test
    void manyTransitionsSpreadAcrossAVeryTallColumnAreAllFound() {
        // Nonstandard tall dimension: 41 separate one-block caves, one every 100 blocks from Y=2000
        // down to Y=-2000. Each cave gives a ceiling and a floor: 82 transitions.
        int minY = -2032, startY = 2030;
        IntPredicate solid = y -> y > minY + 30 ? Math.floorMod(y, 100) != 0 : true;
        List<Transition> found = UndergroundTransitionScan.scan(startY, minY, solid);
        assertEquals(82, found.size(), "no transition may be dropped anywhere in the column");
        assertEquals(new Transition(false, -2001), found.get(found.size() - 1));
    }

    @Test
    void positiveNonstandardMinimumHeightIsNeverProbedPast() {
        // A dimension whose floor is above zero: the scan stops exactly at its own minimum.
        int minY = 64, startY = 200;
        List<Integer> probed = new ArrayList<>();
        List<Transition> found = scanRecording(startY, minY, y -> y == minY, probed);
        assertEquals(List.of(new Transition(true, startY + 1), new Transition(false, minY)), found);
        assertEquals(minY, probed.stream().min(Integer::compareTo).orElseThrow());
        assertEquals(startY, probed.stream().max(Integer::compareTo).orElseThrow());
    }

    @Test
    void highTerrainNearTheTopOfATallDimensionStaysInBounds() {
        // Overhang underside two blocks under a nonstandard ceiling of 2032 (exclusive).
        int min = -2032, max = 2032;
        Transition ceiling = UndergroundTransitionScan.step(max - 3, true, y -> false).transition();
        assertEquals(new Transition(true, max - 2), ceiling);
        assertTrue(SmoothColumnRules.canInspectTop(ceiling.topSolidY(), true, min, max));
        assertFalse(SmoothColumnRules.canInspectTop(max - 1, true, min, max), "no cell above to rise into");
        // A partial at the last cell below the exclusive ceiling never reads the ceiling itself.
        assertFalse(SmoothColumnRules.layerBlocked(SmoothColumnRules.Outcome.DROP_TO_PARTIAL,
                max - 1, max, min, max, y -> fail("out-of-bounds probe at " + y)));
    }
}
