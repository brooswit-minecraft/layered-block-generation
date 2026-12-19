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
