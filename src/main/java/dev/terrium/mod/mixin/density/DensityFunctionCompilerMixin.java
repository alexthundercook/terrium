package dev.terrium.mod.mixin.density;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.terrium.mod.density.FusedTail;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctionCompiler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Wraps each compiled root sampler, and each cache's compiled input, in a {@link FusedTail}
 * when its top is a fusible element-wise region over interpolated leaves. Both calls run
 * inside vanilla's compile lock ({@code prepareCache} is reached from the rewrite in
 * {@code optimizeAndCompile}); the result is immutable and shared like vanilla's.
 */
@Mixin(DensityFunctionCompiler.class)
abstract class DensityFunctionCompilerMixin {
    @WrapOperation(
        method = {"optimizeAndCompile", "prepareCache"},
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/levelgen/densityfunction/DensityFunction;compileSampler(Lnet/minecraft/world/level/levelgen/densityfunction/DensityFunction$CompileContext;)Lnet/minecraft/world/level/levelgen/densityfunction/DensitySampler;"
        )
    )
    private DensitySampler terrium$fuseTail(final DensityFunction function, final DensityFunction.CompileContext context, final Operation<DensitySampler> original) {
        return FusedTail.wrap(original.call(function, context));
    }
}
