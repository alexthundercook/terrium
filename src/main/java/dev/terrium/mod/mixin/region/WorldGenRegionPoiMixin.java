package dev.terrium.mod.mixin.region;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import dev.terrium.mod.region.PoiFlag;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * {@code WorldGenRegion.setBlock}: skip {@code updatePOIOnBlockStateChange} where it provably
 * does nothing. It schedules work only when {@code !Objects.equals(forState(old), forState(new))};
 * the same state, or two states without a POI type (both empty), are equal.
 */
@Mixin(WorldGenRegion.class)
abstract class WorldGenRegionPoiMixin {
    @WrapWithCondition(
        method = "setBlock",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerLevel;updatePOIOnBlockStateChange(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/block/state/BlockState;)V")
    )
    private boolean terrium$poiChangePossible(final ServerLevel level, final BlockPos pos, final BlockState oldState, final BlockState newState) {
        return oldState != newState && (((PoiFlag) oldState).terrium$hasPoi() || ((PoiFlag) newState).terrium$hasPoi());
    }
}
