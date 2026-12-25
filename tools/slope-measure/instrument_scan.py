#!/usr/bin/env python3
"""Measurement only, after instrument_pack.py: what looking for moving liquid costs per tick, and how much liquid is queued."""
import sys
from pathlib import Path
d = Path(sys.argv[1]) / 'src/main/java/io/github/brooswitminecraft/smoothslopes'
def sub(name, *pairs):
    p = d / name; s = p.read_text()
    for a, b in pairs:
        assert s.count(a) == 1, (name, a, s.count(a)); s = s.replace(a, b)
    p.write_text(s)
sub('LiquidWait.java', ('&& liquidMoves.getAsBoolean();', '&& timed(liquidMoves);'),
    ('final class LiquidWait {\n', '''final class LiquidWait {
    static long nanos; static int asked;
    private static boolean timed(BooleanSupplier liquidMoves) {
        long start = System.nanoTime();
        try { return liquidMoves.getAsBoolean(); } finally { nanos += System.nanoTime() - start; asked++; }
    }
'''))
sub('SmoothSlopesListener.java',
    ('        long start = System.nanoTime(); onLevelTickReal(event); TICKS.add(System.nanoTime() - start);\n',
     '''        LiquidWait.nanos = 0; LiquidWait.asked = 0;
        long start = System.nanoTime(); onLevelTickReal(event); TICKS.add(System.nanoTime() - start);
        if (LiquidWait.asked > 0) { SCANS.add(LiquidWait.nanos); asked += LiquidWait.asked; }
'''),
    ('    private static void onLevelTickReal(', '''    static final java.util.ArrayList<Long> SCANS = new java.util.ArrayList<>();
    static long asked;
    private static void onLevelTickReal('''),
    ('+ " loadms " + stats(LOADS));\n', '''+ " loadms " + stats(LOADS));
            try {
            long queued = 0; int most = 0; int crowded = 0;
            for (ChunkPos p : ChunkSmoothing.LOADED.keySet()) {
                var c = ChunkSmoothing.loadedChunkOrNull(measured, p.x, p.z);
                if (c == null) continue;
                int n = ((net.minecraft.world.ticks.LevelChunkTicks<?>) c.getFluidTicks()).count();
                queued += n; most = Math.max(most, n); if (n > 256) crowded++;
            }
            System.out.println("SCANSTAT ticks=" + seen + " asked=" + asked + " scanms " + stats(SCANS) + " queued now=" + queued + " most in a chunk=" + most + " chunks over 256=" + crowded);
            asked = 0;
            } catch (Throwable e) { System.out.println("SCANSTAT failed " + e + " " + java.util.Arrays.stream(e.getStackTrace()).limit(6).toList()); }
'''))
