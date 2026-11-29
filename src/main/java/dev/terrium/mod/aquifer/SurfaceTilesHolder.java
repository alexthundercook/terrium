package dev.terrium.mod.aquifer;

import org.jspecify.annotations.Nullable;

/** Implemented by {@code FindTopSurfaceFunction$Sampler}: the sampler's {@link SurfaceTiles}. */
public interface SurfaceTilesHolder {
    @Nullable SurfaceTiles terrium$surfaceTiles();

    void terrium$setSurfaceTiles(SurfaceTiles tiles);
}
