package dev.terrium.mod.region;

import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jspecify.annotations.Nullable;

/** Implemented by {@code WorldGenRegion} (mixin): its precomputed chunk table. */
public interface RegionChunks {
    /**
     * The chunk vanilla's {@code getChunk(chunkX, chunkZ, status, false)} returns, or null where
     * vanilla would throw (outside the dependency radius, absent, or status too high).
     */
    @Nullable ChunkAccess terrium$visibleChunk(int chunkX, int chunkZ, ChunkStatus status);

    int terrium$centerChunkX();

    int terrium$centerChunkZ();

    /** The region's per-feature biome verdicts (region-confined, like the region itself). */
    BiomeVerdicts terrium$biomeVerdicts();
}
