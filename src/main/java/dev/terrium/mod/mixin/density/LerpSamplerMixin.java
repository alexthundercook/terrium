package dev.terrium.mod.mixin.density;

import dev.terrium.mod.noise.LimitNoiseLerp;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.LerpFunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(LerpFunction.Sampler.class)
public abstract class LerpSamplerMixin {
    @Shadow @Final private DensitySampler alpha;
    @Shadow @Final private DensitySampler first;
    @Shadow @Final private DensitySampler second;

    /**
     * @author terrium
     * @reason Plain noise sides are only evaluated where their value is used; identical output.
     */
    @Overwrite
    public void sampleVolume(final SamplerContext context, final DensityBuffer outputBuffer, final DensityVolume volume) {
        this.alpha.sampleVolume(context, outputBuffer, volume);

        if (this.first instanceof NoiseFunction.Sampler firstNoise
            && this.second instanceof NoiseFunction.Sampler secondNoise
            && outputBuffer.size() == volume.size()
            && LimitNoiseLerp.eligible(firstNoise)
            && LimitNoiseLerp.eligible(secondNoise)) {
            LimitNoiseLerp.finish(context, outputBuffer, volume, firstNoise, secondNoise);
            return;
        }

        try (ScopedDensityBuffer firstBuffer = context.acquireBuffer(volume)) {
            this.first.sampleVolume(context, firstBuffer, volume);

            try (ScopedDensityBuffer secondBuffer = context.acquireBuffer(volume)) {
                this.second.sampleVolume(context, secondBuffer, volume);

                for (int i = 0; i < outputBuffer.size(); i++) {
                    float alpha = outputBuffer.get(i);
                    float first = firstBuffer.get(i);
                    float second = secondBuffer.get(i);
                    if (alpha == 0.0F) {
                        outputBuffer.set(i, first);
                    } else if (alpha == 1.0F) {
                        outputBuffer.set(i, second);
                    } else {
                        outputBuffer.set(i, Mth.lerp(alpha, first, second));
                    }
                }
            }
        }
    }
}
