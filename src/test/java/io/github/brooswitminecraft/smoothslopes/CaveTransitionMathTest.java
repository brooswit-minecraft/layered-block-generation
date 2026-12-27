package io.github.brooswitminecraft.smoothslopes;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class CaveTransitionMathTest {
    @Test
    void floorOrientationIsUnchanged() {
        assertEquals(40, CaveTransitionMath.orient(40, false));
    }

    @Test
    void ceilingOrientationNegates() {
        assertEquals(-40, CaveTransitionMath.orient(40, true));
    }

    @Test
    void orientationIsItsOwnInverse() {
        assertEquals(40, CaveTransitionMath.orient(CaveTransitionMath.orient(40, true), true));
        assertEquals(40, CaveTransitionMath.orient(CaveTransitionMath.orient(40, false), false));
    }

    @Test
    void floorAndCeilingSurfaceConventionMatchesGroundHeight() {
        // topSolidY + 1 is exactly groundHeight()'s own "surface" convention for a floor; a ceiling
        // must land on the same convention once oriented, so the unmodified SurfaceSmoother/
        // SmoothColumnRules pipeline treats both identically.
        int topSolidY = 40;
        assertEquals(41, CaveTransitionMath.orient(topSolidY, false) + 1);
        int ceilingTopSolidY = 60; // the solid block whose underside is exposed
        int orientedCeilingSurface = CaveTransitionMath.orient(ceilingTopSolidY, true) + 1;
        // Converting back: the "top" position (orientedSurface - 1) must recover the real ceiling block's Y.
        assertEquals(ceilingTopSolidY, CaveTransitionMath.orient(orientedCeilingSurface - 1, true));
    }

    @Test
    void closeNeighborValueIsUsedAsIs() {
        assertEquals(42, CaveTransitionMath.neighborOrDefault(42, 40));
    }

    @Test
    void missingNeighborFallsBackToCenter() {
        assertEquals(40, CaveTransitionMath.neighborOrDefault(null, 40));
    }

    @Test
    void tooDistantNeighborFallsBackToCenter() {
        assertEquals(40, CaveTransitionMath.neighborOrDefault(40 + CaveTransitionMath.NEIGHBOR_TOLERANCE + 1, 40));
    }

    @Test
    void neighborAtExactlyToleranceIsStillUsed() {
        int value = 40 + CaveTransitionMath.NEIGHBOR_TOLERANCE;
        assertEquals(value, CaveTransitionMath.neighborOrDefault(value, 40));
    }
}
