package dev.terrium.mod.carver;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;

/**
 * {@link WorldgenRandom} whose {@code setSeed} is vanilla's body without {@code synchronized}.
 * Only for a thread-confined instance (the carver random of
 * {@code NoiseBasedChunkGenerator.generateCarvers}): an uncontended monitor has no effect on
 * the values.
 *
 * <p>{@code source} is the same object as vanilla's private {@code randomSource} and is assigned
 * at the same point (right after the super constructor), so the null test matches vanilla's:
 * the super constructor's {@code setSeed(0L)} call sees null in both and does nothing.
 */
public final class ConfinedWorldgenRandom extends WorldgenRandom {
    private final RandomSource source;

    public ConfinedWorldgenRandom(final RandomSource randomSource) {
        super(randomSource);
        this.source = randomSource;
    }

    @Override
    public void setSeed(final long seed) {
        if (this.source != null) {
            this.source.setSeed(seed);
        }
    }
}
