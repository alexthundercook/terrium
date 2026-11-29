package dev.terrium.mod.mixin.material;

import dev.terrium.mod.material.ReusableRandom;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * {@code vertical_gradient}'s per-block roll without allocating: the source returned by
 * {@code at} is reset to exactly the fresh source's state ({@link ReusableRandom}) and drawn
 * from once ({@code nextFloat}) before this evaluator asks again. One per evaluator instance,
 * which belongs to one chunk's rule context on one thread.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.material.condition.VerticalGradientCondition$1")
abstract class VerticalGradientRandomMixin {
    @Unique private ReusableRandom terrium$random;

    @Redirect(
        method = "compute",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/levelgen/PositionalRandomFactory;at(III)Lnet/minecraft/util/RandomSource;")
    )
    private RandomSource terrium$at(final PositionalRandomFactory factory, final int x, final int y, final int z) {
        ReusableRandom random = this.terrium$random;
        if (random == null) {
            this.terrium$random = random = new ReusableRandom();
        }

        return random.at(factory, x, y, z);
    }
}
