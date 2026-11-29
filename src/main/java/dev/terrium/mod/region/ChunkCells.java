package dev.terrium.mod.region;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import org.jspecify.annotations.Nullable;

/**
 * Per plain ProtoChunk past BIOMES: for each biome of its exact list ({@link ChunkBiomeLists}) and
 * each of its 16 quart columns, the bitmask over quart Y (from the chunk's lowest quart level) of
 * the cells whose noise biome is that holder, read exactly as {@link CornerBiomes#read} (so as
 * {@code chunk.getNoiseBiome}). Immutable once built; memoised on the chunk
 * ({@link ChunkCellsHolder}); a racing double build reads the same final containers.
 */
public final class ChunkCells {
    final Holder<Biome>[] holders;
    final int qMin;
    final int qCount;
    final int words;
    /** index ((holder * 16) + (lz << 2 | lx)) * words + w. */
    final long[] masks;

    private ChunkCells(final Holder<Biome>[] holders, final int qMin, final int qCount, final long[] masks) {
        this.holders = holders;
        this.qMin = qMin;
        this.qCount = qCount;
        this.words = (qCount + 63) >> 6;
        this.masks = masks;
    }

    /** The memo of {@code chunk}, which must be {@link ChunkBiomeLists#usable}; null when it cannot be built. */
    public static @Nullable ChunkCells of(final ChunkAccess chunk) {
        ChunkCellsHolder holder = (ChunkCellsHolder) chunk;
        Object memo = holder.terrium$chunkCells();
        if (memo == null) {
            ChunkCells built = build(chunk);
            memo = built != null ? built : Boolean.FALSE;
            holder.terrium$setChunkCells(memo);
        }
        return memo instanceof ChunkCells cells ? cells : null;
    }

    private static @Nullable ChunkCells build(final ChunkAccess chunk) {
        Holder<Biome>[] holders = ChunkBiomeLists.of(chunk);
        ChunkHeights heights = (ChunkHeights) chunk;
        int qMin = heights.terrium$minY() >> 2;
        int qCount = (heights.terrium$maxY() - heights.terrium$minY() + 1) >> 2;
        if (qCount <= 0 || holders.length == 0 || holders.length > 64) {
            return null;
        }
        int words = (qCount + 63) >> 6;
        long[] masks = new long[holders.length * 16 * words];
        int baseQx = chunk.getPos().x() << 2;
        int baseQz = chunk.getPos().z() << 2;
        Holder<Biome>[] mirror = ((BiomeMirror) chunk).terrium$biomeMirror();
        int sections = qCount >> 2;
        boolean direct = chunk.getClass() == ProtoChunk.class && mirror != null && (qCount & 3) == 0
            && (qMin & 3) == 0 && mirror.length >= sections << 6 && (qMin >> 2) == heights.terrium$minSectionY();
        Holder<Biome> last = null;
        int lastIndex = -1;
        for (int lz = 0; lz < 4; lz++) {
            for (int lx = 0; lx < 4; lx++) {
                int col = lz << 2 | lx;
                for (int j = 0; j < qCount; j++) {
                    // the cell (qMin + j) of column (lx, lz): the mirror entry fillBiomesFromNoise stored, else the container read
                    Holder<Biome> h = direct ? mirror[(j >> 2) << 6 | (j & 3) << 4 | lz << 2 | lx] : null;
                    if (h == null) {
                        h = CornerBiomes.read(chunk, baseQx + lx, qMin + j, baseQz + lz);
                    }
                    int index;
                    if (h == last) {
                        index = lastIndex;
                    } else {
                        index = -1;
                        for (int k = 0; k < holders.length; k++) {
                            if (holders[k] == h) {
                                index = k;
                                break;
                            }
                        }
                        if (index < 0) {
                            return null;
                        }
                        last = h;
                        lastIndex = index;
                    }
                    masks[((index << 4) + col) * words + (j >> 6)] |= 1L << j;
                }
            }
        }
        return new ChunkCells(holders, qMin, qCount, masks);
    }
}
