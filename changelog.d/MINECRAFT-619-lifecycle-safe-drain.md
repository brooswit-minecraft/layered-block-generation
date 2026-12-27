bump: patch

### Fixed
- `SmoothSlopesListener`'s bounded per-tick queue could still process (or, if skipped, permanently
  drop) a queued chunk that unloaded again before its turn -- processing it anyway forced a reload
  from the main thread, recreating the ServerHangWatchdog risk this listener exists to avoid, while
  dropping it meant a genuinely new chunk could go unsmoothed forever. A queued position is now
  only smoothed while its chunk is actually loaded.
- An unloaded position is no longer left on the active queue to be re-checked every tick either --
  that was itself an unbounded, repeated per-tick scan for a pregenerator or fast explorer that
  outruns the per-tick cap and never revisits. Deferral is event-driven instead: an unloaded
  position is parked and costs nothing on any later tick, and is only reactivated by an actual
  chunk-load event naming that exact position again (new generation or an ordinary reload alike),
  at which point it rejoins the active queue for the next tick's bounded drain.
- How many positions are even inspected (polled plus readiness-checked) per tick is itself bounded
  separately from how many are actually smoothed, so a single tick whose active queue happens to
  be entirely not-ready yet (a pregenerator's burst that already unloaded again before this tick
  saw any of it) cannot poll and park an unbounded backlog in one tick either.
- A level's active queue and parked set are both dropped entirely when that level unloads
  (including server shutdown), so nothing lingers referencing a level that no longer exists.
