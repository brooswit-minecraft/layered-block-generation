package io.github.brooswitminecraft.smoothslopes;

import java.util.function.Supplier;

/**
 * Whether a 16x16x16 section holds only solid ground, only open states, or both, for the halo
 * scan's section skip. Pure, so the decision can be tested without a world.
 *
 * <p>A section's palette answers "maybe" more often than the blocks do: a palette keeps every
 * state it was ever given, and a freshly generated section keeps the air it started from even when
 * every block is now rock. So a palette "no" is exact and used as is, but when the palette lists
 * both kinds the actual blocks are counted before calling the section mixed. Without that count no
 * natural underground section ever looked solid, and the skip never fired.
 */
final class SectionSolidity {
    enum Verdict { MIXED, ALL_SOLID, ALL_OPEN }

    /** How many of the section's blocks are solid ground and how many are open. */
    record Counts(int solid, int open) {
    }

    private SectionSolidity() {
    }

    /**
     * @param onlyAir           the section holds nothing but air
     * @param paletteMaybeOpen  the palette lists at least one open (non-solid) state
     * @param paletteMaybeSolid the palette lists at least one solid state
     * @param countBlocks       counts the section's actual blocks; only called when the palette
     *                          lists both kinds
     */
    static Verdict of(boolean onlyAir, boolean paletteMaybeOpen, boolean paletteMaybeSolid, Supplier<Counts> countBlocks) {
        if (onlyAir || !paletteMaybeSolid) {
            return Verdict.ALL_OPEN;
        }
        if (!paletteMaybeOpen) {
            return Verdict.ALL_SOLID;
        }
        Counts counts = countBlocks.get();
        if (counts.open() == 0) {
            return Verdict.ALL_SOLID;
        }
        if (counts.solid() == 0) {
            return Verdict.ALL_OPEN;
        }
        return Verdict.MIXED;
    }
}
