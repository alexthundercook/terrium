package dev.terrium.mod.density;

import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;

/**
 * Duck interface mixed into {@code SamplerContext}: the stack of Y-row sub-volumes that are
 * currently being evaluated in place of a full volume. Each entry maps a sub-volume (by
 * identity) to the volume vanilla would have used at that point ("root") and the row offset
 * of the sub-volume inside it. A context belongs to one chunk on one thread.
 */
public interface SlabContext {
    /** Index of the entry whose sub-volume is {@code volume} (identity), or -1. */
    int terrium$findSlab(DensityVolume volume);

    DensityVolume terrium$slabRoot(int index);

    int terrium$slabOffset(int index);

    void terrium$pushSlab(DensityVolume sub, DensityVolume root, int offset);

    void terrium$popSlab();
}
