package dev.terrium.mod.mixin.density;

import dev.terrium.mod.density.CellRelease;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Returns the chunk context's cache-cell buffers to this NoiseChunk's own pool when it closes.
 *
 * <p>Vanilla drops them with the context, so the large chunk-volume cells (the ore-vein compile's
 * mask and toggle, YSlab cache fills) are allocated fresh every chunk: about two 100+ KiB
 * buffers per chunk. {@code close()} is the context's end of life (both callers,
 * {@code buildTerrain} and {@code iterateNoiseColumn}, close the NoiseChunk last, on the thread
 * that used it, and nothing keeps its samplers), and it runs before the pool goes back to
 * {@code RandomState}, so the buffers enter the pool while this thread still owns it. A pooled
 * buffer's contents are stale in vanilla as well; every reader writes before it reads, so which
 * buffer serves a later acquire never changes a value.
 */
@Mixin(NoiseChunk.class)
abstract class NoiseChunkCellReleaseMixin {
    @Unique private SamplerContext terrium$context;

    @Redirect(
        method = "<init>",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/levelgen/densityfunction/SamplerContext$Builder;build()Lnet/minecraft/world/level/levelgen/densityfunction/SamplerContext;")
    )
    private SamplerContext terrium$keepContext(final SamplerContext.Builder builder) {
        SamplerContext context = builder.build();
        this.terrium$context = context;
        return context;
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void terrium$releaseCells(final CallbackInfo ci) {
        SamplerContext context = this.terrium$context;
        if (context != null) {
            this.terrium$context = null;
            ((CellRelease)context).terrium$releaseCells();
        }
    }
}
