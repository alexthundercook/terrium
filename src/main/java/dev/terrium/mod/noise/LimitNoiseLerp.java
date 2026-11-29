package dev.terrium.mod.noise;

import dev.terrium.mod.compat.LoadConflicts;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NoiseStack;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;

/**
 * Exact volume path for {@code LerpFunction.Sampler} whose two sides are plain noise samplers
 * (BlendedNoise's min/max limit stacks).
 *
 * <p>Vanilla samples alpha, then both sides over the whole volume, then keeps {@code first}
 * where {@code alpha == 0}, {@code second} where {@code alpha == 1} and the lerp elsewhere. A
 * plain noise side ignores the {@link SamplerContext} and every output point of the Perlin
 * volume kernel depends only on that point, so here alpha is sampled first and each side's
 * octaves are evaluated only at the points whose value is read: {@code first} where
 * {@code !(alpha == 1)}, {@code second} where {@code !(alpha == 0)} (NaN needs both). The read
 * values come from the same per-point operations in the same layer order as vanilla, so the
 * output is identical. The side buffers are acquired and closed in vanilla order.
 *
 * <p>Only {@link NoiseStack} (and its Perlin/SmearedPerlin variants, which share its
 * {@code addToVolume}) whose layers are exactly {@link PerlinNoise} or {@link SmearedPerlinNoise}
 * qualify; anything else uses the vanilla path. A {@link SmearedPerlinNoise} layer qualifies only
 * when no other mod has mixin handlers on that class, since the masked kernel does not go through
 * its {@code addToVolume}, where their hooks run.
 */
public final class LimitNoiseLerp {
    private static final boolean SMEARED_ALONE = LoadConflicts.alone(SmearedPerlinNoise.class);
    private static final ThreadLocal<boolean[][]> MASKS = ThreadLocal.withInitial(() -> new boolean[][]{new boolean[0], new boolean[0]});

    private LimitNoiseLerp() {
    }

    public static boolean eligible(final NoiseFunction.Sampler sampler) {
        Noise noise = sampler.noise();
        Class<?> c = noise.getClass();
        if (c != NoiseStack.class && c != NoiseStack.Perlin.class && c != NoiseStack.SmearedPerlin.class) {
            return false;
        }

        for (NoiseStack.Layer layer : ((NoiseStack)noise).layers) {
            Class<?> lc = layer.noise().getClass();
            if (lc != PerlinNoise.class && (lc != SmearedPerlinNoise.class || !SMEARED_ALONE)) {
                return false;
            }
        }

        return true;
    }

    /**
     * Everything after {@code alpha.sampleVolume(context, outputBuffer, volume)} in
     * {@code LerpFunction.Sampler.sampleVolume}; {@code outputBuffer} holds alpha.
     */
    public static void finish(
        final SamplerContext context,
        final DensityBuffer outputBuffer,
        final DensityVolume volume,
        final NoiseFunction.Sampler first,
        final NoiseFunction.Sampler second
    ) {
        int size = outputBuffer.size();
        boolean[][] masks = MASKS.get();
        if (masks[0].length < size) {
            masks[0] = new boolean[size];
            masks[1] = new boolean[size];
        }

        boolean[] needFirst = masks[0];
        boolean[] needSecond = masks[1];
        int firstCount = 0;
        int secondCount = 0;

        for (int i = 0; i < size; i++) {
            float alpha = outputBuffer.get(i);
            boolean f = !(alpha == 1.0F);
            boolean s = !(alpha == 0.0F);
            needFirst[i] = f;
            needSecond[i] = s;
            firstCount += f ? 1 : 0;
            secondCount += s ? 1 : 0;
        }

        try (ScopedDensityBuffer firstBuffer = context.acquireBuffer(volume)) {
            sampleSide(context, first, firstBuffer, volume, needFirst, firstCount, size);

            try (ScopedDensityBuffer secondBuffer = context.acquireBuffer(volume)) {
                sampleSide(context, second, secondBuffer, volume, needSecond, secondCount, size);

                for (int i = 0; i < size; i++) {
                    float alpha = outputBuffer.get(i);
                    if (alpha == 0.0F) {
                        outputBuffer.set(i, firstBuffer.get(i));
                    } else if (alpha == 1.0F) {
                        outputBuffer.set(i, secondBuffer.get(i));
                    } else {
                        outputBuffer.set(i, Mth.lerp(alpha, firstBuffer.get(i), secondBuffer.get(i)));
                    }
                }
            }
        }
    }

    private static void sampleSide(
        final SamplerContext context,
        final NoiseFunction.Sampler sampler,
        final DensityBuffer buffer,
        final DensityVolume volume,
        final boolean[] need,
        final int count,
        final int size
    ) {
        if (count == size) {
            sampler.sampleVolume(context, buffer, volume);
            return;
        }

        // NoiseFunction.Sampler.sampleVolume: fill(0), then noise.addToVolume(buffer, volume, xzScale, yScale, 1.0F)
        buffer.fill(0.0F);
        if (count == 0) {
            return;
        }

        double xzScale = sampler.xzScale();
        double yScale = sampler.yScale();

        // NoiseStack.addToVolume with amplitude 1.0F, layer by layer
        for (NoiseStack.Layer layer : ((NoiseStack)sampler.noise()).layers) {
            double frequency = layer.frequency();
            float amplitude = 1.0F * layer.amplitude();
            if (layer.noise() instanceof SmearedPerlinNoise smeared) {
                FastPerlin.addToVolumeSmearedMasked(smeared, buffer, volume, xzScale * frequency, yScale * frequency, amplitude, need);
            } else {
                FastPerlin.addToVolumeMasked((PerlinNoise)layer.noise(), buffer, volume, xzScale * frequency, yScale * frequency, amplitude, need);
            }
        }
    }
}
