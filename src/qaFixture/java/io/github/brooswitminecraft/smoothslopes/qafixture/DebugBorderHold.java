package io.github.brooswitminecraft.smoothslopes.qafixture;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A live test fixture for the underground pass's border deferral (MINECRAFT-630 review
 * 6415823257). Only in the QA fixture mod, and off unless an operator turns it on with {@code
 * /smoothslopes debug hold}.
 *
 * <p>In normal play a neighbouring chunk is usually ready by the time a deep floor or ceiling on
 * the edge is smoothed, so a deferral can't be produced on purpose. While a chunk is held here,
 * the underground pass treats it as not ready for Sable, on top of the real readiness check, so
 * every eligible write within Sable's reach of it waits. Releasing the hold lets those writes go
 * through on the next ticks, which shows both the wait and the real write in one live run. It
 * only ever makes the pass wait longer, never write sooner, and the surface pass ignores it.
 *
 * <p>MINECRAFT-630 review 6415969328: every hold belongs to one level (in play, the {@code
 * ServerLevel} the command ran in, compared by identity), so a hold in one dimension never
 * applies to another, and a world opened later in the same process starts with nothing held.
 * {@link SmoothSlopesQaFixtureMod} also calls {@link #forget} on level unload so a level's holds don't
 * outlive it. The level is an {@code Object} here so this stays free of Minecraft types and
 * unit-testable.
 */
public final class DebugBorderHold {
    private static final class Holds {
        volatile boolean all;
        final Set<Long> chunks = ConcurrentHashMap.newKeySet();
    }

    private static final Map<Object, Holds> HOLDS = new ConcurrentHashMap<>();

    private DebugBorderHold() {
    }

    /**
     * Whether an underground write at local column {@code (dx, dz)} of a chunk must wait: true when
     * a neighbouring chunk within two blocks of that column, the ones the mod itself checks, is held.
     */
    public static boolean holdsNeighbour(Object level, int chunkX, int chunkZ, int dx, int dz) {
        if (HOLDS.isEmpty()) {
            return false;
        }
        for (int a = -2; a <= 2; a++) {
            for (int b = Math.abs(a) - 2; b <= 2 - Math.abs(a); b++) {
                int x = Math.floorDiv(dx + a, 16);
                int z = Math.floorDiv(dz + b, 16);
                if ((x != 0 || z != 0) && holds(level, chunkX + x, chunkZ + z)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether this chunk of {@code level} is held. */
    public static boolean holds(Object level, int chunkX, int chunkZ) {
        if (HOLDS.isEmpty()) {
            return false;
        }
        Holds holds = HOLDS.get(level);
        return holds != null && (holds.all || holds.chunks.contains(key(chunkX, chunkZ)));
    }

    /** Holds every chunk of {@code level} until {@link #release}. */
    static void holdAll(Object level) {
        HOLDS.computeIfAbsent(level, l -> new Holds()).all = true;
    }

    /** Holds one chunk of {@code level} until {@link #release}. */
    static void hold(Object level, int chunkX, int chunkZ) {
        HOLDS.computeIfAbsent(level, l -> new Holds()).chunks.add(key(chunkX, chunkZ));
    }

    /** Ends every hold in {@code level}. */
    static void release(Object level) {
        HOLDS.remove(level);
    }

    /** Drops everything held for {@code level}; called when that level unloads. */
    static void forget(Object level) {
        HOLDS.remove(level);
    }

    /** A short description of what is held in {@code level}, for command feedback. */
    static String describe(Object level) {
        Holds holds = HOLDS.get(level);
        if (holds == null || (!holds.all && holds.chunks.isEmpty())) {
            return "nothing";
        }
        return holds.all ? "every chunk" : holds.chunks.size() + " chunk(s)";
    }

    private static long key(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xffffffffL);
    }
}
