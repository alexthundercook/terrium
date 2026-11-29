package dev.terrium.mod.aquifer;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.GradientFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.ShiftNoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.SimpleDensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.CacheFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.ClampFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.FindTopSurfaceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.LerpFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.SplineFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction;
import org.apache.commons.lang3.mutable.MutableBoolean;

/**
 * Decides whether an aquifer's {@code surface_level} function may use {@link SurfaceTiles}: its
 * value at a quart must not depend on the evaluation path or on the evaluating context (beyond
 * the blender fields, which the aquifer tests on its own context).
 *
 * <p>Accepts iff the root (after holders) is one {@link FindTopSurfaceFunction} and every node
 * below is one of: constant, gradient; unary, clamp, lerp, spline, and the binary operations
 * below (element-wise, the same float in the volume and the point path, up to the sign of a zero
 * for {@code mul}); a {@code cache} whose domain has no Y; a noise with a zero Y shift and a
 * non-zero X or Z shift (compiles to the shifted-XZ sampler, which
 * calls the noise per element in both paths; an unshifted noise takes the volume path's
 * {@code addToVolume}, whose coordinate product differs from the point path's for non-power-of-two
 * scales); {@code shift_a}, {@code shift_b}; {@code blend_alpha}, {@code blend_offset} (constants
 * without a blender). Everything else is rejected, including unknown classes. Classes are compared
 * by identity.
 *
 * <p>"The same float" allows a different NaN: which NaN an operation on a NaN operand returns
 * is not fixed even within one path (compiled code may swap the operands), and no node here and
 * no {@code floor} tells NaNs apart. Unary operations apply the same method or expression to the
 * input in both paths. Binary operations, as {@code BinaryFunction.compileSampler} compiles
 * them; an operand is a constant there when it is a {@link ConstantFunction} after the
 * compiler's rewrite, which inlines one holder ({@link #compiledConstant}):
 * <ul>
 * <li>{@code add}: {@code l + r} or {@code l + c} in both paths. {@code sub}: {@code c - r},
 *     {@code l + (-c)}, or {@code l + (-r)} (volume) against {@code l - r} (point), which IEEE
 *     754 defines as the same sum.
 * <li>{@code div}: with a constant operand {@code c / r} or {@code l * (1 / c)} in both paths;
 *     else rejected: the point path returns {@code 0} where {@code l == 0}, the volume path
 *     {@code l / r} (NaN for {@code r} zero or NaN, {@code -0.0} for a negative {@code r}).
 * <li>{@code min}, {@code max}: with a constant operand {@code k} (the left one if both are)
 *     the volume path keeps {@code v} unless {@code k < v} (min) or {@code k > v} (max), the point
 *     path is {@code Math.min(v, k)} or {@code Math.max(v, k)}. These agree for every {@code v}
 *     (a NaN {@code v} stays in both) unless {@code k} is NaN, or {@code k} and {@code v} are
 *     zeros of opposite sign, where {@code Math.min} prefers {@code -0.0} and {@code Math.max}
 *     {@code +0.0}: accepted iff {@code k} is not NaN and not {@code -0.0} (min) or {@code +0.0}
 *     (max). Without a constant operand rejected: the point path skips the right operand when
 *     the left passes the right's estimated range bound, and returns NaN where the volume path
 *     keeps the left operand against a NaN right one.
 * <li>{@code mul}: with a constant operand {@code l * c} in both paths. With two non-constant
 *     operands the point path returns {@code +0.0} where {@code l} is a zero, without evaluating
 *     {@code r}, and the volume path {@code l * r}: NaN for an infinite or NaN {@code r}, else a
 *     zero whose sign may differ. Accepted iff {@link PslBound} proves {@code r} finite
 *     everywhere; then the paths differ at most in the sign of a zero.
 * </ul>
 *
 * <p>A zero's sign changes no tile byte unless a node divides by it: {@code +}, {@code -},
 * {@code *}, comparisons, {@code Math.min}/{@code Math.max}, {@code Mth.clamp}, {@code floor},
 * {@code abs}, {@code square}, {@code cube}, {@code sqrt}, {@code log}, {@code sign},
 * {@code squeeze}, the leaky ReLUs, lerp, spline and noise coordinates all map inputs that differ
 * only in a zero's sign to outputs that differ at most in a zero's sign, and the root compares
 * {@code density > 0} and floors {@code upperBound / cellHeight}. The accepted samplers that
 * divide by a non-constant value are {@code ConstDivSampler} ({@code c / r}) and
 * {@code reciprocal} ({@code 1 / x}), where {@code +0.0} and {@code -0.0} give opposite
 * infinities: either is rejected when its divisor's subtree holds a {@code mul} of two
 * non-constant operands. So an accepted function's value at a quart is the same in both paths
 * up to the sign of a zero, and its {@code floor} is the same int.
 */
public final class PslWhitelist {
    private final PslBound bounds = new PslBound();
    private final Map<DensityFunction, Boolean> products = new IdentityHashMap<>();

    private PslWhitelist() {
    }

    public static boolean accepts(final DensityFunction function) {
        DensityFunction root = unwrap(function);
        if (root.getClass() != FindTopSurfaceFunction.class) {
            return false;
        }

        FindTopSurfaceFunction top = (FindTopSurfaceFunction)root;
        PslWhitelist whitelist = new PslWhitelist();
        Set<DensityFunction> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<DensityFunction> stack = new ArrayDeque<>();
        stack.push(top.density());
        stack.push(top.upperBound());
        while (!stack.isEmpty()) {
            DensityFunction f = unwrap(stack.pop());
            if (!seen.add(f)) {
                continue;
            }

            if (!whitelist.acceptNode(f, stack)) {
                return false;
            }
        }

        return true;
    }

    static DensityFunction unwrap(DensityFunction f) {
        for (int i = 0; i < 1024 && f.getClass() == DensityFunctions.HolderHolder.class; i++) {
            f = ((DensityFunctions.HolderHolder)f).function().value();
        }

        return f;
    }

    private boolean acceptNode(final DensityFunction f, final ArrayDeque<DensityFunction> stack) {
        Class<?> c = f.getClass();
        if (c == ConstantFunction.class || c == GradientFunction.class) {
            return true;
        }

        if (c == BinaryFunction.class) {
            BinaryFunction b = (BinaryFunction)f;
            if (!acceptBinary(b)) {
                return false;
            }

            stack.push(b.left());
            stack.push(b.right());
            return true;
        }

        if (c == UnaryFunction.class) {
            UnaryFunction u = (UnaryFunction)f;
            if (u.type() == UnaryFunction.Type.RECIPROCAL && this.hasProduct(u.input())) {
                return false;
            }

            stack.push(u.input());
            return true;
        }

        if (c == ClampFunction.class) {
            stack.push(((ClampFunction)f).input());
            return true;
        }

        if (c == LerpFunction.class) {
            LerpFunction l = (LerpFunction)f;
            stack.push(l.alpha());
            stack.push(l.first());
            stack.push(l.second());
            return true;
        }

        if (c == SplineFunction.class) {
            ((SplineFunction)f).spline().forEachCoordinate(coordinate -> stack.push(coordinate.function()));
            return true;
        }

        if (c == CacheFunction.class) {
            if ((f.domainAxes() & 2) != 0) {
                return false;
            }

            stack.push(((CacheFunction)f).input());
            return true;
        }

        if (c == NoiseFunction.class) {
            NoiseFunction n = (NoiseFunction)f;
            DensityFunction zero = DensityFunctions.zero();
            if (!n.shiftY().equals(zero) || n.shiftX().equals(zero) && n.shiftZ().equals(zero)) {
                return false;
            }

            stack.push(n.shiftX());
            stack.push(n.shiftZ());
            return true;
        }

        if (c == ShiftNoiseFunction.ShiftA.class || c == ShiftNoiseFunction.ShiftB.class) {
            return true;
        }

        return f == SimpleDensityFunction.BLEND_ALPHA || f == SimpleDensityFunction.BLEND_OFFSET;
    }

    /** Whether the compiled binary operation keeps the tile contract (class comment). */
    private boolean acceptBinary(final BinaryFunction b) {
        Float left = compiledConstant(b.left());
        Float right = compiledConstant(b.right());
        Float k = left != null ? left : right;
        return switch (b.type()) {
            case ADD, SUB -> true;
            case MUL -> k != null || this.bounds.of(b.right()) != PslBound.UNBOUNDED;
            case DIV -> left != null ? !this.hasProduct(b.right()) : right != null;
            case MIN -> k != null && !k.isNaN() && Float.floatToRawIntBits(k) != Float.floatToRawIntBits(-0.0F);
            case MAX -> k != null && !k.isNaN() && Float.floatToRawIntBits(k) != Float.floatToRawIntBits(0.0F);
        };
    }

    /**
     * Whether {@code f}'s subtree, along the edges the whitelist walks, holds a {@code mul} of
     * two non-constant operands: a value whose zero may have either sign, depending on the path.
     */
    private boolean hasProduct(final DensityFunction function) {
        DensityFunction f = unwrap(function);
        Boolean known = this.products.get(f);
        if (known != null) {
            return known;
        }

        boolean found = false;
        Class<?> c = f.getClass();
        if (c == BinaryFunction.class) {
            BinaryFunction b = (BinaryFunction)f;
            found = b.type() == BinaryFunction.Type.MUL && compiledConstant(b.left()) == null && compiledConstant(b.right()) == null
                || this.hasProduct(b.left())
                || this.hasProduct(b.right());
        } else if (c == UnaryFunction.class) {
            found = this.hasProduct(((UnaryFunction)f).input());
        } else if (c == ClampFunction.class) {
            found = this.hasProduct(((ClampFunction)f).input());
        } else if (c == LerpFunction.class) {
            LerpFunction l = (LerpFunction)f;
            found = this.hasProduct(l.alpha()) || this.hasProduct(l.first()) || this.hasProduct(l.second());
        } else if (c == SplineFunction.class) {
            MutableBoolean any = new MutableBoolean();
            ((SplineFunction)f).spline().forEachCoordinate(coordinate -> {
                if (this.hasProduct(coordinate.function())) {
                    any.setTrue();
                }
            });
            found = any.isTrue();
        } else if (c == CacheFunction.class) {
            found = this.hasProduct(((CacheFunction)f).input());
        } else if (c == NoiseFunction.class) {
            NoiseFunction n = (NoiseFunction)f;
            found = this.hasProduct(n.shiftX()) || this.hasProduct(n.shiftY()) || this.hasProduct(n.shiftZ());
        }

        this.products.put(f, found);
        return found;
    }

    /**
     * The value of an operand the compiler sees as a {@link ConstantFunction}, else null. Its
     * rewrite inlines one holder per operand (a holder of a holder stays a holder, which
     * compiles to a non-constant sampler).
     */
    static Float compiledConstant(final DensityFunction f) {
        DensityFunction inlined = f.getClass() == DensityFunctions.HolderHolder.class
            ? ((DensityFunctions.HolderHolder)f).function().value()
            : f;
        return inlined.getClass() == ConstantFunction.class ? ((ConstantFunction)inlined).value() : null;
    }
}
