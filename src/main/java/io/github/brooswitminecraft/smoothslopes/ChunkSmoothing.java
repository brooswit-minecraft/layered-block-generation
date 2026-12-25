package io.github.brooswitminecraft.smoothslopes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.brooswitminecraft.layeredslopes.Anchor;
import io.github.brooswitminecraft.layeredslopes.LayerMath;
import io.github.brooswitminecraft.layeredslopes.LayeredBlock;
import io.github.brooswitminecraft.layeredslopes.LayeredSlopesMod;
import io.github.brooswitminecraft.smoothslopes.UndergroundTransitionScan.Transition;

import it.unimi.dsi.fastutil.longs.LongSet;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;

/**
 * MINECRAFT-619: runs once per newly generated chunk -- in every dimension, tagged or not, see
 * {@link SmoothSlopesListener} -- and replaces 1-block steps on the surface, and underground, with
 * layered blocks, so slopes are smoother. It only edits the chunk's own columns. Its target comes
 * from the generator's own natural heights ({@link SurfaceSmoother}), so two neighbouring chunks
 * agree along their edge.
 *
 * <p>Originally a worldgen {@code Feature} invoked through a biome modifier, which only ever
 * reaches biomes a datapack explicitly tags (vanilla's own three dimension-category tags, or
 * whatever a mod's own biomes carry). That left a custom/private dimension whose biomes carry none
 * of those tags unsmoothed, which the ticket requires covering. {@link SmoothSlopesListener}'s
 * {@code ChunkEvent.Load}/tick hook calls {@link #smoothSection} unconditionally for every freshly
 * generated chunk instead, so biome/dimension tagging no longer matters at all.
 *
 * <p>It leaves a column alone unless the surface is plain natural ground: the top block must have
 * a layered form, the cell above it must be air (no trees, plants or water), the cell below must
 * be solid, and the column must not fall inside a generated structure's footprint (village,
 * outpost, etc. -- checked PER PIECE, not one box for the whole structure: {@code
 * StructureStart.getBoundingBox()} is the union of every piece's own box, which for a structure
 * with winding, scattered pieces -- a mineshaft's tunnels, most of all -- can be far larger than
 * anything actually built. {@code structure.adjustBoundingBox(piece)} still runs per piece, since
 * it inflates by 12 blocks on every side whenever the structure declares terrain adaptation -- the
 * margin a village's or outpost's own blending needs kept around each piece so an open plaza or a
 * building's terrain-adaptation beard stays protected even with nothing placed directly above it.
 * If a structure merely referenced from this chunk cannot be resolved (its start chunk is not
 * loaded), the whole chunk is left untouched rather than risk smoothing part of its footprint --
 * see {@link #structureBoundsNear} and {@link StructureProtection}). These material/cover/support/
 * structure checks are shared by both the surface and underground passes. A thin vanilla snow
 * layer counts as plain ground in its own right: unlike every other natural ground top, it doesn't
 * block motion ({@code Blocks.SNOW} is {@code forceSolidOff}), so it has to be explicitly
 * discovered in {@link #groundHeight} rather than simply being the block the usual height scan
 * stops on. Once discovered, smoothing can thicken or thin it exactly like any other material,
 * directly in its own cell, so the result always sits flush with whatever is solid beneath it --
 * resolved to {@link LayeredSlopesMod#LAYERED_SNOW_BLOCK} directly here rather than through
 * {@link SmoothMaterials}, so this stays a worldgen-only behaviour and does not also make thin snow
 * erodible or hand-gradable like a registered material would. The one place that needs its own
 * case is a rising surface, where the snow's own cell has to become a genuinely full block first --
 * unlike every other natural ground top, thin snow is not already a full cube, so a new cell added
 * above it would otherwise float. Roads and farms have no layered form at all, so they are
 * untouched for a different reason. Gated by {@code worldgenSmoothing}.
 *
 * <p>MINECRAFT-619: after the surface pass, each column is also scanned downward for exposed cave
 * floors and ceilings (an overhang's underside is the exact same problem upside down -- see
 * {@link CaveTransitionMath}) and those get the same 1-block-step smoothing, including the same
 * structure-footprint check (a structure's footprint is an X/Z box, so it protects a structure's
 * own basement/foundation voids the same as its surface). Unlike the surface's natural heightmap,
 * a cave is not continuous between neighbouring columns, so a neighbour contributes to the
 * averaging kernel only when it has a transition of the same kind at a comparable depth; otherwise
 * the centre's own value stands in (a no-op contribution), which is why an isolated single-column
 * pocket is simply left alone rather than being guessed at.
 *
 * <p>MINECRAFT-630: the scan runs the full column, from the natural surface down to the
 * dimension's own {@code getMinBuildHeight()} -- no surface-relative depth cutoff and no
 * per-column transition-count cutoff, so a floating island's exposed underside or a deep cave's
 * Nth floor/ceiling is found regardless of how far it sits from the generated surface.
 *
 * <p>MINECRAFT-630 review: a column-granular budget (process N whole columns per call) does not
 * actually bound processing TIME -- each column's own scan is still one unbounded-height walk, so
 * a single tall/custom dimension column can dominate a "budgeted" call anyway. The underground
 * pass is instead resumable at Y-level/transition granularity: {@link #continueChunk} processes
 * one Y examined (during the halo scan, {@link #stepHaloColumn}) or one transition smoothed
 * (during interior smoothing, {@link #stepInteriorColumn}) per unit of {@link #CHUNK_STEP_BUDGET},
 * persisting exactly where it left off -- inside a column, not just between columns -- in
 * {@link ChunkProgress}. {@link #smoothSection} returns an unfinished status until every halo
 * column is scanned and every interior transition smoothed.
 *
 * <p>A not-done chunk must also not simply be re-queued into the SAME tick's active queue --
 * {@link SmoothSlopesListener} collects not-done positions separately while draining and only
 * appends them back onto the queue after that tick's drain finishes, so a chunk's next slice is
 * deferred to a genuinely later tick, never resumed repeatedly within the one tick that started
 * it (see {@link SmoothSlopesListener#onLevelTick}).
 *
 * <p>MINECRAFT-630 Zippy acceptance (Sable coinstalled): the surface pass was left eager/unbudgeted
 * on the assumption that 256 heightmap-seeded READS were cheap -- but its block WRITES ({@link
 * #stepSurfaceColumn}'s own {@link #set}) are not free when a coinstalled physics mod like Sable
 * hooks every block change: live JFR evidence showed {@code SmoothSlopesListener.drain ->
 * ChunkSmoothing.startChunk -> smoothColumn -> set -> Sable handleBlockChange ->
 * VoxelNeighborhoodState -> ServerChunkCache.getChunk} on the sampled server stack (naming the
 * then-current method; its decision logic is {@link #stepSurfaceColumn} now), with tick time
 * during fresh-terrain generation far above a warmed, stationary control. The surface pass is now
 * budgeted exactly like the halo/interior passes, as the SAME chunk's phase 0 (one column's {@link
 * #stepSurfaceColumn} call per step) -- so Sable's own per-write neighbourhood cost is contained
 * by the same per-tick budget as everything else, instead of all 256 of a chunk's writes landing
 * in one unbudgeted call.
 */
public final class ChunkSmoothing {
    private ChunkSmoothing() {}

    private static final int HALO_SIZE = 18; // the chunk's own 16x16 plus a one-block border on every side
    private static final int HALO_COLUMNS = HALO_SIZE * HALO_SIZE; // 324
    private static final int CHUNK_COLUMNS = 16 * 16; // 256

    /**
     * How far, in blocks, a column has to move before a tuft of short grass on it makes way.
     * Everything else that grows keeps its ground as it is, but short grass covers so much gentle
     * land that leaving every tuft on its old step would leave the hill bumpy.
     */
    private static final double SHORT_GRASS_MAKES_WAY = 4.0 / 16.0;

    /**
     * How many steps of this chunk's work -- one surface column written ({@link #stepSurfaceColumn}),
     * one cave-scan step ({@link #stepHaloColumn}), or one interior transition smoothed
     * ({@link #stepInteriorColumn}) -- {@link #smoothSection} does per call. Each unit is one block write,
     * one already-found transition's write decision, or one cave-scan step -- never a whole
     * column. A cave-scan step reads one Y, or reads on down to the bottom of its own 16-block
     * section while the first half of this tick's shared time window lasts (reads only; see
     * {@link HaloColumnScan#stepBatched} and {@link TickWriteBudget#readTimeRemains}). So this
     * stays a real time bound regardless of how tall the dimension is, how transition-dense a
     * column turns out to be, or how expensive a coinstalled mod's own block-change hook (e.g.
     * Sable's) makes each individual write.
     */
    private static final int CHUNK_STEP_BUDGET = 256;

    /**
     * MINECRAFT-630 Zippy acceptance: {@link #CHUNK_STEP_BUDGET} happens to equal
     * {@link #CHUNK_COLUMNS}, so without its own, smaller cap the surface pass's block WRITES
     * (the expensive path the live JFR evidence sampled, coinstalled with Sable) would still all
     * land in a single call -- a shared budget that merely doesn't exceed a phase's own total
     * isn't actually bounding that phase.
     *
     * <p>MINECRAFT-630 review (follow-up): a PER-CHUNK cap alone still allows an aggregate
     * {@code MAX_CHUNKS_PER_TICK} x this many writes in one tick ({@link
     * SmoothSlopesListener#onLevelTick} can drain that many ready chunks in a single call) --
     * exactly the same 256-writes-per-tick exposure, just spread across chunks instead of within
     * one. This is now a genuinely SHARED, per-level, per-TICK budget: {@link #beginTick} resets
     * each level's {@link TickWriteBudget} to this value once per tick, and every chunk drained
     * that tick charges the SAME instance for its own real write cost (see {@link #stepSurfaceColumn})
     * -- so no matter how many chunks are active, the whole tick's worth of Sable-hooked surface
     * writes, across every one of them combined, never exceeds this.
     *
     * <p>MINECRAFT-630 review (correction): this charges the REAL number of {@code set} calls a
     * column needs, not one unit per column -- a rising grass/snow column
     * ({@code RISE_WITH_GRASS_CONVERSION}/{@code RISE_WITH_SNOW_CONVERSION}) needs two. {@link
     * #stepSurfaceColumn} computes a column's whole plan and its real cost BEFORE writing anything,
     * and defers the ENTIRE column -- untouched, cursor unchanged -- if what remains this tick
     * can't cover that whole cost, rather than ever writing only half of a two-write column.
     */
    private static final int TICK_SURFACE_WRITE_BUDGET = 16;

    /**
     * MINECRAFT-630 review (Zippy, comments 58273/58275): the write-COUNT cap above assumed each
     * real write costs roughly the same -- a matching Sable playtest measured a 9.746s "behind"
     * warning and a 55.1s capture with a 47.43ms mean / 395.60ms p99 / 483.87ms max sampled tick
     * time, with server samples joining Sable's own {@code LevelAccelerator.grabChunkFast} to
     * {@link #applySurfacePlan} -- i.e. {@link #TICK_SURFACE_WRITE_BUDGET}'s 16 writes were NOT a
     * truthful time bound once a coinstalled mod's write hook is this much more expensive than
     * assumed. This is a genuine wall-clock ceiling on top of the existing count, picked as a
     * small, conservative slice of an ordinary 50ms tick: generous enough that it would rarely
     * bind under the ASSUMED cheap-write cost (16 writes finishing well under 2ms), but a real
     * backstop against exactly the measured case where it doesn't.
     */
    private static final long TICK_SURFACE_TIME_BUDGET_NANOS = 2_000_000L; // 2ms

    /**
     * This level's remaining surface and interior write allotment for the CURRENT tick, shared across every
     * chunk's own {@link #continueChunk} call within it; reset by {@link #beginTick}. {@link
     * TickBudgetRegistry} is the actual reset-once-per-key-per-tick/shared-instance-lookup seam
     * both this and {@link #continueChunk} delegate to -- pure and generic specifically so a fast
     * test can drive this EXACT seam (not a reimplementation of it) with a plain stand-in key.
     */
    private static final TickBudgetRegistry<ServerLevel> WRITE_BUDGET_THIS_TICK =
            new TickBudgetRegistry<>(TICK_SURFACE_WRITE_BUDGET, TICK_SURFACE_TIME_BUDGET_NANOS);

    /**
     * Resets this level's shared write budget for a new tick. {@link
     * SmoothSlopesListener#onLevelTick} calls this once per level per tick, before draining any
     * chunks -- so every chunk drained in that same tick shares one {@link TickWriteBudget}, never
     * each getting their own independent {@link #TICK_SURFACE_WRITE_BUDGET}.
     */
    static TickWriteBudget beginTick(ServerLevel level) {
        WRITE_BUDGET_THIS_TICK.beginTick(level, System.nanoTime());
        return WRITE_BUDGET_THIS_TICK.forKey(level);
    }

    /** Per-level, per-chunk smoothing progress, surviving across multiple {@link #smoothSection} calls. */
    private static final Map<ServerLevel, Map<ChunkPos, ChunkPlan>> CHUNK_PROGRESS = new ConcurrentHashMap<>();

    /** Shared natural surface/structure snapshot; section cursors and cave halos are allocated lazily. */
    static final class ChunkPlan {
        final int[][] natural;
        final List<StructureBounds> structures;
        final int highestSurface;
        final Map<Integer, ChunkProgress> sections = new java.util.HashMap<>();
        final Map<Long, Boolean> originalSolidity = new java.util.HashMap<>();
        /** The 3x3 chunks' natural heights, filled in as each one is first seen; see {@link #surfaceTargets}. */
        final NaturalHeights[] around = new NaturalHeights[9];
        /** Sections holding natural surface that has not been smoothed yet. */
        final java.util.Set<Integer> surfaceSections = new java.util.HashSet<>();
        /** Loaded from a save with only its surface left to do; its sections were queued for that alone. */
        final boolean resumed;
        double[] targets;
        int finished;

        ChunkPlan(ChunkProgress initial, boolean resumed) {
            this.resumed = resumed;
            natural = initial.natural;
            structures = initial.structures;
            highestSurface = java.util.Arrays.stream(natural).flatMapToInt(java.util.Arrays::stream)
                    .max().orElse(Integer.MIN_VALUE);
            for (int dx = 1; dx <= 16; dx++) for (int dz = 1; dz <= 16; dz++) {
                surfaceSections.add(natural[dx][dz] - 1 >> 4);
            }
        }
    }

    /**
     * Chunks this server run saw being generated and has not finished: their whole column of
     * sections is queued or parked. Any other chunk with a pending record was left unfinished by
     * an earlier run.
     */
    private static final Map<ServerLevel, java.util.Set<ChunkPos>> GENERATED_THIS_RUN = new ConcurrentHashMap<>();

    /**
     * A section's smoothing state between budgeted {@link #smoothSection} calls: the structure bounds
     * and natural heights resolved once on the chunk's first visit (both read-only and cheap), the
     * resumable surface-column cursor (phase 0), the 18x18 halo's cave-transition lists (filled in
     * as each halo column's own scan finishes, phase A) with its own resumable cursor, and the
     * interior-smoothing cursor (phase B, which only advances once phase A is fully done).
     *
     * <p>Package-private (not {@code private}), same reason as {@link #stepSurfaceColumn} below:
     * {@link CoinstalledGameTests} constructs one directly to drive a real deferred-conversion
     * scenario against real {@link BlockState}s, as a production-path regression.
     */
    static final class ChunkProgress {
        final int[][] natural;
        final List<StructureBounds> structures;
        final int sectionMinY;
        final int sectionMaxY;
        final ChunkPlan plan;
        @SuppressWarnings("unchecked")
        final List<Transition>[][] halo = new List[HALO_SIZE][HALO_SIZE];

        // Surface cursor (phase 0): a round-robin sweep over all CHUNK_COLUMNS columns (see
        // ColumnSweep) -- not a linear 0..255 walk. A column whose own write would risk Sable's
        // forcing fallback (see borderNeighboursReady) defers (ColumnSweep.StepOutcome.DEFER) and
        // the sweep moves on to a different column instead, so one blocked border column never
        // stalls every other column behind it (MINECRAFT-630 review, comment 58414/58415).
        //
        // MINECRAFT-630 review (comment 58484): a RISE_WITH_GRASS_CONVERSION/RISE_WITH_SNOW_CONVERSION
        // column needs TWO writes, and the second one can be a border write too -- most columns are
        // one step, but one of these becomes two the moment stepSurfaceColumn discovers it (see
        // surfaceStepCount, read lazily AFTER each step so this can grow from 1 to 2 mid-column).
        //
        // MINECRAFT-630 review (comment 58497/58498): the deferred second write must apply the
        // SAME conversion step 0 actually decided on, not whatever step 1 re-derives from the
        // block state AT RESUME TIME -- a deferral can span ticks, and this chunk's own top block
        // is not touched again by anything else in the meantime, but re-deriving "is it snow right
        // now" and defaulting to dirt otherwise silently reinterprets a still-pending SNOW
        // conversion as a grass one the moment anything (even this same pass, mid-resume) makes it
        // momentarily read as not-snow. surfaceSecondWriteIsSnow remembers step 0's own real
        // decision; step 1 reads it back rather than re-deciding.
        //
        // MINECRAFT-630 review (comment 58503/58504): remembering WHICH conversion isn't enough on
        // its own -- step 1 must also confirm top's own source state is STILL what step 0 actually
        // observed before applying that conversion to it. A deferral spanning ticks leaves a real
        // window for a player or another mod to replace top with something else entirely; blindly
        // applying the remembered conversion anyway would silently overwrite that replacement.
        // surfaceExpectedTopState remembers the exact state step 0 saw; step 1 cancels (writes
        // nothing, advances as done) instead of converting if it no longer matches.
        final ColumnSweep surfaceWork = new ColumnSweep(CHUNK_COLUMNS, this::surfaceStepCount);
        final boolean[] surfaceNeedsSecondWrite = new boolean[CHUNK_COLUMNS];
        final boolean[] surfaceSecondWriteIsSnow = new boolean[CHUNK_COLUMNS];
        final BlockState[] surfaceExpectedTopState = new BlockState[CHUNK_COLUMNS];
        // Keep the intended state, not a readback that could already be another mod's replacement.
        // None of this survives a restart; NaturalHeights.halfRaised does, and step 0 fills these
        // in again from it.
        final BlockState[] expectedCover = new BlockState[CHUNK_COLUMNS];

        // Only without a plan (CoinstalledGameTests), where no neighbouring chunk is known.
        private double[] loneTargets;

        /** The wanted height of the chunk's own column (dx, dz). */
        double target(int dx, int dz) {
            if (plan != null) return plan.targets[dx * 16 + dz];
            if (loneTargets == null) loneTargets = GentleSlope.targets(GentleSlope.padded(natural));
            return loneTargets[dx * 16 + dz];
        }

        private int surfaceStepCount(int col) {
            return surfaceNeedsSecondWrite[col] ? 2 : 1;
        }

        // Halo-scan cursor (phase A): haloColumn in [0, HALO_COLUMNS]; haloColumn == HALO_COLUMNS means phase A is done.
        // haloScan is null exactly when haloColumn's own scan has not started yet. Every column's
        // own chunk is re-resolved fresh each step via loadedChunkOrNull -- no border/interior
        // distinction kept here any more (MINECRAFT-630 review: that distinction is what let an
        // interior column skip the stillLoaded recheck it also needs).
        int haloColumn;
        HaloColumnScan.State haloScan;

        // Interior-smoothing cursor (phase B, only advances once phase A is fully done): same
        // ColumnSweep discipline as surfaceWork, now ALSO guarded against Sable's forcing
        // fallback at a border column's own real write (see smoothTransition) -- but with a
        // PER-COLUMN step count (its own cached transition list's size, read lazily since halo
        // isn't fully populated until phase A finishes), since a column's own transitions must
        // still complete in order, one write-decision at a time.
        final ColumnSweep interiorWork = new ColumnSweep(CHUNK_COLUMNS, this::haloTransitionCount);
        // (col, transition index) -> transitions held back for an unready neighbour, for
        // noteBorderDeferral's log and the /smoothslopes debug status report only.
        final Map<Long, PendingTransitions.Pending> deferredInterior = new java.util.HashMap<>();

        ChunkProgress(int[][] natural, List<StructureBounds> structures) {
            this(natural, structures, Integer.MIN_VALUE, Integer.MAX_VALUE, null);
        }

        ChunkProgress(int[][] natural, List<StructureBounds> structures, int minY, int maxY) {
            this(natural, structures, minY, maxY, null);
        }

        private ChunkProgress(int[][] natural, List<StructureBounds> structures, int minY, int maxY, ChunkPlan plan) {
            this.natural = natural;
            this.structures = structures;
            this.sectionMinY = minY;
            this.sectionMaxY = maxY;
            this.plan = plan;
        }

        boolean owns(int y) { return y >= sectionMinY && y <= sectionMaxY; }

        private int haloTransitionCount(int col) {
            return halo[col / 16 + 1][col % 16 + 1].size();
        }

        boolean surfaceDone() {
            return surfaceWork.allDone();
        }

        boolean haloDone() {
            return haloColumn >= HALO_COLUMNS;
        }

        boolean done() {
            return surfaceDone() && haloDone() && interiorWork.allDone();
        }
    }

    /**
     * A summary for diagnosis, printed by the test-only QA fixture mod: the level's in-progress
     * chunks by pass and every underground write waiting right now for a neighbouring chunk. Reads
     * only. Runs on the server
     * thread, like every other access to this progress.
     */
    static String pendingReport(ServerLevel level, int limit) {
        Map<ChunkPos, ChunkPlan> levelProgress = CHUNK_PROGRESS.getOrDefault(level, Map.of());
        int surface = 0;
        int halo = 0;
        int interior = 0;
        List<PendingTransitions.Pending> pending = new ArrayList<>();
        for (ChunkPlan plan : levelProgress.values()) for (ChunkProgress progress : plan.sections.values()) {
            if (!progress.surfaceDone()) {
                surface++;
            } else if (!progress.haloDone()) {
                halo++;
            } else if (!progress.interiorWork.allDone()) {
                interior++;
            }
            pending.addAll(progress.deferredInterior.values());
        }
        return PendingTransitions.report(new PendingTransitions.Phases(surface, halo, interior), pending, limit);
    }

    /** Clears a level's in-progress smoothing work, e.g. on level unload. */
    static void forgetLevel(ServerLevel level) {
        CHUNK_PROGRESS.remove(level);
        GENERATED_THIS_RUN.remove(level);
        WRITE_BUDGET_THIS_TICK.forget(level);
    }

    /**
     * Measures and saves a newly generated chunk's natural surface, before anything changes it.
     * Reads only {@code chunk} itself, so it is safe while that chunk is still being loaded.
     */
    static void rememberNaturalHeights(ServerLevel level, ChunkAccess chunk) {
        SmoothSlopesAttachments.save(chunk, measure(level, chunk, true));
        GENERATED_THIS_RUN.computeIfAbsent(level, l -> ConcurrentHashMap.newKeySet()).add(chunk.getPos());
    }

    /**
     * The sections of a chunk from an earlier run whose surface was still waiting to be smoothed
     * when it was saved; empty for every other chunk. A chunk without saved heights, so any chunk
     * from before this version, is never waiting.
     */
    static java.util.Set<Integer> unfinishedSurface(ServerLevel level, ChunkAccess chunk) {
        NaturalHeights heights = SmoothSlopesAttachments.heightsOf(chunk);
        if (heights == null || !heights.pending()
                || GENERATED_THIS_RUN.getOrDefault(level, java.util.Set.of()).contains(chunk.getPos())) {
            return java.util.Set.of();
        }
        java.util.Set<Integer> sections = new java.util.HashSet<>();
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) sections.add(heights.ground(x, z) - 1 >> 4);
        return sections;
    }

    /** Somebody built or dug here: if this column's surface is still waiting, it stays as they left it. */
    static void noteEdit(ServerLevel level, BlockPos pos) {
        ChunkAccess chunk = loadedChunkOrNull(level, pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) return;
        NaturalHeights heights = SmoothSlopesAttachments.heightsOf(chunk);
        if (heights != null && heights.markEdited(pos.getX() & 15, pos.getY(), pos.getZ() & 15)) {
            chunk.setUnsaved(true);
        }
    }

    /** Smoothing is off, so a chunk still waiting is existing land from here on. */
    static void surfaceFinished(ChunkAccess chunk) {
        NaturalHeights heights = SmoothSlopesAttachments.heightsOf(chunk);
        if (heights != null && heights.pending()) {
            heights.surfaceFinished();
            chunk.setUnsaved(true);
        }
    }

    private static NaturalHeights measure(ServerLevel level, ChunkAccess chunk, boolean justGenerated) {
        int minY = level.getMinBuildHeight();
        int x0 = chunk.getPos().getMinBlockX();
        int z0 = chunk.getPos().getMinBlockZ();
        int[] ground = new int[NaturalHeights.COLUMNS];
        for (int i = 0; i < ground.length; i++) {
            ground[i] = groundHeight(chunk, minY, x0 + (i >> 4), z0 + (i & 15), !justGenerated);
        }
        return NaturalHeights.capture((x, z) -> ground[x * 16 + z],
                (x, z) -> liquidTop(chunk, ground[x * 16 + z], x0 + x, z0 + z), justGenerated);
    }

    /** Top of the liquid standing on a column's ground, or the ground itself where it is dry. */
    private static int liquidTop(ChunkAccess chunk, int ground, int x, int z) {
        if (ground >= chunk.getMaxBuildHeight() || chunk.getFluidState(new BlockPos(x, ground, z)).isEmpty()) {
            return ground;
        }
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x,
                HeightmapConvention.startYFromChunkHeight(chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x & 15, z & 15)), z);
        while (pos.getY() > ground && chunk.getFluidState(pos).isEmpty()) {
            pos.move(0, -1, 0);
        }
        return Math.max(ground, pos.getY() + 1);
    }

    /** Chunks that are loaded right now; never loads or waits for one. A test can hand in its own. */
    @FunctionalInterface
    interface LoadedChunks {
        ChunkAccess orNull(int chunkX, int chunkZ);
    }

    /**
     * Works out the whole chunk's wanted surface heights, once, as soon as the natural heights of
     * all eight neighbours are known. A neighbour that is not loaded is waited for: guessing that
     * the land simply goes on flat would bend a long slope at the chunk edge, and asking for the
     * neighbour would force it to load. What has been seen of a neighbour is kept, so it may unload
     * again meanwhile.
     *
     * <p>A neighbour without saved heights was generated by an older version of this mod, without
     * it, or with smoothing off. Its present blocks are then measured once, with a layered top
     * rounded to a whole block as before, and saved, so every new chunk beside it sees the same
     * numbers. The neighbour's own blocks are not changed.
     *
     * @return whether the targets are ready
     */
    static boolean surfaceTargets(ServerLevel level, LoadedChunks chunks, ChunkPos pos, ChunkPlan plan) {
        if (plan.targets != null) return true;
        boolean complete = true;
        for (int i = 0; i < 9; i++) {
            if (plan.around[i] != null) continue;
            ChunkAccess chunk = chunks.orNull(pos.x + i / 3 - 1, pos.z + i % 3 - 1);
            if (chunk == null) {
                complete = false;
                continue;
            }
            NaturalHeights heights = SmoothSlopesAttachments.heightsOf(chunk);
            if (heights == null) {
                heights = measure(level, chunk, false);
                SmoothSlopesAttachments.save(chunk, heights);
            }
            plan.around[i] = heights;
        }
        if (!complete) return false;
        plan.targets = GentleSlope.targets(NaturalHeights.field(plan.around));
        java.util.Arrays.fill(plan.around, null);
        return true;
    }

    enum SectionResult { DONE, PROGRESS, BLOCKED, SURFACE_FINISHED }

    /** Smooth one natural 16x16x16 source section; its progress survives ticks and chunk reloads. */
    static SectionResult smoothSection(ServerLevel level, SectionSchedule.Section section, boolean surfaceOnly) {
        ChunkPos pos = new ChunkPos(section.x(), section.z());
        if (!SmoothSlopesConfig.WORLDGEN_SMOOTHING.get()) {
            ChunkAccess chunk = loadedChunkOrNull(level, pos.x, pos.z);
            if (chunk != null) surfaceFinished(chunk);
            return SectionResult.DONE;
        }
        Map<ChunkPos, ChunkPlan> levelProgress = CHUNK_PROGRESS.computeIfAbsent(level, l -> new ConcurrentHashMap<>());
        ChunkPlan plan = levelProgress.get(pos);
        if (plan == null) {
            ChunkProgress initial = startChunk(level, pos);
            if (initial == null) return SectionResult.BLOCKED;
            plan = new ChunkPlan(initial, !GENERATED_THIS_RUN.getOrDefault(level, java.util.Set.of()).contains(pos));
            levelProgress.put(pos, plan);
        }
        // Empty sky sections cannot own a natural surface or cave transition. They do not need
        // hundreds of no-op column steps, and need not hold up actual outward propagation.
        if (section.y() * 16 <= plan.highestSurface) {
            ChunkPlan shared = plan;
            ChunkProgress progress = plan.sections.computeIfAbsent(section.y(),
                    y -> new ChunkProgress(shared.natural, shared.structures, y * 16, y * 16 + 15, shared));
            boolean advanced = continueChunk(level, pos, progress, surfaceOnly || plan.resumed);
            if (progress.surfaceDone() && plan.surfaceSections.remove(section.y()) && plan.surfaceSections.isEmpty()) {
                // Only just worked on, so still loaded; if not, the next run looks at finished columns once more and leaves them.
                ChunkAccess chunk = loadedChunkOrNull(level, pos.x, pos.z);
                if (chunk != null) surfaceFinished(chunk);
            }
            if (plan.resumed) {
                if (!progress.surfaceDone()) return advanced ? SectionResult.PROGRESS : SectionResult.BLOCKED;
                plan.sections.remove(section.y());
                if (plan.surfaceSections.isEmpty()) levelProgress.remove(pos);
                return SectionResult.DONE;
            }
            // In an empty server, make natural ground available across the generated area before
            // spending the background budget on that same section's cave halo. With a player,
            // continue and finish the entire nearby section normally.
            if (surfaceOnly && progress.surfaceDone() && !progress.done()) return SectionResult.SURFACE_FINISHED;
            if (!progress.done()) return advanced ? SectionResult.PROGRESS : SectionResult.BLOCKED;
            plan.sections.remove(section.y());
        }
        if (++plan.finished == level.getMaxSection() - level.getMinSection()) {
            levelProgress.remove(pos);
            GENERATED_THIS_RUN.getOrDefault(level, java.util.Set.of()).remove(pos);
        }
        return SectionResult.DONE;
    }

    /**
     * First visit only: resolves this chunk's structure bounds and natural heights (both read-only
     * and cheap -- unaffected by the Zippy finding above, which is about block WRITES) and returns a
     * fresh {@link ChunkProgress} with every cursor at 0 -- or {@code null} if this chunk, or a
     * structure it references, isn't actually readable yet, in which case the caller retries on a
     * later tick rather than storing any progress (see {@link #structureBoundsNear}).
     *
     * <p>MINECRAFT-630 review (comment 58239): an unresolved referenced structure used to be a
     * distinct, PERMANENT "protect this chunk forever" outcome -- but that unavailability is
     * exactly as transient as the own-chunk case above (the referenced chunk may simply not have
     * reached {@code FULL} yet either), and treating it as permanent silently dropped that chunk's
     * otherwise-eligible smoothing the moment any reference merely hadn't loaded yet. Both cases
     * now retry identically: the worst case (a reference that truly never resolves) still never
     * smooths that chunk, same as before, but the common case (a reference that resolves shortly
     * after) now actually succeeds instead of being silently skipped forever.
     */
    private static ChunkProgress startChunk(ServerLevel level, ChunkPos pos) {
        int x0 = pos.getMinBlockX();
        int z0 = pos.getMinBlockZ();

        // MINECRAFT-630 review: resolved ONCE, here, via the same non-forcing, non-waiting lookup
        // as every neighbour below -- not just "this chunk is obviously loaded, it's the one being
        // smoothed." ServerChunkCache.hasChunk only checks ticket level, which can be true before
        // this chunk's own generation-status future has actually completed, so the interior reads
        // this chunk feeds (natural heights, structure starts) go through this SAME
        // already-resolved reference too, never straight through the level.
        ChunkAccess ownChunk = loadedChunkOrNull(level, x0 >> 4, z0 >> 4);
        if (ownChunk == null) {
            return null;
        }

        // The chunk's own structure starts/references. If a referenced structure's start chunk isn't
        // readable yet, retry later rather than silently smoothing a column that structure might
        // actually cover.
        Optional<List<StructureBounds>> structures = structureBoundsNear(level, ownChunk);
        if (structures.isEmpty()) {
            return null;
        }
        List<StructureBounds> structureBounds = structures.get();

        // Natural surface heights for the chunk plus a one-block border, all read from blocks. (Asking the
        // generator for heights costs milliseconds per column and made chunk generation several times slower.)
        // The chunk's own 16x16 columns read off ownChunk, already confirmed ready above; the border
        // belongs to neighbouring chunks that may not be. Unlike the worldgen-Feature-time version this
        // replaced (which only ever ran inside a WorldGenRegion, whose own bounded cache made every
        // neighbour read safe automatically), this runs against a real ServerLevel, so a border read must
        // never be able to force that neighbour chunk to load (and, if it does not exist yet, to generate)
        // -- which would then fire its own ChunkEvent.Load, which queues more smoothing, whose own halo
        // forces its neighbours, without bound (confirmed live: an unbounded chunk-generation cascade that
        // never finished a GameTestServer boot).
        //
        // MINECRAFT-630 review: a `hasChunk` check followed by a SEPARATE `level.getBlockState`/
        // `getHeight` call is not enough -- the two are not atomic, and the level's own convenience
        // reads resolve the chunk through a force-capable path regardless of what an earlier `hasChunk`
        // found (live JFR evidence of exactly this gap forcing a synchronous load, same shape as
        // stepHaloColumn's). `loadedChunkOrNull` resolves the neighbour chunk once, via the
        // non-forcing overload, and every read below goes straight to that same already-resolved
        // reference, never back through the level -- an unavailable neighbour instead falls back to
        // the nearest already-known (interior) column's own height, the same "assume flat
        // continuation" no-op this mod's border handling already relies on elsewhere. The earlier
        // disagreement between this overload and the level-based one (comment 58233) was its own
        // bug in groundHeight's ChunkAccess overload, now fixed (see HeightmapConvention) -- not a
        // reason to avoid reading off ownChunk here.
        int minY = level.getMinBuildHeight();
        int[][] natural = new int[HALO_SIZE][HALO_SIZE];
        // Saved when the chunk was generated; the surface itself waits for every neighbour's saved
        // heights too (see surfaceTargets). The one-block border below only starts the cave scan.
        NaturalHeights own = SmoothSlopesAttachments.heightsOf(ownChunk);
        for (int dx = 0; dx <= 15; dx++) {
            for (int dz = 0; dz <= 15; dz++) {
                natural[dx + 1][dz + 1] = own != null ? own.ground(dx, dz)
                        : groundHeight(ownChunk, minY, x0 + dx, z0 + dz, false);
            }
        }
        for (int dx = -1; dx <= 16; dx++) {
            for (int dz = -1; dz <= 16; dz++) {
                if (dx >= 0 && dx <= 15 && dz >= 0 && dz <= 15) {
                    continue; // interior: already computed above
                }
                int x = x0 + dx;
                int z = z0 + dz;
                ChunkAccess neighborChunk = loadedChunkOrNull(level, x >> 4, z >> 4);
                NaturalHeights saved = neighborChunk == null ? null : SmoothSlopesAttachments.heightsOf(neighborChunk);
                natural[dx + 1][dz + 1] = saved != null ? saved.ground(x & 15, z & 15)
                        : neighborChunk != null ? groundHeight(neighborChunk, minY, x, z, true)
                        : natural[clampToChunk(dx) + 1][clampToChunk(dz) + 1];
            }
        }
        return new ChunkProgress(natural, structureBounds);
    }

    /**
     * Advances this chunk's smoothing by up to {@link #CHUNK_STEP_BUDGET} steps (or until it
     * finishes, whichever comes first): this section's surface pass (phase 0, {@link #stepSurfaceColumn})
     * always finishes before its own halo scan (phase A), which always finishes
     * before its own interior pass (phase B) -- so every halo entry an interior
     * column's 3x3 window needs is guaranteed already cached, and the surface pass's own target
     * heights never see a half-smoothed neighbour. Surface and interior writes share the same
     * per-level {@link #WRITE_BUDGET_THIS_TICK}. Exhaustion stops the call without advancing
     * the pending write. The read-only cave scan uses the step budget too, and within a step reads on
     * down its 16-block section only while the first half of this tick's time window lasts.
     *
     * <p>MINECRAFT-630 review (task-review-opus, comment 58244): {@link SmoothSlopesListener}'s
     * own queue gate ({@link #mightBeLoaded}) only confirms a holder exists, not that this chunk
     * is still {@code FULL} -- a chunk whose progress already started (so {@link #startChunk}'s
     * own, stronger check is behind it) could in principle drop back below {@code FULL} again by
     * the time a LATER tick resumes it. {@link #stepSurfaceColumn}, {@link #stepInteriorColumn}
     * and {@link #applySurfacePlan}/{@link #smoothTransition} all read and write this chunk's own
     * blocks straight through {@code level}, which would silently re-enter a force/wait-capable
     * path in that scenario. So this chunk is re-resolved via the SAME non-forcing {@link
     * #loadedChunkOrNull} every time this method is entered (once per tick this chunk's work
     * resumes, not per column -- a chunk cannot unload mid-call, only between ticks); if it is not
     * currently available, this whole call defers (no steps, no reads, no writes) rather than
     * falling through to a direct level read of a possibly-not-ready chunk.
     */
    private static boolean continueChunk(ServerLevel level, ChunkPos pos, ChunkProgress progress, boolean surfaceOnly) {
        ChunkAccess ownChunk = loadedChunkOrNull(level, pos.x, pos.z);
        if (ownChunk == null) {
            return false; // not currently FULL -- defer this chunk's whole resumption to a later tick, untouched
        }
        // loadedChunkOrNull already confirmed this is a LevelChunk (never any other ChunkAccess subtype).
        LevelChunk chunk = (LevelChunk) ownChunk;
        TickWriteBudget tickBudget = WRITE_BUDGET_THIS_TICK.forKey(level);
        if (progress.plan != null && progress.plan.targets == null
                && progress.plan.surfaceSections.contains(progress.sectionMinY >> 4)) {
            if (!tickBudget.readTimeRemains(System.nanoTime())) return true; // enough reading for this tick; first in line next tick
            if (!surfaceTargets(level, (x, z) -> loadedChunkOrNull(level, x, z), pos, progress.plan)) return false;
        }
        int step = 0;
        for (; step < CHUNK_STEP_BUDGET && !progress.done() && (!surfaceOnly || !progress.surfaceDone()); step++) {
            if (!progress.surfaceDone()) {
                if (!stepSurfaceColumn(level, chunk, pos, progress, tickBudget)) {
                    break; // this column's own whole write cost doesn't fit what remains this tick; resume later, column untouched
                }
            } else if (!progress.haloDone()) {
                stepHaloColumn(level, pos, progress, tickBudget);
            } else {
                if (!stepInteriorColumn(level, chunk, pos, progress, tickBudget)) {
                    break; // shared budget exhausted or all remaining transitions border-blocked
                }
            }
        }
        return step > 0;
    }

    /**
     * One surface-pass step: decides this chunk's own column {@code (x0 + dx, z0 + dz)}'s plan
     * against its 3x3 natural-height window, WITHOUT writing anything yet, then either applies it
     * and advances (if its whole real write cost -- {@link #surfaceWriteCost}, 0, 1, or 2 -- fits
     * what {@code tickBudget} has left) or defers the entire column intact (no partial write,
     * cursor unchanged, so it is retried in full on a later call once more budget exists).
     *
     * @return whether this column was actually processed (written and advanced, or a free
     *         zero-cost outcome); {@code false} means deferred, and the caller must stop this
     *         call's surface phase entirely rather than skip ahead to a different column
     *
     * <p>MINECRAFT-630 review (Zippy, comment 58320 -- a repeat Sable tick-time stall, WORSE
     * after the write-count/time budget alone): the JFR evidence ties the stall to {@code
     * applySurfacePlan} specifically, every sample alongside Sable's own {@code
     * LevelAccelerator.grabChunkFast}. Reading through {@code level} here (for {@code topState}
     * and its two neighbours) each independently re-resolves this chunk via {@code
     * Level.getBlockState -> getChunkAt}, the same resolution {@code Level.setBlock} ALSO redoes
     * internally for the write itself -- every one of those is a separate opportunity for
     * whatever Sable's accelerator wraps around normal chunk access to run again. All three reads
     * here, and the write itself (see {@link #applySurfacePlan}), now go through the SAME
     * already-resolved {@code chunk} reference instead, cutting that down to the one resolution
     * {@link #continueChunk} already did for this whole call. This reduces, but is not proven to
     * eliminate, the measured stall -- Sable's own source is not available to confirm exactly
     * where its hook runs; a matching Zippy rerun is the only way to confirm whether this is
     * sufficient on its own.
     *
     * <p>MINECRAFT-630 review (comment 58406, root-caused against Sable 2.0.5's own published
     * source): the stall persisted at the exact head that reduced redundant chunk resolution,
     * because Sable's {@code LevelChunkMixin} wraps {@code LevelChunkSection.setBlockState}
     * ITSELF (inside {@code LevelChunk.setBlockState}) -- unavoidable for any real write,
     * regardless of call path -- and dispatches to {@code handleBlockChange ->
     * VoxelNeighborhoodState.getState}, which inspects the 6 face-adjacent neighbours of the
     * changed block. For a column at this chunk's own edge ({@code dx}/{@code dz} 0 or 15), one
     * of those neighbours crosses into an ADJACENT chunk, resolved through Sable's OWN {@code
     * LevelAccelerator.grabChunkFast} -- which tries a non-forcing lookup via {@code
     * ChunkHolder.getFullChunkFuture()} (the same ticket-level-driven, unreliable signal this mod
     * already moved away from in comment 58235) and, when THAT misses, falls back to a FORCING
     * {@code level.getChunk(x, z)}. We cannot change Sable's own code, but we can avoid ever
     * triggering that forcing fallback: {@link #borderNeighboursReady} confirms, via THIS mod's
     * own reliable {@link #loadedChunkOrNull}, that every neighbour chunk a border column's write
     * would hand to Sable is already loaded, deferring (never skipping) the column otherwise --
     * the same "defer, retry later, never force" discipline already applied to every one of this
     * mod's own neighbour reads, now extended to a neighbour SABLE itself would need. Only checked
     * when a real write (cost {@code > 0}) would actually happen, since {@code handleBlockChange}
     * only fires when the chunk's own write genuinely changes something.
     *
     * <p>MINECRAFT-630 review (comment 58414/58415): a linear 0..255 cursor meant a single
     * border-blocked column stalled EVERY later column behind it for the whole call, even columns
     * that have no border dependency at all and could have written immediately. {@code
     * progress.surfaceWork} ({@link ColumnSweep}) instead sweeps past a border-blocked column
     * ({@code StepOutcome.DEFER}, leaving it pending) and tries a DIFFERENT pending column within
     * the same call -- so safe, non-border progress continues while one specific edge is
     * unavailable, and the blocked column is simply found again on a later sweep, same "defer,
     * never skip" discipline as every other not-yet-ready dependency in this file. Only a
     * genuinely exhausted tick-wide write budget ({@code StepOutcome.ABORT}, shared across every
     * chunk, not this column alone) still stops the whole call outright -- trying a different
     * column wouldn't help there, since the budget that blocked this one blocks every other
     * cost-{@code >0} column too.
     *
     * <p>MINECRAFT-630 review (comment 58425/58426): this orchestration -- and the identical one
     * in {@link #stepInteriorColumn} -- is {@link ColumnSweep#tryStep}, the exact production seam
     * {@link ColumnSweepTest} fast-tests directly.
     *
     * <p>MINECRAFT-630 review (comment 58484): a RISE_WITH_GRASS_CONVERSION/RISE_WITH_SNOW_CONVERSION
     * column's SECOND write used to happen unconditionally, right after the first, with no readiness
     * re-check at all -- answering the review's own question directly: no, it did not defer the
     * second write if readiness was lost after the first; both always happened together or not at
     * all. This now re-checks {@link #borderNeighboursReady} fresh immediately before the second
     * write too (step index 1, below), deferring JUST that write -- never replaying the first
     * (already applied and never revisited) and never dropping the second (left pending, retried,
     * in order, on a later sweep, same discipline as every other deferred write in this file).
     *
     * <p>Package-private (not {@code private}) specifically so {@link CoinstalledGameTests} can
     * call this exact method directly, against a real {@link ChunkProgress} and real {@link
     * BlockState}s, as a production-path regression for the deferred-conversion revalidation
     * (comment 58503/58504/58510) -- the generic string-based {@link ColumnSweepTest} pins the
     * general pattern, but does not itself execute this method.
     */
    static boolean stepSurfaceColumn(ServerLevel level, LevelChunk chunk, ChunkPos pos, ChunkProgress progress, TickWriteBudget tickBudget) {
        return progress.surfaceWork.tryStep((col, stepIndex) -> {
            int dx = col / 16;
            int dz = col % 16;
            int x = pos.getMinBlockX() + dx;
            int z = pos.getMinBlockZ() + dz;

            int surface = progress.natural[dx + 1][dz + 1];
            if (!progress.owns(surface - 1)) return ColumnSweep.StepOutcome.DONE;
            int minY = level.getMinBuildHeight();
            int maxY = level.getMaxBuildHeight();
            if (!SmoothColumnRules.canInspectTop(surface - 1, false, minY, maxY)
                    || (stepIndex == 1 && surface >= maxY)) {
                return ColumnSweep.StepOutcome.ADVANCE;
            }
            if (stepIndex == 1) {
                // The second, previously-deferred write of a RISE_WITH_*_CONVERSION column started
                // below. top is fully determined by col/progress.natural (immutable once startChunk
                // ran) -- no block read needed to find IT. Which conversion to apply, though, is
                // NOT re-derived from the current block state (see comment 58497/58498): step 0's
                // own real decision is remembered in surfaceSecondWriteIsSnow and read back here
                // unchanged, so a deferral spanning ticks can never silently reinterpret a pending
                // snow conversion as a grass one (or vice versa).
                BlockPos top = new BlockPos(x, surface - 1, z);

                // MINECRAFT-630 review (comment 58503/58504): revalidate top's own source state
                // against exactly what step 0 observed before ever converting it -- a deferral
                // spanning ticks leaves a real window for a player or another mod to replace top
                // with something else entirely, and applying the remembered conversion regardless
                // would silently overwrite that replacement. A mismatch cancels the conversion
                // (nothing written) rather than overwriting or deferring again -- the plan step 0
                // made for THIS state no longer applies to whatever is there now.
                boolean snow = progress.surfaceSecondWriteIsSnow[col];
                // An edit in between ends the raise (NaturalHeights.markEdited), also one that put the
                // same block back.
                NaturalHeights heights = SmoothSlopesAttachments.heightsOf(chunk);
                boolean sourceMatches = (heights == null || heights.halfRaised(dx, dz))
                        && chunk.getBlockState(top).equals(progress.surfaceExpectedTopState[col]);
                ColumnSweep.StepOutcome converted;
                if (!snow) {
                    converted = SmoothColumnRules.resumeGrassConversion(sourceMatches, progress.expectedCover[col],
                            chunk.getBlockState(top.above()), tickBudget,
                            () -> borderNeighboursReady(level, pos, dx, dz),
                            () -> setViaChunk(level, chunk, top, Blocks.DIRT.defaultBlockState()));
                } else {
                    boolean layerStands = chunk.getBlockState(top.above()).equals(progress.expectedCover[col]);
                    converted = SmoothColumnRules.resumeConversion(
                            sourceMatches && layerStands, snow,
                            () -> !chunk.getFluidState(top.above()).isEmpty(), tickBudget,
                            () -> borderNeighboursReady(level, pos, dx, dz),
                            () -> setViaChunk(level, chunk, top,
                                    partial(LayeredSlopesMod.LAYERED_SNOW_BLOCK.get(), LayerMath.MAX_LAYERS, Anchor.FLOOR)));
                }
                if (converted == ColumnSweep.StepOutcome.ADVANCE) endHalfRaise(chunk, dx, dz);
                return converted;
            }

            if (StructureBounds.containsAny(progress.structures, x, z)) {
                return ColumnSweep.StepOutcome.ADVANCE; // inside a structure's footprint: no writes possible, free to advance regardless of budget
            }
            NaturalHeights saved = SmoothSlopesAttachments.heightsOf(chunk);
            boolean halfRaised = saved != null && saved.halfRaised(dx, dz);
            if (saved != null && saved.edited(dx, dz)) {
                return ColumnSweep.StepOutcome.ADVANCE; // built or dug on before its turn came, or between its two writes
            }
            double target = progress.target(dx, dz);
            BlockPos top = new BlockPos(x, surface - 1, z);
            BlockState topState = chunk.getBlockState(top);
            // A thin snow layer is resolved directly to the mod's layered-snow block rather than through
            // SmoothMaterials, which only maps base blocks for this worldgen-only lookup: registering it
            // there would make every thin snow layer look like a generic base block instead of the special
            // case it is.
            boolean isSnow = topState.is(Blocks.SNOW);
            LayeredBlock layered = isSnow ? LayeredSlopesMod.LAYERED_SNOW_BLOCK.get() : SmoothMaterials.surfaceLayeredFor(topState.getBlock());
            SmoothColumnRules.TopKind kind = layered == null ? SmoothColumnRules.TopKind.NONE
                    : topState.is(Blocks.BEDROCK) ? SmoothColumnRules.TopKind.BEDROCK
                    : isSnow ? SmoothColumnRules.TopKind.SNOW
                    : topState.is(Blocks.GRASS_BLOCK) || topState.is(Blocks.MYCELIUM) || topState.is(Blocks.PODZOL) ? SmoothColumnRules.TopKind.GRASSY
                    : SmoothColumnRules.TopKind.PLAIN;
            BlockState cover = surface == maxY ? Blocks.AIR.defaultBlockState() : chunk.getBlockState(top.above());
            boolean clearsGrass = cover.is(Blocks.SHORT_GRASS) && SmoothSlopesConfig.CLEAR_SHORT_GRASS.get()
                    && Math.abs(target - surface) >= SHORT_GRASS_MAKES_WAY;
            boolean coverIsAir = cover.isAir() || clearsGrass || halfRaised; // then the cover is this column's own new layer
            boolean belowOccludes = halfRaised || chunk.getBlockState(top.below()).canOcclude();
            SurfaceSmoother.Cell cell = SurfaceSmoother.cellOf(target);
            SmoothColumnRules.Plan plan = SmoothColumnRules.plan(kind, coverIsAir, belowOccludes, surface, cell);

            boolean converts = plan.outcome() == SmoothColumnRules.Outcome.RISE_WITH_GRASS_CONVERSION
                    || plan.outcome() == SmoothColumnRules.Outcome.RISE_WITH_SNOW_CONVERSION;
            if (halfRaised) {
                // The server stopped between this column's two writes. The heights and so the plan are
                // the same as then; only the second write is left, and step 1 checks both blocks for it.
                if (converts && convertedGround(topState) == saved.halfRaisedGround(dx, dz)) {
                    expectConversion(progress, col, topState, partial(layered, plan.layers(), Anchor.FLOOR), plan);
                } else {
                    endHalfRaise(chunk, dx, dz); // the ground under the layer is not the one it was written over
                }
                return ColumnSweep.StepOutcome.ADVANCE;
            }
            if (SmoothColumnRules.layerBlocked(plan.outcome(), top.getY(), surface, minY, maxY,
                    y -> !chunk.getFluidState(x, y, z).isEmpty())) {
                return ColumnSweep.StepOutcome.ADVANCE;
            }
            int cost = surfaceWriteCost(plan.outcome());
            // A rise puts its layer where the grass stood. Sinking ground has to take it away first,
            // together with the ground's own write or not at all.
            boolean grassFirst = clearsGrass && (plan.outcome() == SmoothColumnRules.Outcome.DROP_TO_EMPTY
                    || plan.outcome() == SmoothColumnRules.Outcome.DROP_TO_PARTIAL);
            if (grassFirst) cost++;
            if (!tickBudget.canAfford(cost) || !tickBudget.timeRemains(System.nanoTime())) {
                return ColumnSweep.StepOutcome.ABORT; // this column's WHOLE operation (including a two-write rise+conversion) must wait, never half-applied -- and so must every other cost->0 column this tick
            }
            if (cost > 0 && !borderNeighboursReady(level, pos, dx, dz)) {
                return ColumnSweep.StepOutcome.DEFER; // THIS column's own write would trigger Sable's own forcing fallback -- leave it pending, try a different column instead
            }

            if (grassFirst) {
                setViaChunk(level, chunk, top.above(), Blocks.AIR.defaultBlockState());
                tickBudget.consume(1);
            }
            BlockState rise = applySurfacePlan(level, chunk, top, layered, plan);
            if (cost > 0) {
                tickBudget.consume(1); // this step's own write; a conversion outcome's second write is charged separately at step index 1
            }
            if (converts) {
                expectConversion(progress, col, topState, rise, plan);
                if (saved != null) {
                    // Saved with the chunk's blocks, in the same tick as the write it speaks of, so the two never disagree on disk.
                    saved.halfRaise(dx, dz, convertedGround(topState));
                    chunk.setUnsaved(true);
                }
            }
            return ColumnSweep.StepOutcome.ADVANCE;
        });
    }

    /**
     * Queues the second write of a RISE_WITH_*_CONVERSION column. Remembered exactly, not
     * re-derived later -- see comment 58497/58498 and 58503/58504 on step index 1 of {@link
     * #stepSurfaceColumn}. surfaceExpectedTopState is what step 1 revalidates against before ever
     * converting top, so a changed-in-the-meantime replacement is cancelled rather than overwritten.
     */
    private static void expectConversion(ChunkProgress progress, int col, BlockState top, BlockState cover, SmoothColumnRules.Plan plan) {
        progress.surfaceSecondWriteIsSnow[col] = plan.outcome() == SmoothColumnRules.Outcome.RISE_WITH_SNOW_CONVERSION;
        progress.expectedCover[col] = cover;
        progress.surfaceExpectedTopState[col] = top;
        progress.surfaceNeedsSecondWrite[col] = true; // ColumnSweep reads this right after step 0 returns, growing this lane from 1 to 2 steps
    }

    /** The exact ground a conversion replaces, in the three bits the chunk has for it. Snow and grass never mix: their layers differ. */
    private static int convertedGround(BlockState top) {
        if (top.is(Blocks.SNOW)) return top.getValue(SnowLayerBlock.LAYERS) - 1;
        return top.is(Blocks.MYCELIUM) ? 1 : top.is(Blocks.PODZOL) ? 2 : 0;
    }

    private static void endHalfRaise(LevelChunk chunk, int dx, int dz) {
        NaturalHeights heights = SmoothSlopesAttachments.heightsOf(chunk);
        if (heights != null && heights.halfRaised(dx, dz)) {
            heights.endHalfRaise(dx, dz);
            chunk.setUnsaved(true);
        }
    }

    /** Whether one neighbouring chunk is ready for Sable's fast path. */
    @FunctionalInterface
    interface NeighbourReadiness {
        boolean ready(ServerLevel level, int chunkX, int chunkZ);
    }

    /**
     * The readiness check {@link #borderNeighboursReady} asks for each chunk in {@link SableReach}.
     * Always {@link #sableNeighbourReady} in production. {@link CoinstalledGameTests} swaps it for
     * the duration of one synchronous test call (and restores it in {@code finally}) to hold one
     * neighbour unavailable and then make it ready, because a GameTest can't otherwise control
     * when a real neighbour's ticket-level future completes.
     */
    static NeighbourReadiness neighbourReadiness = ChunkSmoothing::sableNeighbourReady;

    /**
     * @return whether every ADJACENT chunk Sable's own {@code VoxelNeighborhoodState.getState}
     *         would need to resolve for a real write at this chunk's own column {@code (dx, dz)}
     *         is already loaded AND ready for SABLE's OWN fast path to resolve it (see {@link
     *         #sableNeighbourReady}) -- always {@code true} for a column at least two blocks
     *         from every edge. Sable reads every block within Manhattan distance 2 of a write, not
     *         just the 6 face neighbours, so {@link SableReach} lists the chunks to check: columns
     *         1 and 14 reach the adjacent chunk too, and a corner column also reaches the diagonal
     *         one. Never forces or waits on anything itself.
     *
     * <p>Called by {@link #stepSurfaceColumn} for the surface pass and by {@link #smoothTransition}
     * for the underground/overhang pass -- the identical guard, since both write through the same
     * {@code LevelChunk.setBlockState} path Sable's mixin wraps, and a column at a chunk edge is a
     * chunk edge regardless of which pass reaches it.
     */
    private static boolean borderNeighboursReady(ServerLevel level, ChunkPos pos, int dx, int dz) {
        // Sable reads every block within Manhattan distance 2 of a write (each of the 6 neighbours'
        // own neighbours), so columns 1 and 14 and the diagonal chunk at a corner count too.
        for (SableReach.Offset offset : SableReach.chunkOffsets(dx, dz)) {
            if (!neighbourReadiness.ready(level, pos.x + offset.x(), pos.z + offset.z())) {
                return false;
            }
        }
        return true;
    }

    /**
     * For the debug log: this chunk's own readiness, then every chunk a write at {@code (dx, dz)}
     * needs, each with Sable's two signals. Reads only; never
     * forces or waits on anything.
     */
    private static String readinessDetail(ServerLevel level, ChunkPos pos, int dx, int dz) {
        StringBuilder detail = new StringBuilder("this chunk ").append(chunkReadiness(level, pos.x, pos.z));
        for (SableReach.Offset offset : SableReach.chunkOffsets(dx, dz)) {
            detail.append("; needs ").append(chunkReadiness(level, pos.x + offset.x(), pos.z + offset.z()));
        }
        return detail.toString();
    }

    private static String chunkReadiness(ServerLevel level, int chunkX, int chunkZ) {
        String where = chunkX + "," + chunkZ;
        ChunkHolder holder = level.getChunkSource().chunkMap.getVisibleChunkIfPresent(ChunkPos.asLong(chunkX, chunkZ));
        if (holder == null) {
            return where + " not loaded";
        }
        return where + " generation FULL " + (generationFull(holder) ? "yes" : "no")
                + ", ticket FULL " + (ticketFullComplete(holder) ? "yes" : "no");
    }

    private static boolean generationFull(ChunkHolder holder) {
        return NonBlockingRead.orNullOnExceptionalCompletion(() -> holder.getChunkIfPresent(ChunkStatus.FULL)) instanceof LevelChunk;
    }

    private static boolean ticketFullComplete(ChunkHolder holder) {
        return NonBlockingRead.isReadyNonBlocking(
                holder.getFullChunkFuture(), ChunkResult.error("pending"), ChunkResult::isSuccess);
    }

    /**
     * MINECRAFT-630 review (comment 58414/58415, exact-head gap): {@link #loadedChunkOrNull} alone
     * checks GENERATION FULL -- the stable signal this mod's own reads rely on -- but Sable 2.0.5's
     * own fast path ({@code LevelAccelerator.grabChunkFast}) checks a DIFFERENT, TICKET-LEVEL-
     * driven signal ({@code ChunkHolder.getFullChunkFuture()}): a chunk can be generation-FULL
     * while that ticket-level future is still incomplete (ticket churn), in which case Sable's own
     * fast path still misses and falls back to its forcing load regardless of what THIS mod found.
     * So "ready" here means BOTH signals, delegated to the pure, fast-testable {@link
     * SableReadiness#ready}.
     *
     * <p>MINECRAFT-630 review (comment 58419): {@code CompletableFuture.isDone()} alone is true
     * for a genuine success, a normally-completed-but-unsuccessful {@code ChunkResult.error(...)}
     * value, AND an exceptional/cancelled completion -- only the first actually means Sable's own
     * fast path would hit. {@link NonBlockingRead#isReadyNonBlocking} (pure, fast-tested against a
     * real {@code CompletableFuture}) is the one call that distinguishes all three correctly;
     * {@code ChunkResult::isSuccess} is the exact same success check {@code ChunkResult.orElse}
     * (what Sable's own {@code grabChunkFast} calls) is built on.
     */
    private static boolean sableNeighbourReady(ServerLevel level, int chunkX, int chunkZ) {
        ChunkHolder holder = level.getChunkSource().chunkMap.getVisibleChunkIfPresent(ChunkPos.asLong(chunkX, chunkZ));
        if (holder == null) {
            return false;
        }
        return SableReadiness.ready(generationFull(holder), ticketFullComplete(holder));
    }

    /**
     * How many real {@code set} calls {@link #applySurfacePlan} makes for a given outcome.
     * MINECRAFT-630 review: a rising grass/snow column needs TWO writes (the new layered cell,
     * then the dirt/snow conversion underneath it) -- counting it as one, like every other
     * outcome, is exactly how the surface-write budget stopped being an actual cap on real writes.
     */
    private static int surfaceWriteCost(SmoothColumnRules.Outcome outcome) {
        return switch (outcome) {
            case BLOCKED, UNCHANGED -> 0;
            case RISE_WITH_GRASS_CONVERSION, RISE_WITH_SNOW_CONVERSION -> 2;
            case RISE, DROP_TO_EMPTY, DROP_TO_PARTIAL -> 1;
        };
    }

    /**
     * Performs this step's own write for {@code plan} -- never called unless this step's own cost
     * already fits the budget. Writes through the already-resolved {@code chunk} (see {@link
     * #stepSurfaceColumn}'s own note), not back through {@code level}.
     *
     * <p>MINECRAFT-630 review (comment 58484): a RISE_WITH_GRASS_CONVERSION/RISE_WITH_SNOW_CONVERSION
     * outcome's SECOND write (the dirt/snow conversion underneath) is deliberately NOT performed
     * here any more -- only the rise itself. {@link #stepSurfaceColumn} performs that second write
     * separately, as its own later step, re-checking border readiness fresh for it; see that
     * method's own comment 58484 note for why (answering the review's exact question: this pass
     * used to write both unconditionally together, with no readiness re-check between them).
     *
     * @return the intended cover for a rise, otherwise null
     */
    private static BlockState applySurfacePlan(ServerLevel level, LevelChunk chunk, BlockPos top, LayeredBlock layered, SmoothColumnRules.Plan plan) {
        switch (plan.outcome()) {
            case RISE, RISE_WITH_GRASS_CONVERSION, RISE_WITH_SNOW_CONVERSION -> {
                BlockState rise = partial(layered, plan.layers(), Anchor.FLOOR);
                setViaChunk(level, chunk, top.above(), rise);
                return rise;
            }
            case DROP_TO_EMPTY -> setViaChunk(level, chunk, top, Blocks.AIR.defaultBlockState()); // blocks above it are air
            case DROP_TO_PARTIAL -> setViaChunk(level, chunk, top, partial(layered, plan.layers(), Anchor.FLOOR));
            case BLOCKED, UNCHANGED -> { /* no writes */ }
        }
        return null;
    }

    /**
     * One halo-scan step, at Y granularity, driving {@link HaloColumnScan} with Minecraft reads.
     * {@code haloColumn} is {@code hx * HALO_SIZE + hz}, with {@code hx}/{@code hz} the same
     * {@code dx + 1}/{@code dz + 1} offset-by-one indexing {@link #startChunk}'s own
     * {@code natural} array uses. A column not yet started either skips immediately (its chunk
     * isn't loaded right now -- an unloaded neighbour contributes no transitions at all, {@link
     * CaveTransitionMath}'s own {@code neighborOrDefault} already treats a missing transition as a
     * no-op) or has its scan state initialised, both counting as this step. A column already in
     * progress gets its own chunk re-resolved -- every single step, not just when the scan started
     * -- BEFORE {@link HaloColumnScan#step} ever touches a block, since it (or, now, ANY halo
     * column's chunk, not just a border one -- see below) may have unloaded on an earlier tick
     * since.
     *
     * <p>MINECRAFT-630 review (showstopper): checking {@code level.hasChunk(...)} and THEN calling
     * {@code level.getBlockState(pos)} as two separate calls leaves a gap -- live JFR evidence
     * showed a synchronous stall at exactly {@code stepHaloColumn -> Level.getBlockState ->
     * ServerChunkCache.getChunk}, meaning {@code getBlockState}'s own internal chunk resolution can
     * still force a load even right after {@code hasChunk} said yes (its force-capable path doesn't
     * know or care that a caller already checked). {@link #loadedChunkOrNull} makes check-and-read
     * the SAME operation on the SAME already-resolved {@link ChunkAccess} reference -- reading
     * directly off it (never back through the level) cannot itself trigger any further loading, no
     * matter what happened a moment before. Previously only a border column ever re-checked at all
     * (an interior column was assumed "trivially always loaded" since it's the chunk being
     * smoothed); that assumption is dropped here too, so every halo column, border or interior,
     * resolves its own chunk fresh, this same race-proof way, every step.
     */
    static void stepHaloColumn(ServerLevel level, ChunkPos pos, ChunkProgress progress, TickWriteBudget tickBudget) {
        int hx = progress.haloColumn / HALO_SIZE;
        int hz = progress.haloColumn % HALO_SIZE;
        int dx = hx - 1;
        int dz = hz - 1;
        int x = pos.getMinBlockX() + dx;
        int z = pos.getMinBlockZ() + dz;
        ChunkAccess chunk = loadedChunkOrNull(level, x >> 4, z >> 4);
        ChunkPlan original = chunk == null ? null : CHUNK_PROGRESS.getOrDefault(level, Map.of()).get(chunk.getPos());

        if (progress.haloScan == null) {
            if (chunk == null) {
                progress.halo[hx][hz] = List.of();
                progress.haloColumn++;
                return;
            }
            int naturalStart = progress.natural[hx][hz] - 2;
            int scanTop = Math.min(naturalStart, progress.sectionMaxY == Integer.MAX_VALUE
                    ? naturalStart : progress.sectionMaxY + CaveTransitionMath.NEIGHBOR_TOLERANCE);
            int scanBottom = Math.max(level.getMinBuildHeight(), progress.sectionMinY == Integer.MIN_VALUE
                    ? level.getMinBuildHeight() : progress.sectionMinY - CaveTransitionMath.NEIGHBOR_TOLERANCE - 1);
            if (scanTop < scanBottom) {
                progress.halo[hx][hz] = List.of();
                progress.haloColumn++;
                return;
            }
            boolean prevSolid = scanTop == naturalStart
                    || originalSolid(chunk, original, new BlockPos(x, scanTop + 1, z));
            progress.haloScan = new HaloColumnScan.State(scanTop, scanBottom, prevSolid, new ArrayList<>());
            return;
        }

        BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos(x, progress.haloScan.y(), z);
        // Reads only, all through the same already-resolved chunk reference within this one call,
        // batched within one section and charged to the first half of this tick's shared time
        // window (see HaloColumnScan.stepBatched and TickWriteBudget.readTimeRemains).
        HaloColumnScan.StepOutcome outcome = HaloColumnScan.stepBatched(progress.haloScan, chunk != null,
                yy -> originalSolid(chunk, original, probe.setY(yy)),
                () -> tickBudget.readTimeRemains(System.nanoTime()));
        if (outcome.finished() != null) {
            progress.halo[hx][hz] = outcome.finished();
            progress.haloScan = null;
            progress.haloColumn++;
        } else {
            progress.haloScan = outcome.next();
        }
    }

    private static boolean originalSolid(ChunkAccess chunk, ChunkPlan original, BlockPos pos) {
        Boolean before = original == null || original.originalSolidity.isEmpty()
                ? null : original.originalSolidity.get(pos.asLong());
        return before != null ? before : isSolidGround(chunk.getBlockState(pos));
    }

    /**
     * The chunk at {@code (chunkX, chunkZ)} if, and only if, it is ALREADY loaded right now --
     * never forces a load, and never WAITS for one already in flight, unlike
     * {@code level.getBlockState}/{@code level.getChunk(x, z)}/{@code level.getChunk(x, z,
     * status, false)}'s own convenience paths.
     *
     * <p>MINECRAFT-630 review (showstopper): {@code level.getChunk(x, z, ChunkStatus.FULL, false)}
     * -- what this method used to delegate to -- only skips ADDING a new ticket when
     * {@code load} is {@code false}; it still unconditionally calls
     * {@code CompletableFuture.join()} (via {@code MainThreadExecutor.managedBlock}) on that
     * status's future, so if the chunk is already ticketed and loading for some OTHER reason (an
     * existing ticket from a nearby player, or from Sable's own plot-chunk bookkeeping), this
     * still synchronously blocks the calling thread until that in-flight load reaches {@code
     * FULL} -- confirmed against the exact installed NeoForge bytecode. {@code
     * ServerChunkCache.getChunkNow} has no such wait (confirmed the same way: no {@code join}/
     * {@code managedBlock} in its bytecode at all), but it has its OWN hazard: it can return a
     * {@code ChunkHolder}'s {@code currentlyLoading} chunk, which has not actually finished
     * reaching {@code FULL} yet. Going straight to the holder's own {@link
     * ChunkHolder#getFullChunkFuture()} and reading it with {@code CompletableFuture.getNow}
     * (which, unlike {@code join}, returns immediately with a default instead of waiting) avoids
     * both: no wait, ever, AND the only non-null result is one that future has ACTUALLY completed
     * with -- the real, fully-ready chunk, never the in-progress placeholder. Reading block state
     * off the returned reference directly, rather than going back through the level for each
     * read, is what makes that read race-proof: there is no separate "is it loaded" step for
     * anything to happen in between. Package-private (not {@code private}) specifically so
     * {@link CoinstalledGameTests} can call this exact method directly as a production-path
     * regression -- see its own class doc.
     *
     * <p>MINECRAFT-630 review: {@code CompletableFuture.getNow} only substitutes its default for
     * an INCOMPLETE future -- for one that completed EXCEPTIONALLY (or was cancelled), it rethrows
     * that exception exactly like {@code join()} would, so an exceptional/cancelled chunk load is
     * explicitly caught and treated the same as an unavailable one below: this is a best-effort,
     * non-forcing read, not a place to propagate a worldgen failure up through an unrelated
     * caller's tick.
     *
     * <p>MINECRAFT-630 review (comment 58235, verified against the exact installed NeoForge
     * bytecode): this used to read {@link ChunkHolder#getFullChunkFuture()}, which tracks
     * TICKET-LEVEL-driven "full chunk" promotion/demotion (it can be reset to a fresh incomplete
     * future whenever ticket level drops below the FULL threshold and rises again), not whether
     * this chunk has actually finished GENERATING -- in a real, actively-ticketed server this
     * future essentially never stayed completed long enough for a one-tick-later read to catch it,
     * which is what made an earlier retry-based attempt at this never converge. {@code
     * ChunkHolder.getChunkIfPresent(ChunkStatus.FULL)} (inherited from {@code
     * GenerationChunkHolder}) reads the GENERATION-status future instead -- set once when
     * generation reaches {@code FULL} and never reset afterward regardless of later ticket
     * churn -- which is the actually stable signal for "is this chunk's real terrain data ready to
     * read." This is also exactly what {@code ServerChunkCache.getChunkNow}'s own ordinary
     * cache-miss branch calls on the same holder, just without its earlier {@code
     * currentlyLoading} override (a chunk still mid-promotion, not actually done). The explicit
     * {@code instanceof LevelChunk} guards against a result at a different, non-{@code LevelChunk}
     * {@link ChunkAccess} subtype in some other status, though {@code FULL} should only ever
     * produce one. {@code getChunkIfPresent} still calls {@code CompletableFuture.getNow}
     * internally, which rethrows for an exceptional or cancelled completion exactly like {@code
     * join()} would; {@link NonBlockingRead} (pure Java, no Minecraft types, directly
     * unit-tested for exactly this) is what guards against that escaping here.
     */
    static ChunkAccess loadedChunkOrNull(ServerLevel level, int chunkX, int chunkZ) {
        ChunkHolder holder = level.getChunkSource().chunkMap.getVisibleChunkIfPresent(ChunkPos.asLong(chunkX, chunkZ));
        if (holder == null) {
            return null;
        }
        ChunkAccess chunk = NonBlockingRead.orNullOnExceptionalCompletion(() -> holder.getChunkIfPresent(ChunkStatus.FULL));
        return chunk instanceof LevelChunk ? chunk : null;
    }

    /**
     * Whether {@code (chunkX, chunkZ)} has ANY chunk holder right now -- not whether it has
     * reached {@code FULL} (see {@link #loadedChunkOrNull} for that), just whether it is still a
     * live position at all. Non-forcing, non-blocking (a plain map lookup, same as {@link
     * #loadedChunkOrNull}'s own first step).
     *
     * <p>MINECRAFT-630 review (comment 58239): {@link SmoothSlopesListener#onLevelTick} used to
     * gate its active queue on {@code serverLevel.hasChunk(x, z)}, which (per {@code
     * ChunkSource.hasChunk}'s own bytecode) is {@code getChunk(x, z, ChunkStatus.FULL, false) !=
     * null} -- the SAME forcing/waiting path {@link #loadedChunkOrNull} exists to avoid, AND it
     * conflates "genuinely unloaded" with "loaded but not yet FULL." A freshly generated chunk
     * whose own {@code ChunkEvent.Load} fires before {@code FULL} promotion (NeoForge explicitly
     * permits this) could fail that gate on its very first queued attempt and get parked in {@code
     * DEFERRED}, which only reactivates on a LATER {@code ChunkEvent.Load} -- one that never comes
     * for a chunk that simply stays loaded, stranding its smoothing forever. The listener's active
     * queue now gates on this method instead: "still a live position, worth attempting" is enough
     * to let {@link #smoothSection}'s own {@code startChunk} retry logic handle "not FULL yet" the same
     * way it already handles any other not-done-yet chunk -- resumed on a later tick via the same
     * active queue, never parked.
     */
    static boolean mightBeLoaded(ServerLevel level, int chunkX, int chunkZ) {
        return level.getChunkSource().chunkMap.getVisibleChunkIfPresent(ChunkPos.asLong(chunkX, chunkZ)) != null;
    }

    /**
     * One interior-smoothing step, at transition granularity: smooths exactly one of the current
     * column's own already-cached transitions (or, for a column inside a structure's footprint or
     * with no transitions left, advances straight to the next column -- both still count as one
     * step, matching {@link #stepSurfaceColumn}'s own structure-footprint short-circuit).
     *
     * @return whether a column was actually finished or advanced this call; {@code false} means
     *         the write budget is exhausted or all remaining transitions are border-blocked (see
     *         {@link #smoothTransition}), and the caller must stop this call's interior phase
     *         entirely rather than mark anything done
     *
     * <p>MINECRAFT-630 review (comment 58414/58415): the underground/overhang pass's own border
     * writes used to go straight through {@link #smoothTransition} with no readiness check at
     * all, and a linear column cursor meant one deferred column would have stalled every later
     * one behind it (the exact same shape of bug {@link #stepSurfaceColumn} already had). Both are
     * fixed the same way: {@code progress.interiorWork} ({@link ColumnSweep}) sweeps past a
     * column whose own next transition is border-blocked ({@code StepOutcome.DEFER}, its own
     * per-column transition index untouched -- never advanced, never dropped) and tries a
     * DIFFERENT pending column instead, so safe progress continues while one specific edge is
     * unavailable, and the blocked column's transition is retried, in order, on a later sweep.
     *
     * <p>MINECRAFT-630 review (comment 58425/58426): this orchestration is {@link
     * ColumnSweep#tryStep}, the exact production seam {@link ColumnSweepTest} fast-tests
     * directly -- the step index {@code ColumnSweep} hands back on each call IS this column's own
     * next transition index, so a fast test driving {@code tryStep} with a stand-in predicate is
     * exercising the real orchestration, not a parallel reimplementation of it.
     *
     * <p>MINECRAFT-630 review (Zippy, comment 58465): a live retest at the ColumnSweep head still
     * found real server-thread parks joining a Smooth stack to {@code grabChunkFast}. {@link
     * #smoothTransition}'s own READS (this column's own top/open/support states) went through
     * {@code level.getBlockState}, independently re-resolving THIS chunk via {@code
     * Level.getChunkAt} every single read -- the exact same re-resolution-per-access shape
     * {@link #stepSurfaceColumn} was already fixed for (comment 58320), just never carried over
     * to this pass. {@code chunk} -- the SAME reference {@link #continueChunk} already resolved
     * once for this whole call -- is threaded through here too, so every read AND write in this
     * pass goes through it directly, never back through {@code level}.
     */
    static boolean stepInteriorColumn(ServerLevel level, LevelChunk chunk, ChunkPos pos, ChunkProgress progress,
            TickWriteBudget tickBudget) {
        return progress.interiorWork.tryStep((col, transitionIndex) -> {
            int dx = col / 16;
            int dz = col % 16;
            int x = pos.getMinBlockX() + dx;
            int z = pos.getMinBlockZ() + dz;
            List<Transition> own = progress.halo[dx + 1][dz + 1];
            if (StructureBounds.containsAny(progress.structures, x, z) || transitionIndex >= own.size()) {
                return ColumnSweep.StepOutcome.DONE;
            }
            @SuppressWarnings("unchecked")
            List<Transition>[][] around = new List[3][3];
            for (int a = 0; a < 3; a++) {
                for (int b = 0; b < 3; b++) {
                    around[a][b] = progress.halo[dx + a][dz + b];
                }
            }
            Transition center = own.get(transitionIndex);
            if (!progress.owns(center.topSolidY())) return ColumnSweep.StepOutcome.ADVANCE;
            long key = ((long) col << 32) | (transitionIndex & 0xffffffffL);
            boolean wasPending = progress.deferredInterior.containsKey(key);
            AppliedWrite[] applied = new AppliedWrite[1];
            ColumnSweep.StepOutcome outcome = smoothTransition(level, chunk, pos, x, z, dx, dz, around, transitionIndex,
                    center, tickBudget, write -> applied[0] = write);
            if (applied[0] != null) {
                if (progress.plan != null && applied[0].landed()) {
                    progress.plan.originalSolidity.putIfAbsent(applied[0].pos().asLong(),
                            isSolidGround(applied[0].before()));
                }
                interiorWriteObserver.accept(applied[0]);
            }
            noteBorderDeferral(level, pos, dx, dz, progress, key, wasPending, x, z, center, outcome, applied[0]);
            return outcome;
        });
    }

    /**
     * One interior write as it actually ran: the block it targeted, what was there before, what
     * was asked for, and what the chunk holds afterwards.
     */
    record AppliedWrite(BlockPos pos, BlockState before, BlockState requested, BlockState after) {
        boolean landed() {
            return after.equals(requested);
        }
    }

    /**
     * Sees every interior write as it actually ran, never a step that only advanced. A no-op in
     * live play; GameTests swap it to count real writes and restore it afterwards.
     */
    static java.util.function.Consumer<AppliedWrite> interiorWriteObserver = write -> { };

    /**
     * Debug-level evidence for live runs. Logs once when a deep floor/ceiling transition is held
     * back because a neighbouring chunk isn't ready for Sable, and once when that transition is
     * resolved: "Applied deferred ... write" only when a write actually ran and the chunk kept the
     * requested state, with the block it wrote and its old and new state; otherwise "did not take"
     * or "resolved with no write" (see {@link DeferredWriteEvents}). The transition Y identifies a
     * DROP's target; a RISE writes the open-side block, which the applied line names. Turn on
     * DEBUG for this package to see the lines in the server log. Logging only; it never changes
     * the outcome.
     */
    private static void noteBorderDeferral(ServerLevel level, ChunkPos pos, int dx, int dz, ChunkProgress progress,
            long key, boolean wasPending, int x, int z, Transition center, ColumnSweep.StepOutcome outcome,
            AppliedWrite applied) {
        if (DeferredWriteEvents.pendingAfter(wasPending, outcome)) {
            progress.deferredInterior.putIfAbsent(key,
                    new PendingTransitions.Pending(x, center.topSolidY(), z, center.ceiling()));
        } else {
            progress.deferredInterior.remove(key);
        }
        DeferredWriteEvents.Write write = applied == null ? DeferredWriteEvents.Write.NONE
                : applied.landed() ? DeferredWriteEvents.Write.LANDED : DeferredWriteEvents.Write.REJECTED;
        DeferredWriteEvents.Event event = DeferredWriteEvents.classify(wasPending, outcome, write);
        if (event == DeferredWriteEvents.Event.NONE) return;
        observeDeferredEvent(level, pos, dx, dz, x, center.topSolidY(), z, center.ceiling(), event.name());
        if (!SmoothSlopesMod.LOGGER.isDebugEnabled()) return;
        String kind = center.ceiling() ? "ceiling" : "floor";
        int y = center.topSolidY();
        switch (event) {
            case DEFERRED -> SmoothSlopesMod.LOGGER.debug(
                    "Deferred {} transition at {} {} {}: neighbouring chunk not ready ({})",
                    kind, x, y, z, readinessDetail(level, pos, dx, dz));
            case APPLIED -> SmoothSlopesMod.LOGGER.debug(
                    "Applied deferred {} write (transition at {} {} {}) to {}: {} -> {} ({})",
                    kind, x, y, z, applied.pos().toShortString(), applied.before(), applied.after(),
                    readinessDetail(level, pos, dx, dz));
            case NOT_APPLIED -> SmoothSlopesMod.LOGGER.debug(
                    "Deferred {} write (transition at {} {} {}) to {} did not take: wanted {}, chunk holds {}",
                    kind, x, y, z, applied.pos().toShortString(), applied.requested(), applied.after());
            case RESOLVED_WITHOUT_WRITE -> SmoothSlopesMod.LOGGER.debug(
                    "Deferred {} transition at {} {} {} resolved with no write", kind, x, y, z);
            case NONE -> { }
        }
    }

    /**
     * Command-free, no-op observation seam. The separate QA fixture may observe the exact
     * already-classified deferred write event without depending on rotating log files. This
     * method never influences scheduling, block state or readiness.
     */
    private static void observeDeferredEvent(ServerLevel level, ChunkPos pos, int dx, int dz,
            int x, int y, int z, boolean ceiling, String event) { }

    /** Clamps a halo offset (-1..16) back into this chunk's own 0..15 range, for the unloaded-neighbour fallback. */
    private static int clampToChunk(int offset) {
        return Math.max(0, Math.min(15, offset));
    }

    /**
     * Bounding boxes of every structure touching this chunk: ones that start here (always resolvable,
     * no lookup needed), plus ones that merely reference this chunk, resolved from the chunk that
     * actually started them when that chunk is loaded. The fail-closed policy for an unresolved
     * reference lives in {@link StructureProtection}, which this only feeds. {@code chunk} itself is
     * always already-resolved: {@link #startChunk} only calls this once {@link #loadedChunkOrNull}
     * has confirmed it (a not-yet-ready own chunk returns {@code null} before this is ever reached
     * -- never conflated with "no structures").
     *
     * <p>MINECRAFT-630 review: this used to check {@code hasChunk} and then separately call
     * {@code level.getChunk(x, z)} (the two-arg overload, which -- unlike the four-arg one this
     * class's own {@link #loadedChunkOrNull} uses -- defaults {@code requireChunk} to {@code
     * true}, forcing a load outright if the gap between the two calls ever let the chunk unload).
     * Every REFERENCED chunk resolves through {@link #loadedChunkOrNull}'s own non-waiting,
     * non-forcing lookup instead, read directly off that same reference.
     */
    private static Optional<List<StructureBounds>> structureBoundsNear(ServerLevel level, ChunkAccess chunk) {
        List<StructureBounds> localStarts = new ArrayList<>();
        for (StructureStart start : chunk.getAllStarts().values()) {
            localStarts.addAll(boundsOf(start));
        }
        List<StructureProtection.ReferenceLookup> referencedStarts = new ArrayList<>();
        for (Map.Entry<Structure, LongSet> entry : chunk.getAllReferences().entrySet()) {
            for (long packed : entry.getValue()) {
                int ox = ChunkPos.getX(packed);
                int oz = ChunkPos.getZ(packed);
                ChunkAccess refChunk = loadedChunkOrNull(level, ox, oz);
                if (refChunk == null) {
                    referencedStarts.add(StructureProtection.ReferenceLookup.unresolved());
                } else {
                    StructureStart start = refChunk.getStartForStructure(entry.getKey());
                    referencedStarts.add(StructureProtection.ReferenceLookup.resolved(boundsOf(start)));
                }
            }
        }
        return StructureProtection.resolve(localStarts, referencedStarts);
    }

    /**
     * MINECRAFT-500 live investigation: per PIECE, not one box for the whole structure.
     * {@code StructureStart.getBoundingBox()} is {@code structure.adjustBoundingBox(...)} applied
     * to the UNION of every piece's own box, which for a structure with winding, scattered pieces
     * (a mineshaft's tunnels, most of all) can be far larger than anything actually built --
     * confirmed live against a real generated mineshaft, whose single whole-structure box alone
     * protected 70%+ of a sampled area with no mineshaft block anywhere near its surface.
     *
     * <p>{@code adjustBoundingBox} itself must still run, per piece, not be dropped: it inflates
     * by 12 blocks on every side whenever {@code structure.terrainAdaptation() != NONE} -- the
     * margin a terrain-adapting structure (a village's or outpost's own "beard"/"bury" blending,
     * declared in its own datapack JSON) needs kept around each of its own pieces so an open plaza
     * or a building's terrain-adaptation beard stays protected even with nothing placed directly
     * above it. A mineshaft configures no terrain adaptation at all, so this is a true no-op for
     * the exact case that motivated the per-piece switch; it only matters for structures that
     * actually declared the margin.
     */
    private static List<StructureBounds> boundsOf(StructureStart start) {
        if (start == null || !start.isValid()) {
            return List.of();
        }
        List<StructureBounds> bounds = new ArrayList<>();
        for (StructurePiece piece : start.getPieces()) {
            BoundingBox box = start.getStructure().adjustBoundingBox(piece.getBoundingBox());
            bounds.add(new StructureBounds(box.minX(), box.minZ(), box.maxX(), box.maxZ()));
        }
        return bounds;
    }

    /**
     * Top of the highest ground block in a column, looking down through trees, leaves and air. With
     * {@code roundLayered}, a floor-anchored layered block on top counts as its fractional height, rounded.
     *
     * <p>Uses {@code OCEAN_FLOOR}, not the worldgen-only {@code OCEAN_FLOOR_WG} variant the original
     * {@code Feature}-time version used: by the time {@link SmoothSlopesListener} calls into this
     * (after the chunk is fully generated, not during generation), only the four heightmap types
     * vanilla actually keeps past {@code ChunkStatus.FULL} are primed at all -- querying {@code
     * OCEAN_FLOOR_WG} here logs "Unprimed heightmap" and returns a bogus value instead (confirmed
     * live). {@code OCEAN_FLOOR} reflects the chunk's real, final state anyway, which by this point
     * is strictly more accurate than the intermediate worldgen snapshot {@code OCEAN_FLOOR_WG} would
     * have given.
     *
     * <p>{@code Blocks.SNOW} (the thin vanilla snow layer) is registered {@code forceSolidOff}, so
     * {@code blocksMotion()} is false for it at any layer count and the loop below walks straight through
     * it to the real ground underneath, same as it walks through air. A thin snow layer directly on top
     * of that real ground counts as the natural surface anyway — it is itself plain, smoothable natural
     * ground (see the class doc) — so it is explicitly discovered and added back in afterwards.
     */
    private static int groundHeight(LevelAccessor level, int x, int z, boolean roundLayered) {
        int startY = HeightmapConvention.startYFromLevelHeight(level.getHeight(Heightmap.Types.OCEAN_FLOOR, x, z));
        return groundHeight(level, startY, level.getMinBuildHeight(), x, z, roundLayered);
    }

    /**
     * MINECRAFT-630 review: the border-column overload of {@link #groundHeight}, reading off an
     * already-resolved {@link ChunkAccess} (see {@link #loadedChunkOrNull}) instead of going back
     * through the level for every read -- the same race-proofing {@link #stepHaloColumn} already
     * applies to halo reads. {@code ChunkAccess.getHeight} takes CHUNK-LOCAL coordinates (0..15),
     * unlike {@code LevelAccessor.getHeight}'s world coordinates, which is the one difference from
     * the level-based overload above.
     *
     * <p>MINECRAFT-630 review (comment 58233, verified against the exact installed NeoForge
     * bytecode): {@code LevelReader.getHeight} is {@code chunk.getHeight(type, x&15, z&15) + 1} --
     * it adds back a one that {@code ChunkAccess.getHeight} itself already subtracted from the raw
     * {@code Heightmap.getFirstAvailable}. So the level-based overload's own "-1" (above) is what
     * recovers the real topmost solid block's Y from {@code level.getHeight}'s result, but {@code
     * chunk.getHeight} is ALREADY that value -- applying the SAME "-1" here double-subtracted,
     * landing one block too low (e.g. on the dirt a grass block sits on, not the grass block
     * itself) every time. See {@link HeightmapConvention} for the pure, unit-tested arithmetic.
     */
    private static int groundHeight(ChunkAccess chunk, int minY, int x, int z, boolean roundLayered) {
        int startY = HeightmapConvention.startYFromChunkHeight(chunk.getHeight(Heightmap.Types.OCEAN_FLOOR, x & 15, z & 15));
        return groundHeight(chunk, startY, minY, x, z, roundLayered);
    }

    /** The shared scan both {@link #groundHeight} overloads above drive, against any {@link BlockGetter} -- a real level or a single already-resolved chunk alike. */
    private static int groundHeight(BlockGetter source, int startY, int minY, int x, int z, boolean roundLayered) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, startY, z);
        while (pos.getY() > minY) {
            BlockState state = source.getBlockState(pos);
            if (!state.isAir() && state.blocksMotion() && !state.is(BlockTags.LEAVES) && !state.is(BlockTags.LOGS)) {
                break;
            }
            pos.move(0, -1, 0);
        }
        if (pos.getY() + 1 < source.getMaxBuildHeight() && source.getBlockState(pos.above()).is(Blocks.SNOW)) {
            pos.move(0, 1, 0);
        }
        if (roundLayered && pos.getY() > minY) {
            BlockState ground = source.getBlockState(pos);
            if (ground.getBlock() instanceof LayeredBlock && !ground.getValue(LayeredBlock.ANCHOR).isCeiling()) {
                return (int) Math.round(pos.getY() + ground.getValue(LayeredBlock.LAYERS) / 16.0);
            }
        }
        return pos.getY() + 1;
    }

    /**
     * Uses the same "solid enough to stop a falling player" test {@link #groundHeight} does
     * (through leaves/logs, not through liquids or plants), so a lava lake or lake bed reads the
     * same way a surface lake already does. {@link #stepHaloColumn} drives this one Y at a time via
     * {@link UndergroundTransitionScan#step} rather than scanning a whole column in one call (see
     * the class doc); no surface-relative depth cutoff or per-column transition-count cutoff
     * remains (MINECRAFT-630).
     */
    private static boolean isSolidGround(BlockState state) {
        return !state.isAir() && state.blocksMotion() && !state.is(BlockTags.LEAVES) && !state.is(BlockTags.LOGS);
    }

    /**
     * Smooths one underground transition, averaging it against the neighbouring columns' own
     * transition of the same kind at a comparable depth (see {@link CaveTransitionMath}).
     * {@code transitionsAround[a][b]} is column {@code (x+a-1, z+b-1)}'s own (already fully
     * computed) transition list.
     *
     * @return ADVANCE for a completed transition, DEFER for an unready border, or ABORT for
     *         shared budget exhaustion. Neither DEFER nor ABORT consumes the transition.
     *
     * <p>MINECRAFT-630 review (comment 58414/58415): this pass used to write straight through a
     * level-based write with no readiness check at all, even at a column on this chunk's own edge
     * -- entering the identical {@code LevelChunk.setBlockState -> Sable handleBlockChange ->
     * VoxelNeighborhoodState -> grabChunkFast} path the surface pass's {@link #stepSurfaceColumn}
     * already guards, just unguarded here. The BLOCKED/UNCHANGED outcomes are checked first and
     * always "advance" (there is nothing to write, so nothing for Sable to react to, so no
     * neighbour dependency exists at all); only once a real write is about to happen is {@link
     * #borderNeighboursReady} consulted, and only for a column actually at this chunk's own edge.
     *
     * <p>MINECRAFT-630 review (Zippy, comment 58465): every read here (top/open/support states)
     * and every write now go through {@code chunk} -- the one reference {@link #continueChunk}
     * already resolved for this whole call -- via {@link #setViaChunk}, instead of independently
     * re-resolving this SAME chunk through {@code level} on every access (what {@link
     * #stepSurfaceColumn} was already fixed to avoid). {@code x}/{@code z} are always this
     * column's own coordinates, inside the one chunk {@code chunk} already is, regardless of
     * {@code center.topSolidY()}'s depth -- only {@code borderNeighboursReady}'s own neighbour
     * lookups (for a column actually at the edge) ever need to resolve a DIFFERENT chunk.
     */
    private static ColumnSweep.StepOutcome smoothTransition(ServerLevel level, LevelChunk chunk, ChunkPos pos,
            int x, int z, int dx, int dz, List<Transition>[][] transitionsAround, int index, Transition center,
            TickWriteBudget tickBudget, java.util.function.Consumer<AppliedWrite> onWrite) {
        boolean ceiling = center.ceiling();
        int minY = level.getMinBuildHeight();
        int maxY = level.getMaxBuildHeight();
        if (!SmoothColumnRules.canInspectTop(center.topSolidY(), ceiling, minY, maxY)) {
            return ColumnSweep.StepOutcome.ADVANCE;
        }
        int centerOriented = CaveTransitionMath.orient(center.topSolidY(), ceiling) + 1;
        int[][] around = new int[3][3];
        for (int a = 0; a < 3; a++) {
            for (int b = 0; b < 3; b++) {
                List<Transition> neighbor = transitionsAround[a][b];
                Integer neighborOriented = CaveTransitionMath.nearestOriented(neighbor, ceiling, center.topSolidY());
                around[a][b] = CaveTransitionMath.neighborOrDefault(neighborOriented, centerOriented);
            }
        }

        BlockPos top = new BlockPos(x, center.topSolidY(), z);
        BlockState topState = chunk.getBlockState(top);
        LayeredBlock layered = SmoothMaterials.layeredFor(topState.getBlock());
        SmoothColumnRules.TopKind kind = layered == null ? SmoothColumnRules.TopKind.NONE
                : topState.is(Blocks.BEDROCK) ? SmoothColumnRules.TopKind.BEDROCK : SmoothColumnRules.TopKind.PLAIN;
        BlockPos openSide = new BlockPos(x, CaveTransitionMath.orient(centerOriented, ceiling), z);
        BlockPos supportSide = new BlockPos(x, CaveTransitionMath.orient(centerOriented - 2, ceiling), z);
        boolean coverIsAir = openSide.getY() == maxY || chunk.getBlockState(openSide).isAir();
        boolean supported = chunk.getBlockState(supportSide).canOcclude();
        SurfaceSmoother.Cell cell = SurfaceSmoother.cellOf(SurfaceSmoother.target(around));
        SmoothColumnRules.Plan plan = SmoothColumnRules.plan(kind, coverIsAir, supported, centerOriented, cell);
        Anchor anchor = ceiling ? Anchor.CEILING : Anchor.FLOOR;

        if (plan.outcome() == SmoothColumnRules.Outcome.BLOCKED || plan.outcome() == SmoothColumnRules.Outcome.UNCHANGED) {
            return ColumnSweep.StepOutcome.ADVANCE;
        }
        if (SmoothColumnRules.layerBlocked(plan.outcome(), top.getY(), openSide.getY(), minY, maxY,
                y -> !chunk.getFluidState(x, y, z).isEmpty())) {
            return ColumnSweep.StepOutcome.ADVANCE;
        }
        if (!borderNeighboursReady(level, pos, dx, dz)) {
            return ColumnSweep.StepOutcome.DEFER;
        }

        BlockPos destination = switch (plan.outcome()) {
            case RISE, RISE_WITH_GRASS_CONVERSION, RISE_WITH_SNOW_CONVERSION -> openSide;
            case DROP_TO_EMPTY, DROP_TO_PARTIAL -> top;
            default -> throw new IllegalStateException("Unexpected interior write: " + plan.outcome());
        };
        BlockState requested = plan.outcome() == SmoothColumnRules.Outcome.DROP_TO_EMPTY
                ? Blocks.AIR.defaultBlockState()
                : partial(layered, plan.layers(), anchor);
        return tickBudget.tryInteriorWrite(System.nanoTime(), () -> {
            BlockState before = chunk.getBlockState(destination);
            setViaChunk(level, chunk, destination, requested);
            onWrite.accept(new AppliedWrite(destination, before, requested, chunk.getBlockState(destination)));
        });
    }

    private static BlockState partial(LayeredBlock layered, int layers, Anchor anchor) {
        return layered.defaultBlockState()
                .setValue(LayeredBlock.LAYERS, Math.max(LayerMath.MIN_LAYERS, layers))
                .setValue(LayeredBlock.ANCHOR, anchor);
    }

    /**
     * MINECRAFT-619 live crash (ServerHangWatchdog, confirmed via the hosted paired-acceptance
     * job's uploaded server log): {@code Level.markAndNotifyBlock} runs its neighbour-shape-update
     * pass ({@code updateNeighbourShapes}/{@code updateIndirectNeighbourShapes}) unless {@code
     * UPDATE_KNOWN_SHAPE} is set, regardless of whether {@code UPDATE_NEIGHBORS} is -- {@code
     * UPDATE_CLIENTS} alone (this call's flag under the old worldgen-{@code Feature} design,
     * unchanged until now) does not suppress it. That pass calls {@code getBlockState} on every
     * face neighbour, including across a chunk boundary; inside a {@code WorldGenRegion} (the old
     * design) that was always already-cached and instant, but against a real {@code ServerLevel}
     * (this design) an unloaded neighbour's {@code getChunk} blocks the main thread waiting for it
     * to load -- while already running ON the main thread, inside this very tick. Confirmed live:
     * a 60-second {@code ServerHangWatchdog} crash with this exact call on the stack. {@code
     * UPDATE_NEIGHBORS} (redstone/observer {@code neighborChanged} notification) was never set by
     * this call either, before or after; only the shape-update pass needed suppressing -- both
     * flags below exist for exactly this reason, and both passes now share them.
     *
     * <p>MINECRAFT-630 review (Zippy, comment 58320): a repeat coinstalled playtest, AFTER the
     * write-count/time budget fix, measured the Sable tick-time stall again -- worse, not better
     * (mean/p99/max all roughly doubled) -- with every sample again joining {@code
     * applySurfacePlan} to Sable's own {@code LevelAccelerator.grabChunkFast}. Throttling HOW MANY
     * writes happen per tick does not reduce how expensive each individual write already is; the
     * actual ask is to avoid the chunk-(re)acquisition that write triggers in the first place.
     *
     * <p>{@code Level.setBlock(pos, state, flags)} -- what this used to delegate to, for both the
     * surface pass and (MINECRAFT-630 review, Zippy, comment 58465) the underground/overhang pass
     * -- independently resolves this same chunk itself via its own {@code getChunkAt(pos)} before
     * ever touching {@code LevelChunk.setBlockState}, confirmed against the exact bytecode. For a
     * pass where {@link #continueChunk} already resolved this exact chunk once for the whole call,
     * every one of THOSE later per-column writes re-resolving it AGAIN is a separate opportunity
     * for whatever Sable's accelerator wraps around that resolution to run again. This writes
     * directly against the already-resolved {@code chunk} instead -- {@code
     * LevelChunk.setBlockState} itself, then {@code Level.markAndNotifyBlock} (public, the exact
     * same call {@code Level.setBlock} makes right after its own chunk lookup) for client sync and
     * lighting, replicating {@code Level.setBlock}'s own behaviour exactly MINUS that one
     * redundant lookup. {@code isMoving=false} matches this call's flags, which never include
     * {@code UPDATE_MOVE_BY_PISTON}.
     *
     * <p>This is a genuine, measurable reduction in how many times the surface pass re-resolves
     * its own chunk per write (from this call's own lookup plus whatever {@code markAndNotifyBlock}
     * itself still does internally for this same position, down to just the latter) -- it is NOT
     * proven to be sufficient on its own: Sable's own source is not available here to confirm
     * exactly where {@code grabChunkFast} is actually invoked from, so whether this alone resolves
     * the measured stall needs a matching Zippy rerun to confirm, same as every other fix in this
     * review chain.
     *
     * <p>MINECRAFT-630 review (task-review-opus, found on 1b0a098): {@code Level.setBlock}'s own
     * notify-or-not decision is guarded by the post-write state it reads back still matching the
     * state that was actually requested -- a write that got cancelled or silently replaced (by
     * some block-specific logic, or by a mod reacting to the write) must NOT be reported to
     * clients/lighting/neighbours as if the requested state had taken effect. This now checks that
     * explicitly before notifying, rather than unconditionally notifying with whatever the chunk
     * now reports.
     */
    private static void setViaChunk(ServerLevel level, LevelChunk chunk, BlockPos pos, BlockState newState) {
        BlockState oldState = chunk.setBlockState(pos, newState, false);
        if (oldState == null) {
            return; // same early-exit Level.setBlock itself has, e.g. a position outside this chunk's loaded section range
        }
        BlockState confirmedNewState = chunk.getBlockState(pos);
        if (!confirmedNewState.equals(newState)) {
            return; // the write was cancelled or replaced -- never notify for a state that was not actually applied as requested
        }
        level.markAndNotifyBlock(pos, chunk, oldState, confirmedNewState, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE, 512);
    }
}
