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
sub('ChunkSmoothing.java', ('        BlockState oldState = chunk.setBlockState(pos, newState, false);\n', '''        BlockState oldState = chunk.setBlockState(pos, newState, false);
        if (level.dimension() == net.minecraft.world.level.Level.OVERWORLD) WRITTEN.put(pos.immutable(), oldState + " -> " + newState + " at " + level.getGameTime());
'''), ('    static boolean mightBeLoaded(', '''    static final java.util.Map<BlockPos, String> WRITTEN = new java.util.HashMap<>();
    static void underLiquid(ServerLevel level) {
        int surface = 0, below = 0;
        java.util.List<String> lines = new java.util.ArrayList<>();
        for (var e : WRITTEN.entrySet()) {
            BlockPos p = e.getKey();
            if (!(loadedChunkOrNull(level, p.getX() >> 4, p.getZ() >> 4) instanceof LevelChunk chunk)) continue;
            if (chunk.getFluidState(p).isEmpty() && chunk.getFluidState(p.above()).isEmpty()) continue;
            boolean top = p.getY() >= SmoothSlopesAttachments.heightsOf(chunk).ground(p.getX() & 15, p.getZ() & 15) - 2;
            if (top) { surface++; lines.add(p.toShortString() + " " + e.getValue()); } else below++;
        }
        System.out.println("UNDERLIQUID written=" + WRITTEN.size() + " surface=" + surface + " caves=" + below + " " + lines.stream().limit(40).toList());
    }

    static boolean mightBeLoaded('''))
sub('SmoothSlopesListener.java', ('        if (++seen % 400 == 0) {\n', '''        if (++seen % 400 == 0) {
            if (seen % 2000 == 0) ChunkSmoothing.underLiquid(measured);
'''))
