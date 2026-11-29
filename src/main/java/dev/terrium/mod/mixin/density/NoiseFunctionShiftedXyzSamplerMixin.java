package dev.terrium.mod.mixin.density;

import dev.terrium.mod.density.NoiseMemo;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.synth.Noise;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(NoiseFunction.ShiftedXyzSampler.class)
public abstract class NoiseFunctionShiftedXyzSamplerMixin {
    @Shadow @Final private DensitySampler shiftX;
    @Shadow @Final private DensitySampler shiftY;
    @Shadow @Final private DensitySampler shiftZ;
    @Shadow @Final private Noise noise;
    @Shadow @Final private double xzScale;
    @Shadow @Final private double yScale;

    /**
     * @author terrium
     * @reason Same shift sampling order and coordinates; the pure noise value may come from this thread's memo.
     */
    @Overwrite
    public float sampleValue(final SamplerContext context, final int blockX, final int blockY, final int blockZ) {
        double x = blockX * this.xzScale + this.shiftX.sampleValue(context, blockX, blockY, blockZ);
        double y = blockY * this.yScale + this.shiftY.sampleValue(context, blockX, blockY, blockZ);
        double z = blockZ * this.xzScale + this.shiftZ.sampleValue(context, blockX, blockY, blockZ);
        return NoiseMemo.get(this.noise, x, y, z);
    }
}
