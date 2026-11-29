package dev.terrium.mod.density;

import net.minecraft.world.level.levelgen.synth.Noise;

/**
 * Per-thread memo of point noise values.
 *
 * <p>{@code NoiseStack$Perlin.get(x, y, z)} is a pure function of the noise instance (its
 * immutable layers) and the three coordinates; it reads no context. So a value computed once
 * can be returned again for the same instance and bit-identical coordinates, and it is
 * identical to what a new call would return. Coordinates are compared by their raw bits, so
 * {@code -0.0} and {@code 0.0} never share an entry. Only exact {@code NoiseStack$Perlin}
 * instances are memoized; any other noise is called directly.
 *
 * <p>Where it pays: {@code find_top_surface} (the aquifer's preliminary surface level) probes
 * its density at many Y levels of one column. The XZ-only noises under it (continentalness,
 * erosion, ridges, shift_z) sit under a Y slice inside cache cells keyed on the full block
 * position, so vanilla evaluates them again at every probe with the same coordinates.
 * Neighbouring chunks generated on the same thread also ask for the same columns again
 * (the aquifer samples surface levels up to three chunks away).
 *
 * <p>The memo only replaces {@code noise.get} calls inside the noise samplers. Cache cells,
 * buffers and every other sampler run exactly as in vanilla. Each thread has its own table,
 * so nothing is shared.
 */
public final class NoiseMemo {
    private static final int SIZE = 4096;
    private static final int MASK = SIZE - 1;
    private static final Class<?> PERLIN_STACK;
    private static final ThreadLocal<NoiseMemo> MEMO = ThreadLocal.withInitial(NoiseMemo::new);

    static {
        try {
            PERLIN_STACK = Class.forName("net.minecraft.world.level.levelgen.synth.NoiseStack$Perlin");
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    private final Noise[] noises = new Noise[SIZE];
    private final long[] keyX = new long[SIZE];
    private final long[] keyY = new long[SIZE];
    private final long[] keyZ = new long[SIZE];
    private final float[] values = new float[SIZE];

    private NoiseMemo() {
    }

    /** {@code noise.get(x, y, z)}, memoized when the noise is known to be pure. */
    public static float get(final Noise noise, final double x, final double y, final double z) {
        if (noise.getClass() == PERLIN_STACK) {
            return MEMO.get().lookup(noise, x, y, z);
        }

        return noise.get(x, y, z);
    }

    private float lookup(final Noise noise, final double x, final double y, final double z) {
        long bx = Double.doubleToRawLongBits(x);
        long by = Double.doubleToRawLongBits(y);
        long bz = Double.doubleToRawLongBits(z);
        long h = bx * 0x9E3779B97F4A7C15L;
        h = (h ^ (h >>> 29) ^ by) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 31) ^ bz) * 0x94D049BB133111EBL;
        h ^= System.identityHashCode(noise) * 0x2545F4914F6CDD1DL;
        int i = (int)(h ^ (h >>> 32) ^ (h >>> 45)) & MASK;
        if (this.noises[i] == noise && this.keyX[i] == bx && this.keyY[i] == by && this.keyZ[i] == bz) {
            return this.values[i];
        }

        float value = noise.get(x, y, z);
        this.noises[i] = noise;
        this.keyX[i] = bx;
        this.keyY[i] = by;
        this.keyZ[i] = bz;
        this.values[i] = value;
        return value;
    }
}
