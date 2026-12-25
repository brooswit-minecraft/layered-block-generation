#!/usr/bin/env python3
"""Measurement only. Times the mod's own tick and chunk-load handlers and logs them every 400 ticks."""
import sys
from pathlib import Path
d = Path(sys.argv[1]) / 'src/main/java/io/github/brooswitminecraft/smoothslopes'
def sub(name, *pairs):
    p = d / name; s = p.read_text()
    for a, b in pairs:
        assert s.count(a) == 1, (name, a, s.count(a)); s = s.replace(a, b)
    p.write_text(s)
sub('TickWriteBudget.java', ('    void consume(int cost) {\n', '    static long WRITES;\n    void consume(int cost) {\n        WRITES += cost;\n'))
sub('SectionSchedule.java', ('private final java.util.Set<Section> backgroundSurfaces', 'final java.util.Set<Section> backgroundSurfaces'))
sub('SmoothSlopesListener.java',
    ('    public static void onLevelTick(LevelTickEvent.Post event) {\n', '''    static final java.util.ArrayList<Long> TICKS = new java.util.ArrayList<>();
    static final java.util.ArrayList<Long> LOADS = new java.util.ArrayList<>();
    static long seen;
    static String stats(java.util.ArrayList<Long> all) {
        if (all.isEmpty()) return "n=0";
        java.util.Collections.sort(all);
        double sum = 0; for (long v : all) sum += v;
        java.util.function.DoubleFunction<Double> at = q -> all.get((int) (q * (all.size() - 1))) / 1e6;
        String text = String.format("n=%d mean=%.3f p50=%.3f p95=%.3f p99=%.3f max=%.3f", all.size(), sum / all.size() / 1e6, at.apply(.5), at.apply(.95), at.apply(.99), at.apply(1));
        all.clear(); return text;
    }
    public static void onLevelTick(LevelTickEvent.Post event) {
        if (!(event.getLevel() instanceof ServerLevel measured) || measured.dimension() != net.minecraft.world.level.Level.OVERWORLD) { onLevelTickReal(event); return; }
        long start = System.nanoTime(); onLevelTickReal(event); TICKS.add(System.nanoTime() - start);
        if (++seen % 400 == 0) {
            SectionSchedule queue = PENDING.get(measured);
            System.out.println("SLOPESTAT ticks=" + seen + " writes=" + TickWriteBudget.WRITES + " surfaces=" + (queue == null ? 0 : queue.backgroundSurfaces.size())
                    + " tickms " + stats(TICKS) + " loadms " + stats(LOADS));
        }
    }
    private static void onLevelTickReal(LevelTickEvent.Post event) {
'''),
    ('    public static void onChunkLoad(ChunkEvent.Load event) {\n', '''    public static void onChunkLoad(ChunkEvent.Load event) {
        long start = System.nanoTime(); onChunkLoadReal(event);
        if (event.isNewChunk() && event.getLevel() instanceof ServerLevel measured && measured.dimension() == net.minecraft.world.level.Level.OVERWORLD) LOADS.add(System.nanoTime() - start);
    }
    private static void onChunkLoadReal(ChunkEvent.Load event) {
'''))
sub('ChunkSmoothing.java', ('        BlockState oldState = chunk.setBlockState(pos, newState, false);\n', '''        if (Math.abs(pos.getX() - 743) <= 1 && Math.abs(pos.getZ() + 3733) <= 1) System.out.println("MODWRITE " + pos + " " + chunk.getBlockState(pos) + " -> " + newState);
        BlockState oldState = chunk.setBlockState(pos, newState, false);
'''))
