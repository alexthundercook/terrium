package dev.terrium.mod.mixin.noise;

import dev.terrium.mod.noise.FastPerlinPoint;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.synth.GradientNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Replaces {@code PerlinNoise.get(x, y, z)} with {@link FastPerlinPoint#get} for an exact-class
 * {@code PerlinNoise}, which goes through the same float and double operations, in the same
 * order, as vanilla's {@code get} and {@code sampleAndLerp}, reading flat gradient tables in
 * place of {@code Gradient} records, so it returns exactly vanilla's value. Subclasses keep
 * vanilla's body.
 *
 * <p>The priority is below the default, so another mod's overwrite of {@code get} at the
 * default priority replaces ours whichever order the configs load in: their body runs, as
 * without this mod.
 */
@Mixin(value = PerlinNoise.class, priority = 900)
public abstract class PerlinNoisePointMixin {
    @Shadow
    protected abstract float sampleAndLerp(int x, int y, int z, float relativeX, float relativeY, float relativeZ, float originalRelativeY);

    /**
     * @author terrium
     * @reason Bit-exact per-point kernel with flat gradient tables (vanilla body kept for subclasses).
     */
    @Overwrite
    public float get(final double _x, final double _y, final double _z) {
        PerlinNoise self = (PerlinNoise)(Object)this;
        if (self.getClass() == PerlinNoise.class) {
            return FastPerlinPoint.get(self, _x, _y, _z);
        }

        double x = GradientNoise.wrap(_x) + self.offsetX;
        double y = GradientNoise.wrap(_y) + self.offsetY;
        double z = GradientNoise.wrap(_z) + self.offsetZ;
        int floorX = Mth.floor(x);
        int floorY = Mth.floor(y);
        int floorZ = Mth.floor(z);
        float relativeX = (float)(x - floorX);
        float relativeY = (float)(y - floorY);
        float relativeZ = (float)(z - floorZ);
        return this.sampleAndLerp(floorX, floorY, floorZ, relativeX, relativeY, relativeZ, relativeY);
    }
}
