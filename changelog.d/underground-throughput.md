bump: patch

### Fixed
- Fresh terrain gets its underground and overhang layers much sooner: the cave scan now passes a
  chunk section that is all solid rock (or all open) in one step instead of one block at a time,
  and finds exactly the same floors and ceilings as before. Same per-tick limits.
- Chunks that reference a structure starting in a not-yet-finished neighbour chunk no longer wait
  forever: the structure's footprint is read from the neighbour's first generation stage, where
  it is already final, without loading or waiting on that chunk. Structure footprints are still
  protected exactly as before; a reference whose chunk is not present at all still waits.
- The underground cave scan's section skip now counts a section's blocks when its palette lists both solid and open states, since a freshly generated section's palette keeps its starting air. Before this, no natural underground section ever counted as solid and the skip never fired.
