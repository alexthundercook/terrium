package dev.terrium.mod.density;

import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;

/**
 * The buffer leaves of one {@link FusedTail} sample (beardifiers and other samplers the fused ops
 * read as a whole buffer): the values each op loads, by leaf slot, and the buffers that hold them,
 * closed together. The ops only load from these values, so a leaf that is a constant
 * {@code +0.0F} ({@link BeardZeroLeaf}) shares an array of zeros and has no buffer.
 */
final class BufferLeaves implements AutoCloseable {
    /** Per slot: the values the fused ops read for that leaf, laid out as the volume it was sampled on. */
    final float[][] values;

    private final ScopedDensityBuffer[] buffers;

    BufferLeaves(final int count) {
        this.values = new float[count][];
        this.buffers = new ScopedDensityBuffer[count];
    }

    /** Leaf {@code slot}'s values on {@code volume}: shared zeros where {@link BeardZeroLeaf} proves them, else the leaf's own sample. */
    void sample(final int slot, final DensitySampler leaf, final SamplerContext context, final DensityVolume volume) {
        float[] zero = BeardZeroLeaf.zeroValues(leaf, context, volume);
        if (zero != null) {
            this.values[slot] = zero;
            return;
        }

        ScopedDensityBuffer buffer = this.hold(slot, context.acquireBuffer(volume));
        leaf.sampleVolume(context, buffer, volume);
    }

    /**
     * Narrows leaf {@code slot}, sampled on {@code volume}, to {@code capped}: the bottom layers of
     * {@code volume} (same columns and minimum Y, fewer Y), whose layout differs, by copying each
     * column's bottom values.
     */
    void narrow(final int slot, final SamplerContext context, final DensityVolume volume, final DensityVolume capped) {
        if (capped == volume) {
            return;
        }

        final float[] full = this.values[slot];
        final float[] out = this.hold(slot, context.acquireBuffer(capped)).values;
        final int sizeYc = capped.sizeY();
        for (int z = 0; z < capped.sizeZ(); z++) {
            for (int x = 0; x < capped.sizeX(); x++) {
                System.arraycopy(full, volume.indexUnchecked(x, 0, z), out, capped.indexUnchecked(x, 0, z), sizeYc);
            }
        }
    }

    /** Makes {@code buffer} slot's values, closing the buffer it replaces. */
    private ScopedDensityBuffer hold(final int slot, final ScopedDensityBuffer buffer) {
        ScopedDensityBuffer old = this.buffers[slot];
        this.buffers[slot] = buffer;
        this.values[slot] = buffer.values;
        if (old != null) {
            old.close();
        }

        return buffer;
    }

    @Override
    public void close() {
        for (ScopedDensityBuffer buffer : this.buffers) {
            if (buffer != null) {
                buffer.close();
            }
        }
    }
}
