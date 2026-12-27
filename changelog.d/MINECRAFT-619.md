bump: minor

### Added
- Underground smoothing: exposed cave floors and overhangs' ceilings now get the same
  1-block-step smoothing the surface already had, bounded to 48 blocks below the natural surface
  and 6 transitions per column so a cavern-riddled column cannot make chunk generation arbitrarily
  expensive. A neighbouring column only contributes to the averaging kernel when it has a
  comparable transition nearby; otherwise the column is left alone rather than smoothed toward
  unrelated terrain.
- Worldgen smoothing (surface and underground) now also applies in the Nether and the End, via a
  new `smoothslopes:smoothable` biome tag that itself references the three vanilla
  `#minecraft:is_overworld`/`is_nether`/`is_end` category tags. This covers every vanilla biome
  plus any biome a mod (including a custom/private dimension's own datapack) adds to one of those
  three tags, the normal modding convention for an Overworld-, Nether- or End-like dimension; a
  custom dimension whose biomes carry none of those tags is not covered.
- End stone smooths like every other registered material, via Layered Slopes' `LAYERED_END_STONE`
  (MINECRAFT-617).
- Structure-footprint protection, per piece (not one box for the whole structure, the same
  MINECRAFT-500 live-investigation fix as the surface pass's own history): a structure's footprint
  now also protects its underground smoothing, and an unresolved referenced structure fails the
  whole chunk closed rather than risking a partial smooth.

### Changed
- Bumped the layered-slopes dependency to v0.4.0 (MINECRAFT-617) for `LAYERED_END_STONE` and the
  gravity/support reaction every layered material now gets from `GravityLayeredBlock`.
