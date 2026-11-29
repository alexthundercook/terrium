package dev.terrium.mod.mixin.density;

import dev.terrium.mod.density.Bands;
import dev.terrium.mod.density.EdgeCache;
import dev.terrium.mod.density.EdgeContext;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.op.LerpFunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Inside an {@link EdgeCache} corner sample, {@code second} only on the levels where alpha != 0 somewhere; see {@link Bands}. */
@Mixin(LerpFunction.ConstFirstSampler.class)
public abstract class LerpConstFirstSamplerMixin {
    @Shadow @Final private DensitySampler alpha;
    @Shadow @Final private float first;
    @Shadow @Final private DensitySampler second;

    /** 0 unknown, 1 {@code second} is band-exact, -1 not. */
    @Unique private int terrium$band;

    @Inject(method = "sampleVolume", at = @At("HEAD"), cancellable = true)
    private void terrium$bands(final SamplerContext context, final DensityBuffer outputBuffer, final DensityVolume volume, final CallbackInfo ci) {
        EdgeCache.Side side = ((EdgeContext)context).terrium$edgeSide();
        if (side == null || !side.bandable(volume)) {
            return;
        }

        int band = this.terrium$band;
        if (band == 0) {
            band = Bands.exact(this.second) ? 1 : -1;
            this.terrium$band = band;
        }

        if (band > 0) {
            EdgeCache.sampleConstFirstBands(side, this.alpha, this.first, this.second, context, outputBuffer, volume);
            ci.cancel();
        }
    }
}
