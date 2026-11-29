package dev.terrium.mod.mixin.density;

import dev.terrium.mod.density.BandContext;
import dev.terrium.mod.density.BandState;
import dev.terrium.mod.density.Bands;
import dev.terrium.mod.density.EdgeCache;
import dev.terrium.mod.density.EdgeContext;
import dev.terrium.mod.density.YSlab;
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

/**
 * Y-row slab evaluation for range choices with a Y-only selector (see {@link YSlab}), and inside
 * an {@link EdgeCache} corner sample the out-of-range branch on its level band only (see {@link Bands}).
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction$Sampler")
public abstract class RangeChoiceSamplerMixin {
    @Shadow @Final private DensitySampler input;
    @Shadow @Final private float minInclusive;
    @Shadow @Final private float maxExclusive;
    @Shadow @Final private DensitySampler whenInRange;
    @Shadow @Final private DensitySampler whenOutOfRange;

    @Unique private YSlab.Plan terrium$plan;
    /** 0 unknown, else 1 | 2 if whenInRange is band-exact | 4 if whenOutOfRange is. */
    @Unique private int terrium$band;

    @Inject(method = "sampleVolume", at = @At("HEAD"), cancellable = true)
    private void terrium$ySlab(final SamplerContext context, final DensityBuffer outputBuffer, final DensityVolume volume, final CallbackInfo ci) {
        EdgeCache.Side side = ((EdgeContext)context).terrium$edgeSide();
        if (side != null) {
            if (side.bandable(volume)) {
                int band = this.terrium$band;
                if (band == 0) {
                    band = 1 | (Bands.exact(this.whenInRange) ? 2 : 0) | (Bands.exact(this.whenOutOfRange) ? 4 : 0);
                    this.terrium$band = band;
                }

                if (band != 1) {
                    EdgeCache.sampleRangeChoiceBands(
                        side, this.input, this.minInclusive, this.maxExclusive, this.whenInRange, this.whenOutOfRange, (band & 2) != 0, (band & 4) != 0,
                        context, outputBuffer, volume
                    );
                    ci.cancel();
                }
            }

            // Inside an EdgeCache corner sample caches go to its private store, so stay on vanilla's path.
            return;
        }

        YSlab.Plan plan = this.terrium$plan;
        if (plan == null) {
            plan = YSlab.plan(this.input, this.whenInRange, this.whenOutOfRange);
            this.terrium$plan = plan;
        }

        if (plan.enabled) {
            // no slab cache fills while a partial cell is being completed
            BandState bands = ((BandContext)context).terrium$bands(false);
            if ((bands == null || bands.through == 0)
                && YSlab.sample(plan, this.input, this.minInclusive, this.maxExclusive, this.whenInRange, this.whenOutOfRange, context, outputBuffer, volume)) {
                ci.cancel();
            }
        }
    }
}
