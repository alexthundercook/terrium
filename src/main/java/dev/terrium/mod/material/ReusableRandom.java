package dev.terrium.mod.material;

import dev.terrium.mod.aquifer.AquiferRandom;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.MarsagliaPolarGaussian;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.Xoroshiro128PlusPlus;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;

/**
 * Allocation-free {@code XoroshiroPositionalRandomFactory.at(x, y, z)} for callers that draw
 * from the returned source at once and drop it.
 *
 * <p>Vanilla's {@code at} builds {@code new XoroshiroRandomSource(Mth.getSeed(x, y, z) ^ seedLo,
 * seedHi)}: a fresh {@code Xoroshiro128PlusPlus} (with the all-zero seed replaced by its fixed
 * constants) and a fresh {@code MarsagliaPolarGaussian} (no pending gaussian). This class owns
 * one real {@code XoroshiroRandomSource} and resets it in full to exactly that state: the
 * generator's two seed words (same xor, same zero substitution) and the gaussian cache. Every
 * method of the returned source then behaves as on the fresh object. Factories of any other
 * class get vanilla's {@code at}.
 *
 * <p>Ownership: one instance per evaluator or per thread; the returned source is valid until
 * the owner's next {@link #at} call, so an owner must finish drawing before it calls again.
 */
public final class ReusableRandom {
    private static final ThreadLocal<ReusableRandom> LOCAL = ThreadLocal.withInitial(ReusableRandom::new);

    private final XoroshiroRandomSource source = new XoroshiroRandomSource(1L, 1L);
    private final Xoroshiro128PlusPlus generator = this.source.randomNumberGenerator;
    private final MarsagliaPolarGaussian gaussian = this.source.gaussianSource;

    public static ReusableRandom local() {
        return LOCAL.get();
    }

    public RandomSource at(final PositionalRandomFactory factory, final int x, final int y, final int z) {
        if (!AquiferRandom.supports(factory) || this.source.randomNumberGenerator != this.generator) {
            return factory.at(x, y, z);
        }

        long lo = Mth.getSeed(x, y, z) ^ AquiferRandom.seedLo(factory);
        long hi = AquiferRandom.seedHi(factory);
        if ((lo | hi) == 0L) {
            lo = -7046029254386353131L;
            hi = 7640891576956012809L;
        }

        Xoroshiro128PlusPlus generator = this.generator;
        generator.seedLo = lo;
        generator.seedHi = hi;
        this.gaussian.reset();
        return this.source;
    }
}
