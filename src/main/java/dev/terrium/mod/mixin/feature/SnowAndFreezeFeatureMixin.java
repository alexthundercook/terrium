package dev.terrium.mod.mixin.feature;

import dev.terrium.mod.feature.WarmChunk;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.SnowAndFreezeFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * {@code SnowAndFreezeFeature.place} in a provably warm chunk ({@link WarmChunk}): no column can
 * freeze or snow, so vanilla writes nothing, draws nothing and returns its constant {@code true}.
 * The skipped calls only fill per-thread value caches (the biome temperature cache).
 */
@Mixin(SnowAndFreezeFeature.class)
abstract class SnowAndFreezeFeatureMixin {
    @Inject(method = "place", at = @At("HEAD"), cancellable = true)
    private void terrium$warmChunk(final WorldGenLevel level, final ChunkGenerator generator, final RandomSource random, final BlockPos origin, final CallbackInfoReturnable<Boolean> cir) {
        if (WarmChunk.provablyWarm(level, origin)) {
            cir.setReturnValue(true);
        }
    }
}
