package io.github.brooswitminecraft.smoothslopes;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/**
 * The operator status report for {@code /smoothslopes debug status} (MINECRAFT-630 review
 * 6416209919): how far each in-progress chunk has got, and every underground floor/ceiling write
 * that is waiting right now for a neighbouring chunk. A transition only waits after it has passed
 * every no-write check (BLOCKED, UNCHANGED, fluid in the way), so each one listed is a write that
 * goes through once its neighbours are ready, unless the world changes first. Pure, so the report
 * is unit-tested without a server.
 */
final class PendingTransitions {

    /** A held-back underground transition: the transition block and whether it is a ceiling. */
    record Pending(int x, int y, int z, boolean ceiling) {
        String describe() {
            return (ceiling ? "ceiling" : "floor") + " at " + x + " " + y + " " + z;
        }
    }

    /** How many in-progress chunks are in each pass. */
    record Phases(int surface, int halo, int interior) {
        int total() {
            return surface + halo + interior;
        }
    }

    /** Transitions at or below this Y count as deep in the report. */
    static final int DEEP_Y = 0;

    private PendingTransitions() {
    }

    /**
     * @param phases  in-progress chunks by pass
     * @param pending every transition waiting right now
     * @param limit   how many of the lowest waiting transitions to list by position
     */
    static String report(Phases phases, Collection<Pending> pending, int limit) {
        long deep = pending.stream().filter(p -> p.y() <= DEEP_Y).count();
        StringBuilder text = new StringBuilder()
                .append(phases.total()).append(" chunk(s) still smoothing (")
                .append(phases.surface()).append(" surface, ")
                .append(phases.halo()).append(" cave scan, ")
                .append(phases.interior()).append(" underground); ")
                .append(pending.size()).append(" underground write(s) waiting for a neighbouring chunk, ")
                .append(deep).append(" at or below Y=").append(DEEP_Y);
        List<Pending> lowest = pending.stream()
                .sorted(Comparator.comparingInt(Pending::y).thenComparingInt(Pending::x).thenComparingInt(Pending::z))
                .limit(limit)
                .toList();
        if (!lowest.isEmpty()) {
            text.append("; lowest: ");
            for (int i = 0; i < lowest.size(); i++) {
                text.append(i == 0 ? "" : ", ").append(lowest.get(i).describe());
            }
        }
        return text.toString();
    }
}
