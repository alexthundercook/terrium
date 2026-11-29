package dev.terrium.mod.mixin.noise;

import dev.terrium.mod.noise.FastPerlin;
import dev.terrium.mod.compat.LoadConflicts;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * {@code SmearedPerlinNoise.addToVolume} through {@link FastPerlin#addToVolumeSmeared}, a bit-exact
 * version with the per-axis terms (including the fudge division) hoisted out of the column loops.
 *
 * <p>A HEAD inject that cancels, not an overwrite, so vanilla's body stays in place for other
 * mods' hooks. It cancels only when no other mod has a mixin handler on this class; otherwise
 * vanilla's body runs with their hooks, as it does without this mod.
 */
@Mixin(SmearedPerlinNoise.class)
public abstract class SmearedPerlinNoiseMixin {
    @Unique private static final boolean terrium$alone = LoadConflicts.alone(SmearedPerlinNoise.class);

    @Inject(method = "addToVolume", at = @At("HEAD"), cancellable = true)
    private void terrium$addToVolume(final DensityBuffer buffer, final DensityVolume volume, final double xzScale, final double yScale,
            final float amplitude, final CallbackInfo ci) {
        if (terrium$alone) {
            FastPerlin.addToVolumeSmeared((SmearedPerlinNoise)(Object)this, buffer, volume, xzScale, yScale, amplitude);
            ci.cancel();
        }
    }
}
