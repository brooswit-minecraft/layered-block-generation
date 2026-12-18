package io.github.brooswitminecraft.smoothslopes;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A live test fixture for the underground pass's border deferral (MINECRAFT-630 review
 * 6415823257). Off unless an operator turns it on with {@code /smoothslopes debug hold}.
 *
 * <p>In normal play a neighbouring chunk is usually ready by the time a deep floor or ceiling on
 * the edge is smoothed, so a deferral can't be produced on purpose. While a chunk is held here,
 * the underground pass treats it as not ready for Sable, on top of the real readiness check, so
 * every eligible write within Sable's reach of it waits. Releasing the hold lets those writes go
 * through on the next ticks, which shows both the wait and the real write in one live run. It
 * only ever makes the pass wait longer, never write sooner, and the surface pass ignores it.
 */
final class DebugBorderHold {
    private static volatile boolean all;
    private static final Set<Long> chunks = ConcurrentHashMap.newKeySet();

    private DebugBorderHold() {
    }

    /** Whether the underground pass must treat this chunk as not ready. */
    static boolean holds(int chunkX, int chunkZ) {
        return all || (!chunks.isEmpty() && chunks.contains(key(chunkX, chunkZ)));
    }

    /** Holds every chunk until {@link #release}. */
    static void holdAll() {
        all = true;
    }

    /** Holds one chunk until {@link #release}. */
    static void hold(int chunkX, int chunkZ) {
        chunks.add(key(chunkX, chunkZ));
    }

    /** Ends every hold. */
    static void release() {
        all = false;
        chunks.clear();
    }

    /** A short description of what is held, for command feedback. */
    static String describe() {
        if (all) {
            return "every chunk";
        }
        return chunks.isEmpty() ? "nothing" : chunks.size() + " chunk(s)";
    }

    private static long key(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xffffffffL);
    }
}
