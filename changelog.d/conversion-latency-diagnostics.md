bump: patch

### Added
- `/smoothslopes debug latency` (operators only) reports where fresh-chunk layer conversion time
  goes in the current dimension: how fast new chunks arrive, how long each waits for its own chunk
  to reach FULL (checked every tick, apart from the smoothing queue), how long a FULL chunk then
  waits for the queue, from FULL to its first layer and to stable (smoothing finished), writes per chunk,
  how often the shared per-tick write budget ran out, tick times against smoothing's own share,
  slow writes and chunk loads that fired during one of our writes. `latency raw` prints the same
  figures as one `key=value` line, `latency reset` starts a new window, and
  `latency stacks <ms>` / `stacks off` samples the server thread's stack during ticks longer than
  `<ms>` and sorts the samples into smoothing, smoothing waiting on a chunk, other chunk waits,
  terrain generation and other. Measuring only: smoothing behaves exactly as before.
- `debug latency` now also reports deep coverage (cave transitions found and layers written below Y=-64, and the lowest write) and, for each structure reference that could not be read, whether its start chunk had no holder or a holder short of FULL whose structure-start stage was already readable.
- `debug latency` now also says what became of each natural cave floor or ceiling below Y=-64 (not layerable, blocked, unchanged, fluid, waiting on a neighbour or the tick budget, written, or written but changed back), with the first few positions found and written. The exact-pack route also runs in a FreeTerraForged world whose floor is Y=-256 (default preset, world depth 256) and checks that it really reaches that floor and finds an eligible deep floor or ceiling.
- The route now logs each chunk's finish time, and `compare_arms.py` compares two runs on the chunks both finished by the same cutoff, separately from chunks only one run finished, with unfinished counts for each. The deep run watches a known eligible floor below Y=-64 as its positive control.
- The deep run now reads the positive-control block (4378,-225,71) with a new non-loading `debug latency block` read, saves, restarts cleanly on the same world with smoothing off, and reads it again, in both the smoothing and no-smoothing runs. It fails if the block changed across the restart, or if smoothing left it the same as the natural block. The region file stays on the CI runner; only its hash is logged.
