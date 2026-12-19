bump: patch

### Fixed
- Fresh terrain's underground layers arrive sooner in cave-heavy ground: one cave-scan step can now
  read a column down to the bottom of its 16-block section instead of a single block, while the
  tick's existing 2 ms smoothing time budget lasts. Reads only (no writes, no chunk loads), the
  same floors and ceilings are found, and once the time budget is spent the scan falls back to one
  block per step, as before.
