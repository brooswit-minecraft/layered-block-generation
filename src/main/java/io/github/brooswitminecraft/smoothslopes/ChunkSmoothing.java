package io.github.brooswitminecraft.smoothslopes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.github.brooswitminecraft.layeredslopes.Anchor;
import io.github.brooswitminecraft.layeredslopes.LayerMath;
import io.github.brooswitminecraft.layeredslopes.LayeredBlock;
import io.github.brooswitminecraft.layeredslopes.LayeredSlopesMod;

import it.unimi.dsi.fastutil.longs.LongSet;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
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
 * {@code ChunkEvent.Load}/tick hook calls {@link #smooth} unconditionally for every freshly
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
 * pocket is simply left alone rather than being guessed at. The scan is capped at
 * {@link #MAX_UNDERGROUND_DEPTH} blocks below the natural surface and
 * {@link #MAX_UNDERGROUND_TRANSITIONS} transitions per column so a deep, cavern-riddled column
 * cannot make a single chunk's generation arbitrarily expensive.
 */
public final class ChunkSmoothing {
    private ChunkSmoothing() {}

    /** @return whether any block was actually changed */
    public static boolean smooth(ServerLevel level, ChunkPos pos) {
        if (!SmoothSlopesConfig.WORLDGEN_SMOOTHING.get()) {
            return false;
        }
        int x0 = pos.getMinBlockX();
        int z0 = pos.getMinBlockZ();

        // Resolved once per chunk, not per column: the chunk's own structure starts/references, kept to
        // chunks that are actually loaded (hasChunk) so this never forces a chunk load. If a referenced
        // structure's start chunk isn't loaded, fail closed: skip the whole chunk rather than silently
        // smoothing a column that structure might actually cover.
        Optional<List<StructureBounds>> structures = structureBoundsNear(level, x0 >> 4, z0 >> 4);
        if (structures.isEmpty()) {
            return false;
        }
        List<StructureBounds> structureBounds = structures.get();

        // Natural surface heights for the chunk plus a one-block border, all read from blocks. (Asking the
        // generator for heights costs milliseconds per column and made chunk generation several times slower.)
        // The chunk's own 16x16 columns are always loaded (this is that chunk); the border belongs to
        // neighbouring chunks that may not be. Unlike the worldgen-Feature-time version this replaced
        // (which only ever ran inside a WorldGenRegion, whose own bounded cache made every neighbour read
        // safe automatically), this runs against a real ServerLevel: EVERY border read is gated on
        // hasChunk first, because an ungated LevelAccessor.getBlockState/getHeight on a real level forces
        // that neighbour chunk to load (and, if it does not exist yet, to generate) -- which then fires
        // its own ChunkEvent.Load, which queues more smoothing, whose own halo forces its neighbours,
        // without bound (confirmed live: an unbounded chunk-generation cascade that never finished a
        // GameTestServer boot). An unloaded neighbour instead falls back to the nearest already-known
        // (interior) column's own height -- the same "assume flat continuation" no-op this mod's border
        // handling already relies on elsewhere -- never a read into that neighbour's chunk.
        int[][] natural = new int[18][18];
        for (int dx = 0; dx <= 15; dx++) {
            for (int dz = 0; dz <= 15; dz++) {
                natural[dx + 1][dz + 1] = groundHeight(level, x0 + dx, z0 + dz, false);
            }
        }
        for (int dx = -1; dx <= 16; dx++) {
            for (int dz = -1; dz <= 16; dz++) {
                if (dx >= 0 && dx <= 15 && dz >= 0 && dz <= 15) {
                    continue; // interior: already computed above
                }
                int x = x0 + dx;
                int z = z0 + dz;
                natural[dx + 1][dz + 1] = level.hasChunk(x >> 4, z >> 4)
                        ? groundHeight(level, x, z, true)
                        : natural[clampToChunk(dx) + 1][clampToChunk(dz) + 1];
            }
        }
        boolean changed = false;
        int[][] around = new int[3][3];
        for (int dx = 0; dx < 16; dx++) {
            for (int dz = 0; dz < 16; dz++) {
                for (int a = 0; a < 3; a++) {
                    for (int b = 0; b < 3; b++) {
                        around[a][b] = natural[dx + a][dz + b];
                    }
                }
                changed |= smoothColumn(level, x0 + dx, z0 + dz, around, structureBounds);
            }
        }

        // MINECRAFT-619: underground/overhang smoothing, below whatever the surface pass just did.
        // Every transition is found before any of them are written (same borrow-the-natural-reading
        // pattern as the surface pass above), so a neighbour's contribution is never read back
        // mid-write. Border columns are hasChunk-gated exactly like the surface pass above, for the
        // same reason -- an unloaded neighbour contributes no transitions at all (CaveTransitionMath's
        // own neighborOrDefault already treats a missing transition as a no-op).
        @SuppressWarnings("unchecked")
        List<Transition>[][] caveTransitions = new List[18][18];
        for (int dx = 0; dx <= 15; dx++) {
            for (int dz = 0; dz <= 15; dz++) {
                caveTransitions[dx + 1][dz + 1] = transitions(level, x0 + dx, natural[dx + 1][dz + 1], z0 + dz);
            }
        }
        for (int dx = -1; dx <= 16; dx++) {
            for (int dz = -1; dz <= 16; dz++) {
                if (dx >= 0 && dx <= 15 && dz >= 0 && dz <= 15) {
                    continue; // interior: already computed above
                }
                int x = x0 + dx;
                int z = z0 + dz;
                caveTransitions[dx + 1][dz + 1] = level.hasChunk(x >> 4, z >> 4)
                        ? transitions(level, x, natural[dx + 1][dz + 1], z)
                        : List.of();
            }
        }
        List<Transition>[][] aroundTransitions = new List[3][3];
        for (int dx = 0; dx < 16; dx++) {
            for (int dz = 0; dz < 16; dz++) {
                for (int a = 0; a < 3; a++) {
                    for (int b = 0; b < 3; b++) {
                        aroundTransitions[a][b] = caveTransitions[dx + a][dz + b];
                    }
                }
                changed |= smoothUnderground(level, x0 + dx, z0 + dz, aroundTransitions, structureBounds);
            }
        }
        return changed;
    }

    /** Clamps a halo offset (-1..16) back into this chunk's own 0..15 range, for the unloaded-neighbour fallback. */
    private static int clampToChunk(int offset) {
        return Math.max(0, Math.min(15, offset));
    }

    /**
     * Bounding boxes of every structure touching this chunk: ones that start here (always resolvable,
     * no lookup needed), plus ones that merely reference this chunk, resolved from the chunk that
     * actually started them when that chunk is loaded ({@code hasChunk} is checked before every
     * {@code getChunk}). The fail-closed policy for an unresolved reference lives in
     * {@link StructureProtection}, which this only feeds.
     */
    private static Optional<List<StructureBounds>> structureBoundsNear(LevelAccessor level, int chunkX, int chunkZ) {
        if (!level.hasChunk(chunkX, chunkZ)) {
            return Optional.of(List.of());
        }
        ChunkAccess chunk = level.getChunk(chunkX, chunkZ);
        List<StructureBounds> localStarts = new ArrayList<>();
        for (StructureStart start : chunk.getAllStarts().values()) {
            localStarts.addAll(boundsOf(start));
        }
        List<StructureProtection.ReferenceLookup> referencedStarts = new ArrayList<>();
        for (Map.Entry<Structure, LongSet> entry : chunk.getAllReferences().entrySet()) {
            for (long packed : entry.getValue()) {
                int ox = ChunkPos.getX(packed);
                int oz = ChunkPos.getZ(packed);
                if (!level.hasChunk(ox, oz)) {
                    referencedStarts.add(StructureProtection.ReferenceLookup.unresolved());
                } else {
                    StructureStart start = level.getChunk(ox, oz).getStartForStructure(entry.getKey());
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
        int minY = level.getMinBuildHeight();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, level.getHeight(Heightmap.Types.OCEAN_FLOOR, x, z) - 1, z);
        while (pos.getY() > minY) {
            BlockState state = level.getBlockState(pos);
            if (!state.isAir() && state.blocksMotion() && !state.is(BlockTags.LEAVES) && !state.is(BlockTags.LOGS)) {
                break;
            }
            pos.move(0, -1, 0);
        }
        if (level.getBlockState(pos.above()).is(Blocks.SNOW)) {
            pos.move(0, 1, 0);
        }
        if (roundLayered && pos.getY() > minY) {
            BlockState ground = level.getBlockState(pos);
            if (ground.getBlock() instanceof LayeredBlock && !ground.getValue(LayeredBlock.ANCHOR).isCeiling()) {
                return (int) Math.round(pos.getY() + ground.getValue(LayeredBlock.LAYERS) / 16.0);
            }
        }
        return pos.getY() + 1;
    }

    private static boolean smoothColumn(LevelAccessor level, int x, int z, int[][] around, List<StructureBounds> structures) {
        if (StructureBounds.containsAny(structures, x, z)) {
            return false; // inside a structure's footprint
        }
        int surface = around[1][1]; // top of the highest solid block
        BlockPos top = new BlockPos(x, surface - 1, z);
        BlockState topState = level.getBlockState(top);
        // A thin snow layer is resolved directly to the mod's layered-snow block rather than through
        // SmoothMaterials, which only maps base blocks for this worldgen-only lookup: registering it
        // there would make every thin snow layer look like a generic base block instead of the special
        // case it is.
        boolean isSnow = topState.is(Blocks.SNOW);
        LayeredBlock layered = isSnow ? LayeredSlopesMod.LAYERED_SNOW_BLOCK.get() : SmoothMaterials.layeredFor(topState.getBlock());
        SmoothColumnRules.TopKind kind = layered == null ? SmoothColumnRules.TopKind.NONE
                : isSnow ? SmoothColumnRules.TopKind.SNOW
                : topState.is(Blocks.GRASS_BLOCK) || topState.is(Blocks.MYCELIUM) || topState.is(Blocks.PODZOL) ? SmoothColumnRules.TopKind.GRASSY
                : SmoothColumnRules.TopKind.PLAIN;
        boolean coverIsAir = level.getBlockState(top.above()).isAir();
        boolean belowOccludes = level.getBlockState(top.below()).canOcclude();
        SurfaceSmoother.Cell cell = SurfaceSmoother.cellOf(SurfaceSmoother.target(around));
        SmoothColumnRules.Plan plan = SmoothColumnRules.plan(kind, coverIsAir, belowOccludes, surface, cell);

        switch (plan.outcome()) {
            case BLOCKED, UNCHANGED -> {
                return false;
            }
            case RISE, RISE_WITH_GRASS_CONVERSION, RISE_WITH_SNOW_CONVERSION -> {
                // The surface rises into the air above: add a layered block there.
                set(level, top.above(), partial(layered, plan.layers(), Anchor.FLOOR));
                if (plan.outcome() == SmoothColumnRules.Outcome.RISE_WITH_GRASS_CONVERSION) {
                    set(level, top, Blocks.DIRT.defaultBlockState()); // a covered grass top turns to dirt
                } else if (plan.outcome() == SmoothColumnRules.Outcome.RISE_WITH_SNOW_CONVERSION) {
                    // Unlike every other natural ground top, a thin vanilla snow layer is not already a
                    // full cube — it can be as little as one of eight layers. The new partial cell rising
                    // above it needs genuinely full support, so the snow itself becomes a full layered-snow
                    // block first; leaving it as-is would float the new cell above whatever fraction of the
                    // block it filled.
                    set(level, top, partial(layered, LayerMath.MAX_LAYERS, Anchor.FLOOR));
                }
            }
            case DROP_TO_EMPTY -> set(level, top, Blocks.AIR.defaultBlockState()); // blocks above it are air
            case DROP_TO_PARTIAL -> set(level, top, partial(layered, plan.layers(), Anchor.FLOOR));
        }
        return true;
    }

    /**
     * One exposed cave floor or ceiling transition found by {@link #transitions}: {@code ceiling}
     * is which kind it is, and {@code topSolidY} is the real Y of the solid block that forms it (for
     * a floor, the ground itself; for a ceiling, the rock whose underside is exposed) -- exactly the
     * block {@link #groundHeight} would stop on for a floor, generalised to also recognise a ceiling.
     */
    private record Transition(boolean ceiling, int topSolidY) {}

    private static final int MAX_UNDERGROUND_DEPTH = 48;
    private static final int MAX_UNDERGROUND_TRANSITIONS = 6;

    /**
     * Every cave floor/ceiling transition below the natural surface, nearest first, bounded by
     * {@link #MAX_UNDERGROUND_DEPTH} and {@link #MAX_UNDERGROUND_TRANSITIONS} so a single column
     * cannot make chunk generation arbitrarily expensive. Uses the same "solid enough to stop a
     * falling player" test {@link #groundHeight} does (through leaves/logs, not through liquids or
     * plants), so a lava lake or lake bed reads the same way a surface lake already does.
     */
    private static List<Transition> transitions(LevelAccessor level, int x, int naturalSurface, int z) {
        List<Transition> out = new ArrayList<>();
        int minY = Math.max(level.getMinBuildHeight(), naturalSurface - MAX_UNDERGROUND_DEPTH);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, naturalSurface - 1, z);
        boolean prevSolid = true; // naturalSurface - 1 is the natural ground itself
        for (pos.setY(naturalSurface - 2); pos.getY() >= minY && out.size() < MAX_UNDERGROUND_TRANSITIONS; pos.move(0, -1, 0)) {
            boolean solid = isSolidGround(level.getBlockState(pos));
            if (solid != prevSolid) {
                out.add(solid
                        ? new Transition(false, pos.getY()) // air above, newly solid below: a floor
                        : new Transition(true, pos.getY() + 1)); // solid above, newly air below: a ceiling
            }
            prevSolid = solid;
        }
        return out;
    }

    private static boolean isSolidGround(BlockState state) {
        return !state.isAir() && state.blocksMotion() && !state.is(BlockTags.LEAVES) && !state.is(BlockTags.LOGS);
    }

    /**
     * Smooths every underground transition the centre column has, averaging each against the
     * neighbouring columns' transition of the same kind at a comparable depth (see
     * {@link CaveTransitionMath}). {@code transitionsAround[a][b]} is column {@code (x+a-1, z+b-1)}'s
     * own transition list, precomputed once per chunk by the caller.
     */
    private static boolean smoothUnderground(LevelAccessor level, int x, int z, List<Transition>[][] transitionsAround,
            List<StructureBounds> structures) {
        if (StructureBounds.containsAny(structures, x, z)) {
            return false; // inside a structure's footprint (its own basement/foundation voids included)
        }
        List<Transition> own = transitionsAround[1][1];
        boolean changed = false;
        for (int i = 0; i < own.size(); i++) {
            changed |= smoothTransition(level, x, z, transitionsAround, i, own.get(i));
        }
        return changed;
    }

    private static boolean smoothTransition(LevelAccessor level, int x, int z, List<Transition>[][] transitionsAround,
            int index, Transition center) {
        boolean ceiling = center.ceiling();
        int centerOriented = CaveTransitionMath.orient(center.topSolidY(), ceiling) + 1;
        int[][] around = new int[3][3];
        for (int a = 0; a < 3; a++) {
            for (int b = 0; b < 3; b++) {
                List<Transition> neighbor = transitionsAround[a][b];
                Integer neighborOriented = null;
                if (index < neighbor.size() && neighbor.get(index).ceiling() == ceiling) {
                    neighborOriented = CaveTransitionMath.orient(neighbor.get(index).topSolidY(), ceiling) + 1;
                }
                around[a][b] = CaveTransitionMath.neighborOrDefault(neighborOriented, centerOriented);
            }
        }

        BlockPos top = new BlockPos(x, center.topSolidY(), z);
        BlockState topState = level.getBlockState(top);
        LayeredBlock layered = SmoothMaterials.layeredFor(topState.getBlock());
        SmoothColumnRules.TopKind kind = layered == null ? SmoothColumnRules.TopKind.NONE : SmoothColumnRules.TopKind.PLAIN;
        BlockPos openSide = new BlockPos(x, CaveTransitionMath.orient(centerOriented, ceiling), z);
        BlockPos supportSide = new BlockPos(x, CaveTransitionMath.orient(centerOriented - 2, ceiling), z);
        boolean coverIsAir = level.getBlockState(openSide).isAir();
        boolean supported = level.getBlockState(supportSide).canOcclude();
        SurfaceSmoother.Cell cell = SurfaceSmoother.cellOf(SurfaceSmoother.target(around));
        SmoothColumnRules.Plan plan = SmoothColumnRules.plan(kind, coverIsAir, supported, centerOriented, cell);
        Anchor anchor = ceiling ? Anchor.CEILING : Anchor.FLOOR;

        switch (plan.outcome()) {
            case BLOCKED, UNCHANGED -> {
                return false;
            }
            case RISE, RISE_WITH_GRASS_CONVERSION, RISE_WITH_SNOW_CONVERSION ->
                    set(level, openSide, partial(layered, plan.layers(), anchor));
            case DROP_TO_EMPTY -> set(level, top, Blocks.AIR.defaultBlockState());
            case DROP_TO_PARTIAL -> set(level, top, partial(layered, plan.layers(), anchor));
        }
        return true;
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
     * this call either, before or after; only the shape-update pass needed suppressing.
     */
    private static void set(LevelAccessor level, BlockPos pos, BlockState state) {
        level.setBlock(pos, state, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
    }
}
