package dev.terrium.mod.mixin.feature;

import dev.terrium.mod.feature.OreAbove;
import dev.terrium.mod.feature.OreChunkPlan;
import dev.terrium.mod.feature.OrePlanner;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.placement.FeaturePlacer;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Skips ore features whose every attempt provably ends at the probe's bound test ({@link OreAbove});
 * applies order-free ore features from the chunk's validated pool-built plan ({@link OrePlanner}).
 * One FeaturePlacer serves one {@code applyBiomeDecoration} call, so the chunk's plan is taken once
 * per FEATURES step.
 */
@Mixin(FeaturePlacer.class)
abstract class FeaturePlacerMixin {
    @Shadow @Final private WorldGenLevel level;
    @Shadow @Final private ChunkGenerator generator;
    @Unique private boolean terrium$planRead;
    @Unique private @Nullable OreChunkPlan terrium$orePlan;

    @Inject(method = "placeWithBiomeCheck", at = @At("HEAD"), cancellable = true)
    private void terrium$oreAbove(final PlacedFeature feature, final RandomSource random, final BlockPos origin, final CallbackInfoReturnable<Boolean> cir) {
        if (OreAbove.skip(this.level, this.generator, feature)) {
            cir.setReturnValue(false);
            return;
        }
        if (!this.terrium$planRead) {
            this.terrium$planRead = true;
            this.terrium$orePlan = OrePlanner.planOf(this.level);
        }
        OreChunkPlan plan = this.terrium$orePlan;
        if (plan != null) {
            Boolean result = OrePlanner.tryApply(plan, this.level, this.generator, feature, random);
            if (result != null) {
                cir.setReturnValue(result);
            }
        }
    }
}
