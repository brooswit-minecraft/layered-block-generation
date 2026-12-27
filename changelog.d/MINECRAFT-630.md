bump: minor

### Changed
- Underground/overhang smoothing no longer stops 48 blocks below the natural surface or after
  the sixth transition in a column. Every eligible exposed cave floor/ceiling and overhang is now
  scanned across the full dimension height, from its own min to max build limit, including deep
  caves and high detached/floating terrain. Bedrock, structure protections, material/support
  rules, chunk-seam consistency, fresh-chunks-only behaviour and the opt-out are unchanged; air,
  fluid and unsupported material are still never converted.
- The underground/overhang pass is now itself budgeted and resumable per chunk, at Y-level/
  transition granularity (not a whole column at a time): a single tall/custom dimension column or
  transition-dense chunk can no longer make one tick's processing arbitrarily long. A chunk whose
  underground pass isn't finished resumes on a genuinely later tick (reusing the existing
  chunk-load queue), never repeatedly within the one tick that started it.
- Fixed: a border halo column's neighbour chunk readiness is now re-checked on every resumed Y
  slice (not just when that column's scan started), so a neighbour that unloads between slices is
  never read into -- it is abandoned (contributing no transitions) instead of forcing a synchronous
  chunk load.
- Fixed: the surface pass's block writes are now budgeted the same way as the underground pass
  (one column's worth of writes per step, not all 256 in one unbudgeted call), so a coinstalled
  mod that hooks every block change (observed with Sable) can no longer make a single chunk's
  surface smoothing dominate a tick.
- Fixed: the surface pass now additionally caps itself at 16 columns per call (well below its own
  256-column total), since the shared per-chunk step budget happened to equal that total and so
  did not, on its own, actually spread a single chunk's surface writes across more than one tick.
- Fixed: that 16-column surface-write cap is now a single budget SHARED across every chunk drained
  in the same tick (reset once per level per tick), not a separate allotment per chunk -- a per-
  chunk-only cap still let up to 16 ready chunks each spend their own full share in one tick (256
  aggregate writes), the same exposure just spread across chunks instead of within one.
- Fixed: the shared surface-write budget now charges the real number of block writes a column
  needs (0, 1, or 2), not one flat unit per column -- a rising grass/snow column writes twice (the
  new layered cell, then the dirt/snow conversion underneath), so the promised 16-write cap was
  not an actual limit on real writes. A column whose own whole operation doesn't fit what remains
  this tick is deferred entirely intact (nothing written, cursor unchanged), never half-applied.
- Fixed: a resumed halo-column read could still force a synchronous chunk load even right after
  confirming the chunk was loaded, because the check (`hasChunk`) and the read (`getBlockState`)
  were two separate calls with a gap between them. Every halo column, border or interior, now
  resolves its own chunk fresh each step via a single non-forcing lookup and reads block state
  directly off that same reference, so a check can never go stale before the read it gates.
- Fixed: the same check-then-read gap in the surface pass's own border natural-height reads (used
  to seed both the surface target heights and the halo scan's own starting depth) -- now resolved
  the same race-proof way, falling back to the nearest already-known interior column's height when
  a neighbour isn't loaded, same as before.
- Fixed: the non-forcing chunk lookup itself (`loadedChunkOrNull`) could still synchronously block
  on an ALREADY in-flight load it never requested -- `load=false` only skips adding a new ticket,
  it does not skip waiting on a load ticketed by something else (a nearby player, or Sable's own
  plot-chunk bookkeeping). Every halo/border read, and the structure-bounds lookup that used a
  separate `hasChunk`-then-forcing-`getChunk` pair of its own, now resolve through a genuinely
  non-waiting lookup that reads a chunk's own already-completed load future without ever blocking
  on it, and without returning a chunk that is still mid-load.
- Fixed: that same non-waiting lookup could still throw if the chunk's own load future completed
  exceptionally or was cancelled, escaping into an unrelated tick instead of being treated as
  unavailable the same as an incomplete one.
- Fixed: a chunk's own structure data (or a referenced structure's) not being visible yet through
  the non-waiting lookup was silently treated as permanent -- either "this chunk merely has no
  structures" or "protect this chunk forever" -- rather than as a gap that is exactly as transient
  as any other not-yet-ready chunk. Both now retry on a later tick instead of being silently
  skipped or permanently protected.
- Fixed: the non-waiting lookup itself used to read a ticket-level-driven "is this chunk currently
  being kept loaded" signal, which can reset to not-yet-ready whenever nearby ticket levels
  fluctuate even long after the chunk's real terrain data is finished generating -- in practice
  this meant a retry could wait indefinitely. It now reads the chunk's own generation-completion
  signal instead, which is set once generation reaches the chunk and never reset afterward.
- Fixed: a freshly generated chunk whose own load notification fires before it is fully promoted
  (which the game explicitly permits) could fail the queue's own readiness check on its very first
  attempt and be parked waiting for a reload that would never come for a chunk that simply stays
  loaded, silently stranding its smoothing forever. That readiness check no longer conflates "not
  yet fully promoted" with "genuinely unloaded" -- only the latter is parked; the former resumes on
  a later tick the same way any other not-yet-finished chunk already does.
- Fixed: the border-column natural-height read (an already-resolved neighbour `ChunkAccess`,
  used for every halo/border sample) and the chunk's own natural-height read disagreed with each
  other on the same column's real topmost solid block by exactly one -- `ChunkAccess.getHeight`
  already returns one less than the raw heightmap value, but the code subtracted one from it
  again on top of that, landing one block too low (on the dirt a grass block sits on, not the
  grass block itself) every time. This silently misclassified real grassy surfaces as plain ones
  along chunk borders and skipped their layered-grass conversion.
- Fixed: once a chunk's own smoothing had already started, resuming it on a later tick read and
  wrote that chunk's own blocks straight through the level without re-confirming it was still
  ready, the same gap already closed for every neighbour read. The chunk is now re-confirmed ready
  every time its own resumption continues; if it is not, that tick's resumption is deferred
  entirely (nothing read, nothing written) rather than risking the same force/wait-capable path.
- Fixed: the surface pass's shared per-tick write-count cap assumed every real write costs about
  the same, which is not true with some other coinstalled mods' own write hooks (observed with
  Sable) -- a write-count cap alone is not a truthful bound on processing TIME when an individual
  write can cost far more than assumed. A genuine wall-clock ceiling now applies alongside the
  existing count: once elapsed, further surface writes for that tick stop regardless of how much
  write-count technically remains, and resume on a later tick exactly like running out of count
  already does.
- Fixed: that new wall-clock ceiling could itself stall all progress indefinitely on a
  persistently busy tick, if enough other work consistently used up the whole ceiling before this
  mod's own surface pass ever got a turn -- every tick would then find no time left before writing
  anything at all, repeating forever. The very first column's worth of work each tick is now
  always let through regardless of the ceiling, guaranteeing real forward progress every tick
  while every write after that first one stays bounded exactly as before.
- Changed: the surface pass's own block reads and writes now go through the one chunk reference
  already resolved for that whole chunk's resumed work, instead of each independently re-resolving
  it through the level. Reducing (though, without the exact coinstalled mod in hand to confirm
  against, not proven to eliminate) how many times that resolution happens per write is aimed
  specifically at a measured stall where a coinstalled mod's own hook on that resolution made each
  real write far more expensive than throttling how many begin per tick alone could address.
- Fixed: a persisting tick-time stall with that coinstalled mod (Sable), even after the chunk-reuse
  change above, was traced to Sable's own per-block-change hook (`LevelChunkMixin`, wrapping
  `LevelChunkSection.setBlockState` directly -- unavoidable for any write regardless of call path)
  and its own 6-face-adjacent neighbour check (`VoxelNeighborhoodState`): for a column at a chunk
  edge, that check's cross-chunk neighbour lookup (`LevelAccelerator.grabChunkFast`) first tries
  Sable's own ticket-level-driven fast path and, on a miss, falls back to a forcing/blocking chunk
  load of its own. A border surface column's write could trigger exactly that fallback whenever the
  specific adjacent chunk(s) Sable would need weren't loaded yet. Border columns now check, via this
  mod's own reliable non-forcing lookup, that every adjacent chunk their own write could cause Sable
  to look at is already loaded; if not, that column's write defers to a later tick, the same as any
  other not-yet-ready dependency, instead of writing and letting Sable force the load.
- Fixed: that border-readiness check only confirmed a neighbour chunk had finished GENERATING, not
  whether Sable's own fast path (which checks a different, ticket-level-driven signal) would
  actually hit -- the two can disagree under ticket churn, in which case Sable's own fast path still
  misses and forces its own load regardless of what this mod found. Readiness now requires both
  signals together before treating a border write as safe.
- Fixed: that same ticket-level readiness check used a raw "is this future done yet" signal, which
  is also true for a normally-completed but UNSUCCESSFUL result and for an exceptionally completed
  or cancelled one -- only a genuine success actually means Sable's own fast path would hit. It now
  distinguishes a real success from all three other cases before treating a neighbour as ready.
- Fixed: the underground/overhang pass's own border writes had no readiness check at all, entering
  the identical Sable hook the surface pass's check already guarded against -- now gated the same
  way, deferring that one transition (unwritten, un-advanced) rather than writing straight through.
- Fixed: a single border column whose own write wasn't ready used to stall every other column behind
  it for the rest of that call, in both the surface and underground/overhang passes, even columns
  with no border dependency of their own. Each pass now sweeps past a not-yet-ready column and
  continues with a different one instead, so safe progress keeps happening while one specific edge
  is unavailable; the blocked column simply stays pending and is retried, in order, on a later sweep.
- Changed: the surface and underground/overhang passes now share one orchestration for that
  sweep-and-defer discipline, instead of each hand-rolling the same loop, so a fast test exercising
  it is exercising the real production code both passes run, not a separate reimplementation of it.
- Fixed: the underground/overhang pass's own reads (this column's own top/open/support block
  states) independently re-resolved this SAME chunk through the level on every single read,
  instead of through the one chunk reference already resolved once for that whole chunk's resumed
  work -- the exact per-access re-resolution shape already fixed for the surface pass, just never
  carried over to this one. Every read and write in this pass now goes through that same
  already-resolved chunk.
- Fixed: a rising grass/snow column's second write (the dirt/snow conversion underneath the new
  layered cell) used to happen unconditionally, right after the first, with no border-readiness
  re-check of its own -- the two writes always happened together or not at all. The second write
  now re-checks readiness fresh, immediately before it: if it has been lost since the first write
  happened, only the second write defers (never replayed, never dropped) and resumes, exactly once,
  on a later sweep -- the first write is never redone.
- Fixed: that deferred second write re-derived which conversion (dirt or snow) to apply from the
  block state AT RESUME time instead of the decision actually made when the column was first
  visited -- a deferral spanning ticks could silently reinterpret a still-pending snow conversion
  as a grass one. The original decision is now captured once and reapplied unchanged whenever the
  second write actually runs, however much later that is.
- Fixed: that deferred second write still applied its remembered conversion unconditionally,
  without confirming the block it is about to convert is still what it was when that decision was
  made -- a deferral spanning ticks leaves a real window for a player or another mod to replace it
  with something else, which would otherwise be silently overwritten. The second write now
  cancels (writes nothing, completes the column) instead of converting whenever the source block
  no longer matches what was originally observed.
- Fixed: with Sable installed, writes two blocks in from a chunk edge (and at chunk corners) could
  still force a synchronous neighbour chunk load. Sable recomputes the physics state of the changed
  block and of each of its six neighbours, so one write reads blocks up to two away, not one. The
  readiness guard now checks every neighbouring chunk within that reach, including the diagonal
  chunk at a corner, and defers the write until they are ready.
- Testing: a new GameTest places a real deep cave floor one block in from a chunk edge, holds the
  neighbouring chunk unavailable, and checks that nothing is written or charged while it waits and
  that the floor is written exactly once after the neighbour is ready, recording the one real
  write (the open block above the floor, air to a layered block). Held-back deep border
  transitions are also logged at DEBUG level. A resolution is logged as "Applied deferred ...
  write" only when a write actually ran and the chunk kept the requested state, with the written
  block and its old and new state; a transition that no longer needs a write is logged as
  "resolved with no write" instead, so a live run counts real writes, not cursor advances.
- Added: operator-only debug commands for checking the underground pass live. `/smoothslopes debug
  hold <x> <z>` (or `hold all`) makes the underground pass treat that chunk (or every chunk) as not
  ready for Sable, so every eligible floor or ceiling write within reach of it waits; `/smoothslopes
  debug release` lets them through. With DEBUG logging on, each deferred and applied line also
  lists the readiness of the chunk being smoothed and of every chunk the write needs. Off unless
  used; it only ever adds waits, and the surface pass ignores it. A hold applies only to the
  dimension it was set in and ends when that dimension unloads, so it never carries over to
  another dimension or to the next world opened after save and quit. `/smoothslopes debug status`
  reports what is held, how many chunks are in each smoothing pass, and how many underground
  writes are waiting for a neighbouring chunk right now, listing the lowest by position, so a live
  run can confirm writes are pending before releasing the hold. It works without DEBUG logging.
- Testing: regression tests pin the full-height reach on current main: a floor 249 blocks under the
  surface in a world whose floor is below vanilla's (the live check's Y=-169 case), every one of 82
  transitions in a 4,064-block-tall column, a dimension whose minimum height is above zero, and an
  overhang just under a tall dimension's ceiling. None of them probe outside the dimension's own
  build height.
