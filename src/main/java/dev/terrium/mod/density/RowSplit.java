package dev.terrium.mod.density;

import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.slf4j.LoggerFactory;

/**
 * Volume path of a root {@code range_choice} (inside a {@link FusedTail}) whose out-of-range
 * branch is evaluated only on the Y rows that select it.
 *
 * <p>Vanilla's {@code RangeChoiceFunction$Sampler.sampleVolume} evaluates whenInRange into the
 * output, then the selector, then whenOutOfRange over the whole volume, and copies an
 * out-of-range element wherever the selector is outside {@code [min, max)}. Here whenInRange
 * and the selector run exactly as in vanilla, in that order. The out branch is then evaluated
 * on sub-volumes (same X/Z extent) covering every row that holds an out-of-range element, one
 * call per run of such rows; elements of other rows are never read by vanilla.
 *
 * <p>Exactness. A tree qualifies only if its out branch reaches no cache and has no other
 * state ({@link YSlab#cachelessAlignment}): skipping it has no side effect. Its element values
 * on a run are those of a whole-volume evaluation when the run covers whole cells of every
 * interpolator: it starts at a multiple of the interpolators' Y cell size in absolute block Y,
 * or at the volume's bottom (interpolation chains start there in vanilla too), and ends one
 * row below such a multiple, or at the volume's top, so that vanilla's
 * {@code InterpolatedFunction$Sampler.sampleWithBlockStep} on the run builds the same upper
 * corner level for its top cell as on the whole volume. A run ending on a cell's bottom row
 * would get one level fewer and interpolate that row against its own lower corner:
 * {@code v0 + (v0 - v0) * inv * 0} instead of {@code v0 + (v1 - v0) * inv * 0}, which differ
 * for an infinite or NaN {@code v1} (NaN) and for {@code v0 = -0.0} ({@code +0.0}). A one-row
 * run starting on a cell boundary would take vanilla's aligned pass-through when the X/Z cell
 * size is 1 (the input's raw value where the whole volume interpolates); with the top widened
 * that happens only at the volume's top, and such a run takes the cell below too. Runs are
 * widened to these bounds; the rows added select whenInRange (runs are separated by at least
 * one cell of such rows), so widened runs never overlap. The rule is structural (any datapack
 * tree with this shape), never tied to particular data.
 */
public final class RowSplit {
    static final boolean STATS = false;
    private static final LongAdder S_CALLS = new LongAdder();
    private static final LongAdder S_ROWS = new LongAdder();
    private static final LongAdder S_NEED = new LongAdder();
    private static final LongAdder S_EVAL = new LongAdder();
    private static final LongAdder S_RUNS = new LongAdder();
    private static final LongAdder S_FULL = new LongAdder();

    private static final String RANGE_CHOICE = "net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction$Sampler";

    private final DensitySampler input;
    private final float minInclusive;
    private final float maxExclusive;
    private final DensitySampler whenInRange;
    /** whenOutOfRange, fused when it is fusible on its own. */
    private final DensitySampler whenOutOfRange;
    private final int align;

    private RowSplit(final DensitySampler input, final float minInclusive, final float maxExclusive, final DensitySampler whenInRange, final DensitySampler whenOutOfRange, final int align) {
        this.input = input;
        this.minInclusive = minInclusive;
        this.maxExclusive = maxExclusive;
        this.whenInRange = whenInRange;
        this.whenOutOfRange = whenOutOfRange;
        this.align = align;
    }

    /** A row split for {@code root} if it is a range choice of the qualifying shape, else null. */
    static RowSplit of(final DensitySampler root) {
        try {
            if (root == null || !RANGE_CHOICE.equals(root.getClass().getName())) {
                return null;
            }

            RecordComponent[] components = root.getClass().getRecordComponents();
            if (components == null || components.length != 5) {
                return null;
            }

            Object[] values = new Object[5];
            String[] names = {"input", "minInclusive", "maxExclusive", "whenInRange", "whenOutOfRange"};
            for (int i = 0; i < 5; i++) {
                if (!names[i].equals(components[i].getName())) {
                    return null;
                }

                Method accessor = components[i].getAccessor();
                accessor.setAccessible(true);
                values[i] = accessor.invoke(root);
            }

            DensitySampler whenOut = (DensitySampler)values[4];
            int align = YSlab.cachelessAlignment(whenOut);
            if (align < 2) {
                return null; // no interpolator (or not qualifying): no worthwhile out branch
            }

            return new RowSplit(
                (DensitySampler)values[0], (Float)values[1], (Float)values[2], (DensitySampler)values[3], FusedTail.wrap(whenOut), align
            );
        } catch (Throwable t) {
            return null;
        }
    }

    /** The volume path; {@code volume} is block-step. */
    void sampleVolume(final SamplerContext context, final DensityBuffer outputBuffer, final DensityVolume volume) {
        this.whenInRange.sampleVolume(context, outputBuffer, volume);

        try (ScopedDensityBuffer inputBuffer = context.acquireBuffer(volume)) {
            this.input.sampleVolume(context, inputBuffer, volume);

            final int sizeY = volume.sizeY();
            final int columns = volume.sizeX() * volume.sizeZ();
            final float[] in = inputBuffer.values;
            final float min = this.minInclusive;
            final float max = this.maxExclusive;
            final boolean[] need = new boolean[sizeY];
            for (int c = 0, base = 0; c < columns; c++, base += sizeY) {
                for (int y = 0; y < sizeY; y++) {
                    float v = in[base + y];
                    if (!(v >= min) || !(v < max)) {
                        need[y] = true;
                    }
                }
            }

            final int align = this.align;
            final int minY = volume.minBlockY();
            int evaluated = 0;
            int runs = 0;
            int needed = 0;
            int y = 0;
            while (y < sizeY) {
                if (!need[y]) {
                    y++;
                    continue;
                }

                int lo = Math.max(0, Math.floorDiv(minY + y, align) * align - minY);
                int hi = y;
                // a run of needed rows; gaps shorter than a cell are bridged (one call)
                while (hi < sizeY) {
                    if (need[hi]) {
                        needed++;
                        hi++;
                        continue;
                    }

                    int next = hi;
                    while (next < sizeY && !need[next]) {
                        next++;
                    }

                    if (next < sizeY && next - hi < align) {
                        hi = next;
                        continue;
                    }

                    break;
                }

                // the top widened to the end of its cell, or to the volume's top; a single row at
                // the volume's top takes the cell below too
                hi = Math.min(sizeY, Math.floorDiv(minY + hi + align - 1, align) * align - minY);
                if (hi - lo == 1 && hi == sizeY && sizeY > 1) {
                    lo = Math.max(0, lo - align);
                }

                runs++;
                evaluated += hi - lo;
                this.sampleRun(context, outputBuffer, volume, in, lo, hi);
                y = hi;
            }

            if (STATS) {
                stat(sizeY, needed, evaluated, runs);
            }
        }
    }

    private void sampleRun(final SamplerContext context, final DensityBuffer outputBuffer, final DensityVolume volume, final float[] in, final int lo, final int hi) {
        final int sizeY = volume.sizeY();
        final int rows = hi - lo;
        final DensityVolume sub = rows == sizeY ? volume : new DensityVolume(
            volume.sizeX(), rows, volume.sizeZ(), volume.minBlockX(), volume.blockY(lo), volume.minBlockZ(), 1, 1, 1
        );
        try (ScopedDensityBuffer temp = context.acquireBuffer(sub)) {
            this.whenOutOfRange.sampleVolume(context, temp, sub);
            final float[] src = temp.values;
            final float[] dst = outputBuffer.values;
            final float min = this.minInclusive;
            final float max = this.maxExclusive;
            final int columns = volume.sizeX() * volume.sizeZ();
            for (int c = 0, srcBase = 0, dstBase = lo; c < columns; c++, srcBase += rows, dstBase += sizeY) {
                for (int r = 0; r < rows; r++) {
                    float v = in[dstBase + r];
                    if (!(v >= min) || !(v < max)) {
                        dst[dstBase + r] = src[srcBase + r];
                    }
                }
            }
        }
    }

    private static void stat(final int sizeY, final int needed, final int evaluated, final int runs) {
        S_CALLS.increment();
        S_ROWS.add(sizeY);
        S_NEED.add(needed);
        S_EVAL.add(evaluated);
        S_RUNS.add(runs);
        if (evaluated == sizeY) {
            S_FULL.increment();
        }

        if ((S_CALLS.sum() & 0x3FF) == 0) {
            LoggerFactory.getLogger("terrium-stats").info(
                "row-split: calls={} rows={} needRows={} evalRows={} runs={} fullCalls={}",
                S_CALLS.sum(), S_ROWS.sum(), S_NEED.sum(), S_EVAL.sum(), S_RUNS.sum(), S_FULL.sum()
            );
        }
    }
}
