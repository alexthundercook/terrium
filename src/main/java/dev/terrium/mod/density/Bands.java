package dev.terrium.mod.density;

import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import net.minecraft.world.level.levelgen.densityfunction.CachingDensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;

/**
 * Level bands: inside an {@link EdgeCache} corner sample, an operator whose other side is unread
 * on some whole Y levels of its volume evaluates that side only on the contiguous level extent
 * that reads it (one sub-volume call).
 *
 * <ul>
 *   <li>{@code LerpFunction$ConstFirstSampler}: {@code second} is unread where alpha == 0.</li>
 *   <li>{@code RangeChoiceFunction$Sampler}: {@code whenOutOfRange} is unread where every element
 *   of the level selects the in-range branch.</li>
 * </ul>
 *
 * <p><b>Extent independence.</b> A side is banded only if {@link #exact} proves its subtree
 * gives, on a Y sub-extent of its volume, bit-identical values on those levels and reaches the
 * same caches with the transformed sub-extent: element-wise nodes, noises, gradients, constants,
 * X/Z slices of such trees, caches whose input is such a tree, and Y slices with any input (a Y
 * slice evaluates its input over a volume that does not depend on the outer Y extent). Splines,
 * interpolation, context-bound and unknown samplers are rejected, so which caches are reached does
 * not depend on the data of the skipped levels.
 *
 * <p><b>Cache cells.</b> Caches reached inside a band hold entries over the band's sub-volume in
 * the corner sample's private store; the cell rebuild then gives such a cache a cell over the
 * levels every part of the corner volume has, and records the full volume vanilla's cell would
 * hold (see {@link BandContext}). Any later access to such a cell first completes it to exactly
 * vanilla's (volume, values), without touching any other cell's state.
 */
public final class Bands {
    private static final String P = "net.minecraft.world.level.levelgen.densityfunction.";

    /** Element-wise nodes (every DensitySampler component, and array of them, is evaluated over the same volume). */
    private static final Set<String> ELEMENTWISE = Set.of(
        P + "op.BinaryFunction$AddSampler",
        P + "op.BinaryFunction$ConstAddSampler",
        P + "op.BinaryFunction$ConstDivSampler",
        P + "op.BinaryFunction$ConstMaxSampler",
        P + "op.BinaryFunction$ConstMinSampler",
        P + "op.BinaryFunction$ConstMulSampler",
        P + "op.BinaryFunction$ConstSubSampler",
        P + "op.BinaryFunction$DivSampler",
        P + "op.BinaryFunction$MaxSampler",
        P + "op.BinaryFunction$MinSampler",
        P + "op.BinaryFunction$MulSampler",
        P + "op.BinaryFunction$SubSampler",
        P + "op.UnaryFunction$AbsSampler",
        P + "op.UnaryFunction$CubeSampler",
        P + "op.UnaryFunction$LeakyReLUSampler",
        P + "op.UnaryFunction$LogSampler",
        P + "op.UnaryFunction$NegateSampler",
        P + "op.UnaryFunction$ReciprocalSampler",
        P + "op.UnaryFunction$SignSampler",
        P + "op.UnaryFunction$SqrtSampler",
        P + "op.UnaryFunction$SquareSampler",
        P + "op.UnaryFunction$SqueezeSampler",
        P + "op.ClampFunction$Sampler",
        P + "op.RangeChoiceFunction$ConstSampler",
        P + "op.RangeChoiceFunction$Sampler",
        P + "op.LerpFunction$Sampler",
        P + "op.LerpFunction$ConstFirstSampler",
        P + "op.LerpFunction$ConstSecondSampler",
        P + "op.IntervalSelectFunction$Sampler",
        P + "op.IntervalSelectFunction$SingleThresholdSampler",
        P + "op.BlendDensityFunction$Sampler",
        P + "generator.NoiseFunction$Sampler",
        P + "generator.NoiseFunction$ShiftedXyzSampler",
        P + "generator.NoiseFunction$ShiftedXzSampler",
        P + "generator.GradientFunction$ClampedSampler",
        P + "generator.GradientFunction$RepeatSampler",
        P + "generator.GradientFunction$MirroredRepeatSampler",
        P + "generator.ConstantFunction$Sampler",
        P + "op.SliceFunction$XSampler",
        P + "op.SliceFunction$ZSampler",
        P + "op.SliceFunction$XzSampler"
    );
    private static final String SLICE_Y = P + "op.SliceFunction$YSampler";

    private static final ClassValue<Method[]> COMPONENTS = new ClassValue<>() {
        @Override
        protected Method[] computeValue(final Class<?> type) {
            if (!type.isRecord()) {
                return null;
            }

            List<Method> out = new ArrayList<>();
            for (RecordComponent component : type.getRecordComponents()) {
                Class<?> t = component.getType();
                if (DensitySampler.class.isAssignableFrom(t) || t.isArray() && DensitySampler.class.isAssignableFrom(t.getComponentType())) {
                    Method accessor = component.getAccessor();
                    accessor.setAccessible(true);
                    out.add(accessor);
                }
            }

            return out.toArray(new Method[0]);
        }
    };

    /** Development counters ({@link EdgeCache#STATS}). */
    static final int B_LERP = 0, B_LERP_LEVELS = 1, B_LERP_SKIP = 2, B_RC = 3, B_RC_LEVELS = 4, B_RC_SKIP = 5, B_COMPLETE = 6, B_PARTIAL = 7, B_CELLS = 8;
    static final int B_RC_IN = 9;
    private static final java.util.concurrent.atomic.LongAdder[] COUNTERS = new java.util.concurrent.atomic.LongAdder[12];
    private static final String[] NAMES = {
        "lerpCalls", "lerpLevels", "lerpSkipped", "rcCalls", "rcLevels", "rcSkipped", "completions", "partialCells", "cells", "rcInCalls", "rcInLevels", "rcInSkipped"
    };

    static {
        for (int i = 0; i < COUNTERS.length; i++) {
            COUNTERS[i] = new java.util.concurrent.atomic.LongAdder();
        }
    }

    public static void count(final int c, final long n) {
        if (EdgeCache.STATS) {
            COUNTERS[c].add(n);
        }
    }

    static void append(final StringBuilder b) {
        for (int i = 0; i < COUNTERS.length; i++) {
            b.append(' ').append(NAMES[i]).append('=').append(COUNTERS[i].sum());
        }
    }

    private Bands() {
    }

    /** Whether {@code sampler}'s subtree may be evaluated on a Y sub-extent (see class comment); false on any failure. */
    public static boolean exact(final DensitySampler sampler) {
        try {
            return exact(sampler, new IdentityHashMap<>());
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean exact(final Object sampler, final IdentityHashMap<Object, Boolean> memo) throws ReflectiveOperationException {
        if (sampler == null) {
            return false;
        }

        Boolean known = memo.get(sampler);
        if (known != null) {
            return known;
        }

        memo.put(sampler, Boolean.FALSE);
        boolean result = exactUncached(sampler, memo);
        memo.put(sampler, result);
        return result;
    }

    private static boolean exactUncached(final Object sampler, final IdentityHashMap<Object, Boolean> memo) throws ReflectiveOperationException {
        if (sampler instanceof FusedTail fused) {
            return exact(fused.original(), memo);
        }

        if (sampler instanceof CachingDensitySampler caching) {
            return exact(caching.input(), memo);
        }

        String name = sampler.getClass().getName();
        if (SLICE_Y.equals(name)) {
            return true;
        }

        if (!ELEMENTWISE.contains(name)) {
            return false;
        }

        Method[] components = COMPONENTS.get(sampler.getClass());
        if (components == null) {
            return false;
        }

        for (Method component : components) {
            Object value = component.invoke(sampler);
            if (value instanceof Object[] array) {
                for (Object child : array) {
                    if (!exact(child, memo)) {
                        return false;
                    }
                }
            } else if (!exact(value, memo)) {
                return false;
            }
        }

        return true;
    }

    /** {@code volume} restricted to its levels {@code y0 .. y0 + rows - 1}. */
    public static DensityVolume levels(final DensityVolume volume, final int y0, final int rows) {
        return new DensityVolume(
            volume.sizeX(), rows, volume.sizeZ(), volume.minBlockX(), volume.blockY(y0), volume.minBlockZ(),
            volume.stepBlockX(), volume.stepBlockY(), volume.stepBlockZ()
        );
    }

    /** Same columns and steps, and {@code inner}'s levels are a subset of {@code outer}'s. */
    static boolean levelsWithin(final DensityVolume inner, final DensityVolume outer) {
        if (inner.sizeX() != outer.sizeX() || inner.sizeZ() != outer.sizeZ()
            || inner.minBlockX() != outer.minBlockX() || inner.minBlockZ() != outer.minBlockZ()
            || inner.stepBlockX() != outer.stepBlockX() || inner.stepBlockY() != outer.stepBlockY() || inner.stepBlockZ() != outer.stepBlockZ()) {
            return false;
        }

        int step = outer.stepBlockY();
        int d = inner.minBlockY() - outer.minBlockY();
        if (d < 0 || step <= 0 || d % step != 0) {
            return false;
        }

        return d / step + inner.sizeY() <= outer.sizeY();
    }

    /**
     * Copies every column of {@code src} (over {@code from}) that is also a column of {@code to}, on the levels
     * both have, into {@code dst} (over {@code to}). Steps must match and levels be aligned.
     */
    static void copyColumns(final float[] src, final DensityVolume from, final float[] dst, final DensityVolume to) {
        int step = to.stepBlockY();
        int lo = Math.max(from.minBlockY(), to.minBlockY());
        int hi = Math.min(from.blockY(from.sizeY() - 1), to.blockY(to.sizeY() - 1));
        if (hi < lo) {
            return;
        }

        int rows = (hi - lo) / step + 1;
        int fy = (lo - from.minBlockY()) / step;
        int ty = (lo - to.minBlockY()) / step;
        for (int iz = 0; iz < from.sizeZ(); iz++) {
            int dz = from.blockZ(iz) - to.minBlockZ();
            int tz = dz / to.stepBlockZ();
            if (dz < 0 || tz >= to.sizeZ()) {
                continue;
            }

            for (int ix = 0; ix < from.sizeX(); ix++) {
                int dx = from.blockX(ix) - to.minBlockX();
                int tx = dx / to.stepBlockX();
                if (dx < 0 || tx >= to.sizeX()) {
                    continue;
                }

                System.arraycopy(src, from.indexUnchecked(ix, fy, iz), dst, to.indexUnchecked(tx, ty, tz), rows);
            }
        }
    }
}
