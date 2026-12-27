bump: minor

### Changed
- Worldgen smoothing (surface and underground) now reaches every dimension unconditionally --
  Overworld, Nether, End, and any custom/private dimension, regardless of what its biomes are
  tagged. It runs from a runtime `ChunkEvent.Load`/level-tick hook (`SmoothSlopesListener`) rather
  than the datapack-driven, biome-tag-gated worldgen `Feature` MINECRAFT-619 originally shipped: a
  data-driven biome modifier only ever reaches a biome a datapack explicitly tags, which still left
  a custom/private dimension whose biomes carry none of the vanilla category tags unsmoothed. The
  actual smoothing decisions (`ChunkSmoothing`, formerly `SmoothSurfaceFeature`) are unchanged;
  only the trigger is new, and there is no longer a `smoothslopes:smooth_surface` registry id, or
  any `biome_modifier`/`tags`/`configured_feature`/`placed_feature` JSON, at all.
