package dev.terrium.mod.mixin.density;

import dev.terrium.mod.density.BandContext;
import dev.terrium.mod.density.BandState;
import dev.terrium.mod.density.EdgeCache;
import dev.terrium.mod.density.EdgeContext;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Side-state slot for {@link EdgeCache}. A cached point read inside a corner sample would read
 * the context's cells, which the region samples do not fill, so it aborts the split sample
 * (vanilla then redoes it); the value returned here is discarded with it and no cell is touched.
 * Also the {@link BandState} slot: partial cells are completed before any read.
 */
@Mixin(SamplerContext.class)
public abstract class EdgeSamplerContextMixin implements EdgeContext, BandContext {
    @Unique private EdgeCache.Side terrium$edgeSide;
    @Unique private BandState terrium$bandState;

    @Override
    public BandState terrium$bands(final boolean create) {
        BandState state = this.terrium$bandState;
        if (state == null && create) {
            state = new BandState();
            this.terrium$bandState = state;
        }

        return state;
    }

    @Override
    public EdgeCache.Side terrium$edgeSide() {
        return this.terrium$edgeSide;
    }

    @Override
    public void terrium$setEdgeSide(final EdgeCache.Side side) {
        this.terrium$edgeSide = side;
    }

    @Inject(method = "sampleValueCached", at = @At("HEAD"), cancellable = true)
    private void terrium$edgePoint(final int cacheId, final DensitySampler input, final int blockX, final int blockY, final int blockZ, final CallbackInfoReturnable<Float> cir) {
        EdgeCache.Side side = this.terrium$edgeSide;
        if (side != null) {
            side.abort();
            cir.setReturnValue(input.sampleValue((SamplerContext)(Object)this, blockX, blockY, blockZ));
            return;
        }

        BandState bands = this.terrium$bandState;
        if (bands != null && (bands.marked != 0 || bands.through != 0)) {
            Float value = bands.valueRead((SamplerContext)(Object)this, cacheId, input, blockX, blockY, blockZ);
            if (value != null) {
                cir.setReturnValue(value);
            }
        }
    }

    @Inject(method = "sampleVolumeCached", at = @At("HEAD"), cancellable = true)
    private void terrium$bandVolume(final int cacheId, final DensitySampler input, final DensityBuffer outputBuffer, final DensityVolume volume, final CallbackInfo ci) {
        BandState bands = this.terrium$bandState;
        if (bands != null && (bands.marked != 0 || bands.through != 0)
            && bands.volumeRead((SamplerContext)(Object)this, cacheId, input, outputBuffer, volume)) {
            ci.cancel();
        }
    }
}
