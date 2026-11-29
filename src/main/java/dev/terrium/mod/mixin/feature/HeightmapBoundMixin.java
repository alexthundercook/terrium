package dev.terrium.mod.mixin.feature;

import dev.terrium.mod.feature.HeightBound;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Keeps {@link HeightBound}'s upper bound of the stored heights. The storage is written only by
 * {@code setHeight} (vanilla's {@code update} and {@code primeHeightmaps}, this mod's prime and
 * {@code TerrainBuffer}'s slow path), {@code setRawData} (copy of foreign data) and
 * {@code TerrainBuffer.updateHeightmap}'s direct writes, which call {@link #terrium$raise} first.
 * The bound is read and written by whoever reads and writes the storage, under the same rules.
 */
@Mixin(Heightmap.class)
abstract class HeightmapBoundMixin implements HeightBound {
    @Shadow @Final private BitStorage data;
    @Shadow @Final private ChunkAccess chunk;

    @Unique private int terrium$bound = HeightBound.UNKNOWN;

    @Inject(method = "setHeight", at = @At("HEAD"))
    private void terrium$onSetHeight(final int x, final int z, final int height, final CallbackInfo ci) {
        this.terrium$raise(height);
    }

    @Inject(method = "setRawData", at = @At("RETURN"))
    private void terrium$afterSetRawData(final CallbackInfo ci) {
        this.terrium$bound = HeightBound.UNKNOWN;
    }

    @Override
    public int terrium$upperBound() {
        int bound = this.terrium$bound;
        if (bound == HeightBound.UNKNOWN) {
            BitStorage storage = this.data;
            int max = 0;
            for (int i = 0, n = storage.getSize(); i < n; i++) {
                int v = storage.get(i);
                if (v > max) {
                    max = v;
                }
            }

            this.terrium$bound = bound = max + this.chunk.getMinY();
        }

        return bound;
    }

    @Override
    public void terrium$raise(final int height) {
        int bound = this.terrium$bound;
        // an unknown bound stays unknown: it is computed from the whole storage when asked
        if (bound != HeightBound.UNKNOWN && height > bound) {
            this.terrium$bound = height;
        }
    }
}
