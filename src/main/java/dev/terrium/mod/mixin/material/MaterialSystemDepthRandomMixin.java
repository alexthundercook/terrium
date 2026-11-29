package dev.terrium.mod.mixin.material;

import dev.terrium.mod.material.ReusableRandom;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.material.MaterialSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * {@code getSurfaceDepth}'s roll ({@code noiseRandom.at(x, 0, z).nextDouble()}) without
 * allocating: a per-thread source reset to exactly the fresh source's state
 * ({@link ReusableRandom}), drawn from once before this thread asks again.
 * Priority above default: when another mod overwrites {@code getSurfaceDepth} at the default
 * priority and keeps this call, Mixin accepts this redirect into the merged body; the source it
 * returns draws exactly what the fresh one would.
 */
@Mixin(value = MaterialSystem.class, priority = 1100)
abstract class MaterialSystemDepthRandomMixin {
    @Redirect(
        method = "getSurfaceDepth",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/levelgen/PositionalRandomFactory;at(III)Lnet/minecraft/util/RandomSource;")
    )
    private RandomSource terrium$at(final PositionalRandomFactory factory, final int x, final int y, final int z) {
        return ReusableRandom.local().at(factory, x, y, z);
    }
}
