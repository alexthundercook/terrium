package dev.terrium.mod.region;

import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.jspecify.annotations.Nullable;

/**
 * Per-{@code WorldGenRegion} verdicts for {@code BiomeFilter.shouldPlace}.
 *
 * <p>For each chunk {@code c} of the 3x3 around the region's center, {@code S_c} is its exact biome
 * set ({@link ChunkBiomeLists}). The sets are used only when all nine chunks are visible at BIOMES
 * (so vanilla's region read of them succeeds) and are plain ProtoChunks past BIOMES (so their
 * {@code getNoiseBiome} reads succeed and return a member of their set). {@code getBiome(origin)}
 * returns the noise biome of one of the 8 corners of the origin's quart cell
 * {@code ((x-2)>>2, (y-2)>>2, (z-2)>>2)}, read from the corner's own chunk (the Y clamp reads a
 * section of the same chunk). So when those corner chunks lie in the 3x3 and every biome of every
 * corner chunk's {@code S_c} has the feature, vanilla's
 * {@code getBiomeGenerationSettings(getBiome(origin)).hasFeature(feature)} is true. The per
 * (feature, chunk) verdict is computed with the same pure calls ({@code getBiomeGenerationSettings},
 * {@code hasFeature}). Region-confined: a region is used by its task's thread.
 */
public final class BiomeVerdicts {
    /** 0: not built; 1: built; 2: no verdicts in this region. */
    private int state;
    private final Holder<Biome>[][] sets = newSets();
    private @Nullable ChunkGenerator generator;
    /** Per feature: bits 0-8 = verdict computed for chunk i, bits 16-24 = every biome of chunk i has it. */
    private final Reference2IntOpenHashMap<PlacedFeature> verdicts = new Reference2IntOpenHashMap<>();

    @SuppressWarnings("unchecked") // reason: generic array creation; only Holder<Biome> arrays are ever stored
    private static Holder<Biome>[][] newSets() {
        return new Holder[9][];
    }

    /** True only when vanilla's {@code BiomeFilter} answer for {@code feature} at {@code origin} is proven true. */
    public static boolean allHave(final RegionChunks region, final ChunkGenerator generator, final PlacedFeature feature, final BlockPos origin) {
        int cx = region.terrium$centerChunkX();
        int cz = region.terrium$centerChunkZ();
        int px = (origin.getX() - 2) >> 2;
        int pz = (origin.getZ() - 2) >> 2;
        // corner cells px, px + 1 lie in chunks px >> 2 .. (px + 1) >> 2 (same for z)
        int x0 = (px >> 2) - cx + 1;
        int x1 = ((px + 1) >> 2) - cx + 1;
        int z0 = (pz >> 2) - cz + 1;
        int z1 = ((pz + 1) >> 2) - cz + 1;
        if (x0 < 0 || x1 > 2 || z0 < 0 || z1 > 2) {
            return false;
        }

        int mask = 1 << (x0 * 3 + z0) | 1 << (x0 * 3 + z1) | 1 << (x1 * 3 + z0) | 1 << (x1 * 3 + z1);
        return region.terrium$biomeVerdicts().verdict(region, generator, feature, mask);
    }

    private boolean verdict(final RegionChunks region, final ChunkGenerator generator, final PlacedFeature feature, final int mask) {
        if (this.state != 1) {
            if (this.state == 2 || !this.build(region, generator)) {
                return false;
            }
        }

        if (generator != this.generator) {
            return false;
        }

        int v = this.verdicts.getInt(feature);
        int missing = mask & ~v;
        if (missing != 0) {
            for (int i = 0; i < 9; i++) {
                if ((missing & 1 << i) != 0) {
                    boolean all = true;
                    for (Holder<Biome> biome : this.sets[i]) {
                        if (!generator.getBiomeGenerationSettings(biome).hasFeature(feature)) {
                            all = false;
                            break;
                        }
                    }

                    v |= 1 << i | (all ? 1 << (i + 16) : 0);
                }
            }

            this.verdicts.put(feature, v);
        }

        return (v >>> 16 & mask) == mask;
    }

    private boolean build(final RegionChunks region, final ChunkGenerator generator) {
        int cx = region.terrium$centerChunkX();
        int cz = region.terrium$centerChunkZ();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                ChunkAccess chunk = region.terrium$visibleChunk(cx + dx, cz + dz, ChunkStatus.BIOMES);
                if (chunk == null || !ChunkBiomeLists.usable(chunk)) {
                    this.state = 2;
                    return false;
                }

                this.sets[(dx + 1) * 3 + dz + 1] = ChunkBiomeLists.of(chunk);
            }
        }

        this.generator = generator;
        this.state = 1;
        return true;
    }
}
