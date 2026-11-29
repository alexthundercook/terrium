package dev.terrium.mod.density;

import net.minecraft.util.context.ContextKey;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.densityfunction.ContextBoundSampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/**
 * Constant-zero buffer leaf for {@link FusedTail}: a beardifier whose affected box is null or
 * misses the volume.
 *
 * <p>Vanilla's {@code Beardifier.sampleVolume} first fills the whole buffer with {@code +0.0F}
 * and then, when {@code affectedBox == null || !volume.intersects(affectedBox)}, writes nothing
 * else and has no other side effect, unless another mod injects into it ({@link BeardHooks#SKIPPABLE}
 * false: then the leaf is always sampled). So the
 * leaf's values are {@code +0.0F} at every index, and a shared array of {@code +0.0F} that
 * nothing ever writes is the same input to every fused op: the fused kernels, lanes and
 * interpreter only load from buffer leaves.
 *
 * <p>The leaf is resolved exactly as {@code ContextBoundSampler.sampleVolume} resolves it
 * ({@code context.getFieldOrDefault(key, fallbackSampler)}); only an exact vanilla
 * {@code ContextBoundSampler} that resolves to an exact vanilla {@code Beardifier} qualifies,
 * any other sampler class takes the normal path. The mod's own HEAD hook on
 * {@code ContextBoundSampler.sampleVolume} (the {@code EdgeCache} purity guard of
 * {@code EdgeContextBoundMixin}) is replayed first, as the skipped call would have run it.
 */
public final class BeardZeroLeaf {
    /** Grows only; every element is the default {@code +0.0F} and is never written. */
    private static volatile float[] zeros = new float[0];

    private BeardZeroLeaf() {
    }

    /** The zero values for this leaf, or null when the leaf must be sampled normally. */
    @SuppressWarnings({"unchecked", "rawtypes"}) // reason: raw ContextBoundSampler and ContextKey; the resolved field is only class-checked against Beardifier before use
    static float[] zeroValues(final DensitySampler leaf, final SamplerContext context, final DensityVolume volume) {
        if (!BeardHooks.SKIPPABLE || leaf.getClass() != ContextBoundSampler.class) {
            return null;
        }

        ContextBoundSampler bound = (ContextBoundSampler)leaf;
        ContextKey key = bound.key();
        DensitySampler resolved = (DensitySampler)context.getFieldOrDefault(key, bound.fallbackSampler());
        if (resolved.getClass() != Beardifier.class) {
            return null;
        }

        BoundingBox box = ((BeardBoxAccess)resolved).terrium$affectedBox();
        if (box != null && volume.intersects(box)) {
            return null;
        }

        // EdgeContextBoundMixin's guard, run at the HEAD of the skipped ContextBoundSampler.sampleVolume
        EdgeCache.Side side = ((EdgeContext)context).terrium$edgeSide();
        if (side != null && context.getField(key) != null) {
            side.abort();
        }

        int size = volume.size();
        float[] z = zeros;
        if (z.length < size) {
            z = new float[size];
            zeros = z;
        }

        return z;
    }
}
