package dev.terrium.mod.mixin.density;

import dev.terrium.mod.density.NoiseMemo;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.synth.Noise;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/** The point sampler of {@code ShiftNoiseFunction.ShiftB} (shift_z). */
@Mixin(targets = "net.minecraft.world.level.levelgen.densityfunction.generator.ShiftNoiseFunction$ShiftB$1")
public abstract class ShiftBSamplerMixin {
    @Shadow @Final Noise val$noise;

    /**
     * @author terrium
     * @reason Same coordinates; the pure noise value may come from this thread's memo.
     */
    @Overwrite
    public float sampleValue(final SamplerContext context, final int blockX, final int blockY, final int blockZ) {
        return NoiseMemo.get(this.val$noise, blockZ * 0.25, blockX * 0.25, 0.0) * 4.0F;
    }
}
