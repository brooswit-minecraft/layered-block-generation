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
    private record Entry(Section section, long sequence, long distance) {}
    private record Retry(Section section, long tick) {}
    private final Map<Section, Entry> active = new HashMap<>();
    private final java.util.Set<Section> waiting = new java.util.HashSet<>();
    private final PriorityQueue<Retry> retries = new PriorityQueue<>(
            java.util.Comparator.comparingLong(Retry::tick));
    private final PriorityQueue<Entry> heap = new PriorityQueue<>(
            java.util.Comparator.comparingLong(Entry::distance).thenComparingLong(Entry::sequence));
    private List<Section> players = List.of();
    private long sequence;

    boolean isEmpty() { return active.isEmpty() && waiting.isEmpty(); }

    void prioritize(Collection<Section> positions) {
        List<Section> next = positions.stream().distinct()
                .sorted(java.util.Comparator.comparingInt(Section::x).thenComparingInt(Section::y)
                        .thenComparingInt(Section::z)).toList();
        if (players.equals(next)) return;
        players = next;
        List<Entry> entries = new ArrayList<>(active.values());
        active.clear();
        heap.clear();
        for (Entry old : entries) insert(old.section, old.sequence);
    }

    private void insert(Section section, long order) {
        long distance = players.stream().mapToLong(section::distanceSquared).min().orElse(0);
        Entry entry = new Entry(section, order, distance);
        active.put(section, entry);
        heap.add(entry);
    }

    void add(Section section) {
        if (!active.containsKey(section) && !waiting.contains(section)) insert(section, sequence++);
    }

    /** A dependency-blocked near section stays pending without monopolizing ready work. */
    void retryAt(Section section, long tick) {
        if (!active.containsKey(section) && waiting.add(section)) retries.add(new Retry(section, tick));
    }

    void advance(long tick) {
        while (!retries.isEmpty() && retries.peek().tick <= tick) {
            Section section = retries.remove().section;
            waiting.remove(section);
            add(section);
        }
    }

    Section poll() {
        Entry entry = heap.poll();
        if (entry == null) return null;
        active.remove(entry.section);
        return entry.section;
    }
}
