package dev.terrium.mod.mixin.region;

import dev.terrium.mod.region.BiomeMirror;
import dev.terrium.mod.region.ChunkBiomeList;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ProtoChunk;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Storage for {@link ChunkBiomeList} and {@link BiomeMirror}: volatile references to arrays never written after publication. */
@Mixin(ProtoChunk.class)
abstract class ProtoChunkBiomeListMixin implements ChunkBiomeList, BiomeMirror {
    @Unique private volatile Holder<Biome> @Nullable [] terrium$biomeList;
    @Unique private volatile Holder<Biome> @Nullable [] terrium$biomeMirror;

    @Override
    public Holder<Biome> @Nullable [] terrium$biomeMirror() {
        return this.terrium$biomeMirror;
    }

    @Override
    public void terrium$setBiomeMirror(final Holder<Biome> @Nullable [] mirror) {
        this.terrium$biomeMirror = mirror;
    }

    @Override
    public Holder<Biome> @Nullable [] terrium$biomeList() {
        return this.terrium$biomeList;
    }

    @Override
    public void terrium$setBiomeList(final Holder<Biome>[] list) {
        this.terrium$biomeList = list;
    }
}
