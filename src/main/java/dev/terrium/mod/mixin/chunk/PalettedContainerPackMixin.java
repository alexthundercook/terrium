package dev.terrium.mod.mixin.chunk;

import dev.terrium.mod.chunk.FastPack;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.Strategy;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * {@code PalettedContainer.pack} through {@link FastPack#pack} (same entries, bits and words), inside
 * the same {@code acquire()}/{@code release()} as vanilla. When the bulk path declines, vanilla's
 * body runs unchanged. Save path only: no per-block-write cost.
 */
@Mixin(PalettedContainer.class)
abstract class PalettedContainerPackMixin<T> {
    @Shadow private volatile PalettedContainer.Data<T> data;

    @Shadow
    public abstract void acquire();

    @Shadow
    public abstract void release();

    @Inject(method = "pack", at = @At("HEAD"), cancellable = true)
    private void terrium$bulkPack(final Strategy<T> strategy, final CallbackInfoReturnable<PalettedContainerRO.PackedData<T>> cir) {
        PalettedContainerRO.PackedData<T> packed;
        this.acquire();
        try {
            packed = FastPack.pack(this.data, strategy);
        } finally {
            this.release();
        }

        if (packed != null) {
            cir.setReturnValue(packed);
        }
    }
}
