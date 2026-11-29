package dev.terrium.mod.mixin.climate;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.terrium.mod.climate.ResolverBuffers;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * {@code MultiNoiseBiomeSource.createResolverForChunk}: its six {@code DensityBuffer.createUnpooled}
 * calls (temperature, humidity, continentalness, erosion, depth, weirdness) take this thread's
 * reused buffers when {@link ResolverBuffers} hands them out, else allocate as vanilla. Each
 * buffer is exactly the requested size and is filled whole by the matching {@code sampleVolume}
 * before the resolver reads it, so the resolver sees vanilla's values. The method and its
 * resolver lambda are otherwise vanilla: each cell still calls {@code getNoiseBiome}, whose
 * {@code findValueIndex} is answered by the climate index ({@code ClimateParameterListMixin}).
 */
@Mixin(MultiNoiseBiomeSource.class)
abstract class MultiNoiseBiomeSourceMixin {
    @WrapOperation(
        method = "createResolverForChunk",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/levelgen/densityfunction/DensityBuffer;createUnpooled(I)Lnet/minecraft/world/level/levelgen/densityfunction/DensityBuffer;"
        )
    )
    private DensityBuffer terrium$reuseClimateBuffer(final int size, final Operation<DensityBuffer> original) {
        DensityBuffer reused = ResolverBuffers.take(size);
        return reused != null ? reused : original.call(size);
    }
}
