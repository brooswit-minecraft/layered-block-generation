package io.github.brooswitminecraft.smoothslopes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import io.github.brooswitminecraft.smoothslopes.SectionSolidity.Counts;
import io.github.brooswitminecraft.smoothslopes.SectionSolidity.Verdict;

/**
 * The section skip's verdict: a palette "no" is trusted, and a palette that lists both kinds is
 * checked against the blocks, because a fresh section's palette keeps air no block uses any more.
 */
class SectionSolidityTest {
    private static final Supplier<Counts> NOT_COUNTED = () -> {
        fail("blocks counted although the palette already settled it");
        return null;
    };

    @Test
    void aPaletteNoIsTrustedWithoutCounting() {
        assertEquals(Verdict.ALL_OPEN, SectionSolidity.of(true, true, false, NOT_COUNTED));
        assertEquals(Verdict.ALL_OPEN, SectionSolidity.of(false, true, false, NOT_COUNTED));
        assertEquals(Verdict.ALL_SOLID, SectionSolidity.of(false, false, true, NOT_COUNTED));
    }

    @Test
    void solidRockWhosePaletteStillListsAirIsSolid() {
        assertEquals(Verdict.ALL_SOLID, SectionSolidity.of(false, true, true, () -> new Counts(4096, 0)));
    }

    @Test
    void openSpaceWhosePaletteStillListsRockIsOpen() {
        assertEquals(Verdict.ALL_OPEN, SectionSolidity.of(false, true, true, () -> new Counts(0, 4096)));
    }

    @Test
    void aSingleOpenOrSolidBlockMakesTheSectionMixed() {
        assertEquals(Verdict.MIXED, SectionSolidity.of(false, true, true, () -> new Counts(4095, 1)));
        assertEquals(Verdict.MIXED, SectionSolidity.of(false, true, true, () -> new Counts(1, 4095)));
    }
}
