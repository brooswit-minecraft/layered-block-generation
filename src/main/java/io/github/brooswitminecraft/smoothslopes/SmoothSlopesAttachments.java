package io.github.brooswitminecraft.smoothslopes;

import java.util.function.Supplier;
import java.util.stream.IntStream;

import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.world.level.chunk.ChunkAccess;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.attachment.AttachmentType;
import net.neoforged.neoforge.registries.DeferredRegister;
import net.neoforged.neoforge.registries.NeoForgeRegistries;

/** What this mod saves with a chunk: {@link NaturalHeights}, and nothing else. */
final class SmoothSlopesAttachments {
    private SmoothSlopesAttachments() {}

    private static final Codec<int[]> COLUMNS = Codec.INT_STREAM.comapFlatMap(stream -> {
        int[] columns = stream.toArray();
        return columns.length == NaturalHeights.COLUMNS ? DataResult.success(columns)
                : DataResult.error(() -> "expected " + NaturalHeights.COLUMNS + " columns, got " + columns.length);
    }, IntStream::of);

    static final Codec<NaturalHeights> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            COLUMNS.fieldOf("columns").forGetter(NaturalHeights::packed),
            Codec.BOOL.optionalFieldOf("pending", false).forGetter(NaturalHeights::pending)
    ).apply(instance, NaturalHeights::new));

    private static final DeferredRegister<AttachmentType<?>> TYPES =
            DeferredRegister.create(NeoForgeRegistries.Keys.ATTACHMENT_TYPES, SmoothSlopesMod.MODID);

    private static final Supplier<AttachmentType<NaturalHeights>> NATURAL_HEIGHTS = TYPES.register("natural_heights",
            () -> AttachmentType.<NaturalHeights>builder(() -> {
                throw new IllegalStateException("natural heights are measured, never defaulted");
            }).serialize(CODEC).build());

    static void register(IEventBus modEventBus) {
        TYPES.register(modEventBus);
    }

    /** This chunk's saved natural heights, or {@code null} if it was generated without them. */
    static NaturalHeights heightsOf(ChunkAccess chunk) {
        return chunk.hasData(NATURAL_HEIGHTS) ? chunk.getData(NATURAL_HEIGHTS) : null;
    }

    static void save(ChunkAccess chunk, NaturalHeights heights) {
        chunk.setData(NATURAL_HEIGHTS, heights);
        chunk.setUnsaved(true);
    }
}
