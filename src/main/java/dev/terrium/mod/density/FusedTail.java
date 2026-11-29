package dev.terrium.mod.density;

import com.mojang.logging.LogUtils;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import org.slf4j.Logger;

/**
 * Fused block-resolution tail of a compiled density sampler tree.
 *
 * <p>The region is the connected set of element-wise nodes below the root (arithmetic with
 * vanilla's constant-specialised forms, unary ops, clamp, range choices). Everything else is a
 * barrier leaf: {@code interpolated} nodes, constants, and any other sampler (noise, caches,
 * beardifier, blending, splines, slices, unknown modded types), which is evaluated with its own
 * {@code sampleVolume} over the same volume object vanilla would pass.
 *
 * <p>Exactness.
 * <ul>
 * <li>{@link #sampleValue} is the vanilla point sampler of the original tree (short-circuits and
 * the cache reads inside it are untouched).</li>
 * <li>Side effects (cache fills) only happen inside barrier leaves. They are evaluated in
 * vanilla's volume-path order (binary: left then right; range_choice: whenInRange, input,
 * whenOutOfRange; unselected branches are still evaluated), each at the volume vanilla would
 * use: the call's volume for plain leaves and vanilla's cell volume for interpolators.</li>
 * <li>Interpolated values are produced per output column with vanilla's (and the
 * {@code InterpolatedSamplerMixin}'s) exact float expressions and serial
 * {@code value += valueStep} chains.</li>
 * <li>Every op applies the formula of its vanilla {@code sampleVolume} loop to the same
 * element values, so each output float is identical; only the loop order changes.</li>
 * </ul>
 * Volumes that are not block-step, or where an interpolator would take vanilla's aligned
 * pass-through branch, run the original sampler.
 */
public final class FusedTail implements DensitySampler {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String P = "net.minecraft.world.level.levelgen.densityfunction.op.";
    private static final String INTERPOLATED = P + "InterpolatedFunction$Sampler";

    // op codes
    static final int ADD = 0, SUB = 1, MUL = 2, DIV = 3, MIN = 4, MAX = 5;
    static final int CADD = 6, CSUB = 7, CMUL = 8, CDIV = 9, CMIN = 10, CMAX = 11;
    static final int ABS = 12, CUBE = 13, SQUARE = 14, LRELU = 15, LOG = 16, NEG = 17, RECIP = 18, SIGN = 19, SQRT = 20, SQUEEZE = 21;
    static final int CLAMP = 22, RCHOICE = 23, RCONST = 24;

    /** Interior node shapes: op code and how components map (by record component order). */
    private record Shape(int op, int samplers, int floats) {
    }

    private static final Map<String, Integer> OPS = Map.ofEntries(
        Map.entry(P + "BinaryFunction$AddSampler", ADD),
        Map.entry(P + "BinaryFunction$SubSampler", SUB),
        Map.entry(P + "BinaryFunction$MulSampler", MUL),
        Map.entry(P + "BinaryFunction$DivSampler", DIV),
        Map.entry(P + "BinaryFunction$MinSampler", MIN),
        Map.entry(P + "BinaryFunction$MaxSampler", MAX),
        Map.entry(P + "BinaryFunction$ConstAddSampler", CADD),
        Map.entry(P + "BinaryFunction$ConstSubSampler", CSUB),
        Map.entry(P + "BinaryFunction$ConstMulSampler", CMUL),
        Map.entry(P + "BinaryFunction$ConstDivSampler", CDIV),
        Map.entry(P + "BinaryFunction$ConstMinSampler", CMIN),
        Map.entry(P + "BinaryFunction$ConstMaxSampler", CMAX),
        Map.entry(P + "UnaryFunction$AbsSampler", ABS),
        Map.entry(P + "UnaryFunction$CubeSampler", CUBE),
        Map.entry(P + "UnaryFunction$SquareSampler", SQUARE),
        Map.entry(P + "UnaryFunction$LeakyReLUSampler", LRELU),
        Map.entry(P + "UnaryFunction$LogSampler", LOG),
        Map.entry(P + "UnaryFunction$NegateSampler", NEG),
        Map.entry(P + "UnaryFunction$ReciprocalSampler", RECIP),
        Map.entry(P + "UnaryFunction$SignSampler", SIGN),
        Map.entry(P + "UnaryFunction$SqrtSampler", SQRT),
        Map.entry(P + "UnaryFunction$SqueezeSampler", SQUEEZE),
        Map.entry(P + "ClampFunction$Sampler", CLAMP),
        Map.entry(P + "RangeChoiceFunction$Sampler", RCHOICE),
        Map.entry(P + "RangeChoiceFunction$ConstSampler", RCONST)
    );

    /** Expected record layout per op: number of DensitySampler and float components. */
    private static Shape shape(final int op) {
        return switch (op) {
            case ADD, SUB, MUL, DIV -> new Shape(op, 2, 0);
            case MIN, MAX -> new Shape(op, 2, 1);
            case CADD, CSUB, CMUL, CDIV, CMIN, CMAX, LRELU -> new Shape(op, 1, 1);
            case CLAMP -> new Shape(op, 1, 2);
            case RCHOICE -> new Shape(op, 3, 2);
            case RCONST -> new Shape(op, 1, 4);
            default -> new Shape(op, 1, 0);
        };
    }

    private static final ClassValue<Method[]> COMPONENTS = new ClassValue<>() {
        @Override
        protected Method[] computeValue(final Class<?> type) {
            if (!type.isRecord()) {
                return null;
            }

            RecordComponent[] components = type.getRecordComponents();
            Method[] out = new Method[components.length];
            for (int i = 0; i < components.length; i++) {
                out[i] = components[i].getAccessor();
                out[i].setAccessible(true);
            }

            return out;
        }
    };

    // ---------------------------------------------------------------------------------------
    // Compiled program

    private static final int LEAF_INTERP = 0, LEAF_BUFFER = 1;

    private final DensitySampler original;
    /** Row-split volume path when the root is a qualifying range choice ({@link RowSplit}), else null. */
    private RowSplit split;

    /** Barrier leaves needing evaluation, in vanilla order. */
    private final int[] leafKind;
    private final DensitySampler[] leafSampler;
    /** For interpolator leaves: index into the interpolator arrays. For buffer leaves: index into buffer leaves. */
    private final int[] leafSlot;

    // interpolators
    private final DensitySampler[] interpSampler;
    private final DensitySampler[] interpInput;
    private final int[] interpCellXz;
    private final int[] interpCellY;
    private final float[] interpCellXzInv;
    private final float[] interpCellYInv;

    private final int bufferLeaves;
    private final float[] constValues;

    // registers: [0, temps) temps, then interps, then buffer leaves, then consts, then OUT
    private final int temps;
    private final int interpBase;
    private final int bufferBase;
    private final int constBase;
    private final int outReg;

    // ops
    private final int[] opc;
    private final int[] dst;
    private final int[] ra;
    private final int[] rb;
    private final int[] rc;
    private final float[] k1;
    private final float[] k2;
    private final float[] k3;
    private final float[] k4;

    /** Generated straight-line kernel, or null to use the column interpreter. */
    private final FusedKernels.Kernel kernel;
    /** Every interpolator has the same Y cell size, so chains can run inline per cell. */
    private final boolean sharedY;
    /**
     * Interpolator (leaf 0) whose negativity proves the root {@code <= 0} when every buffer leaf
     * is {@code +0.0F} ({@link SkyCap}), or -1: {@link #sampleBelowSky} then always declines.
     */
    private final int skyInterp;
    /**
     * Per interpolator: its corner input reaches no cache, spline, blender, beardifier or context
     * field ({@link YSlab#cachelessAlignment} {@code >= 1}), so sampling it on the shorter corner
     * volume of {@link #sampleBelowSky} gives the same values on the levels it shares.
     */
    private final boolean[] cachelessInput;

    private FusedTail(final DensitySampler original, final Builder b) {
        this.original = original;
        this.leafKind = b.leafKind.stream().mapToInt(Integer::intValue).toArray();
        this.leafSampler = b.leafSampler.toArray(new DensitySampler[0]);
        this.leafSlot = b.leafSlot.stream().mapToInt(Integer::intValue).toArray();
        int interps = b.interpSampler.size();
        this.interpSampler = b.interpSampler.toArray(new DensitySampler[0]);
        this.interpInput = b.interpInput.toArray(new DensitySampler[0]);
        this.interpCellXz = b.interpCellXz.stream().mapToInt(Integer::intValue).toArray();
        this.interpCellY = b.interpCellY.stream().mapToInt(Integer::intValue).toArray();
        this.interpCellXzInv = new float[interps];
        this.interpCellYInv = new float[interps];
        for (int i = 0; i < interps; i++) {
            this.interpCellXzInv[i] = b.interpCellXzInv.get(i);
            this.interpCellYInv[i] = b.interpCellYInv.get(i);
        }

        this.bufferLeaves = b.bufferLeaves;
        this.constValues = new float[b.consts.size()];
        for (int i = 0; i < this.constValues.length; i++) {
            this.constValues[i] = b.consts.get(i);
        }

        this.temps = b.maxTemps;
        this.interpBase = this.temps;
        this.bufferBase = this.interpBase + interps;
        this.constBase = this.bufferBase + this.bufferLeaves;
        this.outReg = this.constBase + this.constValues.length;

        int n = b.ops.size();
        this.opc = new int[n];
        this.dst = new int[n];
        this.ra = new int[n];
        this.rb = new int[n];
        this.rc = new int[n];
        this.k1 = new float[n];
        this.k2 = new float[n];
        this.k3 = new float[n];
        this.k4 = new float[n];
        for (int i = 0; i < n; i++) {
            Op op = b.ops.get(i);
            this.opc[i] = op.code;
            this.dst[i] = this.resolve(op.dst);
            this.ra[i] = this.resolve(op.a);
            this.rb[i] = this.resolve(op.b);
            this.rc[i] = this.resolve(op.c);
            this.k1[i] = op.k1;
            this.k2[i] = op.k2;
            this.k3[i] = op.k3;
            this.k4[i] = op.k4;
        }

        FusedKernels.Kernel kernel = null;
        if (!Boolean.getBoolean("terrium.fusedTail.interpreter")) {
            try {
                kernel = FusedKernels.build(b.rootNode, interps, this.bufferLeaves);
            } catch (Throwable t) {
                LOGGER.warn("terrium: fused density kernel not generated, using the interpreter", t);
            }
        }

        this.kernel = kernel;
        boolean sharedY = interps > 0;
        for (int i = 1; i < interps; i++) {
            sharedY &= this.interpCellY[i] == this.interpCellY[0]
                && Float.floatToRawIntBits(this.interpCellYInv[i]) == Float.floatToRawIntBits(this.interpCellYInv[0]);
        }

        this.sharedY = sharedY && !Boolean.getBoolean("terrium.fusedTail.noInlineChains");
        int sky = -1;
        if (this.leafKind.length > 0 && this.leafKind[0] == LEAF_INTERP && !Boolean.getBoolean("terrium.noSkyCap")) {
            int s = this.leafSlot[0];
            int cy = this.interpCellY[s];
            int cxz = this.interpCellXz[s];
            // geometries the chain brute force covers
            if ((cy == 2 || cy == 4 || cy == 8) && (cxz == 1 || cxz == 2 || cxz == 4)) {
                sky = SkyCap.analyse(b.rootNode, s);
            }
        }

        this.skyInterp = sky;
        this.cachelessInput = new boolean[interps];
        for (int i = 0; i < interps; i++) {
            this.cachelessInput[i] = sky >= 0 && i != sky && YSlab.cachelessAlignment(this.interpInput[i]) >= 1;
        }

        LOGGER.info(
            "terrium: fused density tail tree {}; sky cap interpolator {}, cacheless inputs {}", SkyCap.describe(b.rootNode), sky,
            Arrays.toString(this.cachelessInput)
        );

    }

    private int resolve(final Reg reg) {
        if (reg == null) {
            return 0;
        }

        return switch (reg.kind) {
            case TEMP -> reg.index;
            case INTERP -> this.interpBase + reg.index;
            case BUFFER -> this.bufferBase + reg.index;
            case CONST -> this.constBase + reg.index;
            case OUT -> this.outReg;
        };
    }

    public DensitySampler original() {
        return this.original;
    }

    // ---------------------------------------------------------------------------------------
    // Building

    private enum Kind { TEMP, INTERP, BUFFER, CONST, OUT }

    private record Reg(Kind kind, int index, FusedKernels.Node node) {
    }

    private static final class Op {
        int code;
        Reg dst;
        Reg a;
        Reg b;
        Reg c;
        float k1;
        float k2;
        float k3;
        float k4;
    }

    private static final class Builder {
        final List<Integer> leafKind = new ArrayList<>();
        final List<DensitySampler> leafSampler = new ArrayList<>();
        final List<Integer> leafSlot = new ArrayList<>();
        final List<DensitySampler> interpSampler = new ArrayList<>();
        final List<DensitySampler> interpInput = new ArrayList<>();
        final List<Integer> interpCellXz = new ArrayList<>();
        final List<Integer> interpCellY = new ArrayList<>();
        final List<Float> interpCellXzInv = new ArrayList<>();
        final List<Float> interpCellYInv = new ArrayList<>();
        int bufferLeaves;
        final List<Float> consts = new ArrayList<>();
        final List<Op> ops = new ArrayList<>();
        final boolean[] tempUsed = new boolean[64];
        int maxTemps;
        int interiorNodes;
        FusedKernels.Node rootNode;

        Reg allocTemp() {
            for (int i = 0; i < this.tempUsed.length; i++) {
                if (!this.tempUsed[i]) {
                    this.tempUsed[i] = true;
                    this.maxTemps = Math.max(this.maxTemps, i + 1);
                    return new Reg(Kind.TEMP, i, null);
                }
            }

            throw new IllegalStateException("region too deep");
        }

        void free(final Reg reg) {
            if (reg != null && reg.kind == Kind.TEMP) {
                this.tempUsed[reg.index] = false;
            }
        }

        /** Compiles {@code sampler} (a node reached in vanilla evaluation order); returns its register. */
        Reg compile(final DensitySampler sampler, final boolean root) throws ReflectiveOperationException {
            String name = sampler.getClass().getName();
            Integer code = root || OPS.containsKey(name) ? OPS.get(name) : null;
            if (code == null) {
                return this.leaf(sampler);
            }

            Method[] accessors = COMPONENTS.get(sampler.getClass());
            Shape shape = shape(code);
            List<DensitySampler> children = new ArrayList<>();
            List<Float> floats = new ArrayList<>();
            for (Method accessor : accessors) {
                Class<?> type = accessor.getReturnType();
                if (DensitySampler.class.isAssignableFrom(type)) {
                    children.add((DensitySampler)accessor.invoke(sampler));
                } else if (type == float.class) {
                    floats.add((Float)accessor.invoke(sampler));
                } else {
                    throw new IllegalStateException("unexpected component " + accessor + " in " + name);
                }
            }

            if (children.size() != shape.samplers || floats.size() != shape.floats) {
                throw new IllegalStateException("unexpected layout of " + name);
            }

            this.interiorNodes++;
            Op op = new Op();
            op.code = code;
            switch (code) {
                case ADD, SUB, MUL, DIV, MIN, MAX -> {
                    // vanilla volume path: left, then right
                    op.a = this.compile(children.get(0), false);
                    op.b = this.compile(children.get(1), false);
                }
                case CADD, CMUL, CMIN, CMAX, LRELU -> {
                    // (DensitySampler, float)
                    op.a = this.compile(children.get(0), false);
                    op.k1 = floats.get(0);
                }
                case CSUB, CDIV -> {
                    // (float left, DensitySampler right)
                    op.a = this.compile(children.get(0), false);
                    op.k1 = floats.get(0);
                }
                case CLAMP -> {
                    op.a = this.compile(children.get(0), false);
                    op.k1 = floats.get(0);
                    op.k2 = floats.get(1);
                }
                case RCHOICE -> {
                    // components (input, min, max, whenInRange, whenOutOfRange);
                    // vanilla evaluates whenInRange, input, whenOutOfRange
                    op.b = this.compile(children.get(1), false);
                    op.a = this.compile(children.get(0), false);
                    op.c = this.compile(children.get(2), false);
                    op.k1 = floats.get(0);
                    op.k2 = floats.get(1);
                }
                case RCONST -> {
                    // (input, minInclusive, maxExclusive, whenInRange, whenOutOfRange)
                    op.a = this.compile(children.get(0), false);
                    op.k1 = floats.get(0);
                    op.k2 = floats.get(1);
                    op.k3 = floats.get(2);
                    op.k4 = floats.get(3);
                }
                default -> op.a = this.compile(children.get(0), false);
            }

            this.free(op.a);
            this.free(op.b);
            this.free(op.c);
            Reg dst = root ? new Reg(Kind.OUT, 0, null) : this.allocTemp();
            FusedKernels.Node node = new FusedKernels.Node(
                code, 0, op.k1, op.k2, op.k3, op.k4, op.a == null ? null : op.a.node, op.b == null ? null : op.b.node, op.c == null ? null : op.c.node
            );
            op.dst = dst;
            this.ops.add(op);
            Reg result = new Reg(dst.kind, dst.index, node);
            if (root) {
                this.rootNode = node;
            }

            return result;
        }

        Reg leaf(final DensitySampler sampler) throws ReflectiveOperationException {
            if (sampler instanceof ConstantFunction.Sampler constant) {
                this.consts.add(constant.value());
                return new Reg(Kind.CONST, this.consts.size() - 1, new FusedKernels.Node(FusedKernels.CONST, 0, constant.value(), 0, 0, 0, null, null, null));
            }

            if (INTERPOLATED.equals(sampler.getClass().getName())) {
                Method[] accessors = COMPONENTS.get(sampler.getClass());
                // (input, cellSizeXz, cellSizeY, cellSizeXzInv, cellSizeYInv)
                if (accessors == null || accessors.length != 5) {
                    throw new IllegalStateException("unexpected interpolated layout");
                }

                int index = this.interpSampler.size();
                this.interpSampler.add(sampler);
                this.interpInput.add((DensitySampler)accessors[0].invoke(sampler));
                this.interpCellXz.add((Integer)accessors[1].invoke(sampler));
                this.interpCellY.add((Integer)accessors[2].invoke(sampler));
                this.interpCellXzInv.add((Float)accessors[3].invoke(sampler));
                this.interpCellYInv.add((Float)accessors[4].invoke(sampler));
                this.leafKind.add(LEAF_INTERP);
                this.leafSampler.add(sampler);
                this.leafSlot.add(index);
                return new Reg(Kind.INTERP, index, new FusedKernels.Node(FusedKernels.INTERP, index, 0, 0, 0, 0, null, null, null));
            }

            int index = this.bufferLeaves++;
            this.leafKind.add(LEAF_BUFFER);
            this.leafSampler.add(sampler);
            this.leafSlot.add(index);
            return new Reg(Kind.BUFFER, index, new FusedKernels.Node(FusedKernels.BUFFER, index, 0, 0, 0, 0, null, null, null));
        }
    }

    /**
     * Wraps {@code sampler} when its root is an element-wise region with at least one
     * interpolated leaf; otherwise returns it unchanged. Called under the compile lock.
     */
    public static DensitySampler wrap(final DensitySampler sampler) {
        if (sampler == null || !OPS.containsKey(sampler.getClass().getName())) {
            return sampler;
        }

        try {
            Builder b = new Builder();
            b.compile(sampler, true);
            if (b.interpSampler.isEmpty() || b.interiorNodes < 2) {
                return sampler;
            }

            LOGGER.info(
                "terrium: fused density tail: {} ops, {} interpolators, {} buffer leaves, {} constants, {} temps",
                b.ops.size(), b.interpSampler.size(), b.bufferLeaves, b.consts.size(), b.maxTemps
            );
            FusedTail fused = new FusedTail(sampler, b);
            if (!Boolean.getBoolean("terrium.noRowSplit")) {
                fused.split = RowSplit.of(sampler);
                if (fused.split != null) {
                    LOGGER.info("terrium: row-split range choice root");
                }
            }
            LOGGER.info("terrium: fused density tail kernel: {}", fused.kernel != null ? "generated" : "interpreter");
            return fused;
        } catch (Throwable t) {
            LOGGER.debug("terrium: density tail not fused", t);
            return sampler;
        }
    }

    // ---------------------------------------------------------------------------------------
    // Sampling

    @Override
    public float sampleValue(final SamplerContext context, final int blockX, final int blockY, final int blockZ) {
        return this.original.sampleValue(context, blockX, blockY, blockZ);
    }

    /**
     * The corner-input sample of one interpolator: exactly vanilla's
     * {@code this.input.sampleVolume(context, cellBuffer, cellVolume)} in
     * {@code InterpolatedFunction$Sampler.sampleWithBlockStep}. Kept as one small method so
     * other changes can hook corner sampling in one place.
     */
    public static void sampleInterpolatorInput(
        final SamplerContext context, final DensitySampler interpolator, final DensitySampler input, final DensityBuffer cellBuffer, final DensityVolume cellVolume
    ) {
        EdgeCache.sampleCorners(
            ((EdgePlanHolder)interpolator).terrium$edgePlan(), input, context, cellBuffer, cellVolume, cellVolume.stepBlockX(), true
        );
    }

    private boolean fusible(final DensityVolume volume) {
        if (volume.stepBlockX() != 1 || volume.stepBlockY() != 1 || volume.stepBlockZ() != 1) {
            return false;
        }

        for (int i = 0; i < this.interpSampler.length; i++) {
            int xz = this.interpCellXz[i];
            int y = this.interpCellY[i];
            // vanilla's aligned pass-through branch (checked first in InterpolatedFunction$Sampler.sampleVolume)
            if ((1 == xz || volume.sizeX() == 1)
                && (1 == y || volume.sizeY() == 1)
                && (1 == xz || volume.sizeZ() == 1)
                && Math.floorMod(volume.minBlockX(), xz) == 0
                && Math.floorMod(volume.minBlockY(), y) == 0
                && Math.floorMod(volume.minBlockZ(), xz) == 0) {
                return false;
            }
        }

        return true;
    }

    /** Per-interpolator column plan for one call. */
    private static final class Interp {
        DensityVolume cellVolume;
        ScopedDensityBuffer cells;
        int levels;
        int cellSizeY;
        float cellSizeYInv;
        int cellCountY;
        // per output x / z
        int[] baseX;
        int[] nextX;
        float[] alphaX;
        int[] cellZ;
        int[] nextZ;
        float[] alphaZ;
        // per cell y
        int[] runOutY;
        int[] runY0;
        int[] runY1;
        int[] upper;
        boolean fullRuns;
        float[] level;
        float[] column;
        float[] row;
    }

    @Override
    public void sampleVolume(final SamplerContext context, final DensityBuffer outputBuffer, final DensityVolume volume) {
        if (!this.fusible(volume)) {
            this.original.sampleVolume(context, outputBuffer, volume);
            return;
        }

        if (this.split != null) {
            this.split.sampleVolume(context, outputBuffer, volume);
            return;
        }

        final int sizeX = volume.sizeX();
        final int sizeY = volume.sizeY();
        final int sizeZ = volume.sizeZ();
        final int interps = this.interpSampler.length;
        final Interp[] plans = new Interp[interps];
        final BufferLeaves leaves = new BufferLeaves(this.bufferLeaves);

        try {
            // 1. barrier leaves, in vanilla order
            for (int l = 0; l < this.leafKind.length; l++) {
                int slot = this.leafSlot[l];
                if (this.leafKind[l] == LEAF_INTERP) {
                    Interp plan = this.planInterp(slot, volume);
                    plans[slot] = plan;
                    plan.cells = context.acquireBuffer(plan.cellVolume);
                    sampleInterpolatorInput(context, this.interpSampler[slot], this.interpInput[slot], plan.cells, plan.cellVolume);
                } else {
                    leaves.sample(slot, this.leafSampler[l], context, volume);
                }
            }

            // 2. register file: every register is a column-sized array indexed from 0, so the
            // op loops use the same index on every operand (vectorizable even when operands alias)
            final int regs = this.outReg + 1;
            final float[][] arr = new float[regs][];
            for (int r = 0; r < this.temps; r++) {
                arr[r] = new float[sizeY];
            }

            for (int i = 0; i < interps; i++) {
                arr[this.interpBase + i] = plans[i].column;
            }

            for (int i = 0; i < this.constValues.length; i++) {
                float[] values = new float[sizeY];
                Arrays.fill(values, this.constValues[i]);
                arr[this.constBase + i] = values;
            }

            final float[][] leafValues = leaves.values;
            for (int i = 0; i < this.bufferLeaves; i++) {
                arr[this.bufferBase + i] = new float[sizeY];
            }

            final float[] outColumn = new float[sizeY];
            arr[this.outReg] = outColumn;
            final float[] outValues = outputBuffer.values;
            final FusedKernels.Kernel kernel = this.kernel;
            final float[][] interpColumns = new float[interps][];
            final float[][] interpLevels = new float[interps][];
            for (int i = 0; i < interps; i++) {
                interpColumns[i] = plans[i].column;
                interpLevels[i] = plans[i].level;
            }

            if (kernel != null && this.sharedY) {
                final Interp first = plans[0];
                final FusedLanes lanes = FusedLanes.open(
                    kernel, first.fullRuns, first.cellCountY, first.levels, first.cellSizeY, first.runOutY, first.runY0, first.runY1, first.upper,
                    first.cellSizeYInv, sizeY, leafValues, outValues
                );
                for (int z = 0; z < sizeZ; z++) {
                    for (int i = 0; i < interps; i++) {
                        fillRow(plans[i], z);
                    }

                    if (lanes != null) {
                        for (int i = 0; i < interps; i++) {
                            lanes.row(i, plans[i].row, plans[i].alphaX, plans[i].baseX, plans[i].nextX);
                        }

                        for (int x = 0; x < sizeX; x++) {
                            lanes.column(x, volume.indexUnchecked(x, 0, z));
                        }

                        continue;
                    }

                    for (int x = 0; x < sizeX; x++) {
                        for (int i = 0; i < interps; i++) {
                            fillLevelsFromRow(plans[i], x);
                        }

                        kernel.evalCells(
                            interpLevels, leafValues, volume.indexUnchecked(x, 0, z), outValues,
                            first.runOutY, first.runY0, first.runY1, first.upper, first.cellCountY, first.cellSizeYInv
                        );
                    }
                }

                if (lanes != null) {
                    lanes.close();
                }

                return;
            }

            // 3. one pass per output column
            for (int z = 0; z < sizeZ; z++) {
                for (int x = 0; x < sizeX; x++) {
                    int columnBase = volume.indexUnchecked(x, 0, z);
                    for (int i = 0; i < interps; i++) {
                        fillColumn(plans[i], x, z);
                    }

                    if (kernel != null) {
                        kernel.eval(interpColumns, leafValues, columnBase, outValues, sizeY);
                        continue;
                    }

                    for (int i = 0; i < this.bufferLeaves; i++) {
                        System.arraycopy(leafValues[i], columnBase, arr[this.bufferBase + i], 0, sizeY);
                    }

                    this.run(arr, sizeY);
                    System.arraycopy(outColumn, 0, outValues, columnBase, sizeY);
                }
            }
        } finally {
            leaves.close();
            for (Interp plan : plans) {
                if (plan != null && plan.cells != null) {
                    plan.cells.close();
                }
            }
        }
    }

    /**
     * {@code final_density} below the sky cap, for {@code doFill} only; null when declined (then
     * nothing was sampled and the caller runs the plain {@link #sampleVolume}).
     *
     * <p>Leaf 0 (interpolator {@link #skyInterp}) is planned and sampled on the full
     * {@code volume} exactly as {@link #sampleVolume} does. Its corners give the cap {@code K}
     * (cell layers): every corner at a level {@code >= K} is {@code N}, every cell {@code >= K}
     * starts at or above {@code floorY}, and every beardifier box in the volume ends below it (where
     * another mod injects into the beardifier's {@code sampleVolume}: every value of the beardifier
     * leaf, sampled on the full {@code volume}, above it is {@code +0.0F}). The
     * other leaves and the tail then run on {@code V'}, the bottom {@code K} cell layers of
     * {@code volume}, in vanilla order; the noodle interpolators' corners are still sampled on their
     * full cell volumes. Where another mod injects into the beardifier's {@code sampleVolume}, the
     * beardifier leaves are the exception: the cap needs their values, so each is sampled on the
     * full {@code volume} right after leaf 0, ahead of the interpolator leaves vanilla samples
     * before it, and later only narrowed to {@code V'}. That order changes no value: an
     * interpolator leaf's input reads only the noise and the context, never the beardifier's
     * buffer or its state, and the beardifier's {@code sampleVolume}, with any injector of it,
     * reads its own pieces and the volume given, never another leaf's buffer. The returned buffer holds {@code V'} in {@code V'} layout
     * ({@code sizeY' = size / (sizeX * sizeZ)}), each element bit-equal to the same block of
     * {@link #sampleVolume}; every block above {@code V'} has {@code final_density <= 0}.
     */
    public ScopedDensityBuffer sampleBelowSky(final SamplerContext context, final DensityVolume volume, final int floorY) {
        final int s = this.skyInterp;
        if (s < 0 || this.split != null || this.kernel == null || !this.sharedY || !this.fusible(volume)) {
            return null;
        }

        final int cs = this.interpCellY[s];
        final int sizeX = volume.sizeX();
        final int sizeY = volume.sizeY();
        final int sizeZ = volume.sizeZ();
        final int minBlockY = volume.minBlockY();
        if (Math.floorMod(minBlockY, cs) != 0 || sizeY % cs != 0) {
            return null;
        }

        final int cellCountY = sizeY / cs;
        int minK = (int)Math.max(1L, Math.min(cellCountY, (Math.max(0L, (long)floorY - minBlockY) + cs - 1) / cs)); // long: a sea level near Integer.MAX_VALUE
        for (int l = 0; l < this.leafKind.length; l++) {
            if (this.leafKind[l] != LEAF_BUFFER) {
                continue;
            }

            net.minecraft.world.level.levelgen.Beardifier beard = SkyCap.beardifier(this.leafSampler[l], context);
            if (beard == null) {
                return null;
            }

            net.minecraft.world.level.levelgen.structure.BoundingBox box = ((BeardBoxAccess)beard).terrium$affectedBox();
            if (BeardHooks.SKIPPABLE && box != null && volume.intersects(box)) {
                SkyStats.add(0, 1);
                minK = Math.max(minK, Mth.floorDiv(box.maxY() - minBlockY, cs) + 1);
            }
        }

        final int interps = this.interpSampler.length;
        final Interp[] plans = new Interp[interps];
        final BufferLeaves leaves = new BufferLeaves(this.bufferLeaves);
        ScopedDensityBuffer output = null;
        ScopedDensityBuffer mainCells = null;
        boolean done = false;

        try {
            // leaf 0: as sampleVolume samples it
            final Interp full = this.planInterp(s, volume);
            mainCells = context.acquireBuffer(full.cellVolume);
            full.cells = mainCells;
            sampleInterpolatorInput(context, this.interpSampler[s], this.interpInput[s], mainCells, full.cellVolume);

            // Another mod's injector into Beardifier.sampleVolume may write anywhere, whatever the box:
            // each beardifier leaf is sampled as vanilla samples it, on the full volume, and the cap
            // rises above every value of it that is not +0.0F (narrowed to V' below).
            // These run ahead of the interpolator leaves that precede them in vanilla order; see the
            // method comment for why that order changes no value.
            if (!BeardHooks.SKIPPABLE) {
                for (int l = 1; l < this.leafKind.length; l++) {
                    if (this.leafKind[l] == LEAF_BUFFER) {
                        leaves.sample(this.leafSlot[l], this.leafSampler[l], context, volume);
                        minK = Math.max(minK, SkyCap.zeroFrom(leaves.values[this.leafSlot[l]], volume, cs));
                    }
                }
            }

            int k = cellCountY;
            if (minK < cellCountY) {
                k = Math.max(minK, SkyCap.scan(mainCells.values, full.cellVolume.sizeX() * full.cellVolume.sizeZ(), full.levels, minK));
                k = Math.min(k, cellCountY);
            }

            SkyStats.capped(cellCountY - k, minK, k);
            final DensityVolume capped = k == cellCountY ? volume : new DensityVolume(sizeX, k * cs, sizeZ, volume.minBlockX(), minBlockY, volume.minBlockZ());
            final int sizeYc = capped.sizeY();
            if (k == cellCountY) {
                plans[s] = full;
            } else {
                Interp plan = this.planInterp(s, capped, full.cellVolume);
                plan.cells = mainCells;
                plans[s] = plan;
            }

            // the other leaves on V', in vanilla order; beardifier leaves already sampled above are only narrowed
            for (int l = 1; l < this.leafKind.length; l++) {
                int slot = this.leafSlot[l];
                if (this.leafKind[l] == LEAF_INTERP) {
                    // Short corner volume only for a cacheless input whose EdgeCache plan is disabled
                    // (sampleCorners then takes its plain branch: input.sampleVolume on the volume
                    // given, nothing published); otherwise today's full cell volume, read up to K.
                    DensityVolume corners = null;
                    if (k != cellCountY && !(this.cachelessInput[slot] && ((EdgePlanHolder)this.interpSampler[slot]).terrium$edgePlan().disabled)) {
                        corners = this.planInterp(slot, volume).cellVolume;
                        SkyStats.add(6, 1);
                    } else if (k != cellCountY) {
                        SkyStats.add(7, 1);
                    }
                    Interp plan = this.planInterp(slot, capped, corners);
                    plans[slot] = plan;
                    plan.cells = context.acquireBuffer(plan.cellVolume);
                    sampleInterpolatorInput(context, this.interpSampler[slot], this.interpInput[slot], plan.cells, plan.cellVolume);
                } else if (BeardHooks.SKIPPABLE) {
                    leaves.sample(slot, this.leafSampler[l], context, capped);
                } else {
                    leaves.narrow(slot, context, volume, capped);
                }
            }

            final float[][] leafValues = leaves.values;

            output = context.acquireBuffer(capped);
            final float[] outValues = output.values;
            final FusedKernels.Kernel kernel = this.kernel;
            final float[][] interpLevels = new float[interps][];
            for (int i = 0; i < interps; i++) {
                interpLevels[i] = plans[i].level;
            }

            final Interp first = plans[0];
            final FusedLanes lanes = FusedLanes.open(
                kernel, first.fullRuns, first.cellCountY, first.levels, first.cellSizeY, first.runOutY, first.runY0, first.runY1, first.upper,
                first.cellSizeYInv, sizeYc, leafValues, outValues
            );
            for (int z = 0; z < sizeZ; z++) {
                for (int i = 0; i < interps; i++) {
                    fillRow(plans[i], z);
                }

                if (lanes != null) {
                    for (int i = 0; i < interps; i++) {
                        lanes.row(i, plans[i].row, plans[i].alphaX, plans[i].baseX, plans[i].nextX);
                    }

                    for (int x = 0; x < sizeX; x++) {
                        lanes.column(x, capped.indexUnchecked(x, 0, z));
                    }

                    continue;
                }

                for (int x = 0; x < sizeX; x++) {
                    for (int i = 0; i < interps; i++) {
                        fillLevelsFromRow(plans[i], x);
                    }

                    kernel.evalCells(
                        interpLevels, leafValues, capped.indexUnchecked(x, 0, z), outValues,
                        first.runOutY, first.runY0, first.runY1, first.upper, first.cellCountY, first.cellSizeYInv
                    );
                }
            }

            if (lanes != null) {
                lanes.close();
            }

            done = true;
            return output;
        } finally {
            leaves.close();
            for (int i = 0; i < interps; i++) {
                Interp plan = plans[i];
                if (plan != null && plan.cells != null && plan.cells != mainCells) {
                    plan.cells.close();
                }
            }

            if (mainCells != null) {
                mainCells.close();
            }

            if (!done && output != null) {
                output.close();
            }
        }
    }

    /** Vanilla's cell volume and the per-axis lookup tables of {@code sampleWithBlockStep}. */
    private Interp planInterp(final int i, final DensityVolume volume) {
        return this.planInterp(i, volume, null);
    }

    /**
     * {@link #planInterp(int, DensityVolume)}; with {@code cornerVolume} non-null the corners are
     * read from that (taller, same X/Z and minimum Y) cell volume, while the levels and Y tables
     * stay {@code volume}'s.
     */
    private Interp planInterp(final int i, final DensityVolume volume, final DensityVolume cornerVolume) {
        final int cellSizeXz = this.interpCellXz[i];
        final int cellSizeY = this.interpCellY[i];
        final float cellSizeXzInv = this.interpCellXzInv[i];
        int minCellX = Mth.floorDiv(volume.minBlockX(), cellSizeXz);
        int minCellY = Mth.floorDiv(volume.minBlockY(), cellSizeY);
        int minCellZ = Mth.floorDiv(volume.minBlockZ(), cellSizeXz);
        int maxCellX = Mth.floorDiv(volume.maxBlockX(), cellSizeXz);
        int maxCellY = Mth.floorDiv(volume.maxBlockY(), cellSizeY);
        int maxCellZ = Mth.floorDiv(volume.maxBlockZ(), cellSizeXz);
        int cellCountX = maxCellX - minCellX + 1;
        int cellCountY = maxCellY - minCellY + 1;
        int cellCountZ = maxCellZ - minCellZ + 1;
        DensityVolume cellVolume = new DensityVolume(
            Math.floorMod(volume.maxBlockX(), cellSizeXz) == 0 ? cellCountX : cellCountX + 1,
            Math.floorMod(volume.maxBlockY(), cellSizeY) == 0 ? cellCountY : cellCountY + 1,
            Math.floorMod(volume.maxBlockZ(), cellSizeXz) == 0 ? cellCountZ : cellCountZ + 1,
            minCellX * cellSizeXz,
            minCellY * cellSizeY,
            minCellZ * cellSizeXz,
            cellSizeXz,
            cellSizeY,
            cellSizeXz
        );

        Interp plan = new Interp();
        plan.cellVolume = cornerVolume != null ? cornerVolume : cellVolume;
        plan.levels = cellVolume.sizeY();
        plan.cellSizeY = cellSizeY;
        plan.cellSizeYInv = this.interpCellYInv[i];
        plan.cellCountY = cellCountY;

        final int outSizeX = volume.sizeX();
        final int outSizeY = volume.sizeY();
        final int outSizeZ = volume.sizeZ();
        plan.baseX = new int[outSizeX];
        plan.nextX = new int[outSizeX];
        plan.alphaX = new float[outSizeX];
        for (int cellX = 0; cellX < cellCountX; cellX++) {
            int nextCellX = Math.min(cellX + 1, cellVolume.sizeX() - 1);
            int cellOutputX = cellVolume.blockX(cellX) - volume.minBlockX();
            int x0 = Math.max(0, -cellOutputX);
            int x1 = Math.min(cellSizeXz, outSizeX - cellOutputX) - 1;
            for (int x = x0; x <= x1; x++) {
                int outputX = cellOutputX + x;
                plan.baseX[outputX] = cellX;
                plan.nextX[outputX] = nextCellX;
                plan.alphaX[outputX] = x * cellSizeXzInv;
            }
        }

        plan.cellZ = new int[outSizeZ];
        plan.nextZ = new int[outSizeZ];
        plan.alphaZ = new float[outSizeZ];
        for (int cellZ = 0; cellZ < cellCountZ; cellZ++) {
            int nextCellZ = Math.min(cellZ + 1, cellVolume.sizeZ() - 1);
            int cellOutputZ = cellVolume.blockZ(cellZ) - volume.minBlockZ();
            int z0 = Math.max(0, -cellOutputZ);
            int z1 = Math.min(cellSizeXz, outSizeZ - cellOutputZ) - 1;
            for (int z = z0; z <= z1; z++) {
                int outputZ = cellOutputZ + z;
                plan.cellZ[outputZ] = cellZ;
                plan.nextZ[outputZ] = nextCellZ;
                plan.alphaZ[outputZ] = z * cellSizeXzInv;
            }
        }

        plan.runOutY = new int[cellCountY];
        plan.runY0 = new int[cellCountY];
        plan.runY1 = new int[cellCountY];
        plan.upper = new int[cellCountY];
        boolean full = true;
        for (int cellY = 0; cellY < cellCountY; cellY++) {
            int cellOutputY = cellVolume.blockY(cellY) - volume.minBlockY();
            plan.runOutY[cellY] = cellOutputY;
            plan.runY0[cellY] = Math.max(0, -cellOutputY);
            plan.runY1[cellY] = Math.min(cellSizeY, outSizeY - cellOutputY) - 1;
            plan.upper[cellY] = Math.min(cellY + 1, plan.levels - 1);
            full &= plan.runY0[cellY] == 0 && plan.runY1[cellY] == cellSizeY - 1;
        }

        plan.fullRuns = full;
        plan.level = new float[plan.levels];
        plan.column = new float[outSizeY];
        return plan;
    }

    /**
     * Vanilla's Z lerps for output row {@code z}, per cell column: {@code row[cx * levels + k] =
     * lerp(alphaZ, c(cx, k, cellZ), c(cx, k, nextCellZ))}. These are vanilla's {@code v00_} /
     * {@code v10_} values, shared by every output column of the row.
     */
    private static void fillRow(final Interp plan, final int z) {
        final DensityVolume cellVolume = plan.cellVolume;
        final float[] cells = plan.cells.values;
        final int levels = plan.levels;
        final int columns = cellVolume.sizeX();
        if (plan.row == null) {
            plan.row = new float[columns * levels];
        }

        final float[] row = plan.row;
        final float alphaZ = plan.alphaZ[z];
        final int cellZ = plan.cellZ[z];
        final int nextCellZ = plan.nextZ[z];
        for (int cx = 0; cx < columns; cx++) {
            final int base0 = cellVolume.indexUnchecked(cx, 0, cellZ);
            final int base1 = cellVolume.indexUnchecked(cx, 0, nextCellZ);
            final int out = cx * levels;
            for (int k = 0; k < levels; k++) {
                row[out + k] = Mth.lerp(alphaZ, cells[base0 + k], cells[base1 + k]);
            }
        }
    }

    /** Vanilla's X lerp of the row values: {@code level[k] = lerp(alphaX, v00_, v10_)}. */
    private static void fillLevelsFromRow(final Interp plan, final int x) {
        final float[] row = plan.row;
        final float[] level = plan.level;
        final int levels = plan.levels;
        final float alphaX = plan.alphaX[x];
        final int base0 = plan.baseX[x] * levels;
        final int base1 = plan.nextX[x] * levels;
        for (int k = 0; k < levels; k++) {
            level[k] = Mth.lerp(alphaX, row[base0 + k], row[base1 + k]);
        }
    }

    /** Corner-level values of one output column: vanilla's X/Z lerps, one per cell level. */
    private static void fillLevels(final Interp plan, final int x, final int z) {
        final DensityVolume cellVolume = plan.cellVolume;
        final float[] cells = plan.cells.values;
        final float[] level = plan.level;
        final int levels = plan.levels;
        final float alphaX = plan.alphaX[x];
        final float alphaZ = plan.alphaZ[z];
        final int base00 = cellVolume.indexUnchecked(plan.baseX[x], 0, plan.cellZ[z]);
        final int base01 = cellVolume.indexUnchecked(plan.baseX[x], 0, plan.nextZ[z]);
        final int base10 = cellVolume.indexUnchecked(plan.nextX[x], 0, plan.cellZ[z]);
        final int base11 = cellVolume.indexUnchecked(plan.nextX[x], 0, plan.nextZ[z]);

        for (int k = 0; k < levels; k++) {
            float v00 = Mth.lerp(alphaZ, cells[base00 + k], cells[base01 + k]);
            float v10 = Mth.lerp(alphaZ, cells[base10 + k], cells[base11 + k]);
            level[k] = Mth.lerp(alphaX, v00, v10);
        }
    }

    /** One output column of one interpolator: vanilla's float expressions and serial chains. */
    private static void fillColumn(final Interp plan, final int x, final int z) {
        final DensityVolume cellVolume = plan.cellVolume;
        final float[] cells = plan.cells.values;
        final float[] level = plan.level;
        final float[] column = plan.column;
        final int levels = plan.levels;
        final int cellX = plan.baseX[x];
        final int nextCellX = plan.nextX[x];
        final int cellZ = plan.cellZ[z];
        final int nextCellZ = plan.nextZ[z];
        final float alphaX = plan.alphaX[x];
        final float alphaZ = plan.alphaZ[z];
        final int base00 = cellVolume.indexUnchecked(cellX, 0, cellZ);
        final int base01 = cellVolume.indexUnchecked(cellX, 0, nextCellZ);
        final int base10 = cellVolume.indexUnchecked(nextCellX, 0, cellZ);
        final int base11 = cellVolume.indexUnchecked(nextCellX, 0, nextCellZ);

        for (int k = 0; k < levels; k++) {
            float v00 = Mth.lerp(alphaZ, cells[base00 + k], cells[base01 + k]);
            float v10 = Mth.lerp(alphaZ, cells[base10 + k], cells[base11 + k]);
            level[k] = Mth.lerp(alphaX, v00, v10);
        }

        final int cellSizeY = plan.cellSizeY;
        final float cellSizeYInv = plan.cellSizeYInv;
        final int cellCountY = plan.cellCountY;
        final int[] runOutY = plan.runOutY;
        final int[] upper = plan.upper;
        int cellY = 0;

        if (plan.fullRuns) {
            // eight, then four independent serial chains at a time (each chain is vanilla's)
            for (; cellY + 7 < cellCountY; cellY += 8) {
                float b0 = level[cellY];
                float b1 = level[cellY + 1];
                float b2 = level[cellY + 2];
                float b3 = level[cellY + 3];
                float b4 = level[cellY + 4];
                float b5 = level[cellY + 5];
                float b6 = level[cellY + 6];
                float b7 = level[cellY + 7];
                float b8 = level[upper[cellY + 7]];
                float s0 = (b1 - b0) * cellSizeYInv;
                float s1 = (b2 - b1) * cellSizeYInv;
                float s2 = (b3 - b2) * cellSizeYInv;
                float s3 = (b4 - b3) * cellSizeYInv;
                float s4 = (b5 - b4) * cellSizeYInv;
                float s5 = (b6 - b5) * cellSizeYInv;
                float s6 = (b7 - b6) * cellSizeYInv;
                float s7 = (b8 - b7) * cellSizeYInv;
                float q0 = b0 + s0 * 0;
                float q1 = b1 + s1 * 0;
                float q2 = b2 + s2 * 0;
                float q3 = b3 + s3 * 0;
                float q4 = b4 + s4 * 0;
                float q5 = b5 + s5 * 0;
                float q6 = b6 + s6 * 0;
                float q7 = b7 + s7 * 0;
                int i0 = runOutY[cellY];

                for (int y = 0; y < cellSizeY; y++) {
                    int i = i0 + y;
                    column[i] = q0;
                    q0 += s0;
                    column[i + cellSizeY] = q1;
                    q1 += s1;
                    column[i + 2 * cellSizeY] = q2;
                    q2 += s2;
                    column[i + 3 * cellSizeY] = q3;
                    q3 += s3;
                    column[i + 4 * cellSizeY] = q4;
                    q4 += s4;
                    column[i + 5 * cellSizeY] = q5;
                    q5 += s5;
                    column[i + 6 * cellSizeY] = q6;
                    q6 += s6;
                    column[i + 7 * cellSizeY] = q7;
                    q7 += s7;
                }
            }

            for (; cellY + 3 < cellCountY; cellY += 4) {
                float b0 = level[cellY];
                float b1 = level[cellY + 1];
                float b2 = level[cellY + 2];
                float b3 = level[cellY + 3];
                float b4 = level[upper[cellY + 3]];
                float s0 = (b1 - b0) * cellSizeYInv;
                float s1 = (b2 - b1) * cellSizeYInv;
                float s2 = (b3 - b2) * cellSizeYInv;
                float s3 = (b4 - b3) * cellSizeYInv;
                float q0 = b0 + s0 * 0;
                float q1 = b1 + s1 * 0;
                float q2 = b2 + s2 * 0;
                float q3 = b3 + s3 * 0;
                int i0 = runOutY[cellY];
                int i1 = i0 + cellSizeY;
                int i2 = i1 + cellSizeY;
                int i3 = i2 + cellSizeY;

                for (int y = 0; y < cellSizeY; y++) {
                    column[i0 + y] = q0;
                    q0 += s0;
                    column[i1 + y] = q1;
                    q1 += s1;
                    column[i2 + y] = q2;
                    q2 += s2;
                    column[i3 + y] = q3;
                    q3 += s3;
                }
            }
        }

        final int[] runY0 = plan.runY0;
        final int[] runY1 = plan.runY1;
        for (; cellY < cellCountY; cellY++) {
            float bottom = level[cellY];
            float top = level[upper[cellY]];
            float valueStep = (top - bottom) * cellSizeYInv;
            int y0 = runY0[cellY];
            int y1 = runY1[cellY];
            float value = bottom + valueStep * y0;
            int outputIndex = runOutY[cellY] + y0;

            for (int y = y0; y <= y1; y++) {
                column[outputIndex++] = value;
                value += valueStep;
            }
        }
    }

    private static float squeeze(final float input) {
        float clampedInput = Mth.clamp(input, -1.0F, 1.0F);
        return clampedInput / 2.0F - Mth.cube(clampedInput) / 24.0F;
    }

    /** The op program over one column: each op is its vanilla volume-loop formula. */
    private void run(final float[][] arr, final int n) {
        final int[] opc = this.opc;
        for (int p = 0; p < opc.length; p++) {
            switch (opc[p]) {
                case ADD -> opAdd(arr[this.dst[p]], arr[this.ra[p]], arr[this.rb[p]], n);
                case SUB -> opSub(arr[this.dst[p]], arr[this.ra[p]], arr[this.rb[p]], n);
                case MUL -> opMul(arr[this.dst[p]], arr[this.ra[p]], arr[this.rb[p]], n);
                case DIV -> opDiv(arr[this.dst[p]], arr[this.ra[p]], arr[this.rb[p]], n);
                case MIN -> opMin(arr[this.dst[p]], arr[this.ra[p]], arr[this.rb[p]], n);
                case MAX -> opMax(arr[this.dst[p]], arr[this.ra[p]], arr[this.rb[p]], n);
                case CADD -> opCadd(arr[this.dst[p]], arr[this.ra[p]], this.k1[p], n);
                case CSUB -> opCsub(arr[this.dst[p]], arr[this.ra[p]], this.k1[p], n);
                case CMUL -> opCmul(arr[this.dst[p]], arr[this.ra[p]], this.k1[p], n);
                case CDIV -> opCdiv(arr[this.dst[p]], arr[this.ra[p]], this.k1[p], n);
                case CMIN -> opCmin(arr[this.dst[p]], arr[this.ra[p]], this.k1[p], n);
                case CMAX -> opCmax(arr[this.dst[p]], arr[this.ra[p]], this.k1[p], n);
                case ABS -> opAbs(arr[this.dst[p]], arr[this.ra[p]], n);
                case CUBE -> opCube(arr[this.dst[p]], arr[this.ra[p]], n);
                case SQUARE -> opSquare(arr[this.dst[p]], arr[this.ra[p]], n);
                case LRELU -> opLrelu(arr[this.dst[p]], arr[this.ra[p]], this.k1[p], n);
                case LOG -> opLog(arr[this.dst[p]], arr[this.ra[p]], n);
                case NEG -> opNeg(arr[this.dst[p]], arr[this.ra[p]], n);
                case RECIP -> opRecip(arr[this.dst[p]], arr[this.ra[p]], n);
                case SIGN -> opSign(arr[this.dst[p]], arr[this.ra[p]], n);
                case SQRT -> opSqrt(arr[this.dst[p]], arr[this.ra[p]], n);
                case SQUEEZE -> opSqueeze(arr[this.dst[p]], arr[this.ra[p]], n);
                case CLAMP -> opClamp(arr[this.dst[p]], arr[this.ra[p]], this.k1[p], this.k2[p], n);
                case RCHOICE -> opRchoice(arr[this.dst[p]], arr[this.ra[p]], arr[this.rb[p]], arr[this.rc[p]], this.k1[p], this.k2[p], n);
                case RCONST -> opRconst(arr[this.dst[p]], arr[this.ra[p]], this.k1[p], this.k2[p], this.k3[p], this.k4[p], n);
                default -> throw new IllegalStateException("bad op " + opc[p]);
            }
        }
    }

    private static void opAdd(final float[] d, final float[] a, final float[] b, final int n) {
        for (int i = 0; i < n; i++) {
            d[i] = a[i] + b[i];
        }
    }

    private static void opSub(final float[] d, final float[] a, final float[] b, final int n) {
        for (int i = 0; i < n; i++) {
            d[i] = a[i] + -b[i];
        }
    }

    private static void opMul(final float[] d, final float[] a, final float[] b, final int n) {
        for (int i = 0; i < n; i++) {
            d[i] = a[i] * b[i];
        }
    }

    private static void opDiv(final float[] d, final float[] a, final float[] b, final int n) {
        for (int i = 0; i < n; i++) {
            d[i] = a[i] / b[i];
        }
    }

    private static void opMin(final float[] d, final float[] a, final float[] b, final int n) {
        for (int i = 0; i < n; i++) {
            float l = a[i];
            float r = b[i];
            d[i] = r < l ? r : l;
        }
    }

    private static void opMax(final float[] d, final float[] a, final float[] b, final int n) {
        for (int i = 0; i < n; i++) {
            float l = a[i];
            float r = b[i];
            d[i] = r > l ? r : l;
        }
    }

    private static void opCadd(final float[] d, final float[] a, final float k1, final int n) {
        for (int i = 0; i < n; i++) {
            d[i] = a[i] + k1;
        }
    }

    private static void opCsub(final float[] d, final float[] a, final float k1, final int n) {
        for (int i = 0; i < n; i++) {
            d[i] = k1 - a[i];
        }
    }

    private static void opCmul(final float[] d, final float[] a, final float k1, final int n) {
        for (int i = 0; i < n; i++) {
            d[i] = a[i] * k1;
        }
    }

    private static void opCdiv(final float[] d, final float[] a, final float k1, final int n) {
        for (int i = 0; i < n; i++) {
            d[i] = k1 / a[i];
        }
    }

    private static void opCmin(final float[] d, final float[] a, final float k1, final int n) {
        for (int i = 0; i < n; i++) {
            float l = a[i];
            d[i] = k1 < l ? k1 : l;
        }
    }

    private static void opCmax(final float[] d, final float[] a, final float k1, final int n) {
        for (int i = 0; i < n; i++) {
            float l = a[i];
            d[i] = k1 > l ? k1 : l;
        }
    }

    private static void opAbs(final float[] d, final float[] a, final int n) {
        for (int i = 0; i < n; i++) {
            d[i] = Math.abs(a[i]);
        }
    }

    private static void opCube(final float[] d, final float[] a, final int n) {
        for (int i = 0; i < n; i++) {
            d[i] = Mth.cube(a[i]);
        }
    }

    private static void opSquare(final float[] d, final float[] a, final int n) {
        for (int i = 0; i < n; i++) {
            d[i] = Mth.square(a[i]);
        }
    }

    private static void opLrelu(final float[] d, final float[] a, final float k1, final int n) {
        for (int i = 0; i < n; i++) {
            float v = a[i];
            d[i] = v > 0.0F ? v : v * k1;
        }
    }

    private static void opLog(final float[] d, final float[] a, final int n) {
        for (int i = 0; i < n; i++) {
            d[i] = (float)Math.log(a[i]);
        }
    }

    private static void opNeg(final float[] d, final float[] a, final int n) {
        for (int i = 0; i < n; i++) {
            d[i] = -a[i];
        }
    }

    private static void opRecip(final float[] d, final float[] a, final int n) {
        for (int i = 0; i < n; i++) {
            d[i] = 1.0F / a[i];
        }
    }

    private static void opSign(final float[] d, final float[] a, final int n) {
        for (int i = 0; i < n; i++) {
            d[i] = Math.signum(a[i]);
        }
    }

    private static void opSqrt(final float[] d, final float[] a, final int n) {
        for (int i = 0; i < n; i++) {
            d[i] = Mth.sqrt(a[i]);
        }
    }

    private static void opSqueeze(final float[] d, final float[] a, final int n) {
        for (int i = 0; i < n; i++) {
            d[i] = squeeze(a[i]);
        }
    }

    private static void opClamp(final float[] d, final float[] a, final float k1, final float k2, final int n) {
        for (int i = 0; i < n; i++) {
            d[i] = Mth.clamp(a[i], k1, k2);
        }
    }

    private static void opRchoice(final float[] d, final float[] a, final float[] b, final float[] c, final float k1, final float k2, final int n) {
        for (int i = 0; i < n; i++) {
            float input = a[i];
            d[i] = !(input >= k1) || !(input < k2) ? c[i] : b[i];
        }
    }

    private static void opRconst(final float[] d, final float[] a, final float k1, final float k2, final float k3, final float k4, final int n) {
        for (int i = 0; i < n; i++) {
            float input = a[i];
            d[i] = input >= k1 && input < k2 ? k3 : k4;
        }
    }
}
