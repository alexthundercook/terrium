package dev.terrium.mod.aquifer;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.Holder;
import net.minecraft.util.CubicSpline;
import net.minecraft.util.Interval;
import net.minecraft.world.level.levelgen.Noises;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.GradientFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.ShiftNoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.SimpleDensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.CacheFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.ClampFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.LerpFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.SplineFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction;
import net.minecraft.world.level.levelgen.synth.NormalNoise;

/**
 * A hard bound on the values a density function's compiled sampler returns, in either path:
 * {@link #of} returns {@code M} such that every value is a float with {@code |v| <= M}, so
 * never NaN or infinite, or {@link Double#POSITIVE_INFINITY} when no such bound is proven.
 * Vanilla's {@code range()} is not one: a noise's range is a six-sigma estimate, and an
 * {@code Interval} is rounded to nearest.
 *
 * <p>Each node's bound is a sum or product of its operands' bounds and its constants that
 * dominates every intermediate of the node's sampler (both paths), computed in double. Float
 * rounding moves each intermediate by a relative {@code 2^-23} at most, a few dozen times per
 * node at most, which the factor {@link #SLACK} covers with a wide margin. A bound over
 * {@link #LIMIT} is dropped, so a bounded node's intermediates never overflow a float. An
 * operand without a bound leaves its node without one: NaN passes {@code Mth.clamp},
 * {@code Math.signum}, {@code Math.min} and the noise coordinates.
 *
 * <p>Per node, as the vanilla samplers compute it:
 * <ul>
 * <li>constant {@code |c|}; {@code blend_alpha} 1 and {@code blend_offset} 0, the constants
 *     their samplers return without a blender field in the context ({@link SurfaceTiles#resolve}
 *     uses the store only then).
 * <li>gradient: {@code fromValue + rel * coordinateFactor}, where {@code rel} is an int
 *     difference of at most {@code 2^31} in magnitude for every tiling mode (int arithmetic may
 *     wrap), and {@code coordinateFactor} the float the sampler computes.
 * <li>{@code add}, {@code sub}: {@code L + R}. {@code mul}: {@code L * R} (the point path's
 *     {@code 0} for a zero left operand is within it). {@code div} by a constant {@code c}:
 *     {@code L * |1.0F / c|}, as the compiler multiplies by the float reciprocal. A division by a
 *     non-constant may divide by zero: unbounded. {@code min}, {@code max}: {@code max(L, R)},
 *     whether the compiler keeps one operand or both.
 * <li>{@code abs}, {@code negate}, {@code half_negative}, {@code quarter_negative}: {@code M};
 *     {@code square} {@code M^2}; {@code cube} {@code M^3}; {@code sign} 1; {@code squeeze}
 *     {@code 1/2 + 1/24} (it clamps to [-1, 1] first). {@code sqrt}, {@code log},
 *     {@code reciprocal}: unbounded (a bound on the magnitude does not exclude a negative or a
 *     zero input).
 * <li>{@code clamp}: {@code max(|min|, |max|)} (its result is the input only between them).
 *     {@code lerp}: {@code (1 + A)(F + S)}, which covers {@code first}, {@code second} and
 *     {@code first + alpha * (second - first)}. {@code cache}: its input's.
 * <li>noise: the value of {@code NoiseStack.get} is a sum of {@code amplitude * perlin} with
 *     {@code |perlin| <= 2} (a gradient has two components of magnitude 1 against relative
 *     coordinates in [0, 1], and {@code lerp3} interpolates with {@code smoothstep} weights in
 *     [0, 1]). {@code NoiseStack.range()} is that sum of {@code 2 * |amplitude|}; the layers'
 *     amplitudes and frequencies do not depend on the seed, so a stack built with any seed gives
 *     it. The coordinates {@code block * scale + shift} must stay finite through the layer
 *     frequencies (below {@code 2^64}: at most 32 octaves from octave -32 to 32), else
 *     {@code wrap} returns NaN, so the scales must be finite and the shifts bounded. The two
 *     nether noises the compiler builds with the legacy initializer are unbounded here.
 *     {@code shift_a}, {@code shift_b}: 4 times the noise's.
 * <li>spline: strictly increasing finite locations (else {@code findIntervalStart} may pick an
 *     interval that does not hold the input and divide by a zero width) and finite
 *     derivatives, and a bounded coordinate {@code C}. Below the first or above the last
 *     location {@code value + d * (input - location)}: {@code V + |d| (C + |x|)}. Between
 *     {@code x1} and {@code x2}, {@code t} is in [0, 1], and the cubic is
 *     {@code lerp(t, y1, y2) + t (1 - t) lerp(t, a, b)} with
 *     {@code |a|, |b| <= |d| (|x1| + |x2|) + V1 + V2}: {@code max(V1, V2) + (|a| or |b|) / 4}.
 * </ul>
 * Any other node is unbounded.
 */
final class PslBound {
    static final double UNBOUNDED = Double.POSITIVE_INFINITY;
    private static final double SLACK = 1.0 + 0x1p-10;
    private static final double LIMIT = 1.0E30;
    /** Magnitude of an int difference: block coordinates and gradient offsets. */
    private static final double INT_SPAN = 0x1p31;
    /** Above the frequency of any NormalNoise layer: 2^(32 + 31) * INPUT_FACTOR. */
    private static final double MAX_FREQUENCY = 0x1p64;

    private final Map<DensityFunction, Double> bounds = new IdentityHashMap<>();
    private final Map<Holder<NormalNoise>, Double> noises = new IdentityHashMap<>();

    /** The bound of {@code f}'s values, or {@link #UNBOUNDED}. */
    double of(final DensityFunction function) {
        DensityFunction f = PslWhitelist.unwrap(function);
        Double known = this.bounds.get(f);
        if (known != null) {
            return known;
        }

        double raw = this.node(f) * SLACK;
        double bound = raw <= LIMIT ? raw : UNBOUNDED;
        this.bounds.put(f, bound);
        return bound;
    }

    private double node(final DensityFunction f) {
        Class<?> c = f.getClass();
        if (c == ConstantFunction.class) {
            return Math.abs(((ConstantFunction)f).value());
        }

        if (c == GradientFunction.class) {
            GradientFunction g = (GradientFunction)f;
            float coordinateFactor = (g.toValue() - g.fromValue()) / (g.toCoordinate() - g.fromCoordinate());
            return Math.abs(g.fromValue()) + INT_SPAN * Math.abs(coordinateFactor);
        }

        if (c == BinaryFunction.class) {
            return this.binary((BinaryFunction)f);
        }

        if (c == UnaryFunction.class) {
            return this.unary((UnaryFunction)f);
        }

        if (c == ClampFunction.class) {
            ClampFunction clamp = (ClampFunction)f;
            return this.of(clamp.input()) == UNBOUNDED ? UNBOUNDED : Math.max(Math.abs(clamp.min()), Math.abs(clamp.max()));
        }

        if (c == LerpFunction.class) {
            LerpFunction lerp = (LerpFunction)f;
            return (1.0 + this.of(lerp.alpha())) * (this.of(lerp.first()) + this.of(lerp.second()));
        }

        if (c == SplineFunction.class) {
            return this.spline(((SplineFunction)f).spline());
        }

        if (c == CacheFunction.class) {
            return this.of(((CacheFunction)f).input());
        }

        if (c == NoiseFunction.class) {
            NoiseFunction n = (NoiseFunction)f;
            double shift = Math.max(this.of(n.shiftX()), Math.max(this.of(n.shiftY()), this.of(n.shiftZ())));
            double scale = Math.max(Math.abs(n.xzScale()), Math.abs(n.yScale()));
            double coordinate = (INT_SPAN * scale + shift) * MAX_FREQUENCY;
            return coordinate <= Double.MAX_VALUE / 2 ? this.noise(n.noise()) : UNBOUNDED;
        }

        if (c == ShiftNoiseFunction.ShiftA.class || c == ShiftNoiseFunction.ShiftB.class) {
            return 4.0 * this.noise(((ShiftNoiseFunction)f).offsetNoise());
        }

        if (f == SimpleDensityFunction.BLEND_ALPHA) {
            return 1.0;
        }

        return f == SimpleDensityFunction.BLEND_OFFSET ? 0.0 : UNBOUNDED;
    }

    private double binary(final BinaryFunction b) {
        double left = this.of(b.left());
        double right = this.of(b.right());
        return switch (b.type()) {
            case ADD, SUB -> left + right;
            case MUL -> left * right;
            case DIV -> {
                Float divisor = PslWhitelist.compiledConstant(b.right());
                yield PslWhitelist.compiledConstant(b.left()) == null && divisor != null
                    ? left * Math.abs(1.0F / divisor)
                    : UNBOUNDED;
            }
            case MIN, MAX -> Math.max(left, right);
        };
    }

    private double unary(final UnaryFunction u) {
        double m = this.of(u.input());
        if (m == UNBOUNDED) {
            return UNBOUNDED;
        }

        return switch (u.type()) {
            case ABS, NEGATE, HALF_NEGATIVE, QUARTER_NEGATIVE -> m;
            case SQUARE -> m * m;
            case CUBE -> m * m * m;
            case SIGN -> 1.0;
            case SQUEEZE -> 0.5 + 1.0 / 24.0;
            case SQRT, LOG, RECIPROCAL -> UNBOUNDED;
        };
    }

    private double spline(final CubicSpline<SplineFunction.Coordinate> spline) {
        if (spline instanceof CubicSpline.Constant<SplineFunction.Coordinate> constant) {
            return Math.abs(constant.value());
        }

        CubicSpline.Multipoint<SplineFunction.Coordinate> multipoint = (CubicSpline.Multipoint<SplineFunction.Coordinate>)spline;
        double coordinate = this.of(multipoint.coordinate().function());
        float[] locations = multipoint.locations();
        float[] derivatives = multipoint.derivatives();
        List<CubicSpline<SplineFunction.Coordinate>> values = multipoint.values();
        int last = locations.length - 1;
        double[] value = new double[locations.length];
        for (int i = 0; i <= last; i++) {
            if (!Float.isFinite(locations[i]) || !Float.isFinite(derivatives[i]) || i > 0 && !(locations[i - 1] < locations[i])) {
                return UNBOUNDED;
            }

            value[i] = this.spline(values.get(i)) * SLACK;
        }

        double bound = Math.max(
            value[0] + Math.abs(derivatives[0]) * (coordinate + Math.abs(locations[0])),
            value[last] + Math.abs(derivatives[last]) * (coordinate + Math.abs(locations[last]))
        );
        for (int i = 0; i < last; i++) {
            double width = Math.abs(locations[i]) + Math.abs(locations[i + 1]);
            double slope = Math.max(Math.abs(derivatives[i]), Math.abs(derivatives[i + 1]));
            double cubic = (slope * width + value[i] + value[i + 1]) / 4.0;
            bound = Math.max(bound, Math.max(value[i], value[i + 1]) + cubic);
        }

        return bound;
    }

    private double noise(final Holder<NormalNoise> holder) {
        Double known = this.noises.get(holder);
        if (known != null) {
            return known;
        }

        double bound = UNBOUNDED;
        if (!holder.is(Noises.TEMPERATURE_NETHER) && !holder.is(Noises.VEGETATION_NETHER)) {
            Interval range = holder.value().create(new XoroshiroRandomSource(0L)).range();
            bound = Math.max(Math.abs((double)range.min()), Math.abs((double)range.max()));
            if (Double.isNaN(bound)) {
                bound = UNBOUNDED;
            }
        }

        this.noises.put(holder, bound);
        return bound;
    }
}
