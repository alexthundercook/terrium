package dev.terrium.mod.mixin.region;

import dev.terrium.mod.region.ChunkCellsHolder;
import net.minecraft.world.level.chunk.ProtoChunk;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Storage for {@link dev.terrium.mod.region.ChunkCells}: a volatile reference to an immutable object. */
@Mixin(ProtoChunk.class)
abstract class ProtoChunkCellsMixin implements ChunkCellsHolder {
    @Unique private volatile @Nullable Object terrium$chunkCells;

    @Override
    public @Nullable Object terrium$chunkCells() {
        return this.terrium$chunkCells;
    }

    @Override
    public void terrium$setChunkCells(final Object memo) {
        this.terrium$chunkCells = memo;
    }
}
