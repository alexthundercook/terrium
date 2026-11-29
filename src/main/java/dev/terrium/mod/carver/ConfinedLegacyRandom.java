package dev.terrium.mod.carver;

import net.minecraft.world.level.levelgen.LegacyRandomSource;

/**
 * {@link LegacyRandomSource} with its 48-bit seed in a plain field instead of an
 * {@code AtomicLong} compare-and-set. For a source used by one thread only (the carver random
 * that {@code NoiseBasedChunkGenerator.generateCarvers} creates as a local): there, the CAS pair
 * and a plain read/write produce the same values in program order, and vanilla's only other
 * behaviour, the {@code ThreadingDetector} exception on a lost CAS, needs a second thread.
 *
 * <p>{@link #setSeed} and {@link #next} are vanilla's arithmetic verbatim, including the
 * gaussian reset. Every other method is inherited and draws through {@link #next}
 * ({@code nextInt/Long/Float/Double/Boolean}, {@code fork}, {@code forkPositional}, and
 * {@code nextGaussian} through the inherited {@code MarsagliaPolarGaussian(this)}).
 */
public final class ConfinedLegacyRandom extends LegacyRandomSource {
    private static final long MODULUS_MASK = 281474976710655L;
    private static final long MULTIPLIER = 25214903917L;
    private static final long INCREMENT = 11L;

    /**
     * No initializer on purpose: the super constructor calls the overridden {@link #setSeed}
     * before this class's initializers run, and an initializer would then overwrite the seed.
     */
    private long seed48;

    public ConfinedLegacyRandom(final long seed) {
        super(seed);
    }

    @Override
    public void setSeed(final long seed) {
        this.seed48 = (seed ^ MULTIPLIER) & MODULUS_MASK;
        this.gaussianSource.reset();
    }

    @Override
    public int next(final int bits) {
        long newSeed = this.seed48 * MULTIPLIER + INCREMENT & MODULUS_MASK;
        this.seed48 = newSeed;
        return (int)(newSeed >> 48 - bits);
    }
}
