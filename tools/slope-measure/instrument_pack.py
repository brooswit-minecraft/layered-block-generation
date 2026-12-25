#!/usr/bin/env python3
"""Measurement only, after instrument.py: when each surface write that ends up under liquid got wet."""
import sys
from pathlib import Path
d = Path(sys.argv[1]) / 'src/main/java/io/github/brooswitminecraft/smoothslopes'
def sub(name, *pairs):
    p = d / name; s = p.read_text()
    for a, b in pairs:
        assert s.count(a) == 1, (name, a, s.count(a)); s = s.replace(a, b)
    p.write_text(s)
sub('ChunkSmoothing.java',
    ('WRITTEN.put(pos.immutable(), oldState', 'if (level.dimension() == net.minecraft.world.level.Level.OVERWORLD) { WRITETICK.put(pos.immutable(), level.getGameTime()); NEARLIQUID.put(pos.immutable(), near(level, chunk, pos)); } if (level.dimension() == net.minecraft.world.level.Level.OVERWORLD) WRITTEN.put(pos.immutable(), oldState'),
    ('    static void underLiquid(', '''    static final java.util.Map<BlockPos, Long> WRITETICK = new java.util.HashMap<>();
    static final java.util.Map<BlockPos, String> NEARLIQUID = new java.util.HashMap<>();
    static final java.util.Map<ChunkPos, Long> LOADED = new java.util.HashMap<>();
    static final java.util.Set<BlockPos> WET = new java.util.HashSet<>();
    static String near(ServerLevel level, LevelChunk own, BlockPos pos) {
        StringBuilder text = new StringBuilder();
        for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) for (int dy = 0; dy <= 1; dy++) {
            BlockPos p = pos.offset(dx, dy, dz);
            ChunkAccess c = loadedChunkOrNull(level, p.getX() >> 4, p.getZ() >> 4);
            if (c != null && !c.getFluidState(p).isEmpty()) text.append(dx + "/" + dy + "/" + dz + "=" + c.getFluidState(p).getAmount() + (c.getFluidState(p).isSource() ? "s " : " "));
        }
        return text.toString();
    }
    static void wetCheck(ServerLevel level) {
        for (var e : WRITETICK.entrySet()) {
            BlockPos p = e.getKey();
            if (WET.contains(p) || !(loadedChunkOrNull(level, p.getX() >> 4, p.getZ() >> 4) instanceof LevelChunk chunk)) continue;
            if (chunk.getFluidState(p).isEmpty() && chunk.getFluidState(p.above()).isEmpty()) continue;
            NaturalHeights h = SmoothSlopesAttachments.heightsOf(chunk);
            if (h == null || p.getY() < h.ground(p.getX() & 15, p.getZ() & 15) - 2) continue;
            WET.add(p);
            System.out.println("WETNOW " + p.toShortString() + " ground=" + h.ground(p.getX() & 15, p.getZ() & 15) + " loaded=" + LOADED.get(chunk.getPos()) + " written=" + e.getValue() + " wet<=" + level.getGameTime()
                    + " now=" + chunk.getBlockState(p) + " above=" + chunk.getBlockState(p.above()) + " write=" + WRITTEN.get(p) + " liquid beside it then: " + NEARLIQUID.get(p) + " now: " + near(level, chunk, p));
        }
    }
    static void underLiquid('''),
    ('        SmoothSlopesAttachments.save(chunk, measure(level, chunk, true));\n', '        SmoothSlopesAttachments.save(chunk, measure(level, chunk, true));\n        if (level.dimension() == net.minecraft.world.level.Level.OVERWORLD) LOADED.put(chunk.getPos(), level.getGameTime());\n'))
sub('SmoothSlopesListener.java', ('        if (++seen % 400 == 0) {\n', '        if (seen % 20 == 0) ChunkSmoothing.wetCheck(measured);\n        if (++seen % 400 == 0) {\n'))
