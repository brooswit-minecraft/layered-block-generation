# Layered Block Generation

Layered Block Generation (formerly Layered Slopes Smooth Terrain, and before
that Smooth Slopes) — automatic world-generation smoothing extracted from
Dynamic Terrain, depending on Layered Blocks (formerly Layered Slopes).
Repository renamed from `smooth-slopes` for naming consistency with the other
Layered Slopes compatibility mods (MINECRAFT-556), and renamed in display from
Layered Slopes Smooth Terrain to Layered Block Generation; the shipped mod ID,
package, registry and config namespaces are deliberately unchanged — see
Compatibility note below.

NeoForge 1.21.1, Java 21. Mod ID: `smoothslopes` (unchanged; see
Compatibility note). MIT licensed.

Ships Dynamic Terrain's worldgen-only surface smoothing (MINECRAFT-500),
extended underground and to every dimension (MINECRAFT-619):
`ChunkSmoothing` (the actual smoothing decisions and block writes),
`SmoothSlopesListener` (the runtime chunk-load hook that drives it, see
below), `CaveTransitionMath` (cave-floor/overhang-ceiling math),
`GentleSlope` (the surface's long even slopes, see "Long gentle slopes"),
`NaturalHeights` (the land as it was generated, saved with each chunk),
`SmoothColumnRules`/`SurfaceSmoother` (the pure column/height decisions),
`StructureBounds`/`StructureProtection` (structure-footprint protection), and
`SmoothMaterials` (which natural blocks may be smoothed, and into which layers). It
replaces 1-block steps on newly generated surfaces, and on underground cave
floors/ceilings, in every dimension, with
[Layered Blocks](https://github.com/brooswit-minecraft/layered-blocks)
blocks, so slopes read as fractional ramps instead of staircases. **Only
newly generated chunks are ever touched; existing chunks are never
retroactively edited.** Manual grading, erosion, cave-ins and
driving-surface physics are **not** part of this mod — they stay in
[Legacy Dynamic Terrain](https://github.com/brooswit-minecraft/legacy-dynamic-terrain)
(formerly Dynamic Terrain), which no longer registers this feature once it
depends on this mod.

**Why a runtime hook, not a worldgen `Feature`/biome modifier (MINECRAFT-619):**
a datapack-driven biome modifier only ever reaches a biome a datapack
explicitly tags (vanilla's own per-dimension category tags, or whatever a
mod's own biomes carry) — a custom/private dimension whose biomes carry
none of those tags would never get smoothed. `SmoothSlopesListener`
listens for `ChunkEvent.Load` with `isNewChunk() == true` instead, which
fires for every freshly generated chunk in every dimension with no tag
involved at all, and defers the actual smoothing one level tick (NeoForge's
own javadoc warns that touching the level directly inside that event can
deadlock chunk loading) to `ChunkSmoothing.smoothSection`.

Pending terrain work is divided into 16×16×16 sections and ranked by the
nearest player in three dimensions. Completing a nearby section takes priority
over distant sections, including underground ones; moving players rerank
the pending work. When no player is present, background work completes the
surface lanes across newly generated chunks before spending the rest of the
budget on caves. Each section scans only its own cave heights plus a small
neighbor halo, rather than waiting for a full-height column/chunk scan.
Existing per-tick write/time budgets and non-loading border safety still
apply. Unfinished work resumes on subsequent ticks, when an unloaded chunk
returns, and after a restart: a chunk saves its natural heights and which of its
surfaces are still waiting. Chunks from before this version, and chunks that are
finished, are never smoothed again.

## Long gentle slopes

A gentle hill is a row of wide flat steps, each one block high. Averaging a
column with its direct neighbours only rounds the edge of every step and leaves
the rest flat. `GentleSlope` instead looks up to 8 blocks both ways for the next
step up and the next step down and puts the column on the straight line between
them, so a 1:5 or 1:10 hill becomes one even slope of sixteenths.

- **Kept as it was:** cliffs and steep ground (a step of two blocks or more next
  to a column) use the old 3x3 rounding, flat land stays flat, and caves use
  their own unchanged rules. Structures, water, and ground somebody has built on
  or dug in keep the guards they had.
- **Chunk edges:** heights come from the land as it was generated, which every
  chunk saves the first time it loads, never from ground this mod already
  changed. So the result doesn't depend on the order chunks load in, or on a
  restart. A chunk waits for its eight neighbours and never loads one itself.
- **Streams:** a new stream is only a spring until its chunk starts ticking, so
  the ground it is about to cover looks dry at first. A new chunk's surface
  therefore waits while liquid at its height or above still flows in it or in a
  loaded neighbour, for ten seconds at most. Other chunks go on meanwhile, and
  dry land doesn't wait. The lists of moving liquid are read once per chunk and
  tick, and long ones only while the tick has time. Water that arrives later than that, or from further
  away, can still end up on ground that was already smoothed.
- **Beside chunks from an older version:** their natural heights were never
  saved, so they are measured once from the blocks that are there and those
  blocks aren't changed. The first new chunk beside old land can show a slightly
  different slope there.
- **Short grass:** a tuft of vanilla short grass stops a column from changing,
  which leaves a bump in the middle of a slope. On newly generated land it is
  removed where the ground under it moves by a quarter block or more. `clearShortGrass = false` in
  `smoothslopes-server.toml` keeps every tuft. No other plant is touched.
- **Cost:** the limit per tick (16 block writes, 2 ms) is the same. More columns
  change than before, so new land takes more ticks to finish.

## Compatibility note

This repository and its display name changed (most recently to Layered Block
Generation); the shipped mod ID
(`smoothslopes`), Java package, config keys, registry/resource/data
namespaces, migration checks and networking IDs did not. Existing worlds and
modpacks keep recognizing this mod exactly as before — do not install this
alongside any build still published under the old repository as a separate
mod; they are the same mod.

## Smoothing another mod's terrain

Which blocks are smoothed is data. A mod or data pack adds its own natural block with two entries:

1. **Its layers**, in Layered Blocks' shared list (`data/layeredslopes/data_maps/block/layered_form.json`, see
   [Layered Blocks' layer guide](https://github.com/brooswit-minecraft/layered-blocks/blob/main/docs/layer-api.md)).
2. **Permission to smooth it**, in this mod's block tag `smoothslopes:smoothable`, or `smoothslopes:smoothable_surface`
   for open ground only (use that one if the block also forms unprotected rooms underground, as mossy
   cobblestone does).

Being in the shared list isn't enough by itself: slime and bricks have layers too, and terrain smoothing
leaves them alone. A block worth less than a full block, like dirt path, is never smoothed.

`src/secondMod` is a small mod that does this. CI builds it, makes a world of its ground on a real server and
checks every block against the same ground in stone (`scripts/check_second_mod.py`).

## Install / upgrade pairing

Runs fully standalone with only Layered Blocks installed — **Dynamic
Terrain is not required**. `neoforge.mods.toml` declares `layeredslopes`
as a required dependency (not optional): this mod cannot place anything
without the real registered layered-block family.

**Config migration — why upgrading never silently re-enables smoothing:**
before this split, Dynamic Terrain's own `worldgenSmoothing` key (default
`true`) gated this feature from `config/dynamicterrain-server.toml`.
Dynamic Terrain no longer defines that key. This mod defines its own
`worldgenSmoothing` key in `config/smoothslopes-server.toml`, and on first
write (no existing `smoothslopes-server.toml` yet) its default is migrated
from Dynamic Terrain's own pre-split file if that file is still present:
an explicit `worldgenSmoothing = false` there carries forward as `false`
here (see `MigrationPolicy`/`LegacyConfigMigration`); anything else
defaults to the pre-split default of `true`. The legacy file itself is
only read, never rewritten or deleted. **Existing-config precedence:** this
default is only ever consulted by NeoForge the first time it creates
`smoothslopes-server.toml` — an already-existing file's real value always
wins, migrated or not, which is NeoForge's own config-loading behavior,
not something this mod re-implements.

**Per-world override migration (MINECRAFT-500 review, 52752):** NeoForge
also lets an operator override the global SERVER config for just one
world, via `<world save>/serverconfig/<modid>-server.toml` (resolved only
once that world is actually starting — see
`ServerLifecycleHooks.handleServerAboutToStart` in NeoForge itself). A
world could have had `worldgenSmoothing` disabled only for itself this
way, independent of the global default. `PerWorldConfigMigration`, run
from `SmoothSlopesMod`'s own `ServerAboutToStartEvent` listener (the
earliest point this world's override directory is known), migrates that
per-world legacy file into this mod's own per-world override exactly
like the global case: skipped entirely if this mod already has its own
per-world override for that world (operator-authored or migrated on a
previous start always wins), and never overwritten afterwards.

**Registry identifiers:** block ids stay exactly as described above
(Layered Blocks' preserved `dynamicterrain:layered_*` namespace). As of
MINECRAFT-619 there is no longer a registered worldgen `Feature`/biome
modifier id for worldgen smoothing at all — smoothing runs from
`SmoothSlopesListener`'s runtime chunk-load hook instead (see above), so
there is no `smoothslopes:smooth_surface` (or earlier
`dynamicterrain:smooth_surface`) id for a third-party datapack to
reference in the first place; nothing to migrate for that removal.

## Test coverage — what's covered, what isn't

Headless (no game bootstrap): `SmoothColumnRulesTest`/`SurfaceSmootherTest`/
`StructureBoundsTest`/`StructureProtectionTest` cover the pure worldgen
decisions ported unchanged from Dynamic Terrain. `GentleSlopeTest`/
`NaturalHeightsTest` cover the slope's shape, its cliffs and flats, equal
chunk edges and the saved heights. `MigrationPolicyTest`/
`LegacyConfigMigrationTest` cover the global config-migration decision and
its file-reading glue, including a missing, key-less, or unreadable legacy
file. `PerWorldConfigMigrationTest` covers the per-world override
migration the same way, including that an existing per-world override of
this mod's own is never overwritten.

Real runtime evidence: `CoinstalledGameTests` (`ci.yml`'s "Run GameTests"
step, `./gradlew runGameTestServer` against a real NeoForge server with
Layered Blocks installed alongside this mod —
`scripts/check_gametest_count.py` fails closed unless both tests below
are confirmed to have actually run and passed):
- `smoothMaterialsResolvesToTheRealLayeredSlopesBlocks` — this mod's
  worldgen-only lookup resolves vanilla dirt/grass/stone to Layered
  Blocks' real registered block instances in a live, coinstalled level.
- `structureAdjustBoundingBoxVanillaBehaviorStaysAsExpected` — pins down
  actual vanilla registry behaviour for `Structure.adjustBoundingBox`,
  which `ChunkSmoothing`'s own structure-footprint guard relies on,
  against the real registered vanilla structures.
- `podzolAndMossyBouldersSmoothOnOpenGround` and
  `builtMossyCobblestoneStaysWhole` — podzol and mossy cobblestone ground
  smooths into its own layers in the surface pass, while mossy cobblestone in
  a structure footprint, on a cave floor or ceiling, or in a chunk that
  already existed is left alone, as is ground under a plant or water.
- `GentleSlopeGameTests`: generated 1:5 and 1:10 hills have no step over a
  quarter and an eighth of a block in their real collision shapes and a cliff
  stays a cliff; short grass goes only where the ground moves; grass and thin
  snow are raised together with their ground or not at all, and what a player
  does to a column before or after stays; a restart resumes unfinished surfaces
  only, and a stop at any point ends like a run nobody stopped; and two chunks
  meet the same way whichever comes first, with an unloaded neighbour waited for
  and never loaded.
- `StreamEdgeGameTests`: real water runs down a hill in a new chunk, and all the
  ground it ends up covering stays as it generated while the rest comes out like
  the same hill without water; the same when the server stops halfway and the
  chunk comes back from disk; liquid that never comes to rest holds a chunk for
  ten seconds and no longer, and dry land isn't held; springs in caves,
  liquid at rest and unloaded neighbours hold nothing; and thousands of queued
  steps are read once for all the chunks around them, within the tick's time.

Exact-release FreeTerraForged acceptance (`ci.yml`'s `freeterraforged-acceptance`
job, `tools/freeterraforged-acceptance/ftf_acceptance.py`): FreeTerraForged
1.0.0's own default preset (`Presets.makeFTFDefault()`) is generated as a
real, applied datapack headlessly, via its own public API
(`Preset.buildPatch` + `DataGenUtil.createRegistryProvider` —
`FreeTerraForgedPresetFixture`, the exact mechanism
`PresetConfigScreen.exportAsDatapack` uses client-side, with no GUI
involved). A real dedicated server boots twice on that applied datapack,
same seed, once with `worldgenSmoothing` enabled and once disabled, and a
grid of columns around spawn is sampled over RCON. The disposable world's
own log confirms FreeTerraForged's real noise pipeline generated it (its
own shutdown report: `Total Chunks Generated: 242`), not vanilla's. The
enabled run found 5 `dynamicterrain:layered_grass` columns; the disabled
run, same seed and columns, found zero — e.g. `(16, -8)` is
`layered_grass` at y=68 enabled, plain `grass_block` at y=67 disabled.
That is a real, direct before/after result, not an inference from
co-loading.

**Still not covered, and not manually playtested in this PR:** a genuine
player-driven in-game playtest across multiple real dimensions. (As of
MINECRAFT-619, `ChunkSmoothing.smooth` takes an ordinary `ServerLevel` and
`ChunkPos` rather than a worldgen-only `WorldGenLevel`, so unlike the
original `Feature`-based design, the GameTest framework's real
`ServerLevel` can exercise it directly — see `CoinstalledGameTests` for
what currently does.)

## Building

Requires a JDK 21 with `javac` on `JAVA_HOME`.

```sh
./gradlew build
```

## Releasing

Every PR that touches `src/` must add exactly one fragment under
`changelog.d/` (see `changelog.d/README.md`). Pushing to `main` with new
fragments tags a GitHub release automatically; nothing is committed back by
hand.

## CurseForge and Nexus Mods

GitHub releases are the original; other sites only get the same jar. A workflow for each site can send a new
release there by itself. Both are off (`curseforge_publishing` and `nexus_publishing` in
`distribution.properties`) until the steps in [docs/publishing-setup.md](docs/publishing-setup.md) are done. More:
[CurseForge](docs/curseforge-publishing.md), [Nexus Mods by hand](docs/nexus-release-checklist.md),
[Nexus page text](docs/nexus-listing.md).

Layered Block Generation is also on [Nexus Mods](https://www.nexusmods.com/minecraft/mods/1626).
