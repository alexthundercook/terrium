package dev.terrium.mod.region;

import java.util.ArrayList;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;

/**
 * The biomes a plain {@code ProtoChunk}'s sections hold: what the sections' {@code getAll} yield
 * (sections bottom-up, first occurrence), memoized on the chunk through {@link ChunkBiomeList}.
 * {@code PalettedContainer.getAll} yields only ids present in storage, so the list is the exact
 * set of holders any {@code getNoiseBiome} read of the chunk can return.
 *
 * <p>Hinge: a plain ProtoChunk's biome containers are written by the BIOMES step only, so callers
 * build the list only for chunks at or past BIOMES. A racing double build is harmless: both
 * builds read the same final containers.
 */
public final class ChunkBiomeLists {
    private ChunkBiomeLists() {}

    /** The memoized list of a plain ProtoChunk ({@code getClass() == ProtoChunk.class}) at or past BIOMES. */
    public static Holder<Biome>[] of(final ChunkAccess chunk) {
        ChunkBiomeList holder = (ChunkBiomeList) chunk;
        Holder<Biome>[] list = holder.terrium$biomeList();
        if (list == null) {
            list = build(chunk);
            holder.terrium$setBiomeList(list);
        }

        return list;
    }

    @SuppressWarnings("unchecked") // reason: generic array creation; the list holds only the chunk's Holder<Biome> values
    private static Holder<Biome>[] build(final ChunkAccess chunk) {
        ArrayList<Holder<Biome>> list = new ArrayList<>();
        for (LevelChunkSection section : chunk.getSections()) {
            section.getBiomes().getAll(biome -> {
                if (!list.contains(biome)) {
                    list.add(biome);
                }
            });
        }

        return list.toArray(new Holder[0]);
    }

    /** True when {@code chunk} is a plain ProtoChunk whose biome reads succeed (vanilla's {@code getNoiseBiome} status check). */
    public static boolean usable(final ChunkAccess chunk) {
        return chunk.getClass() == ProtoChunk.class && chunk.getHighestGeneratedStatus().isOrAfter(net.minecraft.world.level.chunk.status.ChunkStatus.BIOMES);
    }
}
