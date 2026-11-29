package dev.terrium.mod.mixin.density;

import dev.terrium.mod.density.EdgeCache;
import dev.terrium.mod.density.EdgeContext;
import net.minecraft.util.context.ContextKey;
import net.minecraft.world.level.levelgen.densityfunction.ContextBoundSampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Purity guard of {@link EdgeCache}: a context-bound sampler whose field is set (beardifier,
 * blender alpha/offset) depends on the chunk, so a corner sample that reaches one is redone
 * as in vanilla. The sampler itself runs unchanged.
 */
@Mixin(ContextBoundSampler.class)
public abstract class EdgeContextBoundMixin {
    @Shadow @Final private ContextKey<? extends DensitySampler> key;

    @Inject(method = "sampleVolume", at = @At("HEAD"))
    private void terrium$edgeGuardVolume(final SamplerContext context, final DensityBuffer outputBuffer, final DensityVolume volume, final CallbackInfo ci) {
        this.terrium$guard(context);
    }

    @Inject(method = "sampleValue", at = @At("HEAD"))
    private void terrium$edgeGuardValue(final SamplerContext context, final int blockX, final int blockY, final int blockZ, final CallbackInfoReturnable<Float> cir) {
        this.terrium$guard(context);
    }

    @Unique
    private void terrium$guard(final SamplerContext context) {
        EdgeCache.Side side = ((EdgeContext)context).terrium$edgeSide();
        if (side != null && context.getField((ContextKey<?>)this.key) != null) {
            side.abort();
        }
    }
}
