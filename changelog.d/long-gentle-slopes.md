bump: minor

### Changed
- Turn long, gentle hills in newly generated land into one even slope instead of a row of rounded steps. The height of the ground is now drawn between the hill's own height steps, up to 8 blocks either way, instead of averaged over the 3x3 columns around each one. Ground beside a drop of two blocks or more, flat ground, caves, structures and liquids are treated as before.
- Slope the ground beside water toward the water's surface instead of the bed below it.
- Remove short grass where smoothing moves the ground under it by a quarter block or more. Set `clearShortGrass = false` in `smoothslopes-server.toml` to keep every tuft on its old step. Every other plant keeps its ground as before.

### Added
- Save each new chunk's natural heights with it, so both sides of a chunk edge always follow the same slope, whatever order they load in and across restarts. Chunks that already exist keep their blocks.
- Finish the surface of chunks that were still waiting when the server stopped.

### Fixed
- Leave a column alone when somebody places or breaks a block at its surface before its turn to be smoothed.
