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

    static {
        Boolean legacyValue = LegacyConfigMigration.readLegacyWorldgenSmoothing(
                FMLPaths.CONFIGDIR.get().resolve("dynamicterrain-server.toml"));
        boolean migratedDefault = MigrationPolicy.defaultWorldgenSmoothing(legacyValue);

        ModConfigSpec.Builder builder = new ModConfigSpec.Builder();
        WORLDGEN_SMOOTHING = builder
                .comment("Smooth newly generated terrain with layered blocks (1-block steps become fractional ramps), on the "
                        + "surface and underground. Applied to every biome tagged #minecraft:is_overworld, #minecraft:is_nether "
                        + "or #minecraft:is_end (data/smoothslopes/tags/worldgen/biome/smoothable.json) -- this covers every "
                        + "vanilla biome plus any biome a mod adds to one of those three tags, including a custom/private "
                        + "dimension's own biomes if that dimension's datapack tags them the same way (the normal modding "
                        + "convention for an Overworld-, Nether- or End-like dimension). A custom dimension whose biomes carry "
                        + "none of those tags is NOT covered; nothing short of a tag this mod cannot predict in advance would "
                        + "cover that case. Existing chunks are never changed. At the border between old and new chunks the old side keeps its steps. "
                        + "Extracted from Dynamic Terrain (MINECRAFT-500): if this server previously had Dynamic Terrain's own "
                        + "worldgenSmoothing explicitly set to false, that choice is carried over as this key's default on first write.")
                .define("worldgenSmoothing", migratedDefault);
        SPEC = builder.build();
    }

    private SmoothSlopesConfig() {}
}
