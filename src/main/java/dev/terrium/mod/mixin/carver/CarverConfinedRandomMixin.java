package dev.terrium.mod.mixin.carver;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.terrium.mod.carver.ConfinedLegacyRandom;
import dev.terrium.mod.carver.ConfinedWorldgenRandom;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * The carver random of {@code generateCarvers} ({@code new WorldgenRandom(new
 * LegacyRandomSource(RandomSupport.generateUniqueSeed()))}) as thread-confined classes with the
 * same draw sequence: no {@code AtomicLong} CAS per draw and no monitor per {@code setSeed}.
 * Only this construction site; it is a local of {@code generateCarvers} that runs on the chunk
 * task's thread and is only passed down to {@code WorldCarver.isStartChunk}/{@code carve},
 * which use it on the same thread and never store it.
 *
 * <p>Wrapped, not redirected: another mod may substitute these allocations too (C2ME
 * {@code @Redirect}s every {@code new LegacyRandomSource(long)} in this class), and a
 * {@code @Redirect} of ours would conflict with it and fail the class. Each wrapper calls the
 * original (or the other mod's handler) and replaces the result only when it is exactly the
 * vanilla class, i.e. nobody else substituted it; a substitute is kept as is. Neither vanilla
 * constructor has a side effect outside the new object (the seed argument is evaluated before
 * the {@code NEW} either way), so the discarded instance changes nothing; it is one extra small
 * allocation per chunk.
 */
@Mixin(NoiseBasedChunkGenerator.class)
abstract class CarverConfinedRandomMixin {
    @WrapOperation(method = "generateCarvers", at = @At(value = "NEW", target = "(J)Lnet/minecraft/world/level/levelgen/LegacyRandomSource;"))
    private LegacyRandomSource terrium$confinedLegacy(final long seed, final Operation<LegacyRandomSource> original) {
        final LegacyRandomSource made = original.call(seed);
        return made.getClass() == LegacyRandomSource.class ? new ConfinedLegacyRandom(seed) : made;
    }

    @WrapOperation(method = "generateCarvers", at = @At(value = "NEW", target = "(Lnet/minecraft/util/RandomSource;)Lnet/minecraft/world/level/levelgen/WorldgenRandom;"))
    private WorldgenRandom terrium$confinedWorldgen(final RandomSource randomSource, final Operation<WorldgenRandom> original) {
        final WorldgenRandom made = original.call(randomSource);
        return made.getClass() == WorldgenRandom.class ? new ConfinedWorldgenRandom(randomSource) : made;
    }
}
