package dev.terrium.mod.density;

import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Label;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.AccessFlag;
import java.util.List;
import net.minecraft.util.Mth;

/**
 * Straight-line per-element code for a fused tail: one hidden class per region, defined while
 * the region is built (under vanilla's compile lock). The generated
 * {@link Kernel#eval} runs the region's expression once per element of a column, with every
 * intermediate in a JVM local or on the operand stack. Each op is the formula of its vanilla
 * volume loop (the helpers below), so values are identical to {@link FusedTail}'s interpreter.
 */
public final class FusedKernels {
    private FusedKernels() {
    }

    /** One fused column: {@code out[base + i] = expr(i)} for {@code i < n}. */
    public interface Kernel {
        void eval(float[][] interpColumns, float[][] bufferLeaves, int base, float[] out, int n);

        /**
         * One fused column with the interpolators' serial chains run inline: for each cell
         * {@code cy}, each interpolator k starts at {@code bottom + step * runY0[cy]} with
         * {@code step = (levels[k][upper[cy]] - levels[k][cy]) * cellSizeYInv} (vanilla's
         * expressions) and adds {@code step} per element, for elements
         * {@code base + runOutY[cy] + runY0[cy] .. base + runOutY[cy] + runY1[cy]}. Only valid when
         * every interpolator has the same Y cell geometry.
         */
        void evalCells(
            float[][] levels, float[][] bufferLeaves, int base, float[] out, int[] runOutY, int[] runY0, int[] runY1, int[] upper, int cellCountY, float cellSizeYInv
        );
    }

    /**
     * Superclass of every generated scalar kernel: carries the optional lane kernel of the same
     * region (set while the region is built, before the kernel is published).
     */
    public abstract static class Generated implements Kernel {
        LanePlan lanePlan;

        protected Generated() {
        }
    }

    /**
     * Lane form of a region (see {@link FusedLanes}): lanes are independent (column, cell) chains
     * of a block of output columns; one call evaluates element {@code j} of every lane's cell.
     * For each lane {@code l < n}: {@code out[l] = expr(l)}, then every interpolator chain
     * advances {@code q[k][l] += s[k][l]}. {@code leaves[b]} holds buffer leaf {@code b} at
     * element {@code j} of each lane; {@code tmp} is per-call scratch; {@code chk[l]} becomes
     * NaN when a lane met an input for which the vector select forms are not exact.
     */
    public interface Lanes {
        void evalLanes(float[][] q, float[][] s, float[][] leaves, float[][] tmp, float[] out, float[] chk, int n);
    }

    /** How a generated lane kernel is driven. */
    static final class LanePlan {
        final Lanes lanes;
        final int interps;
        final int buffers;
        final int temps;
        /** Buffer leaf added by the root after the lane kernel (folded into the transpose), or -1. */
        final int foldLeaf;
        /** The folded leaf is the left operand of the root add. */
        final boolean foldLeafFirst;
        /** Buffer leaves read inside the lane kernel (transposed into lane order per block). */
        final int[] gather;
        /** The loops, for diagnostics. */
        final String describe;

        LanePlan(
            final Lanes lanes, final int interps, final int buffers, final int temps, final int foldLeaf, final boolean foldLeafFirst, final int[] gather,
            final String describe
        ) {
            this.describe = describe;
            this.lanes = lanes;
            this.interps = interps;
            this.buffers = buffers;
            this.temps = temps;
            this.foldLeaf = foldLeaf;
            this.foldLeafFirst = foldLeafFirst;
            this.gather = gather;
        }
    }

    /** Expression node handed to the generator. */
    public static final class Node {
        /** -1 interpolator column, -2 buffer leaf, -3 constant, else an op code of {@link FusedTail}. */
        final int code;
        final int index;
        final float k1;
        final float k2;
        final float k3;
        final float k4;
        final Node a;
        final Node b;
        final Node c;

        Node(final int code, final int index, final float k1, final float k2, final float k3, final float k4, final Node a, final Node b, final Node c) {
            this.code = code;
            this.index = index;
            this.k1 = k1;
            this.k2 = k2;
            this.k3 = k3;
            this.k4 = k4;
            this.a = a;
            this.b = b;
            this.c = c;
        }
    }

    static final int INTERP = -1;
    static final int BUFFER = -2;
    static final int CONST = -3;

    // ---- helpers: vanilla volume-path formulas ------------------------------------------

    public static float min(final float left, final float right) {
        return right < left ? right : left;
    }

    public static float max(final float left, final float right) {
        return right > left ? right : left;
    }

    public static float leakyRelu(final float input, final float negativeFactor) {
        return input > 0.0F ? input : input * negativeFactor;
    }

    public static float log(final float input) {
        return (float)Math.log(input);
    }

    public static float squeeze(final float input) {
        float clampedInput = Mth.clamp(input, -1.0F, 1.0F);
        return clampedInput / 2.0F - Mth.cube(clampedInput) / 24.0F;
    }

    public static float rangeChoice(final float input, final float whenIn, final float whenOut, final float minInclusive, final float maxExclusive) {
        return !(input >= minInclusive) || !(input < maxExclusive) ? whenOut : whenIn;
    }

    public static float rangeChoiceConst(final float input, final float minInclusive, final float maxExclusive, final float whenIn, final float whenOut) {
        return input >= minInclusive && input < maxExclusive ? whenIn : whenOut;
    }

    // ---- lane helpers: select-free forms, exact under the conditions the generator checks ----

    private static final float LANE_SCALE = 0x1p100f;

    /** {@code Mth.clamp(input, -1, 1)} as min(max()) (lo is -1, so exact incl. NaN and -0), then vanilla's squeeze; {@code / 2.0F} is {@code * 0.5F} (exact). */
    public static float squeezeLane(final float input) {
        float clampedInput = Math.min(Math.max(input, -1.0F), 1.0F);
        return clampedInput * 0.5F - clampedInput * clampedInput * clampedInput / 24.0F;
    }

    /** {@code Mth.clamp}; exact when {@code lo <= hi}, neither is NaN and {@code lo} is not +0. */
    public static float clampLane(final float input, final float lo, final float hi) {
        return Math.min(Math.max(input, lo), hi);
    }

    /**
     * {@code input >= lo && input < hi ? whenIn : whenOut}, exact when {@code input} is finite,
     * {@code whenIn} / {@code whenOut} are not NaN and {@code lo} / {@code hi} are not NaN: the
     * scaled differences are at least 2^51 in magnitude unless zero (equal operands), so
     * {@code m} is +inf exactly when the input is in range and -inf otherwise.
     */
    public static float rangeChoiceLane(final float input, final float whenIn, final float whenOut, final float lo, final float hi) {
        float m = Math.min((input - lo) * LANE_SCALE * LANE_SCALE + 1.0F, (hi - input) * LANE_SCALE * LANE_SCALE - 1.0F) * Float.POSITIVE_INFINITY;
        return Math.max(Math.min(whenIn, m), Math.min(whenOut, -m));
    }

    // ---- generation ----------------------------------------------------------------------

    private static final ClassDesc CD_SELF = ClassDesc.of(FusedKernels.class.getName());
    private static final ClassDesc CD_KERNEL = ClassDesc.of(Kernel.class.getName());
    private static final ClassDesc CD_GENERATED = ClassDesc.of(Generated.class.getName());
    private static final ClassDesc CD_LANES = ClassDesc.of(Lanes.class.getName());
    private static final ClassDesc CD_MTH = ClassDesc.of(Mth.class.getName());
    private static final ClassDesc CD_MATH = ClassDesc.of("java.lang.Math");
    private static final ClassDesc CD_FLOAT_ARRAY = ConstantDescs.CD_float.arrayType();
    private static final ClassDesc CD_FLOAT_ARRAY2 = CD_FLOAT_ARRAY.arrayType();
    private static final MethodTypeDesc F_F = MethodTypeDesc.of(ConstantDescs.CD_float, ConstantDescs.CD_float);
    private static final MethodTypeDesc F_FF = MethodTypeDesc.of(ConstantDescs.CD_float, ConstantDescs.CD_float, ConstantDescs.CD_float);
    private static final MethodTypeDesc F_FFF = MethodTypeDesc.of(ConstantDescs.CD_float, ConstantDescs.CD_float, ConstantDescs.CD_float, ConstantDescs.CD_float);
    private static final MethodTypeDesc F_FFFFF = MethodTypeDesc.of(
        ConstantDescs.CD_float, ConstantDescs.CD_float, ConstantDescs.CD_float, ConstantDescs.CD_float, ConstantDescs.CD_float, ConstantDescs.CD_float
    );
    private static final MethodTypeDesc EVAL = MethodTypeDesc.of(
        ConstantDescs.CD_void, CD_FLOAT_ARRAY2, CD_FLOAT_ARRAY2, ConstantDescs.CD_int, CD_FLOAT_ARRAY, ConstantDescs.CD_int
    );
    private static final ClassDesc CD_INT_ARRAY = ConstantDescs.CD_int.arrayType();
    private static final MethodTypeDesc EVAL_CELLS = MethodTypeDesc.of(
        ConstantDescs.CD_void,
        CD_FLOAT_ARRAY2,
        CD_FLOAT_ARRAY2,
        ConstantDescs.CD_int,
        CD_FLOAT_ARRAY,
        CD_INT_ARRAY,
        CD_INT_ARRAY,
        CD_INT_ARRAY,
        CD_INT_ARRAY,
        ConstantDescs.CD_int,
        ConstantDescs.CD_float
    );

    /** How a leaf is read inside a generated loop. */
    private interface Leaves {
        void interp(CodeBuilder code, int index);

        void buffer(CodeBuilder code, int index);
    }
    /** Generated methods above this many bytes are not built (HugeMethodLimit is 8000). */
    private static final int MAX_CODE_BYTES = 6000;

    /**
     * Builds the kernel for {@code root}, or returns null (the caller keeps the interpreter)
     * when the code would be too large or anything fails.
     */
    static Kernel build(final Node root, final int interps, final int buffers) throws Throwable {
        ClassLoader loader = FusedKernels.class.getClassLoader();
        ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(
            ClassHierarchyResolver.defaultResolver().orElse(ClassHierarchyResolver.ofClassLoading(loader))
        ));
        ClassDesc self = ClassDesc.of(FusedKernels.class.getPackageName() + ".FusedKernelImpl");
        int[] codeSize = new int[1];
        byte[] bytes = cf.build(self, cb -> {
            cb.withFlags(AccessFlag.FINAL, AccessFlag.SYNTHETIC);
            cb.withSuperclass(CD_GENERATED);
            cb.withMethodBody(ConstantDescs.INIT_NAME, ConstantDescs.MTD_void, ClassFile.ACC_PUBLIC, code -> {
                code.aload(0);
                code.invokespecial(CD_GENERATED, ConstantDescs.INIT_NAME, ConstantDescs.MTD_void);
                code.return_();
            });
            cb.withMethodBody("eval", EVAL, ClassFile.ACC_PUBLIC, code -> {
                // locals: 0 this, 1 interpColumns, 2 bufferLeaves, 3 base, 4 out, 5 n
                int next = 6;
                int[] interpLocal = new int[interps];
                for (int i = 0; i < interps; i++) {
                    interpLocal[i] = next++;
                    code.aload(1);
                    code.loadConstant(i);
                    code.aaload();
                    code.astore(interpLocal[i]);
                }

                int[] bufferLocal = new int[buffers];
                for (int i = 0; i < buffers; i++) {
                    bufferLocal[i] = next++;
                    code.aload(2);
                    code.loadConstant(i);
                    code.aaload();
                    code.astore(bufferLocal[i]);
                }

                int iLocal = next++;
                int jLocal = next++;
                Label top = code.newLabel();
                Label end = code.newLabel();
                code.iconst_0();
                code.istore(iLocal);
                code.labelBinding(top);
                code.iload(iLocal);
                code.iload(5);
                code.if_icmpge(end);
                code.iload(3);
                code.iload(iLocal);
                code.iadd();
                code.istore(jLocal);
                code.aload(4);
                code.iload(jLocal);
                emit(code, root, new Leaves() {
                    @Override
                    public void interp(final CodeBuilder c, final int index) {
                        c.aload(interpLocal[index]);
                        c.iload(iLocal);
                        c.faload();
                    }

                    @Override
                    public void buffer(final CodeBuilder c, final int index) {
                        c.aload(bufferLocal[index]);
                        c.iload(jLocal);
                        c.faload();
                    }
                });
                code.fastore();
                code.iinc(iLocal, 1);
                code.goto_(top);
                code.labelBinding(end);
                code.return_();
            });
            cb.withMethodBody("evalCells", EVAL_CELLS, ClassFile.ACC_PUBLIC, code -> emitEvalCells(code, root, interps, buffers));
        });

        // the eval body dominates the class; a coarse size bound is enough
        if (bytes.length > MAX_CODE_BYTES + 1000) {
            return null;
        }

        MethodHandles.Lookup lookup = MethodHandles.lookup().defineHiddenClass(bytes, true);
        Generated kernel = (Generated)lookup.findConstructor(lookup.lookupClass(), java.lang.invoke.MethodType.methodType(void.class)).invoke();
        if (!Boolean.getBoolean("terrium.fusedTail.noLanes")) {
            try {
                kernel.lanePlan = FusedLaneGen.build(root, interps, buffers);
            } catch (Throwable t) {
                kernel.lanePlan = null;
            }
        }

        return kernel;
    }

    private static void emitEvalCells(final CodeBuilder code, final Node root, final int interps, final int buffers) {
        // locals: 0 this, 1 levels, 2 bufferLeaves, 3 base, 4 out, 5 runOutY, 6 runY0, 7 runY1,
        // 8 upper, 9 cellCountY, 10 cellSizeYInv (float)
        int next = 11;
        int[] levelLocal = new int[interps];
        for (int i = 0; i < interps; i++) {
            levelLocal[i] = next++;
            code.aload(1);
            code.loadConstant(i);
            code.aaload();
            code.astore(levelLocal[i]);
        }

        int[] bufferLocal = new int[buffers];
        for (int i = 0; i < buffers; i++) {
            bufferLocal[i] = next++;
            code.aload(2);
            code.loadConstant(i);
            code.aaload();
            code.astore(bufferLocal[i]);
        }

        int[] qLocal = new int[interps];
        int[] sLocal = new int[interps];
        for (int i = 0; i < interps; i++) {
            qLocal[i] = next++;
            sLocal[i] = next++;
        }

        final int cyLocal = next++;
        final int y0Local = next++;
        final int upLocal = next++;
        final int oLocal = next++;
        final int endLocal = next++;
        Label cellTop = code.newLabel();
        Label cellEnd = code.newLabel();
        Label elemTop = code.newLabel();
        Label elemEnd = code.newLabel();

        code.iconst_0();
        code.istore(cyLocal);
        code.labelBinding(cellTop);
        code.iload(cyLocal);
        code.iload(9);
        code.if_icmpge(cellEnd);

        // y0 = runY0[cy]; up = upper[cy]
        code.aload(6);
        code.iload(cyLocal);
        code.iaload();
        code.istore(y0Local);
        code.aload(8);
        code.iload(cyLocal);
        code.iaload();
        code.istore(upLocal);
        // o = base + runOutY[cy] + y0; end = base + runOutY[cy] + runY1[cy] + 1
        code.iload(3);
        code.aload(5);
        code.iload(cyLocal);
        code.iaload();
        code.iadd();
        code.dup();
        code.iload(y0Local);
        code.iadd();
        code.istore(oLocal);
        code.aload(7);
        code.iload(cyLocal);
        code.iaload();
        code.iadd();
        code.iconst_1();
        code.iadd();
        code.istore(endLocal);

        for (int k = 0; k < interps; k++) {
            // s = (levels[k][up] - levels[k][cy]) * cellSizeYInv
            code.aload(levelLocal[k]);
            code.iload(upLocal);
            code.faload();
            code.aload(levelLocal[k]);
            code.iload(cyLocal);
            code.faload();
            code.fsub();
            code.fload(10);
            code.fmul();
            code.fstore(sLocal[k]);
            // q = bottom + s * y0
            code.aload(levelLocal[k]);
            code.iload(cyLocal);
            code.faload();
            code.fload(sLocal[k]);
            code.iload(y0Local);
            code.i2f();
            code.fmul();
            code.fadd();
            code.fstore(qLocal[k]);
        }

        code.labelBinding(elemTop);
        code.iload(oLocal);
        code.iload(endLocal);
        code.if_icmpge(elemEnd);
        code.aload(4);
        code.iload(oLocal);
        emit(code, root, new Leaves() {
            @Override
            public void interp(final CodeBuilder c, final int index) {
                c.fload(qLocal[index]);
            }

            @Override
            public void buffer(final CodeBuilder c, final int index) {
                c.aload(bufferLocal[index]);
                c.iload(oLocal);
                c.faload();
            }
        });
        code.fastore();
        for (int k = 0; k < interps; k++) {
            code.fload(qLocal[k]);
            code.fload(sLocal[k]);
            code.fadd();
            code.fstore(qLocal[k]);
        }

        code.iinc(oLocal, 1);
        code.goto_(elemTop);
        code.labelBinding(elemEnd);
        code.iinc(cyLocal, 1);
        code.goto_(cellTop);
        code.labelBinding(cellEnd);
        code.return_();
    }

    private static void emit(final CodeBuilder code, final Node node, final Leaves leaves) {
        switch (node.code) {
            case INTERP -> {
                leaves.interp(code, node.index);
                return;
            }
            case BUFFER -> {
                leaves.buffer(code, node.index);
                return;
            }
            case CONST -> {
                code.loadConstant(node.k1);
                return;
            }
            default -> {
            }
        }

        switch (node.code) {
            case FusedTail.ADD -> {
                emit(code, node.a, leaves);
                emit(code, node.b, leaves);
                code.fadd();
            }
            case FusedTail.SUB -> {
                emit(code, node.a, leaves);
                emit(code, node.b, leaves);
                code.fneg();
                code.fadd();
            }
            case FusedTail.MUL -> {
                emit(code, node.a, leaves);
                emit(code, node.b, leaves);
                code.fmul();
            }
            case FusedTail.DIV -> {
                emit(code, node.a, leaves);
                emit(code, node.b, leaves);
                code.fdiv();
            }
            case FusedTail.MIN, FusedTail.MAX -> {
                emit(code, node.a, leaves);
                emit(code, node.b, leaves);
                code.invokestatic(CD_SELF, node.code == FusedTail.MIN ? "min" : "max", F_FF);
            }
            case FusedTail.CADD -> {
                emit(code, node.a, leaves);
                code.loadConstant(node.k1);
                code.fadd();
            }
            case FusedTail.CSUB -> {
                code.loadConstant(node.k1);
                emit(code, node.a, leaves);
                code.fsub();
            }
            case FusedTail.CMUL -> {
                emit(code, node.a, leaves);
                code.loadConstant(node.k1);
                code.fmul();
            }
            case FusedTail.CDIV -> {
                code.loadConstant(node.k1);
                emit(code, node.a, leaves);
                code.fdiv();
            }
            case FusedTail.CMIN, FusedTail.CMAX -> {
                emit(code, node.a, leaves);
                code.loadConstant(node.k1);
                code.invokestatic(CD_SELF, node.code == FusedTail.CMIN ? "min" : "max", F_FF);
            }
            case FusedTail.ABS -> {
                emit(code, node.a, leaves);
                code.invokestatic(CD_MATH, "abs", F_F);
            }
            case FusedTail.CUBE -> {
                emit(code, node.a, leaves);
                code.invokestatic(CD_MTH, "cube", F_F);
            }
            case FusedTail.SQUARE -> {
                emit(code, node.a, leaves);
                code.invokestatic(CD_MTH, "square", F_F);
            }
            case FusedTail.LRELU -> {
                emit(code, node.a, leaves);
                code.loadConstant(node.k1);
                code.invokestatic(CD_SELF, "leakyRelu", F_FF);
            }
            case FusedTail.LOG -> {
                emit(code, node.a, leaves);
                code.invokestatic(CD_SELF, "log", F_F);
            }
            case FusedTail.NEG -> {
                emit(code, node.a, leaves);
                code.fneg();
            }
            case FusedTail.RECIP -> {
                code.loadConstant(1.0F);
                emit(code, node.a, leaves);
                code.fdiv();
            }
            case FusedTail.SIGN -> {
                emit(code, node.a, leaves);
                code.invokestatic(CD_MATH, "signum", F_F);
            }
            case FusedTail.SQRT -> {
                emit(code, node.a, leaves);
                code.invokestatic(CD_MTH, "sqrt", F_F);
            }
            case FusedTail.SQUEEZE -> {
                emit(code, node.a, leaves);
                code.invokestatic(CD_SELF, "squeeze", F_F);
            }
            case FusedTail.CLAMP -> {
                emit(code, node.a, leaves);
                code.loadConstant(node.k1);
                code.loadConstant(node.k2);
                code.invokestatic(CD_MTH, "clamp", F_FFF);
            }
            case FusedTail.RCHOICE -> {
                emit(code, node.a, leaves);
                emit(code, node.b, leaves);
                emit(code, node.c, leaves);
                code.loadConstant(node.k1);
                code.loadConstant(node.k2);
                code.invokestatic(CD_SELF, "rangeChoice", F_FFFFF);
            }
            case FusedTail.RCONST -> {
                emit(code, node.a, leaves);
                code.loadConstant(node.k1);
                code.loadConstant(node.k2);
                code.loadConstant(node.k3);
                code.loadConstant(node.k4);
                code.invokestatic(CD_SELF, "rangeChoiceConst", F_FFFFF);
            }
            default -> throw new IllegalStateException("bad op " + node.code);
        }
    }
}
