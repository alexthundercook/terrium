package dev.terrium.mod.mixin.noise;

import dev.terrium.mod.noise.FastPerlinPoint;
import net.minecraft.world.level.levelgen.synth.NoiseStack;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;

/**
 * {@code NoiseStack$Perlin.get(x, y, z)} over a flattened copy of the layers. The builder only
 * creates this class when every layer's noise is exactly {@code PerlinNoise}, and the layers
 * array is never modified after construction.
 *
 * <p>The priority is below the default, so another mod's overwrite of {@code get} at the
 * default priority replaces ours whichever order the configs load in: their body runs, as
 * without this mod, and the flattened copy is never built.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.synth.NoiseStack$Perlin", priority = 900)
public abstract class NoiseStackPerlinMixin {
    @Unique
    private FastPerlinPoint.Stack terrium$flat;

    /**
     * @author terrium
     * @reason Flattened bit-exact per-point evaluation (same ops, same summation order).
     */
    @Overwrite
    public float get(final double x, final double y, final double z) {
        FastPerlinPoint.Stack flat = this.terrium$flat;
        if (flat == null) {
            flat = terrium$build();
            this.terrium$flat = flat;
        }

        return flat.get(x, y, z);
    }

    @Unique
    private FastPerlinPoint.Stack terrium$build() {
        NoiseStack.Layer[] layers = ((NoiseStack)(Object)this).layers;
        int n = layers.length;
        double[] frequency = new double[n];
        float[] amplitude = new float[n];
        PerlinNoise[] noises = new PerlinNoise[n];

        for (int i = 0; i < n; i++) {
            NoiseStack.Layer layer = layers[i];
            frequency[i] = layer.frequency();
            amplitude[i] = layer.amplitude();
            noises[i] = (PerlinNoise)layer.noise();
        }

        return new FastPerlinPoint.Stack(frequency, amplitude, noises);
    }
}
