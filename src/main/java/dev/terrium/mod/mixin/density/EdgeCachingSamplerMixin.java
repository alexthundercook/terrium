package dev.terrium.mod.mixin.density;

import dev.terrium.mod.density.EdgeCache;
import dev.terrium.mod.density.EdgeContext;
import net.minecraft.world.level.levelgen.densityfunction.CachingDensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Inside an {@link EdgeCache} corner sample, caches use its private store instead of the context's cells. */
@Mixin(CachingDensitySampler.class)
public abstract class EdgeCachingSamplerMixin {
    @Inject(method = "sampleVolume", at = @At("HEAD"), cancellable = true)
    private void terrium$edgeStore(final SamplerContext context, final DensityBuffer outputBuffer, final DensityVolume volume, final CallbackInfo ci) {
        EdgeCache.Side side = ((EdgeContext)context).terrium$edgeSide();
        if (side != null) {
            side.sampleCached((CachingDensitySampler)(Object)this, outputBuffer, volume);
            ci.cancel();
        }
    }
}
