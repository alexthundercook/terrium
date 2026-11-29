package dev.terrium.mod.mixin.aquifer;

import dev.terrium.mod.aquifer.SurfaceTiles;
import dev.terrium.mod.aquifer.SurfaceTilesHolder;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Holds the aquifer's {@link SurfaceTiles} on the compiled sampler (one per RandomState). */
@Mixin(targets = "net.minecraft.world.level.levelgen.densityfunction.op.FindTopSurfaceFunction$Sampler")
abstract class FindTopSurfaceSamplerMixin implements SurfaceTilesHolder {
    @Unique private volatile @Nullable SurfaceTiles terrium$surfaceTiles;

    @Override
    public @Nullable SurfaceTiles terrium$surfaceTiles() {
        return this.terrium$surfaceTiles;
    }

    @Override
    public void terrium$setSurfaceTiles(final SurfaceTiles tiles) {
        this.terrium$surfaceTiles = tiles;
    }
}
