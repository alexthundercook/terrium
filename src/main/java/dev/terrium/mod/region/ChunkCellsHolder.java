package dev.terrium.mod.region;

import org.jspecify.annotations.Nullable;

/** Implemented by {@code ProtoChunk} (mixin): the published {@link ChunkCells} memo (or {@code Boolean.FALSE}). */
public interface ChunkCellsHolder {
    @Nullable Object terrium$chunkCells();

    void terrium$setChunkCells(Object memo);
}
