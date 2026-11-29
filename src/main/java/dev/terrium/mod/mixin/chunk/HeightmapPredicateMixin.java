package dev.terrium.mod.mixin.chunk;

import dev.terrium.mod.chunk.HeightmapFlags;
import java.util.function.Predicate;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * {@code Heightmap.update}'s predicate calls through {@link HeightmapFlags} when this map's
 * predicate is one of the tag-reading {@code Types} predicates (resolved by identity at
 * construction); any other predicate is called as before. Same answers, so same stored heights and
 * the same return values.
 *
 * <p>For the four final types {@code update}'s {@code getFirstAvailable} also uses a lazy lower bound
 * of the stored heights (lowered in {@code setHeight}, forgotten in {@code setRawData}; these maps
 * are written by nothing else: {@code TerrainBuffer}'s direct writes are TERRAIN's {@code _WG} maps),
 * which returns early without the read where {@code update} would return false anyway.
 */
@Mixin(Heightmap.class)
abstract class HeightmapPredicateMixin {
    @Shadow @Final private Predicate<BlockState> isOpaque;
    @Shadow @Final private BitStorage data;

    @Unique private static final int UNKNOWN = Integer.MIN_VALUE;

    @Unique private int terrium$flagBit = -1;
    /** One of the four final types: written only through {@code setHeight} and {@code setRawData}. */
    @Unique private boolean terrium$final;
    @Unique private int terrium$minY;
    /** A lower bound of every column's first available height, or {@link #UNKNOWN}. */
    @Unique private int terrium$lower = UNKNOWN;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void terrium$resolveFlagBit(final ChunkAccess chunk, final Heightmap.Types heightmapType, final CallbackInfo ci) {
        this.terrium$flagBit = HeightmapFlags.bitFor(this.isOpaque);
        this.terrium$final = heightmapType != Heightmap.Types.WORLD_SURFACE_WG && heightmapType != Heightmap.Types.OCEAN_FLOOR_WG;
        this.terrium$minY = chunk.getMinY();
    }

    @Inject(method = "setHeight", at = @At("HEAD"))
    private void terrium$lowerOnSetHeight(final int x, final int z, final int height, final CallbackInfo ci) {
        int lower = this.terrium$lower;
        if (lower != UNKNOWN && height < lower) {
            this.terrium$lower = height;
        }
    }

    @Inject(method = "setRawData", at = @At("RETURN"))
    private void terrium$forgetLowerOnSetRawData(final CallbackInfo ci) {
        this.terrium$lower = UNKNOWN;
    }

    /**
     * {@code update}'s {@code getFirstAvailable(x, z)}. For a final map whose lower bound {@code L}
     * already makes {@code localY <= L - 2}, the true value {@code fa >= L} makes {@code update}
     * return false at its first test as well, so {@code L} is returned without the read. Otherwise
     * the stored value, with the chunk's (fixed) minimum Y resolved once.
     */
    @Redirect(method = "update", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/levelgen/Heightmap;getFirstAvailable(II)I"))
    private int terrium$firstAvailable(
        final Heightmap self, final int x, final int z, final int localX, final int localY, final int localZ, final BlockState state
    ) {
        if (this.terrium$final) {
            int lower = this.terrium$lower;
            if (lower == UNKNOWN) {
                BitStorage storage = this.data;
                int min = Integer.MAX_VALUE;
                for (int i = 0, n = storage.getSize(); i < n; i++) {
                    min = Math.min(min, storage.get(i));
                }

                this.terrium$lower = lower = min + this.terrium$minY;
            }

            if (localY <= lower - 2) {
                return lower;
            }
        }

        return this.data.get(x + z * 16) + this.terrium$minY;
    }

    @Redirect(method = "update", at = @At(value = "INVOKE", target = "Ljava/util/function/Predicate;test(Ljava/lang/Object;)Z"))
    private boolean terrium$test(final Predicate<BlockState> predicate, final Object state) {
        int bit = this.terrium$flagBit;
        return bit < 0 ? predicate.test((BlockState)state) : HeightmapFlags.test(predicate, bit, (BlockState)state);
    }
}
