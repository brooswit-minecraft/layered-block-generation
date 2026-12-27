bump: patch

### Fixed
- Fresh terrain's underground layers arrive sooner: one cave-scan step can now read a column down to
  the bottom of its 16-block section instead of a single block, while the first half of the tick's
  existing 2 ms smoothing time window lasts. Reads only (no writes, no chunk loads), the same floors
  and ceilings are found, and once that time is spent the scan falls back to one block per step, as
  before. Writes keep at least half of the window.
