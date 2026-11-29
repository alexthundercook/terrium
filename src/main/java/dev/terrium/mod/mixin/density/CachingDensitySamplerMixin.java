package dev.terrium.mod.mixin.density;

import dev.terrium.mod.density.RowPlanHolder;
import dev.terrium.mod.density.SlabContext;
import dev.terrium.mod.density.YSlab;
import net.minecraft.world.level.levelgen.densityfunction.CachingDensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * A cache reached with a Y-slab sub-volume is filled with the volume vanilla would have passed
 * (see {@link YSlab}); every other call is vanilla. Also holds the cache's band-row plan
 * ({@link RowPlanHolder}), which no vanilla code reads.
 */
@Mixin(CachingDensitySampler.class)
public abstract class CachingDensitySamplerMixin implements RowPlanHolder {
    @Unique private volatile Object[] terrium$rowPlan;

    @Override
    public Object[] terrium$rowPlan() {
        return this.terrium$rowPlan;
    }

    @Override
    public void terrium$setRowPlan(final Object[] plan) {
        this.terrium$rowPlan = plan;
    }

    @Inject(method = "sampleVolume", at = @At("HEAD"), cancellable = true)
    private void terrium$slabCache(final SamplerContext context, final DensityBuffer outputBuffer, final DensityVolume volume, final CallbackInfo ci) {
        SlabContext slabs = (SlabContext)context;
        int index = slabs.terrium$findSlab(volume);
        if (index >= 0) {
            YSlab.cachedRows(context, (CachingDensitySampler)(Object)this, outputBuffer, volume, slabs.terrium$slabRoot(index), slabs.terrium$slabOffset(index));
            ci.cancel();
        }
    }
}
