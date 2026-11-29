package dev.terrium.mod.material;

import java.util.Arrays;
import java.util.Set;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.MaterialRules;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.material.condition.AbovePreliminarySurfaceCondition;
import net.minecraft.world.level.levelgen.material.condition.BiomeCondition;
import net.minecraft.world.level.levelgen.placement.CaveSurface;
import net.minecraft.world.level.levelgen.material.condition.HoleCondition;
import net.minecraft.world.level.levelgen.material.condition.NoiseThresholdCondition;
import net.minecraft.world.level.levelgen.material.condition.SteepCondition;
import net.minecraft.world.level.levelgen.material.condition.WaterCondition;
import net.minecraft.world.level.levelgen.material.condition.ConditionEvaluator;
import net.minecraft.world.level.levelgen.material.condition.MaterialCondition;
import net.minecraft.world.level.levelgen.material.condition.NotCondition;
import net.minecraft.world.level.levelgen.material.condition.StoneDepthCondition;
import net.minecraft.world.level.levelgen.material.condition.VerticalGradientCondition;
import net.minecraft.world.level.levelgen.material.condition.YCondition;
import net.minecraft.world.level.levelgen.material.rule.BlockRule;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import org.jspecify.annotations.Nullable;

/**
 * Per-context Y masks for compiled material rules.
 *
 * <p>A mask is a {@code boolean[]} indexed by {@code blockY - volume.minBlockY()} over the
 * context's expected volume. {@code mask[i] == false} means: at that Y, evaluating the node
 * provably returns {@code null} (rules) / {@code false} (mayTrue) / {@code true} (mayFalse)
 * and has no observable side effect. A {@code null} mask means "unknown / may happen
 * everywhere". Y outside the mask range is always treated as "may happen".
 *
 * <p>Only condition and rule types whose evaluation is side-effect free (apart from their own
 * per-Y lazy caches, which are keyed by the context's update counter) are analysed; any other
 * type yields "unknown" and is never skipped.
 */
public final class RuleMasks {
    /** Contexts with fewer Y levels than this (topMaterial's 1x1x1 volume) get no masks. */
    private static final int MIN_MASK_SIZE = 16;

    private RuleMasks() {
    }

    /** Implemented by the rule evaluators this mod builds. */
    public interface Masked {
        boolean @Nullable [] yMask();

        /**
         * Constant result at mask index {@code iy} (0 <= iy < mask size): non-null means that at
         * that Y the node returns exactly this state and evaluating it has no observable side effect.
         */
        default @Nullable BlockState constAtY(final int iy) {
            return null;
        }
    }

    // Evaluator kinds for typed (non-interface) dispatch to this mod's final evaluator classes.
    static final byte K_OTHER = 0;
    static final byte K_BLOCK = 1;
    static final byte K_SEQ = 2;
    static final byte K_COND = 3;
    static final byte K_ORE = 4;
    static final byte K_PRELIM = 5;

    private static final int[] NO_CHILDREN = new int[0];

    static byte kindOf(final RuleEvaluator evaluator) {
        if (evaluator instanceof BlockRule) {
            return K_BLOCK;
        } else if (evaluator instanceof SeqRule) {
            return K_SEQ;
        } else if (evaluator instanceof CondRule) {
            return K_COND;
        } else if (evaluator instanceof OreRule) {
            return K_ORE;
        } else if (evaluator instanceof PrelimRule) {
            return K_PRELIM;
        }
        return K_OTHER;
    }

    /** Whether evaluating {@code evaluator} maintains its context's {@link Horizon} (this mod's rule evaluators). */
    public static boolean keepsHorizon(final RuleEvaluator evaluator) {
        byte kind = kindOf(evaluator);
        return kind == K_SEQ || kind == K_COND || kind == K_ORE || kind == K_PRELIM;
    }

    /** Same as {@code evaluator.tryApply}, with a direct call for the known final classes. */
    static @Nullable BlockState apply(
        final byte kind, final RuleEvaluator evaluator, final int blockX, final int blockY, final int blockZ, final Horizon horizon
    ) {
        switch (kind) {
            case K_BLOCK:
                return ((BlockRule)evaluator).resultState();
            case K_SEQ:
                return ((SeqRule)evaluator).tryApply(blockX, blockY, blockZ);
            case K_COND:
                return ((CondRule)evaluator).tryApply(blockX, blockY, blockZ);
            case K_ORE:
                return ((OreRule)evaluator).tryApply(blockX, blockY, blockZ);
            case K_PRELIM:
                return ((PrelimRule)evaluator).tryApply(blockX, blockY, blockZ);
            default:
                // a rule of unknown type: nothing below this Y is known to repeat it
                horizon.clamp(blockY);
                return evaluator.tryApply(blockX, blockY, blockZ);
        }
    }

    /** Constant result of the evaluator at mask index {@code iy}, or null if not provably constant. */
    static @Nullable BlockState constAtY(final RuleEvaluator evaluator, final int iy) {
        if (evaluator instanceof BlockRule blockRule) {
            return blockRule.resultState();
        }
        return evaluator instanceof Masked masked ? masked.constAtY(iy) : null;
    }

    /** Result of analysing a condition: masks of the Y levels where it may be true / false. */
    public record CondMasks(boolean @Nullable [] mayTrue, boolean @Nullable [] mayFalse) {
        static final CondMasks UNCONSTRAINED = new CondMasks(null, null);
    }

    public static @Nullable DensityVolume maskVolume(final MaterialRuleContext context) {
        DensityVolume volume = context.expectedVolume;
        if (volume.sizeY() < MIN_MASK_SIZE || volume.stepBlockY() != 1) {
            return null;
        }
        return volume;
    }

    public static boolean @Nullable [] maskOf(final RuleEvaluator evaluator) {
        return evaluator instanceof Masked masked ? masked.yMask() : null;
    }

    /**
     * Analyses a condition record. Returns null when the condition type is not known to be
     * side-effect free (it must then never be skipped, and rules under it are not pruned).
     */
    public static @Nullable CondMasks analyse(final MaterialCondition condition, final MaterialRuleContext context, final DensityVolume volume) {
        MaterialCondition c = condition;
        while (c instanceof MaterialCondition.HolderHolder(Holder<MaterialCondition> holder)) {
            c = holder.value();
        }

        if (c instanceof VerticalGradientCondition gradient) {
            int trueAtAndBelow = context.resolveAnchorY(gradient.trueAtAndBelow());
            int falseAtAndAbove = context.resolveAnchorY(gradient.falseAtAndAbove());
            int base = volume.minBlockY();
            int size = volume.sizeY();
            boolean[] mayTrue = new boolean[size];
            boolean[] mayFalse = new boolean[size];
            for (int i = 0; i < size; i++) {
                int y = base + i;
                // vanilla: y <= trueAtAndBelow -> true; else y >= falseAtAndAbove -> false; else random
                mayTrue[i] = y <= trueAtAndBelow || y < falseAtAndAbove;
                mayFalse[i] = y > trueAtAndBelow;
            }
            return new CondMasks(mayTrue, mayFalse);
        }

        if (c instanceof YCondition yCondition) {
            if (yCondition.surfaceDepthMultiplier() != 0 || yCondition.addStoneDepth()) {
                return CondMasks.UNCONSTRAINED;
            }
            // vanilla: blockY + 0 >= anchorY + surfaceDepth * 0
            int anchorY = context.resolveAnchorY(yCondition.anchor());
            int base = volume.minBlockY();
            int size = volume.sizeY();
            boolean[] mayTrue = new boolean[size];
            boolean[] mayFalse = new boolean[size];
            for (int i = 0; i < size; i++) {
                boolean result = base + i >= anchorY;
                mayTrue[i] = result;
                mayFalse[i] = !result;
            }
            return new CondMasks(mayTrue, mayFalse);
        }

        if (c instanceof NotCondition(MaterialCondition target)) {
            CondMasks inner = analyse(target, context, volume);
            return inner == null ? null : new CondMasks(inner.mayFalse(), inner.mayTrue());
        }

        if (c instanceof BiomeCondition biomeCondition) {
            Set<Holder<Biome>> possibleBiomes = context.possibleBiomes();
            if (possibleBiomes != null) {
                // same order and logic as BiomeCondition.compile
                if (canNeverMatch(biomeCondition, possibleBiomes)) {
                    return new CondMasks(new boolean[volume.sizeY()], null);
                }
                if (willAlwaysMatch(biomeCondition, possibleBiomes)) {
                    return new CondMasks(null, new boolean[volume.sizeY()]);
                }
            }
            return CondMasks.UNCONSTRAINED;
        }

        if (c instanceof StoneDepthCondition) {
            return CondMasks.UNCONSTRAINED;
        }

        return null;
    }

    private static boolean canNeverMatch(final BiomeCondition condition, final Set<Holder<Biome>> possibleBiomes) {
        for (Holder<Biome> biome : condition.biomes()) {
            if (possibleBiomes.contains(biome)) {
                return false;
            }
        }
        return true;
    }

    private static boolean willAlwaysMatch(final BiomeCondition condition, final Set<Holder<Biome>> possibleBiomes) {
        for (Holder<Biome> possibleBiome : possibleBiomes) {
            if (!condition.biomes().contains(possibleBiome)) {
                return false;
            }
        }
        return true;
    }

    /** a AND b, where null means all-true. */
    public static boolean @Nullable [] and(final boolean @Nullable [] a, final boolean @Nullable [] b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        boolean[] out = new boolean[a.length];
        for (int i = 0; i < out.length; i++) {
            out[i] = a[i] && b[i];
        }
        return out;
    }

    /** a OR b, where null means all-true. */
    public static boolean @Nullable [] or(final boolean @Nullable [] a, final boolean @Nullable [] b) {
        if (a == null || b == null) {
            return null;
        }
        boolean[] out = new boolean[a.length];
        for (int i = 0; i < out.length; i++) {
            out[i] = a[i] || b[i];
        }
        return out;
    }

    /** Layers of a prefilled density buffer where some density is not {@code <= 0} (NaN counts as possible). */
    public static boolean[] positiveLayers(final DensityBuffer buffer, final DensityVolume volume) {
        int sizeY = volume.sizeY();
        int columns = volume.sizeX() * volume.sizeZ();
        boolean[] mask = new boolean[sizeY];
        int index = 0;
        for (int column = 0; column < columns; column++) {
            for (int y = 0; y < sizeY; y++) {
                if (!(buffer.get(index++) <= 0.0F)) {
                    mask[y] = true;
                }
            }
        }
        return mask;
    }

    // How a tested condition's result bounds the horizon (see CondRule.testBound).
    static final byte T_UNKNOWN = 0;
    static final byte T_STABLE = 1;
    static final byte T_FLOOR = 2;
    static final byte T_CEILING = 3;
    static final byte T_Y = 4;
    static final byte T_WATER = 5;
    static final byte T_GRADIENT = 6;
    static final byte T_PRELIM = 7;

    /**
     * Builds the evaluator of a ConditionRule over the compiled condition and child, as
     * {@code ConditionRule.compile} does after compiling them (in that order). {@code condition}
     * is the rule's condition record.
     */
    public static RuleEvaluator conditionRule(
        final MaterialCondition condition,
        final ConditionEvaluator ifTrue,
        final RuleEvaluator thenRun,
        final MaterialRuleContext context,
        final Horizon horizon
    ) {
        DensityVolume volume = maskVolume(context);
        if (volume == null) {
            return (blockX, blockY, blockZ) -> !ifTrue.test() ? null : thenRun.tryApply(blockX, blockY, blockZ);
        }

        MaterialCondition c = unwrap(condition);
        if (c instanceof AbovePreliminarySurfaceCondition) {
            return new PrelimRule(context, thenRun, horizon);
        }

        CondMasks condMasks = analyse(condition, context, volume);
        boolean[] mask = condMasks == null ? null : and(condMasks.mayTrue(), maskOf(thenRun));
        ZoomBiomeGetter.Cells biomeCells = null;
        if (c instanceof BiomeCondition biomeCondition
            && ifTrue instanceof MaterialRuleContext.LazyYCondition
            && context.biomeGetter instanceof ZoomBiomeGetter getter) {
            biomeCells = getter.cells(biomeCondition.biomes());
        }
        return new CondRule(ifTrue, thenRun, mask, sureTrue(condMasks), volume.minBlockY(), context, biomeCells, condition, horizon);
    }

    /** Builds the evaluator of a SequenceRule of two or more compiled children, as {@code SequenceRule.compile}. */
    public static RuleEvaluator sequenceRule(final RuleEvaluator[] sequence, final MaterialRuleContext context, final Horizon horizon) {
        DensityVolume volume = maskVolume(context);
        if (volume == null) {
            return (blockX, blockY, blockZ) -> {
                for (RuleEvaluator rule : sequence) {
                    BlockState state = rule.tryApply(blockX, blockY, blockZ);
                    if (state != null) {
                        return state;
                    }
                }

                return null;
            };
        }

        boolean[][] masks = new boolean[sequence.length][];
        boolean[] union = maskOf(sequence[0]);
        for (int i = 0; i < sequence.length; i++) {
            masks[i] = maskOf(sequence[i]);
            if (i > 0) {
                union = or(union, masks[i]);
            }
        }

        return new SeqRule(sequence, masks, volume.minBlockY(), volume.sizeY(), union, horizon);
    }

    static MaterialCondition unwrap(final MaterialCondition condition) {
        MaterialCondition c = condition;
        while (c instanceof MaterialCondition.HolderHolder(Holder<MaterialCondition> holder)) {
            c = holder.value();
        }
        return c;
    }

    /**
     * ConditionRule evaluator, same semantics as the vanilla lambda. Where the (side-effect free)
     * condition is provably true at the block's Y, its test is skipped.
     *
     * <p>Horizon: each decision raises it to the lowest Y of the run down to which it provably
     * keeps its value. Inside a stone run, with {@code a} = stone depth above and {@code b} =
     * below at {@code y}, {@code a + y} and {@code y - b} are constant, as are the water height and
     * everything updateXZ set; the bounds follow from vanilla's tests (testBound).
     */
    public static final class CondRule implements RuleEvaluator, Masked {
        private final ConditionEvaluator ifTrue;
        private final RuleEvaluator thenRun;
        private final byte thenKind;
        private final boolean @Nullable [] mask;
        private final boolean @Nullable [] sureTrue;
        private final int baseY;

        private final MaterialRuleContext context;
        private final ZoomBiomeGetter.@Nullable Cells biomeCells;
        private final Horizon horizon;
        /** Test kind (T_*) of the condition under any number of {@code not}s. */
        private final byte testKind;
        /** Whether an odd number of {@code not}s wraps the classified condition. */
        private final boolean negated;
        private final int p0;
        private final int p1;
        private final int p2;
        private final boolean flag;
        /** Per mask index where sureTrue holds: 1 + lowest index of its sureTrue stretch, 0 not known yet. */
        private int @Nullable [] sureBottom;

        public CondRule(
            final ConditionEvaluator ifTrue,
            final RuleEvaluator thenRun,
            final boolean @Nullable [] mask,
            final boolean @Nullable [] sureTrue,
            final int baseY,
            final MaterialRuleContext context,
            final ZoomBiomeGetter.@Nullable Cells biomeCells,
            final MaterialCondition condition,
            final Horizon horizon
        ) {
            this.context = context;
            this.biomeCells = biomeCells;
            this.ifTrue = ifTrue;
            this.thenRun = thenRun;
            this.thenKind = kindOf(thenRun);
            this.mask = mask;
            this.sureTrue = sureTrue;
            this.baseY = baseY;
            this.horizon = horizon;

            // classify the test (parameters read from the record, anchors resolved as the test does)
            MaterialCondition c = unwrap(condition);
            boolean negated = false;
            while (c instanceof NotCondition(MaterialCondition target)) {
                negated = !negated;
                c = unwrap(target);
            }
            byte kind = T_UNKNOWN;
            int p0 = 0;
            int p1 = 0;
            int p2 = 0;
            boolean flag = false;
            if (c instanceof StoneDepthCondition depth) {
                kind = depth.surfaceType() == CaveSurface.CEILING ? T_CEILING : T_FLOOR;
                p0 = depth.offset();
                flag = depth.addSurfaceDepth();
                p2 = depth.secondaryDepthRange();
            } else if (c instanceof YCondition yCondition) {
                if (yCondition.addStoneDepth()) {
                    kind = T_STABLE;
                } else {
                    kind = T_Y;
                    p0 = context.resolveAnchorY(yCondition.anchor());
                    p1 = yCondition.surfaceDepthMultiplier();
                }
            } else if (c instanceof WaterCondition water) {
                if (water.addStoneDepth()) {
                    kind = T_STABLE;
                } else {
                    kind = T_WATER;
                    p0 = water.offset();
                    p1 = water.surfaceDepthMultiplier();
                }
            } else if (c instanceof VerticalGradientCondition gradient) {
                kind = T_GRADIENT;
                p0 = context.resolveAnchorY(gradient.trueAtAndBelow());
                p1 = context.resolveAnchorY(gradient.falseAtAndAbove());
            } else if (c instanceof HoleCondition || c instanceof SteepCondition) {
                kind = T_STABLE;
            } else if (c instanceof NoiseThresholdCondition noise) {
                kind = noise.is3d() ? T_UNKNOWN : T_STABLE;
            } else if (c instanceof AbovePreliminarySurfaceCondition) {
                kind = T_PRELIM;
            } else if (c instanceof BiomeCondition biomeCondition) {
                // folded at compile (same order and logic as BiomeCondition.compile): a constant
                Set<Holder<Biome>> possibleBiomes = context.possibleBiomes();
                if (possibleBiomes != null && (canNeverMatch(biomeCondition, possibleBiomes) || willAlwaysMatch(biomeCondition, possibleBiomes))) {
                    kind = T_STABLE;
                }
            }
            this.testKind = kind;
            this.negated = negated;
            this.p0 = p0;
            this.p1 = p1;
            this.p2 = p2;
            this.flag = flag;
        }

        @Override
        public @Nullable BlockState tryApply(final int blockX, final int blockY, final int blockZ) {
            boolean[] sureTrue = this.sureTrue;
            if (sureTrue != null) {
                int iy = blockY - this.baseY;
                if (iy >= 0 && iy < sureTrue.length && sureTrue[iy]) {
                    int[] memo = this.sureBottom;
                    int b = memo == null ? 0 : memo[iy];
                    if (b == 0) {
                        b = this.sureStretch(iy) + 1;
                    }
                    this.horizon.raise((long)this.baseY + b - 1);
                    return apply(this.thenKind, this.thenRun, blockX, blockY, blockZ, this.horizon);
                }
            }
            ZoomBiomeGetter.Cells biomeCells = this.biomeCells;
            if (biomeCells != null) {
                // a biome condition whose set holds none (all) of the corners the zoomed lookup can
                // pick for this block is false (true); its test only fills caches, so it is skipped
                MaterialRuleContext context = this.context;
                int decided = biomeCells.decide(context.blockX(), context.blockY(), context.blockZ());
                if (decided != -1) {
                    Horizon horizon = this.horizon;
                    horizon.raise(biomeCells.stableBottom(context.blockX(), context.blockY(), context.blockZ(), decided, horizon.lo));
                    return decided == 0 ? null : apply(this.thenKind, this.thenRun, blockX, blockY, blockZ, horizon);
                }
            }
            boolean result = this.ifTrue.test();
            if (this.testKind != T_STABLE) {
                this.testBound(result);
            }
            return !result ? null : apply(this.thenKind, this.thenRun, blockX, blockY, blockZ, this.horizon);
        }

        /** Raises the horizon to the lowest Y down to which the test just made keeps {@code result}. */
        private void testBound(final boolean result) {
            MaterialRuleContext context = this.context;
            Horizon horizon = this.horizon;
            int y = context.blockY();
            boolean inner = result != this.negated;
            switch (this.testKind) {
                case T_FLOOR:
                    // a <= T stays true while a grows by one per block down: down to y + a - T
                    if (inner) {
                        horizon.raise((long)y + context.stoneDepthAbove() - this.depthLimit());
                    }
                    return;
                case T_CEILING:
                    // b <= T false stays false while b shrinks by one per block down, down to b = T + 1
                    if (!inner) {
                        horizon.raise((long)y - context.stoneDepthBelow() + 1 + this.depthLimit());
                    }
                    return;
                case T_Y:
                    // y >= R: true down to R, false everywhere below
                    if (inner) {
                        horizon.raise(this.p0 + context.surfaceDepth() * this.p1);
                    }
                    return;
                case T_WATER: {
                    int waterHeight = context.waterHeight();
                    if (inner && waterHeight != Integer.MIN_VALUE) {
                        horizon.raise(waterHeight + this.p0 + context.surfaceDepth() * this.p1);
                    }
                    return;
                }
                case T_GRADIENT:
                    if (y <= this.p0) {
                        return;
                    }
                    if (y >= this.p1) {
                        horizon.raise(Math.max((long)this.p1, (long)this.p0 + 1));
                        return;
                    }
                    horizon.clamp(y);
                    return;
                case T_PRELIM:
                    // the test called getMinSurfaceLevel for this column: a cache read
                    if (inner) {
                        horizon.raise(context.getMinSurfaceLevel());
                    }
                    return;
                default:
                    horizon.clamp(y);
            }
        }

        /** The stone_depth test's right side, as vanilla computes it (after the test: XZ caches are filled). */
        private int depthLimit() {
            MaterialRuleContext context = this.context;
            int surfaceDepth = this.flag ? context.surfaceDepth() : 0;
            int secondarySurfaceDepth = this.p2 == 0 ? 0 : (int)Mth.map(context.getSurfaceSecondary(), -1.0, 1.0, 0.0, this.p2);
            return 1 + this.p0 + surfaceDepth + secondarySurfaceDepth;
        }

        /** Lowest mask index of the sureTrue stretch containing iy (sureTrue[iy] is true); memoised. */
        private int sureStretch(final int iy) {
            boolean[] sureTrue = this.sureTrue;
            int[] memo = this.sureBottom;
            if (memo == null) {
                this.sureBottom = memo = new int[sureTrue.length];
            }
            int j = iy;
            int result;
            while (true) {
                if (j == 0 || !sureTrue[j - 1]) {
                    result = j;
                    break;
                }
                int m = memo[j - 1];
                if (m != 0) {
                    result = m - 1;
                    break;
                }
                j--;
            }
            for (int k = j; k <= iy; k++) {
                memo[k] = result + 1;
            }
            return result;
        }

        @Override
        public boolean @Nullable [] yMask() {
            return this.mask;
        }

        @Override
        public @Nullable BlockState constAtY(final int iy) {
            // Where the condition is provably true its test is skipped, so the result is the child's.
            boolean[] sureTrue = this.sureTrue;
            boolean[] mask = this.mask;
            if (sureTrue == null || !sureTrue[iy] || mask != null && !mask[iy]) {
                return null;
            }
            return RuleMasks.constAtY(this.thenRun, iy);
        }
    }

    /**
     * ConditionRule over {@code above_preliminary_surface}: the same test as the vanilla condition
     * lambda ({@code context.blockY() >= context.getMinSurfaceLevel()}), evaluated inline. Never
     * pruned: the first getMinSurfaceLevel call samples a volume, so it runs exactly where vanilla's does.
     * Horizon: true holds down to the level, false everywhere below.
     */
    public static final class PrelimRule implements RuleEvaluator, Masked {
        private final MaterialRuleContext context;
        private final RuleEvaluator thenRun;
        private final byte thenKind;
        private final Horizon horizon;

        public PrelimRule(final MaterialRuleContext context, final RuleEvaluator thenRun, final Horizon horizon) {
            this.context = context;
            this.thenRun = thenRun;
            this.thenKind = kindOf(thenRun);
            this.horizon = horizon;
        }

        @Override
        public @Nullable BlockState tryApply(final int blockX, final int blockY, final int blockZ) {
            MaterialRuleContext context = this.context;
            int minSurfaceLevel = context.getMinSurfaceLevel();
            if (!(context.blockY() >= minSurfaceLevel)) {
                return null;
            }
            Horizon horizon = this.horizon;
            horizon.raise(minSurfaceLevel);
            return apply(this.thenKind, this.thenRun, blockX, blockY, blockZ, horizon);
        }

        @Override
        public boolean @Nullable [] yMask() {
            return null;
        }
    }

    /** Y levels where the analysed condition can only be true, or null if there are none / unknown. */
    public static boolean @Nullable [] sureTrue(final @Nullable CondMasks masks) {
        if (masks == null || masks.mayFalse() == null) {
            return null;
        }
        boolean[] mayFalse = masks.mayFalse();
        boolean[] out = new boolean[mayFalse.length];
        boolean any = false;
        for (int i = 0; i < out.length; i++) {
            out[i] = !mayFalse[i];
            any |= out[i];
        }
        return any ? out : null;
    }

    /**
     * SequenceRule evaluator that skips children which provably return null at this Y. Per Y it
     * lazily builds the list of children that may fire, cut at the first child that is provably
     * constant there (that state is then the result if no listed child fires).
     */
    public static final class SeqRule implements RuleEvaluator, Masked {
        /** Y of the per-chunk warm-up call of {@link #tryApply}: outside every mask volume, no effect. */
        public static final int SENTINEL_Y = Integer.MIN_VALUE;

        private final RuleEvaluator[] sequence;
        private final boolean[][] masks;
        private final byte[] kinds;
        private final int baseY;
        private final int sizeY;
        private final boolean @Nullable [] mask;
        private int @Nullable [][] activeAt;
        private BlockState @Nullable [] tailAt;
        /** Per mask index: 0 not classified, 1 only PrelimRule children may fire, 2 otherwise. */
        private byte @Nullable [] prelimOnly;
        /**
         * Per mask index k: {@code m > 0} when every index in [m - 1, k] has a plan equal to k's
         * and m - 1 is the bottom of that stretch; {@code m < 0} when every index in [-m - 1, k]
         * has a plan equal to k's (lower ones not compared yet); 0 not known.
         */
        private int @Nullable [] planBottom;
        private final Horizon horizon;

        public SeqRule(
            final RuleEvaluator[] sequence, final boolean[][] masks, final int baseY, final int sizeY, final boolean @Nullable [] mask, final Horizon horizon
        ) {
            this.horizon = horizon;
            this.sequence = sequence;
            this.masks = masks;
            this.baseY = baseY;
            this.sizeY = sizeY;
            this.mask = mask;
            byte[] kinds = new byte[sequence.length];
            for (int i = 0; i < kinds.length; i++) {
                kinds[i] = kindOf(sequence[i]);
            }
            this.kinds = kinds;
        }

        /** Builds the plan for mask index {@code iy}. Evaluators are confined to one chunk's thread. */
        private int[] plan(final int iy) {
            int[][] activeAt = this.activeAt;
            BlockState[] tailAt = this.tailAt;
            if (activeAt == null || tailAt == null) {
                activeAt = this.activeAt = new int[this.sizeY][];
                tailAt = this.tailAt = new BlockState[this.sizeY];
            }

            RuleEvaluator[] sequence = this.sequence;
            boolean[][] masks = this.masks;
            int n = sequence.length;
            int[] buffer = new int[n];
            int count = 0;
            BlockState tail = null;
            for (int i = 0; i < n; i++) {
                boolean[] m = masks[i];
                if (m != null && !m[iy]) {
                    continue;
                }
                BlockState state = RuleMasks.constAtY(sequence[i], iy);
                if (state != null) {
                    tail = state;
                    break;
                }
                buffer[count++] = i;
            }

            int[] active = count == 0 ? NO_CHILDREN : Arrays.copyOf(buffer, count);
            // share identical lists with a neighbouring Y
            if (iy > 0 && activeAt[iy - 1] != null && Arrays.equals(activeAt[iy - 1], active)) {
                active = activeAt[iy - 1];
            } else if (iy + 1 < activeAt.length && activeAt[iy + 1] != null && Arrays.equals(activeAt[iy + 1], active)) {
                active = activeAt[iy + 1];
            }
            tailAt[iy] = tail;
            activeAt[iy] = active;
            return active;
        }

        @Override
        public @Nullable BlockState tryApply(final int blockX, final int blockY, final int blockZ) {
            RuleEvaluator[] sequence = this.sequence;
            int iy = blockY - this.baseY;
            // 0 <= iy < sizeY as one (unsigned) compare: the warm-up call (SENTINEL_Y) profiles
            // the outside branch every chunk, so C2 compiles it as a branch, not a trap
            if (iy + Integer.MIN_VALUE < this.sizeY + Integer.MIN_VALUE) {
                int[][] activeAt = this.activeAt;
                int[] active = activeAt == null ? null : activeAt[iy];
                if (active == null) {
                    active = this.plan(iy);
                }
                // every Y down to the plan stretch's bottom runs the same children, same tail
                Horizon horizon = this.horizon;
                int[] planBottom = this.planBottom;
                int m = planBottom == null ? 0 : planBottom[iy];
                int limit = horizon.lo - this.baseY;
                int b;
                if (m > 0) {
                    b = m - 1;
                } else if (m < 0 && -m - 1 <= limit) {
                    b = -m - 1;
                } else {
                    b = this.planStretch(iy, limit);
                }
                horizon.raise(this.baseY + b);
                byte[] kinds = this.kinds;
                for (int k = 0; k < active.length; k++) {
                    int i = active[k];
                    BlockState state = apply(kinds[i], sequence[i], blockX, blockY, blockZ, horizon);
                    if (state != null) {
                        return state;
                    }
                }
                return this.tailAt[iy];
            }
            return this.outside(blockX, blockY, blockZ);
        }

        /**
         * {@link #tryApply} outside the mask volume: every child in order. The warm-up call
         * ({@link #SENTINEL_Y}, never a block Y) returns before touching any state.
         */
        private @Nullable BlockState outside(final int blockX, final int blockY, final int blockZ) {
            if (blockY == SENTINEL_Y) {
                return null;
            }
            this.horizon.clamp(blockY);
            for (RuleEvaluator rule : this.sequence) {
                BlockState state = rule.tryApply(blockX, blockY, blockZ);
                if (state != null) {
                    return state;
                }
            }
            return null;
        }

        /**
         * A mask index j such that every index in [j, iy] has a plan equal to iy's (same active
         * list, same tail): the bottom of iy's stretch, or any index at or below {@code limit}
         * (the horizon's floor: lower ones cannot matter to this evaluation). iy is planned. Plans
         * are pure, so lower ones are built early; equal lists are unified to one array. Results
         * are memoised in {@link #planBottom}, partial ones as negative entries that a later call
         * continues from.
         */
        private int planStretch(final int iy, final int limit) {
            int[] memo = this.planBottom;
            if (memo == null) {
                this.planBottom = memo = new int[this.sizeY];
            }
            int[][] activeAt = this.activeAt;
            BlockState[] tailAt = this.tailAt;
            int[] active = activeAt[iy];
            BlockState tail = tailAt[iy];
            int m0 = memo[iy];
            int j = m0 < 0 ? -m0 - 1 : iy;
            boolean last = false;
            while (j > limit) {
                if (j == 0) {
                    break;
                }
                int k = j - 1;
                int[] other = activeAt[k];
                if (other == null) {
                    other = this.plan(k);
                }
                if (tailAt[k] != tail || other != active && !Arrays.equals(other, active)) {
                    last = true;
                    break;
                }
                activeAt[k] = active;
                int mk = memo[k];
                if (mk > 0) {
                    j = mk - 1;
                    last = true;
                    break;
                }
                j = mk < 0 ? -mk - 1 : k;
            }
            if (j == 0) {
                last = true;
            }
            int value = last ? j + 1 : -(j + 1);
            // record it on iy and down the chain of entries the scan went through
            int k = iy;
            while (k > j) {
                int mk = memo[k];
                memo[k] = value;
                if (mk > 0) {
                    break;
                }
                k = mk < 0 ? Math.min(-mk - 1, k - 1) : k - 1;
            }
            if (last) {
                memo[j] = value;
            }
            return j;
        }

        public int baseY() {
            return this.baseY;
        }

        public int sizeY() {
            return this.sizeY;
        }

        /**
         * Interior table, indexed by mask index: 0 not classified yet ({@link #classify}), 1 when
         * every child that may fire there is a {@link PrelimRule}, 2 otherwise. Where it is 1 and
         * the block is below the context's preliminary surface level ({@code blockY <
         * getMinSurfaceLevel()}, already computed for the column), every such child returns null
         * with no side effect, so {@link #tryApply} returns {@link #tailTable}{@code [iy]} and
         * touches nothing. Allocates the plan tables, so the tail table is non-null after this.
         */
        public byte[] prelimOnlyTable() {
            if (this.activeAt == null || this.tailAt == null) {
                this.activeAt = new int[this.sizeY][];
                this.tailAt = new BlockState[this.sizeY];
            }
            byte[] prelimOnly = this.prelimOnly;
            if (prelimOnly == null) {
                prelimOnly = this.prelimOnly = new byte[this.sizeY];
            }
            return prelimOnly;
        }

        /** The plan's constant tails; entry iy is valid once iy is classified. Non-null after {@link #prelimOnlyTable}. */
        public BlockState[] tailTable() {
            return this.tailAt;
        }

        /** Classifies mask index iy (building its plan if needed; plans are pure); returns the table value. */
        public int classify(final int iy) {
            byte[] prelimOnly = this.prelimOnlyTable();
            int[] active = this.activeAt[iy];
            if (active == null) {
                active = this.plan(iy);
            }
            byte v = 1;
            for (int i : active) {
                if (this.kinds[i] != K_PRELIM) {
                    v = 2;
                    break;
                }
            }
            prelimOnly[iy] = v;
            return v;
        }

        @Override
        public boolean @Nullable [] yMask() {
            return this.mask;
        }

        @Override
        public @Nullable BlockState constAtY(final int iy) {
            int[][] activeAt = this.activeAt;
            int[] active = activeAt == null ? null : activeAt[iy];
            if (active == null) {
                active = this.plan(iy);
            }
            return active.length == 0 ? this.tailAt[iy] : null;
        }
    }

    /** OreVeinRule evaluator (non-debug path), same semantics as the vanilla lambda. */
    public static final class OreRule implements RuleEvaluator, Masked {
        private final MaterialRuleContext context;
        private final DensityVolume volume;
        private final DensitySampler.Bound densitySampler;
        private final DensityBuffer densityBuffer;
        private final MaterialRules.DensityGetter richnessSampler;
        private final MaterialRules.DensityGetter fillerGapSampler;
        private final PositionalRandomFactory randomFactory;
        private final BlockState oreBlock;
        private final BlockState rawOreBlock;
        private final BlockState fillerBlock;
        private final float rawOreChance;
        private final boolean @Nullable [] mask;
        private @Nullable ReusableRandom random;
        private Horizon horizon;

        public OreRule(
            final MaterialRuleContext context,
            final DensityVolume volume,
            final DensitySampler.Bound densitySampler,
            final DensityBuffer densityBuffer,
            final MaterialRules.DensityGetter richnessSampler,
            final MaterialRules.DensityGetter fillerGapSampler,
            final PositionalRandomFactory randomFactory,
            final BlockState oreBlock,
            final BlockState rawOreBlock,
            final BlockState fillerBlock,
            final float rawOreChance,
            final boolean @Nullable [] mask
        ) {
            this.context = context;
            this.volume = volume;
            this.densitySampler = densitySampler;
            this.densityBuffer = densityBuffer;
            this.richnessSampler = richnessSampler;
            this.fillerGapSampler = fillerGapSampler;
            this.randomFactory = randomFactory;
            this.oreBlock = oreBlock;
            this.rawOreBlock = rawOreBlock;
            this.fillerBlock = fillerBlock;
            this.rawOreChance = rawOreChance;
            this.mask = mask;
            this.horizon = (Object)context instanceof Horizon.Holder holder ? holder.terrium$horizon() : new Horizon();
        }

        /** Replaces the context's horizon (offline tests, where the context mixin is absent). */
        public void horizon(final Horizon horizon) {
            this.horizon = horizon;
        }

        @Override
        public @Nullable BlockState tryApply(final int blockX, final int blockY, final int blockZ) {
            MaterialRuleContext context = this.context;
            int cx = context.blockX();
            int cy = context.blockY();
            int cz = context.blockZ();
            int index = this.volume.indexOfBlock(cx, cy, cz);
            float density = index == -1 ? this.densitySampler.sampleValue(cx, cy, cz) : this.densityBuffer.get(index);
            if (density <= 0.0F) {
                if (index == -1) {
                    this.horizon.clamp(cy);
                } else {
                    this.signBound(cx, cy, cz);
                }
                return null;
            }
            // randoms are drawn from here on
            this.horizon.clamp(cy);
            ReusableRandom reusable = this.random;
            if (reusable == null) {
                this.random = reusable = new ReusableRandom();
            }
            // all draws below finish before this evaluator's next at(): the samplers in between
            // evaluate densities, never this rule
            RandomSource random = reusable.at(this.randomFactory, blockX, blockY, blockZ);
            if (random.nextFloat() > density) {
                return null;
            }
            float richness = this.richnessSampler.get();
            if (random.nextFloat() < richness && this.fillerGapSampler.get() < 0.0F) {
                return random.nextFloat() < this.rawOreChance ? this.rawOreBlock : this.oreBlock;
            }
            return this.fillerBlock;
        }

        /**
         * After {@code density <= 0} at (cx, cy, cz) in the volume: raises the horizon to the lowest
         * Y of the column down to which the density stays {@code <= 0} (NaN stops it). The buffer is
         * read only at layers whose mask is true (elsewhere its contents are undefined); a false or
         * missing mask stops the scan, as does the horizon already reached.
         */
        private void signBound(final int cx, final int cy, final int cz) {
            Horizon horizon = this.horizon;
            boolean[] mask = this.mask;
            if (mask == null) {
                horizon.clamp(cy);
                return;
            }
            DensityVolume volume = this.volume;
            DensityBuffer buffer = this.densityBuffer;
            int base = volume.minBlockY();
            int limit = horizon.lo;
            int q = cy;
            while (q > limit) {
                int below = q - 1;
                int iq = below - base;
                if (iq < 0 || iq >= mask.length || !mask[iq]) {
                    break;
                }
                int index = volume.indexOfBlock(cx, below, cz);
                if (index == -1 || !(buffer.get(index) <= 0.0F)) {
                    break;
                }
                q = below;
            }
            horizon.raise(q);
        }

        @Override
        public boolean @Nullable [] yMask() {
            return this.mask;
        }
    }
}
