package dev.terrium.mod.region;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import org.jspecify.annotations.Nullable;

/**
 * Implemented by {@code ProtoChunk} (mixin): a flat copy of the chunk's biome containers,
 * recorded while {@code fillBiomesFromNoise} writes them ({@code ChunkAccessBiomeMirrorMixin}).
 * Index {@code (sectionIndex << 6) | (qy & 3) << 4 | (qz & 3) << 2 | (qx & 3)}; a null entry
 * (a section the fill did not cover) means "read the container".
 */
public interface BiomeMirror {
    Holder<Biome> @Nullable [] terrium$biomeMirror();

    void terrium$setBiomeMirror(Holder<Biome> @Nullable [] mirror);
}
