package dev.terrium.mod.mixin.density;

import dev.terrium.mod.density.NoiseMemo;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.synth.Noise;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(NoiseFunction.Sampler.class)
public abstract class NoiseFunctionSamplerMixin {
    @Shadow @Final private Noise noise;
    @Shadow @Final private double xzScale;
    @Shadow @Final private double yScale;

    /**
     * @author terrium
     * @reason Same coordinates; the pure noise value may come from this thread's memo.
     */
    @Overwrite
    public float sampleValue(final SamplerContext context, final int blockX, final int blockY, final int blockZ) {
        return NoiseMemo.get(this.noise, blockX * this.xzScale, blockY * this.yScale, blockZ * this.xzScale);
    }
}
