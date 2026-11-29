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
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.util.Mth;

/**
 * Generates the lane form ({@link FusedKernels.Lanes}) of a fused region, or returns null when
 * the region has an op without an exact select-free form.
 *
 * <p>The region is split into a few counted loops over the lanes, every array indexed by the
 * same lane index (the shape C2 SuperWord packs). A subtree is computed inline in its parent's
 * loop while the loop touches at most {@link #BUDGET} arrays; otherwise it is written to a
 * scratch array by its own earlier loop. Per lane, every op keeps the scalar kernel's float
 * operations in the same order; only the selects change form:
 * <ul>
 * <li>{@code min}: {@code right < left ? right : left} equals {@code Math.min(left, right)}
 * unless right is NaN or left is +0 and right -0 (excluded statically: right proved never
 * -0);</li>
 * <li>{@code max}: {@code right > left ? right : left} equals {@code Math.max(left, right)}
 * unless right is NaN or left is -0 and right +0 (left proved never -0);</li>
 * <li>clamp / squeeze: min(max()) when lo is not +0 and lo <= hi;</li>
 * <li>range choice: {@link FusedKernels#rangeChoiceLane}, exact when the input is finite and the
 * branches are not NaN.</li>
 * </ul>
 * NaN handling: a lane is poisoned ({@code chk[l]} becomes NaN, via {@code + v * 0}) when a
 * range choice input is not finite or a branch is NaN or infinite, or when the region's value is.
 * Every other lane op propagates NaN (Math.min/max included), so a NaN that Math.min/max
 * produce where the select would not reaches either a range choice operand or the region's
 * value, and is caught there.
 * A poisoned lane makes its block fall back to the scalar kernel ({@link FusedLanes}).
 */
final class FusedLaneGen {
    private FusedLaneGen() {
    }

    /** Most arrays one generated loop may touch (measured: 8 still packs, 13 does not). */
    private static final int BUDGET = Integer.getInteger("terrium.fusedTail.laneBudget", 6);
    private static final boolean FUSED_STEPS = Boolean.getBoolean("terrium.fusedTail.fusedSteps");
    private static final boolean STEPS_NO_ABS = !Boolean.getBoolean("terrium.fusedTail.stepsAlone");
    /** Most op cost per loop: above about this C2 stops unrolling the body, and nothing packs. */
    private static final int COST_LIMIT = Integer.getInteger("terrium.fusedTail.laneCost", 24);

    private static final ClassDesc CD_KERNELS = ClassDesc.of(FusedKernels.class.getName());
    private static final ClassDesc CD_LANES = ClassDesc.of(FusedKernels.Lanes.class.getName());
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
    private static final MethodTypeDesc EVAL_LANES = MethodTypeDesc.of(
        ConstantDescs.CD_void, CD_FLOAT_ARRAY2, CD_FLOAT_ARRAY2, CD_FLOAT_ARRAY2, CD_FLOAT_ARRAY2, CD_FLOAT_ARRAY, CD_FLOAT_ARRAY, ConstantDescs.CD_int
    );
    /** Same parameters, static: one method per loop. */
    private static final MethodTypeDesc LOOP = EVAL_LANES;
    private static final int MAX_CLASS_BYTES = 7000;

    private static final int NEG_ZERO = Float.floatToRawIntBits(-0.0F);
    private static final int POS_ZERO = 0;

    // ---- analysis -----------------------------------------------------------------------

    /** Value is never -0 (NaN allowed). */
    private static boolean nz(final FusedKernels.Node n) {
        return switch (n.code) {
            case FusedKernels.CONST -> Float.floatToRawIntBits(n.k1) != NEG_ZERO;
            case FusedKernels.INTERP, FusedKernels.BUFFER -> false;
            case FusedTail.ADD -> nz(n.a) || nz(n.b);
            case FusedTail.SUB -> nz(n.a);
            case FusedTail.CADD -> Float.floatToRawIntBits(n.k1) != NEG_ZERO || nz(n.a);
            case FusedTail.CSUB -> Float.floatToRawIntBits(n.k1) != NEG_ZERO;
            case FusedTail.MIN, FusedTail.MAX -> nz(n.a) && nz(n.b);
            case FusedTail.CMIN, FusedTail.CMAX -> nz(n.a) && Float.floatToRawIntBits(n.k1) != NEG_ZERO;
            case FusedTail.ABS, FusedTail.SQUARE, FusedTail.SQUEEZE -> true;
            case FusedTail.CLAMP -> nz(n.a) && Float.floatToRawIntBits(n.k1) != NEG_ZERO && Float.floatToRawIntBits(n.k2) != NEG_ZERO;
            case FusedTail.RCHOICE -> nz(n.b) && nz(n.c);
            case FusedTail.RCONST -> Float.floatToRawIntBits(n.k3) != NEG_ZERO && Float.floatToRawIntBits(n.k4) != NEG_ZERO;
            default -> nn(n);
        };
    }

    /** Value is +0, positive or NaN: never negative, never -0. */
    private static boolean nn(final FusedKernels.Node n) {
        return switch (n.code) {
            case FusedKernels.CONST -> Float.floatToRawIntBits(n.k1) >= 0;
            case FusedKernels.INTERP, FusedKernels.BUFFER -> false;
            case FusedTail.ABS, FusedTail.SQUARE -> true;
            case FusedTail.ADD, FusedTail.MUL, FusedTail.DIV -> nn(n.a) && nn(n.b);
            case FusedTail.CADD, FusedTail.CMUL -> nn(n.a) && Float.floatToRawIntBits(n.k1) >= 0;
            case FusedTail.CDIV -> nn(n.a) && Float.floatToRawIntBits(n.k1) >= 0;
            case FusedTail.MAX -> nn(n.a);
            case FusedTail.CMAX -> nn(n.a);
            case FusedTail.MIN -> nn(n.a) && nn(n.b);
            case FusedTail.CMIN -> nn(n.a) && Float.floatToRawIntBits(n.k1) >= 0;
            case FusedTail.CUBE -> nn(n.a);
            case FusedTail.CLAMP -> Float.floatToRawIntBits(n.k1) >= 0 && Float.floatToRawIntBits(n.k1) != POS_ZERO;
            case FusedTail.RCHOICE -> nn(n.b) && nn(n.c);
            case FusedTail.RCONST -> Float.floatToRawIntBits(n.k3) >= 0 && Float.floatToRawIntBits(n.k4) >= 0;
            default -> false;
        };
    }

    /** Whether every op below {@code n} has an exact lane form. */
    private static boolean supported(final FusedKernels.Node n) {
        switch (n.code) {
            case FusedKernels.CONST, FusedKernels.INTERP, FusedKernels.BUFFER:
                return true;
            case FusedTail.ADD, FusedTail.SUB, FusedTail.MUL, FusedTail.DIV:
                return supported(n.a) && supported(n.b);
            case FusedTail.MIN:
                return nz(n.b) && supported(n.a) && supported(n.b);
            case FusedTail.MAX:
                return nz(n.a) && supported(n.a) && supported(n.b);
            case FusedTail.CMIN:
                return !Float.isNaN(n.k1) && Float.floatToRawIntBits(n.k1) != NEG_ZERO && supported(n.a);
            case FusedTail.CMAX:
                return !Float.isNaN(n.k1) && (Float.floatToRawIntBits(n.k1) != POS_ZERO || nz(n.a)) && supported(n.a);
            case FusedTail.CADD, FusedTail.CSUB, FusedTail.CMUL, FusedTail.CDIV, FusedTail.ABS, FusedTail.CUBE, FusedTail.SQUARE, FusedTail.NEG, FusedTail.RECIP,
                FusedTail.SQUEEZE:
                return supported(n.a);
            case FusedTail.CLAMP:
                return !Float.isNaN(n.k1) && !Float.isNaN(n.k2) && n.k1 <= n.k2 && Float.floatToRawIntBits(n.k1) != POS_ZERO && supported(n.a);
            case FusedTail.RCHOICE:
                return !Float.isNaN(n.k1) && !Float.isNaN(n.k2) && supported(n.a) && supported(n.b) && supported(n.c);
            case FusedTail.RCONST:
                return !Float.isNaN(n.k1) && !Float.isNaN(n.k2) && !Float.isNaN(n.k3) && !Float.isNaN(n.k4) && supported(n.a);
            default:
                return false;
        }
    }

    private static List<FusedKernels.Node> children(final FusedKernels.Node n) {
        List<FusedKernels.Node> out = new ArrayList<>(3);
        if (n.a != null) {
            out.add(n.a);
        }

        if (n.b != null) {
            out.add(n.b);
        }

        if (n.c != null) {
            out.add(n.c);
        }

        return out;
    }

    private static boolean isOp(final FusedKernels.Node n) {
        return n.code >= 0;
    }

    /** Whether the op poisons the lane on some operand (it then touches {@code chk}). */
    private static boolean guards(final FusedKernels.Node n) {
        return n.code == FusedTail.RCHOICE || n.code == FusedTail.RCONST;
    }

    // ---- clustering ----------------------------------------------------------------------

    /** Array keys: "q"+k / "s"+k interpolator chain, "g"+b gathered leaf, "t"+i temp, "chk". */
    private static final class Plan {
        final Map<FusedKernels.Node, Integer> temp = new IdentityHashMap<>();
        /** Materialized nodes in evaluation order (children first); the last one is the root value. */
        final List<FusedKernels.Node> loops = new ArrayList<>();
        final Map<FusedKernels.Node, Set<String>> arrays = new IdentityHashMap<>();
        /** Op cost of a node's inline subtree (leaves 0). */
        final Map<FusedKernels.Node, Integer> cost = new IdentityHashMap<>();
        int temps;
    }

    /** Rough size of an op's lane form in C2 nodes, poison included. */
    private static int opCost(final FusedKernels.Node n) {
        return switch (n.code) {
            case FusedTail.MIN, FusedTail.MAX -> 4;
            case FusedTail.CMIN, FusedTail.CMAX, FusedTail.CUBE, FusedTail.SQUARE, FusedTail.CLAMP, FusedTail.SUB -> 2;
            case FusedTail.SQUEEZE -> 7;
            case FusedTail.RCHOICE -> 20;
            case FusedTail.RCONST -> 16;
            default -> 1;
        };
    }

    /** Arrays the inline subtree of {@code n} reads (not counting its own output). */
    private static Set<String> cluster(final FusedKernels.Node n, final Plan plan) {
        Set<String> own = new LinkedHashSet<>();
        switch (n.code) {
            case FusedKernels.INTERP -> {
                own.add("q" + n.index);
                if (FUSED_STEPS) {
                    own.add("s" + n.index);
                }
                return own;
            }
            case FusedKernels.BUFFER -> {
                own.add("g" + n.index);
                return own;
            }
            case FusedKernels.CONST -> {
                return own;
            }
            default -> {
            }
        }

        List<FusedKernels.Node> kids = children(n);
        List<Set<String>> kidSets = new ArrayList<>();
        for (FusedKernels.Node kid : kids) {
            kidSets.add(cluster(kid, plan));
        }

        boolean[] cut = new boolean[kids.size()];
        while (true) {
            own.clear();
            if (guards(n)) {
                own.add("chk");
            }

            int cost = opCost(n);
            for (int i = 0; i < kids.size(); i++) {
                if (cut[i]) {
                    own.add("t" + plan.temp.get(kids.get(i)));
                } else {
                    own.addAll(kidSets.get(i));
                    cost += plan.cost.getOrDefault(kids.get(i), 0);
                }
            }

            plan.cost.put(n, cost);
            // +1: the loop's output
            if (own.size() + 1 <= BUDGET && cost <= COST_LIMIT) {
                return own;
            }

            int best = -1;
            for (int i = 0; i < kids.size(); i++) {
                if (!cut[i] && isOp(kids.get(i)) && (best < 0 || weight(kids.get(i), kidSets.get(i), plan) > weight(kids.get(best), kidSets.get(best), plan))) {
                    best = i;
                }
            }

            if (best < 0) {
                // only leaves left: accept an over-budget loop
                return own;
            }

            cut[best] = true;
            materialize(kids.get(best), kidSets.get(best), plan);
        }
    }

    private static int weight(final FusedKernels.Node n, final Set<String> arrays, final Plan plan) {
        return arrays.size() * 64 + plan.cost.getOrDefault(n, 0);
    }

    private static void materialize(final FusedKernels.Node n, final Set<String> arrays, final Plan plan) {
        plan.temp.put(n, plan.temps++);
        plan.arrays.put(n, arrays);
        plan.loops.add(n);
    }

    // ---- build ---------------------------------------------------------------------------

    static FusedKernels.LanePlan build(final FusedKernels.Node root, final int interps, final int buffers) throws Throwable {
        if (!isOp(root) || !supported(root)) {
            return null;
        }

        // root add of a buffer leaf: folded into the transpose
        FusedKernels.Node body = root;
        int foldLeaf = -1;
        boolean foldFirst = false;
        if (root.code == FusedTail.ADD && root.b.code == FusedKernels.BUFFER) {
            foldLeaf = root.b.index;
            body = root.a;
        } else if (root.code == FusedTail.ADD && root.a.code == FusedKernels.BUFFER) {
            foldLeaf = root.a.index;
            foldFirst = true;
            body = root.b;
        }

        Plan plan = new Plan();
        Set<String> rootArrays = cluster(body, plan);
        rootArrays.add("chk");
        plan.arrays.put(body, rootArrays);
        plan.loops.add(body);

        // interpolator uses: a chain advances in the (single) loop that reads it
        int[] uses = new int[interps];
        countUses(body, uses);
        Map<FusedKernels.Node, List<Integer>> stepIn = new IdentityHashMap<>();
        List<Integer> stepAlone = new ArrayList<>();
        for (int k = 0; k < interps; k++) {
            FusedKernels.Node reader = null;
            for (FusedKernels.Node loop : plan.loops) {
                if (plan.arrays.get(loop).contains("q" + k)) {
                    reader = loop;
                    break;
                }
            }

            // measured (JDK 25.0.5 C2): a chain update next to Math.abs of chain values can stop the loop from packing
            if (uses[k] != 1 || reader == null || !(FUSED_STEPS || STEPS_NO_ABS && !hasAbs(reader, plan, true))) {
                stepAlone.add(k);
            } else {
                stepIn.computeIfAbsent(reader, x -> new ArrayList<>()).add(k);
            }
        }

        Set<Integer> gathered = new LinkedHashSet<>();
        for (FusedKernels.Node loop : plan.loops) {
            for (String a : plan.arrays.get(loop)) {
                if (a.startsWith("g")) {
                    gathered.add(Integer.parseInt(a.substring(1)));
                }
            }
        }

        final FusedKernels.Node bodyFinal = body;
        ClassLoader loader = FusedKernels.class.getClassLoader();
        ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(
            ClassHierarchyResolver.defaultResolver().orElse(ClassHierarchyResolver.ofClassLoading(loader))
        ));
        ClassDesc self = ClassDesc.of(FusedKernels.class.getPackageName() + ".FusedLaneImpl");
        byte[] bytes = cf.build(self, cb -> {
            cb.withFlags(AccessFlag.FINAL, AccessFlag.SYNTHETIC);
            cb.withInterfaceSymbols(CD_LANES);
            cb.withMethodBody(ConstantDescs.INIT_NAME, ConstantDescs.MTD_void, ClassFile.ACC_PUBLIC, code -> {
                code.aload(0);
                code.invokespecial(ConstantDescs.CD_Object, ConstantDescs.INIT_NAME, ConstantDescs.MTD_void);
                code.return_();
            });
            int loopCount = plan.loops.size();
            for (int i = 0; i < loopCount; i++) {
                final FusedKernels.Node loop = plan.loops.get(i);
                final boolean last = loop == bodyFinal;
                final List<Integer> steps = stepIn.getOrDefault(loop, List.of());
                cb.withMethodBody("loop" + i, LOOP, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code ->
                    emitLoop(code, loop, plan, steps, last ? -1 : plan.temp.get(loop))
                );
            }

            for (int i = 0; i < stepAlone.size(); i++) {
                final int k = stepAlone.get(i);
                cb.withMethodBody("step" + i, LOOP, ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC, code -> emitStep(code, k));
            }

            cb.withMethodBody("evalLanes", EVAL_LANES, ClassFile.ACC_PUBLIC, code -> {
                for (int i = 0; i < loopCount; i++) {
                    for (int p = 1; p <= 7; p++) {
                        if (p == 7) {
                            code.iload(p);
                        } else {
                            code.aload(p);
                        }
                    }

                    code.invokestatic(self, "loop" + i, LOOP);
                }

                for (int i = 0; i < stepAlone.size(); i++) {
                    for (int p = 1; p <= 7; p++) {
                        if (p == 7) {
                            code.iload(p);
                        } else {
                            code.aload(p);
                        }
                    }

                    code.invokestatic(self, "step" + i, LOOP);
                }

                code.return_();
            });
        });

        if (bytes.length > MAX_CLASS_BYTES) {
            return null;
        }

        MethodHandles.Lookup lookup = MethodHandles.lookup().defineHiddenClass(bytes, true);
        FusedKernels.Lanes lanes = (FusedKernels.Lanes)lookup.findConstructor(lookup.lookupClass(), java.lang.invoke.MethodType.methodType(void.class)).invoke();
        int[] gather = gathered.stream().mapToInt(Integer::intValue).toArray();
        StringBuilder describe = new StringBuilder();
        for (int i = 0; i < plan.loops.size(); i++) {
            FusedKernels.Node loop = plan.loops.get(i);
            describe.append("loop").append(i).append(' ').append(show(loop, plan, true)).append(' ').append(plan.arrays.get(loop))
                .append(" steps ").append(stepIn.getOrDefault(loop, List.of())).append('\n');
        }

        return new FusedKernels.LanePlan(lanes, interps, buffers, plan.temps, foldLeaf, foldFirst, gather, describe.toString());
    }

    private static String show(final FusedKernels.Node n, final Plan plan, final boolean top) {
        return switch (n.code) {
            case FusedKernels.INTERP -> "I" + n.index;
            case FusedKernels.BUFFER -> "B" + n.index;
            case FusedKernels.CONST -> Float.toString(n.k1);
            default -> {
                if (!top && plan.temp.containsKey(n)) {
                    yield "t" + plan.temp.get(n);
                }

                StringBuilder sb = new StringBuilder("op").append(n.code).append('(');
                for (FusedKernels.Node kid : children(n)) {
                    sb.append(show(kid, plan, false)).append(',');
                }

                yield sb.append(')').toString();
            }
        };
    }

    private static boolean hasAbs(final FusedKernels.Node n, final Plan plan, final boolean top) {
        if (!isOp(n) || !top && plan.temp.containsKey(n)) {
            return false;
        }

        if (n.code == FusedTail.ABS) {
            return true;
        }

        for (FusedKernels.Node kid : children(n)) {
            if (hasAbs(kid, plan, false)) {
                return true;
            }
        }

        return false;
    }

    private static void countUses(final FusedKernels.Node n, final int[] uses) {
        if (n.code == FusedKernels.INTERP) {
            uses[n.index]++;
            return;
        }

        for (FusedKernels.Node kid : children(n)) {
            countUses(kid, uses);
        }
    }

    // ---- emission ------------------------------------------------------------------------

    // params of every loop method (static): 0 q, 1 s, 2 leaves, 3 tmp, 4 out, 5 chk, 6 n
    private static final int P_Q = 0, P_S = 1, P_LEAVES = 2, P_TMP = 3, P_OUT = 4, P_CHK = 5, P_N = 6;

    private static final class Ctx {
        final Map<String, Integer> arrayLocal = new java.util.HashMap<>();
        final Map<Integer, Integer> interpValue = new java.util.HashMap<>();
        Plan plan;
        int lane;
        int poison;
        int next;
    }

    private static void loadArray(final CodeBuilder code, final Ctx ctx, final String key) {
        if (ctx.arrayLocal.containsKey(key)) {
            return;
        }

        int local = ctx.next++;
        switch (key.charAt(0)) {
            case 'q' -> {
                code.aload(P_Q);
                code.loadConstant(Integer.parseInt(key.substring(1)));
                code.aaload();
            }
            case 's' -> {
                code.aload(P_S);
                code.loadConstant(Integer.parseInt(key.substring(1)));
                code.aaload();
            }
            case 'g' -> {
                code.aload(P_LEAVES);
                code.loadConstant(Integer.parseInt(key.substring(1)));
                code.aaload();
            }
            case 't' -> {
                code.aload(P_TMP);
                code.loadConstant(Integer.parseInt(key.substring(1)));
                code.aaload();
            }
            case 'c' -> code.aload(P_CHK);
            case 'o' -> code.aload(P_OUT);
            default -> throw new IllegalStateException(key);
        }

        code.astore(local);
        ctx.arrayLocal.put(key, local);
    }

    private static void emitStep(final CodeBuilder code, final int k) {
        Ctx ctx = new Ctx();
        ctx.next = 7;
        loadArray(code, ctx, "q" + k);
        loadArray(code, ctx, "s" + k);
        int q = ctx.arrayLocal.get("q" + k);
        int s = ctx.arrayLocal.get("s" + k);
        int lane = ctx.next++;
        Label top = code.newLabel();
        Label end = code.newLabel();
        code.iconst_0();
        code.istore(lane);
        code.labelBinding(top);
        code.iload(lane);
        code.iload(P_N);
        code.if_icmpge(end);
        code.aload(q);
        code.iload(lane);
        code.aload(q);
        code.iload(lane);
        code.faload();
        code.aload(s);
        code.iload(lane);
        code.faload();
        code.fadd();
        code.fastore();
        code.iinc(lane, 1);
        code.goto_(top);
        code.labelBinding(end);
        code.return_();
    }

    /** One loop: {@code dst[l] = inline expr of node}; dst is temp {@code tempOut} or the out array (-1). */
    private static void emitLoop(final CodeBuilder code, final FusedKernels.Node node, final Plan plan, final List<Integer> steps, final int tempOut) {
        Ctx ctx = new Ctx();
        ctx.plan = plan;
        ctx.next = 7;
        Set<String> arrays = plan.arrays.get(node);
        for (String a : arrays) {
            loadArray(code, ctx, a);
        }

        for (int k : steps) {
            loadArray(code, ctx, "s" + k);
        }

        String dstKey = tempOut < 0 ? "o" : "t" + tempOut;
        loadArray(code, ctx, dstKey);
        final boolean chk = arrays.contains("chk");
        ctx.lane = ctx.next++;
        ctx.poison = ctx.next++;
        // interpolator values read at the top of the body
        for (String a : arrays) {
            if (a.charAt(0) == 'q') {
                ctx.interpValue.put(Integer.parseInt(a.substring(1)), ctx.next++);
            }
        }

        Label top = code.newLabel();
        Label end = code.newLabel();
        code.iconst_0();
        code.istore(ctx.lane);
        code.labelBinding(top);
        code.iload(ctx.lane);
        code.iload(P_N);
        code.if_icmpge(end);
        for (Map.Entry<Integer, Integer> e : ctx.interpValue.entrySet()) {
            code.aload(ctx.arrayLocal.get("q" + e.getKey()));
            code.iload(ctx.lane);
            code.faload();
            code.fstore(e.getValue());
        }

        if (chk) {
            code.fconst_0();
            code.fstore(ctx.poison);
        }

        code.aload(ctx.arrayLocal.get(dstKey));
        code.iload(ctx.lane);
        emit(code, node, ctx, true);
        if (tempOut < 0) {
            // the region's value: catches every NaN a Math.min/max produced where the select would not
            poison(code, ctx);
        }

        code.fastore();
        if (chk) {
            // chk[l] = chk[l] + poison
            int c = ctx.arrayLocal.get("chk");
            code.aload(c);
            code.iload(ctx.lane);
            code.aload(c);
            code.iload(ctx.lane);
            code.faload();
            code.fload(ctx.poison);
            code.fadd();
            code.fastore();
        }

        for (int k : steps) {
            // q[l] = value + s[l]
            code.aload(ctx.arrayLocal.get("q" + k));
            code.iload(ctx.lane);
            code.fload(ctx.interpValue.get(k));
            code.aload(ctx.arrayLocal.get("s" + k));
            code.iload(ctx.lane);
            code.faload();
            code.fadd();
            code.fastore();
        }

        code.iinc(ctx.lane, 1);
        code.goto_(top);
        code.labelBinding(end);
        code.return_();
    }

    /** Pushes {@code value * 0} into the lane's poison (NaN iff value is NaN or infinite); value stays on the stack. */
    private static void poison(final CodeBuilder code, final Ctx ctx) {
        code.dup();
        code.fconst_0();
        code.fmul();
        code.fload(ctx.poison);
        code.fadd();
        code.fstore(ctx.poison);
    }

    private static void emit(final CodeBuilder code, final FusedKernels.Node node, final Ctx ctx, final boolean top) {
        switch (node.code) {
            case FusedKernels.INTERP -> {
                code.fload(ctx.interpValue.get(node.index));
                return;
            }
            case FusedKernels.BUFFER -> {
                code.aload(ctx.arrayLocal.get("g" + node.index));
                code.iload(ctx.lane);
                code.faload();
                return;
            }
            case FusedKernels.CONST -> {
                code.loadConstant(node.k1);
                return;
            }
            default -> {
            }
        }

        if (!top && ctx.plan.temp.containsKey(node)) {
            code.aload(ctx.arrayLocal.get("t" + ctx.plan.temp.get(node)));
            code.iload(ctx.lane);
            code.faload();
            return;
        }

        switch (node.code) {
            case FusedTail.ADD -> {
                emit(code, node.a, ctx, false);
                emit(code, node.b, ctx, false);
                code.fadd();
            }
            case FusedTail.SUB -> {
                emit(code, node.a, ctx, false);
                emit(code, node.b, ctx, false);
                code.fneg();
                code.fadd();
            }
            case FusedTail.MUL -> {
                emit(code, node.a, ctx, false);
                emit(code, node.b, ctx, false);
                code.fmul();
            }
            case FusedTail.DIV -> {
                emit(code, node.a, ctx, false);
                emit(code, node.b, ctx, false);
                code.fdiv();
            }
            case FusedTail.MIN, FusedTail.MAX -> {
                emit(code, node.a, ctx, false);
                emit(code, node.b, ctx, false);
                code.invokestatic(CD_MATH, node.code == FusedTail.MIN ? "min" : "max", F_FF);
            }
            case FusedTail.CADD -> {
                emit(code, node.a, ctx, false);
                code.loadConstant(node.k1);
                code.fadd();
            }
            case FusedTail.CSUB -> {
                code.loadConstant(node.k1);
                emit(code, node.a, ctx, false);
                code.fsub();
            }
            case FusedTail.CMUL -> {
                emit(code, node.a, ctx, false);
                code.loadConstant(node.k1);
                code.fmul();
            }
            case FusedTail.CDIV -> {
                code.loadConstant(node.k1);
                emit(code, node.a, ctx, false);
                code.fdiv();
            }
            case FusedTail.CMIN, FusedTail.CMAX -> {
                emit(code, node.a, ctx, false);
                code.loadConstant(node.k1);
                code.invokestatic(CD_MATH, node.code == FusedTail.CMIN ? "min" : "max", F_FF);
            }
            case FusedTail.ABS -> {
                emit(code, node.a, ctx, false);
                code.invokestatic(CD_MATH, "abs", F_F);
            }
            case FusedTail.CUBE -> {
                emit(code, node.a, ctx, false);
                code.invokestatic(CD_MTH, "cube", F_F);
            }
            case FusedTail.SQUARE -> {
                emit(code, node.a, ctx, false);
                code.invokestatic(CD_MTH, "square", F_F);
            }
            case FusedTail.NEG -> {
                emit(code, node.a, ctx, false);
                code.fneg();
            }
            case FusedTail.RECIP -> {
                code.loadConstant(1.0F);
                emit(code, node.a, ctx, false);
                code.fdiv();
            }
            case FusedTail.SQUEEZE -> {
                emit(code, node.a, ctx, false);
                code.invokestatic(CD_KERNELS, "squeezeLane", F_F);
            }
            case FusedTail.CLAMP -> {
                emit(code, node.a, ctx, false);
                code.loadConstant(node.k1);
                code.loadConstant(node.k2);
                code.invokestatic(CD_KERNELS, "clampLane", F_FFF);
            }
            case FusedTail.RCHOICE -> {
                // scalar order: input, whenInRange, whenOutOfRange
                emit(code, node.a, ctx, false);
                poison(code, ctx);
                emit(code, node.b, ctx, false);
                poison(code, ctx);
                emit(code, node.c, ctx, false);
                poison(code, ctx);
                code.loadConstant(node.k1);
                code.loadConstant(node.k2);
                code.invokestatic(CD_KERNELS, "rangeChoiceLane", F_FFFFF);
            }
            case FusedTail.RCONST -> {
                emit(code, node.a, ctx, false);
                poison(code, ctx);
                code.loadConstant(node.k3);
                code.loadConstant(node.k4);
                code.loadConstant(node.k1);
                code.loadConstant(node.k2);
                code.invokestatic(CD_KERNELS, "rangeChoiceLane", F_FFFFF);
            }
            default -> throw new IllegalStateException("bad op " + node.code);
        }
    }
}
