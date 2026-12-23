package io.github.brooswitminecraft.smoothslopes;

/**
 * A round-robin cursor over {@code size} independent units of work, each either done or pending.
 * {@link #next} always returns a PENDING index (never one already marked done) and advances past
 * it, so a caller that chooses NOT to mark that index done this round -- because its own specific
 * dependency isn't ready yet, e.g. a cross-chunk neighbour Sable itself would need -- gets a
 * DIFFERENT pending index on the next call, instead of being stuck retrying the same blocked one.
 * The blocked index simply stays pending and is found again on a later sweep once its own
 * dependency clears: "defer, never skip, eventually resume," the same discipline this mod already
 * applies to every other not-yet-ready read, now at the granularity of one unit of work among many
 * independent ones instead of a whole chunk.
 */
final class RoundRobinWork {
    private final boolean[] done;
    private int remaining;
    private int cursor;

    RoundRobinWork(int size) {
        this.done = new boolean[size];
        this.remaining = size;
    }

    boolean allDone() {
        return remaining == 0;
    }

    /** How many of the {@code size} units are still pending right now. */
    int remainingCount() {
        return remaining;
    }

    /** @return the next pending index at or after the cursor (wrapping), or -1 if {@link #allDone()}. */
    int next() {
        if (remaining == 0) {
            return -1;
        }
        while (done[cursor]) {
            cursor = (cursor + 1) % done.length;
        }
        int found = cursor;
        cursor = (cursor + 1) % done.length;
        return found;
    }

    void markDone(int index) {
        if (!done[index]) {
            done[index] = true;
            remaining--;
        }
    }
}
