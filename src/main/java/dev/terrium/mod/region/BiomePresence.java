package dev.terrium.mod.region;

import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.jspecify.annotations.Nullable;

/**
 * Per-{@code WorldGenRegion} proof that {@code BiomeFilter.shouldPlace} is false: the presence
 * map of a placed feature over the quart cells of the region's 3x3 chunks.
 *
 * <p>For chunk slot {@code s} and placed feature {@code f}, the map holds per quart column a
 * bitmask over quart Y of the cells whose noise biome has {@code f}: the OR, over the biomes of
 * the chunk's exact list whose generation settings have {@code f} (one {@code hasFeature} call
 * per biome), of that biome's cells ({@link ChunkCells}). A chunk gives proofs only when it is
 * visible at BIOMES (vanilla's region read of it succeeds) and a plain ProtoChunk past BIOMES
 * ({@link ChunkBiomeLists#usable}), as {@link BiomeVerdicts} requires. A corner read
 * ({@code getNoiseBiome(qx, qy, qz)}) clamps qy into the chunk's quart range, so a range query
 * clamps both ends the same way. Region-confined: a region is used by its task's thread.
 */
public final class BiomePresence {
    private static final long[] UNPROVABLE = new long[0];
    /** A slot where no cell has the feature (shared, never written). */
    private static final long[] ABSENT = new long[0];

    private @Nullable ChunkGenerator generator;
    /** 0 not looked up, 1 usable, 2 not usable. */
    private final byte[] slotState = new byte[9];
    private final @Nullable ChunkCells[] cells = new ChunkCells[9];
    private final Reference2ObjectOpenHashMap<PlacedFeature, long[][]> perFeature = new Reference2ObjectOpenHashMap<>();
    private @Nullable PlacedFeature lastFeature;
    private long @Nullable [][] lastMasks;

    /**
     * True only when every cell of quart columns {@code px, px + 1} by {@code pz, pz + 1} at quart
     * Y {@code qy0..qy1} (each end clamped as the chunk's read clamps it) holds a biome whose
     * generation settings lack {@code feature}. False means "not proven".
     */
    public static boolean noneHave(final RegionChunks region, final ChunkGenerator generator, final PlacedFeature feature,
                                   final int px, final int pz, final int qy0, final int qy1) {
        BiomePresence p = ((RegionPresenceHolder) region).terrium$biomePresence();
        if (p.generator != generator) {
            if (p.generator != null) {
                return false;
            }
            p.generator = generator;
        }
        long[][] masks;
        if (feature == p.lastFeature) {
            masks = p.lastMasks;
        } else {
            masks = p.perFeature.get(feature);
            if (masks == null) {
                masks = new long[9][];
                p.perFeature.put(feature, masks);
            }
            p.lastFeature = feature;
            p.lastMasks = masks;
        }
        int cx = region.terrium$centerChunkX() - 1;
        int cz = region.terrium$centerChunkZ() - 1;
        for (int ax = 0; ax <= 1; ax++) {
            int qx = px + ax;
            int sx = (qx >> 2) - cx;
            if (sx < 0 || sx > 2) {
                return false;
            }
            for (int az = 0; az <= 1; az++) {
                int qz = pz + az;
                int sz = (qz >> 2) - cz;
                if (sz < 0 || sz > 2) {
                    return false;
                }
                int slot = sx * 3 + sz;
                long[] m = masks[slot];
                if (m == null) {
                    m = p.build(region, generator, feature, slot, cx + sx, cz + sz);
                    masks[slot] = m;
                }
                if (m == ABSENT) {
                    continue;
                }
                if (m == UNPROVABLE) {
                    return false;
                }
                ChunkCells c = p.cells[slot];
                int qMax = c.qMin + c.qCount - 1;
                int lo = (qy0 < c.qMin ? c.qMin : Math.min(qy0, qMax)) - c.qMin;
                int hi = (qy1 < c.qMin ? c.qMin : Math.min(qy1, qMax)) - c.qMin;
                if (lo > hi) {
                    continue;
                }
                int base = ((qz & 3) << 2 | (qx & 3)) * c.words;
                int wLo = lo >> 6;
                int wHi = hi >> 6;
                for (int w = wLo; w <= wHi; w++) {
                    long range = -1L;
                    if (w == wLo) {
                        range &= -1L << lo;
                    }
                    if (w == wHi) {
                        range &= -1L >>> (63 - (hi & 63));
                    }
                    if ((m[base + w] & range) != 0L) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private long[] build(final RegionChunks region, final ChunkGenerator generator, final PlacedFeature feature, final int slot, final int chunkX, final int chunkZ) {
        if (this.slotState[slot] == 0) {
            ChunkAccess chunk = region.terrium$visibleChunk(chunkX, chunkZ, ChunkStatus.BIOMES);
            ChunkCells c = chunk != null && ChunkBiomeLists.usable(chunk) ? ChunkCells.of(chunk) : null;
            this.cells[slot] = c;
            this.slotState[slot] = (byte) (c != null ? 1 : 2);
        }
        ChunkCells c = this.cells[slot];
        if (c == null) {
            return UNPROVABLE;
        }
        long[] out = null;
        Holder<Biome>[] holders = c.holders;
        int stride = 16 * c.words;
        for (int k = 0; k < holders.length; k++) {
            if (generator.getBiomeGenerationSettings(holders[k]).hasFeature(feature)) {
                if (out == null) {
                    out = new long[stride];
                }
                for (int i = 0; i < stride; i++) {
                    out[i] |= c.masks[k * stride + i];
                }
            }
        }
        return out == null ? ABSENT : out;
    }
}
