package dev.terrium.mod.mixin.noise;

import dev.terrium.mod.noise.FastPerlin;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/**
 * Replaces {@code PerlinNoise.addToVolume} with {@link FastPerlin#addToVolume}, which computes
 * the per-axis terms once per call instead of per column and adds each point's value to the
 * buffer through the same float and double operations, in the same order, as vanilla, so the
 * buffer holds exactly vanilla's values.
 *
 * <p>The priority is below the default, so another mod's overwrite of {@code addToVolume} at
 * the default priority replaces ours whichever order the configs load in: their body runs,
 * as without this mod.
 */
@Mixin(value = PerlinNoise.class, priority = 900)
public abstract class PerlinNoiseMixin {
    /**
     * @author terrium
     * @reason Bit-exact version with per-axis terms hoisted out of the column loops.
     */
    @Overwrite
    public void addToVolume(final DensityBuffer buffer, final DensityVolume volume, final double xzScale, final double yScale, final float amplitude) {
        FastPerlin.addToVolume((PerlinNoise)(Object)this, buffer, volume, xzScale, yScale, amplitude);
    }
}
