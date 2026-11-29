package dev.terrium.mod.feature;

import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.jspecify.annotations.Nullable;

/**
 * Immutable per-chunk plan of its order-free ore placed features, built at the end of the
 * chunk's TERRAIN task ({@link OrePlanner#build}) and published once through a volatile field
 * on the {@code ProtoChunk}. Never mutated after publication.
 */
public final class OreChunkPlan {
    final Entry[] entries;

    OreChunkPlan(final Entry[] entries) {
        this.entries = entries;
    }

    /** The entry of {@code feature} whose recorded start state is {@code (lo, hi)}, or null. */
    public @Nullable Entry find(final PlacedFeature feature, final long lo, final long hi) {
        for (Entry e : this.entries) {
            if (e.feature == feature && e.seedLo == lo && e.seedHi == hi) {
                return e;
            }
        }
        return null;
    }

    /** One planned placed feature: the start state of the decoration random and every attempt. */
    public static final class Entry {
        final PlacedFeature feature;
        final long seedLo;
        final long seedHi;
        /** Attempts that reached the biome filter. */
        final int n;
        /** x, y, z of the filter's position per attempt. */
        final int[] pos;
        /** The biome filter answer per attempt. */
        final boolean[] b;
        /** The predicted probe answer per attempt (where b). */
        final boolean[] p;
        /** xStart, yStart, zStart, sizeXZ of the probe box per attempt (where b). */
        final int[] box;
        /** The vein per attempt (where b and p). */
        final OreVein.PlannedVein[] veins;

        Entry(final PlacedFeature feature, final long seedLo, final long seedHi, final int n, final int[] pos, final boolean[] b, final boolean[] p,
            final int[] box, final OreVein.PlannedVein[] veins) {
            this.feature = feature;
            this.seedLo = seedLo;
            this.seedHi = seedHi;
            this.n = n;
            this.pos = pos;
            this.b = b;
            this.p = p;
            this.box = box;
            this.veins = veins;
        }
    }
}
