package dev.terrium.mod.density;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;

/**
 * Partial cache cells of one {@code SamplerContext} (see {@link Bands}). A partial cell holds
 * correct values over a level sub-range of {@code full[id]}, the volume vanilla's cell would
 * hold; its values over {@code full[id]} are the cache input's (extent independence). Every
 * access to a partial cell first completes it: the input is evaluated over {@code full[id]} in
 * read-through mode and the cell set to exactly vanilla's (volume, values). In read-through mode
 * no cell or point memo changes except by completion, so completion leaves every other cell in
 * the state vanilla's (which never ran it) would have. The context belongs to one thread.
 */
public final class BandState {
    public DensityVolume[] full = new DensityVolume[32];
    public int marked;
    public int through;
    /**
     * Cells left pending by a proven-empty ore-vein compile (see {@link #defer}): vanilla's cell
     * would hold {@code (full[id], values)}; this one holds no buffer and no volume.
     */
    boolean[] deferred = new boolean[32];
    /** Per deferred cell, the ids of the caches its input reads with the same volume. */
    int[][] nested = new int[32][];
    /** Above 0 while an ore-vein compile prefills: caches reached from a Y slab get band-row partial cells ({@link YSlab#cachedRows}). */
    public int rowCells;
    /** {@link VeinBound}'s corner memo for this context. */
    VeinBound.CornerMemo cornerMemo;

    /** The context's band state, created on first use. */
    public static BandState of(final SamplerContext context) {
        return ((BandContext)context).terrium$bands(true);
    }

    void mark(final int id, final DensityVolume volume) {
        if (id >= this.full.length) {
            int size = Math.max(id + 1, this.full.length * 2);
            this.full = java.util.Arrays.copyOf(this.full, size);
            this.deferred = java.util.Arrays.copyOf(this.deferred, size);
            this.nested = java.util.Arrays.copyOf(this.nested, size);
        }

        if (this.full[id] == null) {
            this.marked++;
        }

        this.full[id] = volume;
    }

    void clear(final int id) {
        if (id < this.full.length && this.full[id] != null) {
            this.full[id] = null;
            this.deferred[id] = false;
            this.nested[id] = null;
            this.marked--;
        }
    }

    /** True if cell {@code id} is marked (partial or deferred) for exactly {@code volume}. */
    boolean markedFor(final int id, final DensityVolume volume) {
        return id < this.full.length && this.full[id] != null && this.full[id].equals(volume);
    }

    boolean isDeferred(final int id) {
        return id < this.full.length && this.deferred[id];
    }

    /**
     * Leaves cell {@code id} pending where vanilla's would now hold {@code (volume, values)}:
     * no buffer, no volume, marked for {@code volume}. {@code nestedIds} are the caches the
     * input reads with the same volume (each deferred or holding {@code volume} as well). The
     * point memo is not touched (vanilla's volume fill does not touch it either).
     */
    void defer(final SamplerContext.CacheCell cell, final int id, final DensityVolume volume, final int[] nestedIds) {
        if (cell.buffer != null) {
            cell.buffer.close();
            cell.buffer = null;
        }

        cell.volume = null;
        this.mark(id, volume);
        this.deferred[id] = true;
        this.nested[id] = nestedIds;
    }

    /**
     * A read of deferred cell {@code id} with {@code volume} outside read-through mode. Vanilla's
     * cell holds {@code (full[id], values)}:
     * <ul>
     * <li>another volume: vanilla's body, which runs next, replaces the cell; so the mark is
     *     dropped (the cell has no buffer) and nothing is evaluated here;
     * <li>the same volume, and every nested cache still deferred for it or holding it: the mark
     *     is dropped and the caller's normal fill runs now; its nested reads resolve the same way,
     *     so every cell ends as vanilla's fill at deferral time left it;
     * <li>otherwise: completed in read-through mode (nested cells unchanged).
     * </ul>
     * Returns true if the cell was completed (it then holds {@code full[id]}).
     */
    boolean resolveDeferred(final SamplerContext context, final int id, final DensitySampler input, final DensityVolume volume) {
        DensityVolume full = this.full[id];
        SamplerContext.CacheCell cell = context.getCacheCell(id);
        if (!full.equals(volume)) {
            this.clear(id);
            dropCell(cell);
            return false;
        }

        if (this.nestedSafe(context, id)) {
            this.clear(id);
            dropCell(cell);
            return false;
        }

        this.complete(context, id, input);
        return true;
    }

    /**
     * True if every cache the input of deferred cell {@code id} reads is itself deferred for
     * the same volume or holds it: then evaluating that input now, through the normal paths,
     * leaves every nested cell where vanilla's evaluation at deferral time left it.
     */
    boolean nestedSafe(final SamplerContext context, final int id) {
        DensityVolume full = this.full[id];
        int[] nestedIds = this.nested[id];
        if (nestedIds == null) {
            return true;
        }

        for (int n : nestedIds) {
            if (n == id) {
                continue;
            }

            if (n < this.full.length && this.full[n] != null) {
                if (!this.deferred[n] || !this.full[n].equals(full)) {
                    return false;
                }
            } else {
                SamplerContext.CacheCell nestedCell = context.getCacheCell(n);
                if (nestedCell.buffer == null || !full.equals(nestedCell.volume)) {
                    return false;
                }
            }
        }

        return true;
    }

    /**
     * Installs a partial deferred cell: vanilla's would hold {@code (volume, values)}; this one
     * holds the input's values over {@code rows} (a row range of {@code volume}, see
     * {@link YSlab#cachedRows}) in {@code buffer}.
     */
    void deferPartial(final SamplerContext.CacheCell cell, final int id, final DensityVolume volume, final int[] nestedIds, final DensityVolume rows, final ScopedDensityBuffer buffer) {
        this.defer(cell, id, volume, nestedIds);
        cell.volume = rows;
        cell.buffer = buffer;
    }

    private static void dropCell(final SamplerContext.CacheCell cell) {
        if (cell.buffer != null) {
            cell.buffer.close();
            cell.buffer = null;
        }

        cell.volume = null;
    }

    /** Completes cell {@code id} if it is partial. */
    public void touch(final SamplerContext context, final int id, final DensitySampler input) {
        if (id < this.full.length && this.full[id] != null) {
            this.complete(context, id, input);
        }
    }

    private void complete(final SamplerContext context, final int id, final DensitySampler input) {
        DensityVolume volume = this.full[id];
        this.full[id] = null;
        this.deferred[id] = false;
        this.nested[id] = null;
        this.marked--;
        Bands.count(Bands.B_COMPLETE, 1);
        ScopedDensityBuffer buffer = context.acquireBuffer(volume);
        this.through++;
        try {
            input.sampleVolume(context, buffer, volume);
        } finally {
            this.through--;
        }

        SamplerContext.CacheCell cell = context.getCacheCell(id);
        if (cell.buffer != null) {
            cell.buffer.close();
        }

        cell.volume = volume;
        cell.buffer = buffer;
    }

    /**
     * {@code sampleVolumeCached} while some cell is partial or in read-through mode. Returns true
     * when it produced the output (the caller skips vanilla's body).
     */
    public boolean volumeRead(final SamplerContext context, final int id, final DensitySampler input, final DensityBuffer output, final DensityVolume volume) {
        SamplerContext.CacheCell cell = context.getCacheCell(id);
        if (cell == null) {
            return false;
        }

        if (this.through == 0 && this.isDeferred(id)) {
            // vanilla's body runs next and fills or copies the cell
            this.resolveDeferred(context, id, input, volume);
            return false;
        }

        this.touch(context, id, input);
        if (this.through == 0) {
            return false;
        }

        if (cell.buffer != null && volume.equals(cell.volume)) {
            output.copyFrom(cell.buffer);
        } else {
            try (ScopedDensityBuffer temp = context.acquireBuffer(volume)) {
                input.sampleVolume(context, temp, volume);
                output.copyFrom(temp);
            }
        }

        return true;
    }

    /**
     * {@code sampleValueCached} while some cell is partial or in read-through mode: completes the
     * cell, then returns null (vanilla's body runs) or, in read-through mode, vanilla's value
     * without storing the point memo.
     */
    public Float valueRead(final SamplerContext context, final int id, final DensitySampler input, final int blockX, final int blockY, final int blockZ) {
        SamplerContext.CacheCell cell = context.getCacheCell(id);
        if (cell == null) {
            return null;
        }

        this.touch(context, id, input);
        if (this.through == 0) {
            return null;
        }

        if (cell.valueKey == BlockPos.asLong(blockX, blockY, blockZ) && !Float.isNaN(cell.value)) {
            return cell.value;
        }

        if (cell.buffer != null && cell.volume != null) {
            int index = cell.volume.indexOfBlock(blockX, blockY, blockZ);
            if (index != -1) {
                return cell.buffer.get(index);
            }
        }

        return input.sampleValue(context, blockX, blockY, blockZ);
    }
}
