package dev.terrium.mod.mixin.density;

import dev.terrium.mod.density.CellRelease;
import dev.terrium.mod.density.SlabContext;
import java.util.Arrays;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Slab stack storage for {@link dev.terrium.mod.density.YSlab}; see {@link SlabContext}.
 * Also {@link CellRelease}, used when a NoiseChunk closes.
 */
@Mixin(SamplerContext.class)
public abstract class SamplerContextMixin implements SlabContext, CellRelease {
    @Shadow private SamplerContext.CacheCell @Nullable [] cacheCells;

    @Override
    public void terrium$releaseCells() {
        SamplerContext.CacheCell[] cells = this.cacheCells;
        if (cells == null) {
            return;
        }

        for (SamplerContext.CacheCell cell : cells) {
            ScopedDensityBuffer buffer = cell.buffer;
            if (buffer != null) {
                cell.buffer = null;
                cell.volume = null;
                buffer.close();
            }
        }
    }

    @Unique private DensityVolume[] terrium$subs = new DensityVolume[4];
    @Unique private DensityVolume[] terrium$roots = new DensityVolume[4];
    @Unique private int[] terrium$offsets = new int[4];
    @Unique private int terrium$depth;

    @Override
    public int terrium$findSlab(final DensityVolume volume) {
        for (int i = this.terrium$depth - 1; i >= 0; i--) {
            if (this.terrium$subs[i] == volume) {
                return i;
            }
        }

        return -1;
    }

    @Override
    public DensityVolume terrium$slabRoot(final int index) {
        return this.terrium$roots[index];
    }

    @Override
    public int terrium$slabOffset(final int index) {
        return this.terrium$offsets[index];
    }

    @Override
    public void terrium$pushSlab(final DensityVolume sub, final DensityVolume root, final int offset) {
        int depth = this.terrium$depth;
        if (depth == this.terrium$subs.length) {
            this.terrium$subs = Arrays.copyOf(this.terrium$subs, depth * 2);
            this.terrium$roots = Arrays.copyOf(this.terrium$roots, depth * 2);
            this.terrium$offsets = Arrays.copyOf(this.terrium$offsets, depth * 2);
        }

        this.terrium$subs[depth] = sub;
        this.terrium$roots[depth] = root;
        this.terrium$offsets[depth] = offset;
        this.terrium$depth = depth + 1;
    }

    @Override
    public void terrium$popSlab() {
        int depth = --this.terrium$depth;
        this.terrium$subs[depth] = null;
        this.terrium$roots[depth] = null;
    }
}
