package dev.terrium.mod.density;

import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.IdentityHashMap;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.densityfunction.CachingDensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction;

/**
 * Interval bound of a density sampler over a block-step volume, used to prove that a whole
 * volume evaluates to one constant (an ore-vein band with no vein in the chunk).
 *
 * <p>A {@link Node} tree is compiled once per sampler; {@link #constantOver} then returns the
 * float every element of the volume's evaluation equals, or NaN for "unknown". Each node gives
 * an inclusion {@code [lo, hi]} of the values its sampler produces on the volume's rows
 * {@code y0..y1} (absolute block Y), computed with the same float operation as the sampler on
 * the endpoints (round-to-nearest is monotone, so no widening is needed):
 * <ul>
 * <li>constants: {@code [v, v]};
 * <li>pure Y-only subtrees ({@link YSlab.Info#yOnly}): evaluated exactly on a 1-column volume
 *     of the rows (element-wise, so each row's value is the row's value in any volume);
 * <li>{@code interpolated} over a pure input at block step: the input is sampled once on the
 *     cell-corner volume vanilla's {@code sampleWithBlockStep} builds for the volume (memoized
 *     per context, volume and sampler); the rows' cells use corner levels
 *     {@code floorDiv(y0, cs) .. min(floorDiv(y1, cs) + 1, top)} relative to that volume;
 *     result {@code [min - m, max + m]} with the rounding margin {@code m} (see {@link #margin}),
 *     unknown when a corner's magnitude exceeds {@link #MAX_CORNER} (the steps could overflow);
 * <li>add, constant add/mul/sub, negate: the float operation on the endpoints (monotone also
 *     where it overflows to an infinity; an element is NaN only from opposite infinities, which
 *     make the interval NaN, so unknown, or {@code [-inf, +inf]}, on which no range choice
 *     decides a branch);
 * <li>caches: their input (the cell is not touched);
 * <li>{@code range_choice} with a Y-only selector: the selector per row, each branch over the
 *     hull of its own rows; otherwise branches first (equal single values decide without the
 *     selector), then the selector's interval;
 * <li>anything else, and any NaN: unknown.
 * </ul>
 * Sampling the corner volume has no side effect: the input is pure (no cache, no context state).
 */
public final class VeinBound {
    private static final String P = "net.minecraft.world.level.levelgen.densityfunction.";
    private static final String RANGE_CHOICE = P + "op.RangeChoiceFunction$Sampler";
    private static final String RANGE_CONST = P + "op.RangeChoiceFunction$ConstSampler";
    private static final String INTERPOLATED = P + "op.InterpolatedFunction$Sampler";

    private VeinBound() {
    }

    /** Evaluation state of one bound query. */
    static final class Eval {
        final SamplerContext context;
        final DensityVolume volume;
        float lo;
        float hi;

        Eval(final SamplerContext context, final DensityVolume volume) {
            this.context = context;
            this.volume = volume;
        }

        boolean set(final float lo, final float hi) {
            if (Float.isNaN(lo) || Float.isNaN(hi) || lo > hi) {
                return false;
            }

            this.lo = lo;
            this.hi = hi;
            return true;
        }
    }

    /** A compiled bound node. {@code bound} sets {@code e.lo/e.hi}, or returns false for unknown. */
    public abstract static class Node {
        abstract boolean bound(Eval e, int y0, int y1);
    }

    private static final Node UNKNOWN = new Node() {
        @Override
        boolean bound(final Eval e, final int y0, final int y1) {
            return false;
        }
    };

    /** True for a usable constant: one float (same bits at both ends), not NaN, not a zero of unknown sign. */
    static boolean single(final float lo, final float hi) {
        return Float.floatToRawIntBits(lo) == Float.floatToRawIntBits(hi) && !Float.isNaN(lo) && lo != 0.0F;
    }

    /**
     * The float every element of {@code node}'s evaluation over {@code volume} equals, or NaN.
     * Requires a block-step volume.
     */
    public static float constantOver(final Node node, final SamplerContext context, final DensityVolume volume) {
        if (node == null || volume.stepBlockX() != 1 || volume.stepBlockY() != 1 || volume.stepBlockZ() != 1 || volume.sizeY() < 1) {
            return Float.NaN;
        }

        Eval e = new Eval(context, volume);
        if (!node.bound(e, volume.minBlockY(), volume.maxBlockY())) {
            return Float.NaN;
        }

        return single(e.lo, e.hi) ? e.lo : Float.NaN;
    }

    /** Compiles the bound plan of a sampler tree; never throws (unknown parts give up). */
    public static Node compile(final DensitySampler sampler) {
        try {
            return new Compiler().node(sampler, 0);
        } catch (Throwable t) {
            return UNKNOWN;
        }
    }

    private static final class Compiler {
        final IdentityHashMap<DensitySampler, Node> memo = new IdentityHashMap<>();
        final IdentityHashMap<DensitySampler, YSlab.Info> infos = new IdentityHashMap<>();

        Node node(final DensitySampler sampler, final int depth) throws ReflectiveOperationException {
            if (sampler == null || depth > 64) {
                return UNKNOWN;
            }

            Node cached = this.memo.get(sampler);
            if (cached != null) {
                return cached;
            }

            Node node = this.build(sampler, depth);
            this.memo.put(sampler, node);
            return node;
        }

        private Node build(final DensitySampler sampler, final int depth) throws ReflectiveOperationException {
            if (sampler instanceof FusedTail fused) {
                return this.node(fused.original(), depth + 1);
            }

            if (sampler instanceof ConstantFunction.Sampler c) {
                float v = c.value();
                return new Node() {
                    @Override
                    boolean bound(final Eval e, final int y0, final int y1) {
                        return e.set(v, v);
                    }
                };
            }

            if (sampler instanceof CachingDensitySampler caching) {
                return this.node(caching.input(), depth + 1);
            }

            YSlab.Info info = YSlab.analyzeWith(sampler, this.infos);
            if (info.yOnly) {
                return new ColumnNode(sampler);
            }

            if (sampler instanceof BinaryFunction.AddSampler add) {
                Node l = this.node(add.left(), depth + 1);
                Node r = this.node(add.right(), depth + 1);
                return new Node() {
                    @Override
                    boolean bound(final Eval e, final int y0, final int y1) {
                        if (!l.bound(e, y0, y1)) {
                            return false;
                        }

                        float llo = e.lo;
                        float lhi = e.hi;
                        if (!r.bound(e, y0, y1)) {
                            return false;
                        }

                        return e.set(llo + e.lo, lhi + e.hi);
                    }
                };
            }

            if (sampler instanceof BinaryFunction.ConstAddSampler add) {
                Node l = this.node(add.left(), depth + 1);
                float c = add.right();
                return new Node() {
                    @Override
                    boolean bound(final Eval e, final int y0, final int y1) {
                        return l.bound(e, y0, y1) && e.set(e.lo + c, e.hi + c);
                    }
                };
            }

            if (sampler instanceof BinaryFunction.ConstMulSampler mul) {
                Node l = this.node(mul.left(), depth + 1);
                float c = mul.right();
                if (!(c > 0.0F)) {
                    return UNKNOWN;
                }

                return new Node() {
                    @Override
                    boolean bound(final Eval e, final int y0, final int y1) {
                        return l.bound(e, y0, y1) && e.set(e.lo * c, e.hi * c);
                    }
                };
            }

            if (sampler instanceof BinaryFunction.ConstSubSampler sub) {
                float c = sub.left();
                Node r = this.node(sub.right(), depth + 1);
                return new Node() {
                    @Override
                    boolean bound(final Eval e, final int y0, final int y1) {
                        return r.bound(e, y0, y1) && e.set(c - e.hi, c - e.lo);
                    }
                };
            }

            if (sampler instanceof UnaryFunction.NegateSampler neg) {
                Node in = this.node(neg.input(), depth + 1);
                return new Node() {
                    @Override
                    boolean bound(final Eval e, final int y0, final int y1) {
                        return in.bound(e, y0, y1) && e.set(-e.hi, -e.lo);
                    }
                };
            }

            String name = sampler.getClass().getName();
            if (INTERPOLATED.equals(name)) {
                RecordComponent[] components = sampler.getClass().getRecordComponents();
                // (input, cellSizeXz, cellSizeY, cellSizeXzInv, cellSizeYInv)
                if (components == null || components.length != 5 || !"input".equals(components[0].getName())
                    || !"cellSizeXz".equals(components[1].getName()) || !"cellSizeY".equals(components[2].getName())) {
                    return UNKNOWN;
                }

                DensitySampler input = (DensitySampler)accessor(components[0]).invoke(sampler);
                int cellSizeXz = (Integer)accessor(components[1]).invoke(sampler);
                int cellSizeY = (Integer)accessor(components[2]).invoke(sampler);
                if (!YSlab.analyzeWith(input, this.infos).pure || cellSizeXz < 1 || cellSizeY < 1 || cellSizeXz > 64 || cellSizeY > 64) {
                    return UNKNOWN;
                }

                return new InterpNode(sampler, input, cellSizeXz, cellSizeY);
            }

            if (RANGE_CONST.equals(name)) {
                RecordComponent[] components = sampler.getClass().getRecordComponents();
                // (input, minInclusive, maxExclusive, whenInRange, whenOutOfRange)
                if (components == null || components.length != 5 || !"input".equals(components[0].getName())
                    || !"minInclusive".equals(components[1].getName()) || !"maxExclusive".equals(components[2].getName())
                    || !"whenInRange".equals(components[3].getName()) || !"whenOutOfRange".equals(components[4].getName())) {
                    return UNKNOWN;
                }

                Node in = this.node((DensitySampler)accessor(components[0]).invoke(sampler), depth + 1);
                float min = (Float)accessor(components[1]).invoke(sampler);
                float max = (Float)accessor(components[2]).invoke(sampler);
                float whenIn = (Float)accessor(components[3]).invoke(sampler);
                float whenOut = (Float)accessor(components[4]).invoke(sampler);
                return new Node() {
                    @Override
                    boolean bound(final Eval e, final int y0, final int y1) {
                        if (!in.bound(e, y0, y1)) {
                            return false;
                        }

                        int choice = choice(e.lo, e.hi, min, max);
                        if (choice == 1) {
                            return e.set(whenIn, whenIn);
                        } else if (choice == 2) {
                            return e.set(whenOut, whenOut);
                        }

                        return e.set(Math.min(whenIn, whenOut), Math.max(whenIn, whenOut));
                    }
                };
            }

            if (RANGE_CHOICE.equals(name)) {
                RecordComponent[] components = sampler.getClass().getRecordComponents();
                // (input, minInclusive, maxExclusive, whenInRange, whenOutOfRange)
                if (components == null || components.length != 5 || !"input".equals(components[0].getName())
                    || !"minInclusive".equals(components[1].getName()) || !"maxExclusive".equals(components[2].getName())
                    || !"whenInRange".equals(components[3].getName()) || !"whenOutOfRange".equals(components[4].getName())) {
                    return UNKNOWN;
                }

                DensitySampler input = (DensitySampler)accessor(components[0]).invoke(sampler);
                float min = (Float)accessor(components[1]).invoke(sampler);
                float max = (Float)accessor(components[2]).invoke(sampler);
                Node whenIn = this.node((DensitySampler)accessor(components[3]).invoke(sampler), depth + 1);
                Node whenOut = this.node((DensitySampler)accessor(components[4]).invoke(sampler), depth + 1);
                if (YSlab.analyzeWith(input, this.infos).yOnly) {
                    return new RangeYNode(input, min, max, whenIn, whenOut);
                }

                return new RangeNode(this.node(input, depth + 1), min, max, whenIn, whenOut);
            }

            return UNKNOWN;
        }
    }

    private static Method accessor(final RecordComponent component) {
        Method method = component.getAccessor();
        method.setAccessible(true);
        return method;
    }

    /** 1: every value in [lo, hi] is in [min, max); 2: every value is out; 0: either. */
    static int choice(final float lo, final float hi, final float min, final float max) {
        if (lo >= min && hi < max) {
            return 1;
        }

        if (hi < min || lo >= max) {
            return 2;
        }

        return 0;
    }

    /** Samples a pure Y-only sampler on a column of the rows {@code y0..y1}. */
    static ScopedDensityBuffer column(final Eval e, final DensitySampler sampler, final int y0, final int y1) {
        DensityVolume v = e.volume;
        DensityVolume column = new DensityVolume(1, y1 - y0 + 1, 1, v.minBlockX(), y0, v.minBlockZ(), 1, 1, 1);
        ScopedDensityBuffer buffer = e.context.acquireBuffer(column);
        sampler.sampleVolume(e.context, buffer, column);
        return buffer;
    }

    private static final class ColumnNode extends Node {
        private final DensitySampler sampler;

        ColumnNode(final DensitySampler sampler) {
            this.sampler = sampler;
        }

        /** Pure Y-only values depend on the rows alone: memo of {lo, hi} (NaN: unknown) per row range. */
        private final java.util.concurrent.ConcurrentHashMap<Long, float[]> memo = new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        boolean bound(final Eval e, final int y0, final int y1) {
            Long key = ((long)y0 << 32) | (y1 & 0xFFFFFFFFL);
            float[] known = this.memo.get(key);
            if (known == null) {
                known = this.compute(e, y0, y1);
                if (this.memo.size() > 1024) {
                    this.memo.clear();
                }

                this.memo.put(key, known);
            }

            return e.set(known[0], known[1]);
        }

        private float[] compute(final Eval e, final int y0, final int y1) {
            float lo = Float.POSITIVE_INFINITY;
            float hi = Float.NEGATIVE_INFINITY;
            try (ScopedDensityBuffer buffer = column(e, this.sampler, y0, y1)) {
                for (int i = 0, n = y1 - y0 + 1; i < n; i++) {
                    float value = buffer.get(i);
                    if (Float.isNaN(value)) {
                        return new float[]{Float.NaN, Float.NaN};
                    }

                    lo = Math.min(lo, value);
                    hi = Math.max(hi, value);
                }
            }

            return new float[]{lo, hi};
        }
    }

    /** {@code range_choice} with a pure Y-only selector: per row, each branch over its own rows. */
    private static final class RangeYNode extends Node {
        private final DensitySampler selector;
        private final float min;
        private final float max;
        private final Node whenIn;
        private final Node whenOut;

        RangeYNode(final DensitySampler selector, final float min, final float max, final Node whenIn, final Node whenOut) {
            this.selector = selector;
            this.min = min;
            this.max = max;
            this.whenIn = whenIn;
            this.whenOut = whenOut;
        }

        /** The selector is pure and Y-only: memo of {inLo, inHi, outLo, outHi} per row range. */
        private final java.util.concurrent.ConcurrentHashMap<Long, int[]> memo = new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        boolean bound(final Eval e, final int y0, final int y1) {
            Long key = ((long)y0 << 32) | (y1 & 0xFFFFFFFFL);
            int[] split = this.memo.get(key);
            if (split == null) {
                split = this.split(e, y0, y1);
                if (this.memo.size() > 1024) {
                    this.memo.clear();
                }

                this.memo.put(key, split);
            }

            return this.bound(e, split[0], split[1], split[2], split[3]);
        }

        private int[] split(final Eval e, final int y0, final int y1) {
            int inLo = Integer.MAX_VALUE;
            int inHi = Integer.MIN_VALUE;
            int outLo = Integer.MAX_VALUE;
            int outHi = Integer.MIN_VALUE;
            try (ScopedDensityBuffer buffer = column(e, this.selector, y0, y1)) {
                for (int y = y0; y <= y1; y++) {
                    float value = buffer.get(y - y0);
                    // vanilla: !(v >= min) || !(v < max) takes the out branch (NaN too)
                    if (value >= this.min && value < this.max) {
                        inLo = Math.min(inLo, y);
                        inHi = Math.max(inHi, y);
                    } else {
                        outLo = Math.min(outLo, y);
                        outHi = Math.max(outHi, y);
                    }
                }
            }

            return new int[]{inLo, inHi, outLo, outHi};
        }

        private boolean bound(final Eval e, final int inLo, final int inHi, final int outLo, final int outHi) {
            float lo = Float.POSITIVE_INFINITY;
            float hi = Float.NEGATIVE_INFINITY;
            if (inLo <= inHi) {
                if (!this.whenIn.bound(e, inLo, inHi)) {
                    return false;
                }

                lo = e.lo;
                hi = e.hi;
            }

            if (outLo <= outHi) {
                if (!this.whenOut.bound(e, outLo, outHi)) {
                    return false;
                }

                if (inLo <= inHi && !(single(lo, hi) && single(e.lo, e.hi) && Float.floatToRawIntBits(lo) == Float.floatToRawIntBits(e.lo))) {
                    return e.set(Math.min(lo, e.lo), Math.max(hi, e.hi));
                }

                return true;
            }

            return e.set(lo, hi);
        }
    }

    /** {@code range_choice}: branches first, then the selector's interval. */
    private static final class RangeNode extends Node {
        private final Node selector;
        private final float min;
        private final float max;
        private final Node whenIn;
        private final Node whenOut;

        RangeNode(final Node selector, final float min, final float max, final Node whenIn, final Node whenOut) {
            this.selector = selector;
            this.min = min;
            this.max = max;
            this.whenIn = whenIn;
            this.whenOut = whenOut;
        }

        @Override
        boolean bound(final Eval e, final int y0, final int y1) {
            boolean inKnown = this.whenIn.bound(e, y0, y1);
            float inLo = e.lo;
            float inHi = e.hi;
            boolean outKnown = this.whenOut.bound(e, y0, y1);
            float outLo = e.lo;
            float outHi = e.hi;
            if (inKnown && outKnown && single(inLo, inHi) && single(outLo, outHi) && Float.floatToRawIntBits(inLo) == Float.floatToRawIntBits(outLo)) {
                return e.set(inLo, inHi);
            }

            if (!this.selector.bound(e, y0, y1)) {
                return false;
            }

            int choice = choice(e.lo, e.hi, this.min, this.max);
            if (choice == 1) {
                return inKnown && e.set(inLo, inHi);
            } else if (choice == 2) {
                return outKnown && e.set(outLo, outHi);
            }

            return inKnown && outKnown && e.set(Math.min(inLo, outLo), Math.max(inHi, outHi));
        }
    }

    /**
     * The rounding margin of block-step interpolation inside a hull of corners whose largest
     * magnitude is {@code maxAbs}. Each output is {@code value = v_0_ + valueStep * y0} then
     * {@code value += valueStep} at most {@code cellSizeY - 1} times, with
     * {@code v_0_, v_1_} two levels of {@code Mth.lerp(a, x, y) = x + a * (y - x)} on corners in
     * {@code [min, max]}, and {@code valueStep = (v_1_ - v_0_) * cellSizeYInv}. Every operand stays
     * within {@code 2 * maxAbs} in magnitude and finite ({@code maxAbs <= }{@link #MAX_CORNER}),
     * every operation rounds by at most half an ulp of that, and there are at most 3 operations
     * per lerp, 3 lerps on any path, 3 for the step and {@code 2 + (cellSizeY - 1)} for the
     * chain: under {@code 2 * (12 + cellSizeY)} ulps of {@code maxAbs} for
     * {@code cellSizeY <= 64} including the first-order growth of each error through later
     * operations. {@code max(1e-4, 4 * (12 + cellSizeY) * ulp(maxAbs))} is twice that.
     */
    static float margin(final float maxAbs, final int cellSizeY) {
        return Math.max(1.0E-4F, 4.0F * (12 + cellSizeY) * Math.ulp(maxAbs));
    }

    /**
     * The largest corner magnitude {@link InterpNode} bounds. Vanilla's block-step interpolation
     * computes, on corners of magnitude at most {@code maxAbs}: in each {@code Mth.lerp}, a
     * difference {@code y - x} and a product {@code a * (y - x)} with {@code 0 <= a < 1}, both at
     * most {@code 2 * maxAbs}, and a sum back inside the corners' hull; then
     * {@code v_1_ - v_0_}, {@code valueStep} ({@code cellSizeYInv <= 1}) and
     * {@code valueStep * y0} ({@code y0 < cellSizeY}), each at most {@code 2 * maxAbs}; then
     * {@code value} and each {@code value += valueStep}, inside the hull widened by
     * {@link #margin}. Each bound holds up to a few roundings (factors {@code 1 + 2^-24}). With
     * {@code maxAbs <= 2^125} every intermediate stays under {@code 2^127}, below the float
     * overflow threshold (just under {@code 2^128}): no step is infinite and no element is NaN.
     * Above it two corners of one cell with opposite signs can make {@code y - x} infinite and
     * the element NaN, which no interval holds, so the bound is unknown there.
     */
    static final float MAX_CORNER = 0x1.0p125F;

    /** Per-context memo of one interpolated input's corner-level min/max (shared by both vein rules). */
    static final class CornerMemo {
        DensitySampler sampler;
        DensityVolume volume;
        int minCellY;
        int levels;
        float[] levelMin;
        float[] levelMax;
        boolean nan;
    }

    private static final class InterpNode extends Node {
        private final DensitySampler self;
        private final DensitySampler input;
        private final int cellSizeXz;
        private final int cellSizeY;

        InterpNode(final DensitySampler self, final DensitySampler input, final int cellSizeXz, final int cellSizeY) {
            this.self = self;
            this.input = input;
            this.cellSizeXz = cellSizeXz;
            this.cellSizeY = cellSizeY;
        }

        private CornerMemo corners(final Eval e) {
            BandState bands = BandState.of(e.context);
            CornerMemo memo = bands.cornerMemo;
            if (memo != null && memo.sampler == this.self && memo.volume.equals(e.volume)) {
                return memo;
            }

            DensityVolume volume = e.volume;
            int cs = this.cellSizeXz;
            int cy = this.cellSizeY;
            // vanilla's cell volume of sampleWithBlockStep (InterpolatedFunction.java :99-118)
            int minCellX = Mth.floorDiv(volume.minBlockX(), cs);
            int minCellY = Mth.floorDiv(volume.minBlockY(), cy);
            int minCellZ = Mth.floorDiv(volume.minBlockZ(), cs);
            int maxCellX = Mth.floorDiv(volume.maxBlockX(), cs);
            int maxCellY = Mth.floorDiv(volume.maxBlockY(), cy);
            int maxCellZ = Mth.floorDiv(volume.maxBlockZ(), cs);
            int cellCountX = maxCellX - minCellX + 1;
            int cellCountY = maxCellY - minCellY + 1;
            int cellCountZ = maxCellZ - minCellZ + 1;
            DensityVolume cellVolume = new DensityVolume(
                Math.floorMod(volume.maxBlockX(), cs) == 0 ? cellCountX : cellCountX + 1,
                Math.floorMod(volume.maxBlockY(), cy) == 0 ? cellCountY : cellCountY + 1,
                Math.floorMod(volume.maxBlockZ(), cs) == 0 ? cellCountZ : cellCountZ + 1,
                minCellX * cs,
                minCellY * cy,
                minCellZ * cs,
                cs,
                cy,
                cs
            );
            if (memo == null) {
                memo = new CornerMemo();
            }

            int levels = cellVolume.sizeY();
            if (memo.levelMin == null || memo.levelMin.length < levels) {
                memo.levelMin = new float[levels];
                memo.levelMax = new float[levels];
            }

            float[] levelMin = memo.levelMin;
            float[] levelMax = memo.levelMax;
            java.util.Arrays.fill(levelMin, 0, levels, Float.POSITIVE_INFINITY);
            java.util.Arrays.fill(levelMax, 0, levels, Float.NEGATIVE_INFINITY);
            boolean nan = false;
            try (ScopedDensityBuffer buffer = e.context.acquireBuffer(cellVolume)) {
                this.input.sampleVolume(e.context, buffer, cellVolume);
                float[] values = buffer.values;
                int columns = cellVolume.sizeX() * cellVolume.sizeZ();
                // index = (x * sizeZ + z) * sizeY + y: Y is the innermost axis
                for (int c = 0, base = 0; c < columns; c++, base += levels) {
                    for (int y = 0; y < levels; y++) {
                        float v = values[base + y];
                        if (Float.isNaN(v)) {
                            nan = true;
                        }

                        if (v < levelMin[y]) {
                            levelMin[y] = v;
                        }

                        if (v > levelMax[y]) {
                            levelMax[y] = v;
                        }
                    }
                }
            }

            memo.sampler = this.self;
            memo.volume = volume;
            memo.minCellY = minCellY;
            memo.levels = levels;
            memo.nan = nan;
            bands.cornerMemo = memo;
            return memo;
        }

        @Override
        boolean bound(final Eval e, final int y0, final int y1) {
            CornerMemo memo = this.corners(e);
            if (memo.nan) {
                return false;
            }

            int lo = Mth.floorDiv(y0, this.cellSizeY) - memo.minCellY;
            int hi = Math.min(Mth.floorDiv(y1, this.cellSizeY) - memo.minCellY + 1, memo.levels - 1);
            if (lo < 0 || hi >= memo.levels || lo > hi) {
                return false;
            }

            float min = Float.POSITIVE_INFINITY;
            float max = Float.NEGATIVE_INFINITY;
            for (int y = lo; y <= hi; y++) {
                min = Math.min(min, memo.levelMin[y]);
                max = Math.max(max, memo.levelMax[y]);
            }

            float maxAbs = Math.max(Math.abs(min), Math.abs(max));
            if (!(maxAbs <= MAX_CORNER)) {
                return false; // also infinite corners
            }

            float m = margin(maxAbs, this.cellSizeY);
            return e.set(min - m, max + m);
        }
    }
}
