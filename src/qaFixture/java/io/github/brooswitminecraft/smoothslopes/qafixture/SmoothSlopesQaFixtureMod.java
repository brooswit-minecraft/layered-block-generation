package io.github.brooswitminecraft.smoothslopes.qafixture;

import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.LevelEvent;

/** Test-only mod for QA and CI, never released. Adds {@link SmoothSlopesDebugCommand}. */
@Mod("smoothslopes_qa_fixture")
public final class SmoothSlopesQaFixtureMod {
    public SmoothSlopesQaFixtureMod() {
        NeoForge.EVENT_BUS.addListener(SmoothSlopesDebugCommand::register);
        NeoForge.EVENT_BUS.addListener(LevelEvent.Unload.class, event -> DebugBorderHold.forget(event.getLevel()));
    }
}
