bump: patch

### Fixed
- `SmoothSlopesListener` no longer drains its whole per-level queue of newly generated chunks in a
  single tick. Pregeneration or fast exploration can enqueue far more chunks than one tick should
  process, and draining all of them synchronously recreated the same unbounded-tick/watchdog risk
  the runtime hook itself was fixed for -- now at most 16 chunks are smoothed per level per tick,
  the rest staying queued for a later tick.
