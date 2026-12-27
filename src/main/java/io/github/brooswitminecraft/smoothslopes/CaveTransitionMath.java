package io.github.brooswitminecraft.smoothslopes;

/**
 * Pure math shared by underground (cave) smoothing. A cave ceiling is the exact same smoothing
 * problem as a surface floor, upside down: {@link #orient} mirrors a ceiling's real Y so the
 * unmodified {@link SurfaceSmoother}/{@link SmoothColumnRules} pipeline can be reused verbatim for
 * it (feed it {@code orient(topSolidY, true) + 1} wherever floor code feeds {@code topSolidY + 1}),
 * and the same function converts an oriented Y back to a real one since it is its own inverse.
 *
 * <p>Two adjacent surface columns always agree because the generator's natural heightmap is
 * continuous everywhere. A cave is not: a neighbouring column may have no cave at a comparable
 * depth at all. {@link #neighborOrDefault} is the fail-safe for that gap -- a neighbour's own
 * value only feeds the averaging kernel when it is both the same kind of transition (floor vs.
 * ceiling) and close enough in depth to plausibly be the same surface; otherwise the centre's own
 * value stands in, which is a no-op contribution to {@link SurfaceSmoother}'s kernel rather than a
 * guess at unrelated terrain.
 */
final class CaveTransitionMath {
    /** How many blocks apart a neighbour's transition may sit from the centre's before it is treated as unrelated. */
    static final int NEIGHBOR_TOLERANCE = 3;

    private CaveTransitionMath() {}

    /** Mirrors a ceiling's real Y so it fits the same increasing-means-growing-into-open-space convention
     * floor code already uses; a floor keeps its real Y unchanged. Its own inverse either way. */
    static int orient(int y, boolean ceiling) {
        return ceiling ? -y : y;
    }

    /** Match the physically closest same-kind surface in the section halo, not a full-height ordinal.
     *  Ties prefer the upper surface, matching the original descending scan order. */
    static Integer nearestOriented(java.util.List<UndergroundTransitionScan.Transition> candidates,
            boolean ceiling, int centerY) {
        Integer nearest = null;
        int distance = NEIGHBOR_TOLERANCE + 1;
        for (var candidate : candidates) {
            if (candidate.ceiling() != ceiling) continue;
            int delta = Math.abs(candidate.topSolidY() - centerY);
            if (delta < distance || (delta == distance && nearest != null && candidate.topSolidY() > nearest)) {
                distance = delta;
                nearest = candidate.topSolidY();
            }
        }
        return nearest == null ? null : orient(nearest, ceiling) + 1;
    }

    /**
     * @param neighborOriented the neighbour's own transition at this index/kind, already {@link #orient}ed, or
     *                          null if it has none
     * @param centerOriented the centre column's own value for the same index/kind
     * @return the value to feed the averaging kernel for this neighbour
     */
    static int neighborOrDefault(Integer neighborOriented, int centerOriented) {
        if (neighborOriented == null || Math.abs(neighborOriented - centerOriented) > NEIGHBOR_TOLERANCE) {
            return centerOriented;
        }
        return neighborOriented;
    }
}
