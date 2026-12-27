"""What the shared CurseForge and Nexus scripts need to know about this mod. Everything else is the same
in every mod's repository. A test compares this with the mod's own neoforge.mods.toml."""

REPOSITORY = "brooswit-minecraft/layered-block-generation"
MOD_NAME = "Layered Block Generation"
# Every mod in the jar, in the jar's order. The jar is named after the first.
MOD_IDS = ("smoothslopes",)
# The other mods the jar names, besides Minecraft and NeoForge: mod id -> its name in distribution.properties,
# where its page on each site is written down.
OTHER_MODS = {"layeredslopes": "layered_blocks"}
# Those of them that aren't on Nexus. Its API can't express a requirement on another site, so the page's
# owner lists them there by hand.
OFF_NEXUS = frozenset()
