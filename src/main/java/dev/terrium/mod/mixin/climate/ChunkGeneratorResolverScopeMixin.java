package dev.terrium.mod.mixin.climate;

import dev.terrium.mod.climate.ResolverBuffers;
import net.minecraft.world.level.chunk.ChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Scope of the per-thread chunk biome resolver buffers ({@link ResolverBuffers}). */
@Mixin(ChunkGenerator.class)
abstract class ChunkGeneratorResolverScopeMixin {
    @Inject(method = "doCreateBiomes", at = @At("HEAD"))
    private void terrium$resolverScope(final CallbackInfo ci) {
        ResolverBuffers.begin();
    }

    @Inject(method = "doCreateBiomes", at = @At("RETURN"))
    private void terrium$resolverScopeEnd(final CallbackInfo ci) {
        ResolverBuffers.end();
    }
}
