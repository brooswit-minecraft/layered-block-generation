package io.github.brooswitminecraft.smoothslopes;

import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * Server config. {@code worldgenSmoothing} mirrors the key Dynamic Terrain used to define itself
 * before MINECRAFT-500 extracted worldgen smoothing into this mod; its default on first write
 * migrates Dynamic Terrain's own pre-split choice (see {@link MigrationPolicy}/{@link LegacyConfigMigration})
 * so a server that had explicitly disabled it is not silently re-enabled by the upgrade.
 */
public final class SmoothSlopesConfig {
    public static final ModConfigSpec SPEC;
    public static final ModConfigSpec.BooleanValue WORLDGEN_SMOOTHING;
    public static final ModConfigSpec.BooleanValue CLEAR_SHORT_GRASS;

    static {
        Boolean legacyValue = LegacyConfigMigration.readLegacyWorldgenSmoothing(
                FMLPaths.CONFIGDIR.get().resolve("dynamicterrain-server.toml"));
        boolean migratedDefault = MigrationPolicy.defaultWorldgenSmoothing(legacyValue);

        ModConfigSpec.Builder builder = new ModConfigSpec.Builder();
        WORLDGEN_SMOOTHING = builder
                .comment("Smooth newly generated terrain with layered blocks (1-block steps become fractional ramps), on the "
                        + "surface and underground, in every dimension -- Overworld, Nether, End, and any custom/private "
                        + "dimension, regardless of what its biomes are tagged, since this runs from a runtime chunk-load "
                        + "hook (MINECRAFT-619) rather than a datapack-driven, tag-gated worldgen feature. "
                        + "Existing chunks are never changed. At the border between old and new chunks the old side keeps its steps. "
                        + "Extracted from Dynamic Terrain (MINECRAFT-500): if this server previously had Dynamic Terrain's own "
                        + "worldgenSmoothing explicitly set to false, that choice is carried over as this key's default on first write.")
                .define("worldgenSmoothing", migratedDefault);
        CLEAR_SHORT_GRASS = builder
                .comment("Where smoothing newly generated ground moves it by a quarter block or more, remove the short grass "
                        + "standing on it. Turned off, the ground under every tuft keeps its old height, which leaves "
                        + "grassy hills bumpy. Every other plant always keeps its ground as it is.")
                .define("clearShortGrass", true);
        SPEC = builder.build();
    }

    private SmoothSlopesConfig() {}
}
