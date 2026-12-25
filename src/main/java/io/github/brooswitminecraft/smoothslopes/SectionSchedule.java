package io.github.brooswitminecraft.smoothslopes;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/** Ready 16-cube work, nearest active player first. Re-rank only when player sections change. */
final class SectionSchedule {
    record Section(int x, int y, int z) {
        long distanceSquared(Section other) {
            long dx = (long) x - other.x, dy = (long) y - other.y, dz = (long) z - other.z;
            return dx * dx + dy * dy + dz * dz;
        }
    }
    private record Entry(Section section, long sequence, long distance, boolean retry) {}
    private record Retry(Section section, long tick, long order) {}
    private final Map<Section, Entry> active = new HashMap<>();
    private final Map<Section, Long> orders = new HashMap<>();
    private final java.util.Set<Section> backgroundSurfaces = new java.util.HashSet<>();
    private final java.util.Set<Section> waiting = new java.util.HashSet<>();
    // A released dependency may need several write-budget slices. Do not throw the
    // section behind all fresh work after its first successful slice.
    private final java.util.Set<Section> resuming = new java.util.HashSet<>();
    private final PriorityQueue<Retry> retries = new PriorityQueue<>(
            java.util.Comparator.comparingLong(Retry::tick).thenComparingLong(Retry::order));
    private static final java.util.Comparator<Entry> PRIORITY =
            java.util.Comparator.comparingLong(Entry::distance).thenComparingLong(Entry::sequence);
    private final PriorityQueue<Entry> heap = new PriorityQueue<>(PRIORITY);
    private final PriorityQueue<Entry> readyRetries = new PriorityQueue<>(PRIORITY);
    // Let ready retries take half the normal 16-visit slice at most while other work exists.
    static final int MAX_VISITS = 16;
    private int retriesVisited;
    private List<Section> players = List.of();
    private long sequence;

    boolean isEmpty() { return active.isEmpty() && waiting.isEmpty(); }

    /** Whether any section of this chunk column is queued, ready or waiting. */
    boolean hasWorkFor(int chunkX, int chunkZ) {
        return java.util.stream.Stream.concat(active.keySet().stream(), waiting.stream())
                .anyMatch(section -> section.x() == chunkX && section.z() == chunkZ);
    }

    void prioritize(Collection<Section> positions) {
        List<Section> next = positions.stream().distinct()
                .sorted(java.util.Comparator.comparingInt(Section::x).thenComparingInt(Section::y)
                        .thenComparingInt(Section::z)).toList();
        if (players.equals(next)) return;
        players = next;
        List<Entry> entries = new ArrayList<>(active.values());
        active.clear();
        heap.clear();
        readyRetries.clear();
        for (Entry old : entries) insert(old.section, old.sequence, old.retry);
    }

    private void insert(Section section, long order, boolean retry) {
        long distance = players.stream().mapToLong(section::distanceSquared).min()
                .orElse(backgroundSurfaces.contains(section) && !retry ? 0 : 1);
        Entry entry = new Entry(section, order, distance, retry);
        active.put(section, entry);
        (retry ? readyRetries : heap).add(entry);
    }

    void add(Section section) {
        if (!active.containsKey(section) && !waiting.contains(section))
            insert(section, orders.computeIfAbsent(section, ignored -> sequence++), resuming.contains(section));
    }

    /** Initial hint from the new chunk's own heightmap; never changes player-present priority. */
    void addNew(Section section, boolean likelySurface) {
        if (likelySurface) backgroundSurfaces.add(section);
        add(section);
    }

    boolean isBackgroundSurface(Section section) { return backgroundSurfaces.contains(section); }

    /** Surface lane completed, so its section's cave work may wait behind other surface lanes. */
    void surfaceComplete(Section section) { backgroundSurfaces.remove(section); }

    /** This section completed or was parked until its entire chunk reloads. */
    void finish(Section section) {
        orders.remove(section);
        backgroundSurfaces.remove(section);
        resuming.remove(section);
    }

    /** A dependency-blocked near section stays pending without monopolizing ready work. */
    void retryAt(Section section, long tick) {
        if (!active.containsKey(section) && waiting.add(section)) {
            // A blocked section must not indefinitely reclaim the oldest place among its
            // equal-distance peers. Keep spatial priority but yield tie order on retries.
            orders.remove(section);
            retries.add(new Retry(section, tick, sequence++));
        }
    }

    void advance(long tick) {
        retriesVisited = 0;
        while (!retries.isEmpty() && retries.peek().tick <= tick) {
            Retry retry = retries.remove();
            Section section = retry.section;
            waiting.remove(section);
            resuming.add(section);
            orders.put(section, retry.order);
            // An empty-server surface lane gets priority for its first ready work, not for
            // indefinite blocked attempts. All due background retries share the same rank.
            insert(section, retry.order, true);
        }
    }

    Section poll() {
        Entry retry = readyRetries.peek(), fresh = heap.peek();
        // Prefer spatially-near retries, but never let a mass of still-blocked dependencies
        // consume every visit. Fresh nearby work still wins over a more distant retry.
        boolean takeRetry = retry != null && (fresh == null
                || (retriesVisited < MAX_VISITS / 2
                    && retry.distance <= fresh.distance));
        Entry entry = takeRetry ? readyRetries.poll() : heap.poll();
        if (entry == null) return null;
        if (takeRetry) retriesVisited++;
        active.remove(entry.section);
        return entry.section;
    }
}
