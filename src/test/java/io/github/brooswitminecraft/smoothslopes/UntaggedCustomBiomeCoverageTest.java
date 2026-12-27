package io.github.brooswitminecraft.smoothslopes;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

/**
 * MINECRAFT-619, no-boot: demonstrates that worldgen smoothing reaches a custom/private
 * dimension's biome even when that biome carries none of the vanilla dimension-category tags
 * (#minecraft:is_overworld/is_nether/is_end) the data-driven biome modifier this replaced would
 * have required. {@code fixtures/untagged-custom-biome.json} is a concrete example of exactly
 * that case: a made-up custom-dimension biome with an empty tag list.
 *
 * <p>The real guarantee isn't that this one fixture happens to pass some check -- it's that
 * {@link SmoothSlopesListener}'s trigger ({@code ChunkEvent.Load}'s {@code isNewChunk()}, not a
 * biome lookup) has no way to consult ANY biome's tags at all, so there is no code path that
 * could single this fixture (or any other untagged biome) out for exclusion. This is asserted
 * directly against the actual source of the listener and the smoothing it drives, not merely
 * against this fixture's own easily-satisfied shape.
 */
class UntaggedCustomBiomeCoverageTest {
    private static final String[] VANILLA_DIMENSION_TAGS = {
            "minecraft:is_overworld", "minecraft:is_nether", "minecraft:is_end",
    };

    @Test
    void theFixtureBiomeCarriesNoneOfTheVanillaDimensionCategoryTags() throws IOException {
        String fixture = readFixture("untagged-custom-biome.json");
        for (String tag : VANILLA_DIMENSION_TAGS) {
            assertFalse(fixture.contains(tag), "fixture must not carry " + tag + " to represent an untagged custom biome");
        }
    }

    @Test
    void theRuntimeHookNeverReferencesAnyBiomeTypeAtAll() throws IOException {
        // The whole point of the runtime chunk-load hook, versus the data-driven biome modifier it
        // replaced, is that it has no biome lookup to gate on in the first place: the fixture above
        // is reachable by this mechanism precisely because there is no code path here that could
        // check its (or any biome's) tags.
        for (String className : new String[] {"SmoothSlopesListener", "ChunkSmoothing"}) {
            String source = readSource(className);
            assertFalse(source.contains("Biome"), className + " must not reference any Biome type: a "
                    + "biome-gated runtime hook would reintroduce the same tagged-only coverage gap a "
                    + "data-driven biome modifier had.");
        }
    }

    private static String readFixture(String name) throws IOException {
        return Files.readString(Path.of("src/test/resources/fixtures", name));
    }

    private static String readSource(String simpleClassName) throws IOException {
        return Files.readString(Path.of(
                "src/main/java/io/github/brooswitminecraft/smoothslopes", simpleClassName + ".java"));
    }
}
