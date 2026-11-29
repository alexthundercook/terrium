package dev.terrium.mod.density;

import net.minecraft.util.context.ContextKey;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.densityfunction.ContextBoundSampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

/**
 * Sky cap of a fused {@code final_density} tail (see {@link FusedTail#sampleBelowSky}).
 *
 * <p>Sign rules on the fused graph, with one interpolator {@code s} known to be {@code N}
 * (finite and {@code <= -T}, {@code T} normal) and every buffer leaf {@code Z} (exactly
 * {@code +0.0F}); {@code NP} = {@code <= 0} and not NaN:
 * <ul>
 * <li>{@code INTERP(s)} is {@code N}, hence {@code NP};</li>
 * <li>{@code SQUEEZE(N)} is {@code NP}: {@code c = clamp(x, -1, 1)} is in {@code [-1, -T]},
 * {@code c / 2} is exact and {@code |c^3 / 24| < |c / 2|};</li>
 * <li>{@code MIN(l, r) = r < l ? r : l} with {@code l} {@code NP} is {@code NP} whatever {@code r}
 * is (a NaN {@code r} compares false and {@code l} is returned);</li>
 * <li>{@code ADD(NP, Z)} and {@code ADD(Z, NP)} are {@code NP};</li>
 * <li>{@code CMUL(NP, k)} with finite {@code k > 0} is {@code NP}.</li>
 * </ul>
 * Anything else is unknown and gives no cap.
 */
public final class SkyCap {
    /** Margin: a corner proves the sky only when {@code -BIG <= v <= -T}. */
    static final float T = 1.0e-20F;
    static final float BIG = 1.0e30F;

    private SkyCap() {
    }

    /**
     * The interpolator index {@code s} for which the root is provably {@code NP} when {@code s} is
     * {@code N} and every buffer leaf is {@code Z}, or -1.
     */
    static int analyse(final FusedKernels.Node root, final int s) {
        if (root == null || s < 0) {
            return -1;
        }

        return np(root, s) ? s : -1;
    }

    private static boolean isN(final FusedKernels.Node n, final int s) {
        return n != null && n.code == FusedKernels.INTERP && n.index == s;
    }

    private static boolean isZ(final FusedKernels.Node n) {
        return n != null && n.code == FusedKernels.BUFFER;
    }

    private static boolean np(final FusedKernels.Node n, final int s) {
        if (n == null) {
            return false;
        }

        if (isN(n, s)) {
            return true;
        }

        return switch (n.code) {
            case FusedTail.SQUEEZE -> isN(n.a, s);
            case FusedTail.MIN -> np(n.a, s);
            case FusedTail.ADD -> np(n.a, s) && isZ(n.b) || isZ(n.a) && np(n.b, s);
            case FusedTail.CMUL -> Float.isFinite(n.k1) && n.k1 > 0.0F && np(n.a, s);
            default -> false;
        };
    }

    /** Text form of a node tree, for the log. */
    static String describe(final FusedKernels.Node n) {
        if (n == null) {
            return "-";
        }

        return switch (n.code) {
            case FusedKernels.INTERP -> "I" + n.index;
            case FusedKernels.BUFFER -> "B" + n.index;
            case FusedKernels.CONST -> "CONST";
            default -> "op" + n.code + "[" + n.k1 + "," + n.k2 + "](" + describe(n.a) + "," + describe(n.b) + "," + describe(n.c) + ")";
        };
    }

    /**
     * The exact vanilla {@code Beardifier} a buffer leaf resolves to, as
     * {@code ContextBoundSampler.sampleVolume} resolves it, or null. No side effects.
     */
    @SuppressWarnings({"unchecked", "rawtypes"}) // reason: raw ContextBoundSampler and ContextKey; the resolved field is only class-checked against Beardifier before use
    static Beardifier beardifier(final DensitySampler leaf, final SamplerContext context) {
        if (leaf.getClass() != ContextBoundSampler.class) {
            return null;
        }

        ContextBoundSampler bound = (ContextBoundSampler)leaf;
        ContextKey key = bound.key();
        DensitySampler resolved = (DensitySampler)context.getFieldOrDefault(key, bound.fallbackSampler());
        return resolved.getClass() == Beardifier.class ? (Beardifier)resolved : null;
    }

    /**
     * The lowest cell level (of {@code cellSizeY} blocks, from {@code volume.minBlockY()}) at and
     * above which every value of {@code values}, a buffer of {@code volume}, is {@code +0.0F}.
     */
    static int zeroFrom(final float[] values, final DensityVolume volume, final int cellSizeY) {
        final int sizeY = volume.sizeY();
        final int columns = volume.sizeX() * volume.sizeZ();
        int top = -1;
        for (int c = 0; c < columns; c++) {
            final int base = c * sizeY;
            for (int y = sizeY - 1; y > top; y--) {
                if (Float.floatToRawIntBits(values[base + y]) != 0) {
                    top = y;
                    break;
                }
            }
        }

        return top < 0 ? 0 : Math.floorDiv(volume.blockY(top) - volume.minBlockY(), cellSizeY) + 1;
    }

    /**
     * Lowest level {@code L >= minLevel} such that every corner at a level {@code >= L} of every
     * column is {@code N} ({@code -BIG <= v <= -T}; NaN fails). Corners are column-major:
     * column {@code c}, level {@code k} at {@code c * levels + k}.
     */
    static int scan(final float[] corners, final int columns, final int levels, final int minLevel) {
        int bad = minLevel - 1;
        for (int c = 0; c < columns; c++) {
            final int base = c * levels;
            for (int k = levels - 1; k > bad; k--) {
                final float v = corners[base + k];
                if (!(v <= -T && v >= -BIG)) {
                    bad = k;
                    break;
                }
            }
        }

        return bad + 1;
    }
}
