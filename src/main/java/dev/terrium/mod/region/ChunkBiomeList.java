package dev.terrium.mod.region;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import org.jspecify.annotations.Nullable;

/** Implemented by {@code ProtoChunk} (mixin): the memoized biomes its sections hold. */
public interface ChunkBiomeList {
    /** The published list, or null when not built yet. */
    Holder<Biome> @Nullable [] terrium$biomeList();

    /** Publishes {@code list} (immutable from here on). */
    void terrium$setBiomeList(Holder<Biome>[] list);
}
