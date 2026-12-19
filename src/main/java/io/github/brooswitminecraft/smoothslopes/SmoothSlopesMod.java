package io.github.brooswitminecraft.smoothslopes;

import java.io.IOException;
import java.nio.file.Path;

import org.slf4j.Logger;

import com.mojang.logging.LogUtils;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ConfigTracker;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;

/**
 * Entry point. Extracted from Dynamic Terrain (MINECRAFT-500); the layered block family itself
 * stays in Layered Slopes (MINECRAFT-499), which this mod requires. Worldgen smoothing itself is
 * driven by {@link SmoothSlopesListener}'s runtime chunk-load hook (MINECRAFT-619), not a
 * registered worldgen {@code Feature} -- see that class for why.
 */
@Mod(SmoothSlopesMod.MODID)
public class SmoothSlopesMod {
    public static final String MODID = "smoothslopes";
    public static final Logger LOGGER = LogUtils.getLogger();
    private static final LevelResource SERVER_CONFIG_DIR = new LevelResource("serverconfig");

    public SmoothSlopesMod(IEventBus modEventBus, ModContainer modContainer) {
        EarlyPerWorldLegacyMigration.migrateAll(Path.of("."), LOGGER);
        modContainer.registerConfig(ModConfig.Type.SERVER, SmoothSlopesConfig.SPEC);
        NeoForge.EVENT_BUS.addListener(SmoothSlopesMod::onServerAboutToStart);
        NeoForge.EVENT_BUS.addListener(SmoothSlopesListener::onChunkLoad);
        NeoForge.EVENT_BUS.addListener(SmoothSlopesListener::onLevelTick);
        NeoForge.EVENT_BUS.addListener(SmoothSlopesListener::onLevelUnload);
        NeoForge.EVENT_BUS.addListener(SmoothSlopesDebugCommand::register);
        NeoForge.EVENT_BUS.addListener(LongTickSampler::onServerTickPre);
        NeoForge.EVENT_BUS.addListener(LongTickSampler::onServerTickPost);
        NeoForge.EVENT_BUS.addListener(LongTickSampler::onServerStopping);
        LOGGER.info("Smooth Slopes loaded");
    }

    /**
     * Fallback only, for a save created or legacy-config-edited after mod construction (so
     * {@link EarlyPerWorldLegacyMigration} never saw it): NeoForge itself resolves this world's {@code serverconfig}
     * override directory and reloads SERVER configs against it right before firing this same event
     * (see {@code ServerLifecycleHooks.handleServerAboutToStart}). By then Dynamic Terrain's own
     * legacy file may already have been corrected and the key lost (confirmed live for the
     * dedicated-server case the primary path above now handles), so this is a best effort, not the
     * mechanism this migration actually relies on. If a migration writes a new override here,
     * SERVER configs must be reloaded again so this session actually picks it up, the same call
     * NeoForge itself just made.
     */
    private static void onServerAboutToStart(ServerAboutToStartEvent event) {
        MinecraftServer server = event.getServer();
        Path worldConfigDir = server.getWorldPath(SERVER_CONFIG_DIR);
        Path legacyFile = worldConfigDir.resolve("dynamicterrain-server.toml");
        Path ownFile = worldConfigDir.resolve("smoothslopes-server.toml");
        try {
            if (PerWorldConfigMigration.migrate(legacyFile, ownFile)) {
                ConfigTracker.INSTANCE.loadConfigs(ModConfig.Type.SERVER, FMLPaths.CONFIGDIR.get(), worldConfigDir);
            }
        } catch (IOException e) {
            LOGGER.warn("Could not migrate per-world worldgenSmoothing override to {}: {}", ownFile, e.toString());
        }
    }
}
