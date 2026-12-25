bump: minor

### Changed
- Read what each block becomes from Layered Blocks' shared list instead of a list of its own. The same blocks are smoothed into the same layers as before. This needs Layered Blocks 0.11.0 or newer.

### Added
- Let another mod or a data pack have its own terrain smoothed: list the block's layers in Layered Blocks' shared list, and the block itself in the tag `smoothslopes:smoothable` (or `smoothslopes:smoothable_surface` for open ground only).
