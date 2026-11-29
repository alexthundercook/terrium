package dev.terrium.mod.mixin.feature;

import dev.terrium.mod.feature.ScanDrop;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.placement.EnvironmentScanPlacement;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A hopeless scan ({@link ScanDrop}) outputs nothing: every output it could make is rejected by the biome filter. */
@Mixin(EnvironmentScanPlacement.class)
abstract class EnvironmentScanPlacementMixin {
    @Inject(method = "modify", at = @At("HEAD"), cancellable = true)
    private void terrium$hopeless(final PlacementContext context, final RandomSource random, final BlockPos origin, final Consumer<BlockPos> output, final CallbackInfo ci) {
        if (ScanDrop.hopeless((EnvironmentScanPlacement) (Object) this, context, origin)) {
            ci.cancel();
        }
    }
}
