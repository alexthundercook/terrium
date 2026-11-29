package dev.terrium.mod.region;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jspecify.annotations.Nullable;

/**
 * The all-corners-equal shortcut of {@code BiomeManager.getBiome} over a {@code WorldGenRegion}.
 *
 * <p>{@code BiomeManager.getBiome} returns the noise biome of one of the 8 corners of quart cell
 * {@code (px, py, pz)}. If all 8 corners hold the identical holder, that is the answer whatever
 * the fiddle search picks. Each corner is read as vanilla's {@code LevelReader.getNoiseBiome}
 * reads it: the chunk from {@code getChunk(secX, secZ, BIOMES, false)} and that chunk's
 * {@code getNoiseBiome}. A corner whose chunk vanilla would not hand out (vanilla's region throws
 * there; it never reaches {@code getUncachedNoiseBiome}) makes this return null, and the caller
 * runs vanilla. All reads are pure: no climate search, no RTree {@code lastResult} move.
 */
public final class CornerBiomes {
    private CornerBiomes() {}

    public static @Nullable Holder<Biome> uniform(final RegionChunks region, final int px, final int py, final int pz) {
        int sx0 = px >> 2;
        int sz0 = pz >> 2;
        int sx1 = (px + 1) >> 2;
        int sz1 = (pz + 1) >> 2;
        ChunkAccess c00 = region.terrium$visibleChunk(sx0, sz0, ChunkStatus.BIOMES);
        if (c00 == null) {
            return null;
        }
        Holder<Biome> h = read(c00, px, py, pz);
        if (read(c00, px, py + 1, pz) != h) {
            return null;
        }
        ChunkAccess c01 = c00;
        if (sz1 != sz0) {
            c01 = region.terrium$visibleChunk(sx0, sz1, ChunkStatus.BIOMES);
            if (c01 == null) {
                return null;
            }
        }
        if (read(c01, px, py, pz + 1) != h || read(c01, px, py + 1, pz + 1) != h) {
            return null;
        }
        ChunkAccess c10 = c00;
        ChunkAccess c11 = c01;
        if (sx1 != sx0) {
            c10 = region.terrium$visibleChunk(sx1, sz0, ChunkStatus.BIOMES);
            if (c10 == null) {
                return null;
            }
            c11 = c10;
            if (sz1 != sz0) {
                c11 = region.terrium$visibleChunk(sx1, sz1, ChunkStatus.BIOMES);
                if (c11 == null) {
                    return null;
                }
            }
        }
        if (read(c10, px + 1, py, pz) != h || read(c10, px + 1, py + 1, pz) != h) {
            return null;
        }
        if (read(c11, px + 1, py, pz + 1) != h || read(c11, px + 1, py + 1, pz + 1) != h) {
            return null;
        }
        return h;
    }

    /**
     * When the chunks of the quart cell's corners ({@code px, px + 1} by {@code pz, pz + 1}, any
     * Y) are each visible at BIOMES, plain ProtoChunks past BIOMES, and each hold exactly the one
     * registry holder {@code b} ({@link ChunkBiomeLists}: the exact set their sections hold), every
     * corner read returns {@code b}, so {@code getBiome} does. Otherwise null.
     */
    public static @Nullable Holder<Biome> singleBiomeChunks(final RegionChunks region, final int px, final int pz) {
        int sx0 = px >> 2;
        int sz0 = pz >> 2;
        int sx1 = (px + 1) >> 2;
        int sz1 = (pz + 1) >> 2;
        Holder<Biome> b = single(region, sx0, sz0);
        if (b == null) {
            return null;
        }
        if (sz1 != sz0 && single(region, sx0, sz1) != b) {
            return null;
        }
        if (sx1 != sx0) {
            if (single(region, sx1, sz0) != b) {
                return null;
            }
            if (sz1 != sz0 && single(region, sx1, sz1) != b) {
                return null;
            }
        }
        return b;
    }

    private static @Nullable Holder<Biome> single(final RegionChunks region, final int chunkX, final int chunkZ) {
        ChunkAccess chunk = region.terrium$visibleChunk(chunkX, chunkZ, ChunkStatus.BIOMES);
        if (chunk == null || !ChunkBiomeLists.usable(chunk)) {
            return null;
        }
        Holder<Biome>[] list = ChunkBiomeLists.of(chunk);
        return list.length == 1 && list[0] instanceof Holder.Reference ? list[0] : null;
    }

    /** Exactly {@code chunk.getNoiseBiome(qx, qy, qz)}; plain ProtoChunks read with cached heights. */
    public static Holder<Biome> read(final ChunkAccess chunk, final int qx, final int qy, final int qz) {
        if (chunk.getClass() != ProtoChunk.class || !chunk.getHighestGeneratedStatus().isOrAfter(ChunkStatus.BIOMES)) {
            return chunk.getNoiseBiome(qx, qy, qz);
        }
        ChunkHeights heights = (ChunkHeights) chunk;
        int quartMinY = heights.terrium$minY() >> 2;
        int quartMaxY = quartMinY + ((heights.terrium$maxY() - heights.terrium$minY() + 1) >> 2) - 1;
        int y = qy < quartMinY ? quartMinY : Math.min(qy, quartMaxY);
        Holder<Biome>[] mirror = ((BiomeMirror) chunk).terrium$biomeMirror();
        if (mirror != null) {
            // what fillBiomesFromNoise stored in that container cell (BiomeMirror)
            Holder<Biome> h = mirror[((y >> 2) - heights.terrium$minSectionY()) << 6 | (y & 3) << 4 | (qz & 3) << 2 | (qx & 3)];
            if (h != null) {
                return h;
            }
        }
        return chunk.getSections()[(y >> 2) - heights.terrium$minSectionY()].getNoiseBiome(qx & 3, y & 3, qz & 3);
    }
}
