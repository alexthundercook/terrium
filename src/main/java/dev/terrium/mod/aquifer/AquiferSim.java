package dev.terrium.mod.aquifer;

/**
 * Exact table of vanilla's aquifer {@code similarity(d1, d2) = 1.0 - (d2 - d1) / 25.0}.
 *
 * <p>The value depends only on the int gap {@code g = d2 - d1}; {@code SIM[g]} is computed with
 * the identical expression ({@code int / double}, then {@code 1.0 -}), so it is bit-identical.
 * The aquifer's nearest-4 distances are below 2^12, and the gaps of a sorted nearest-4 are
 * non-negative, so {@code g} is in {@code 0..4095}.
 *
 * <p>Integer forms of the branch tests, proven over the whole domain (g / 25.0 is correctly
 * rounded and strictly increasing in g, and {@code 1.0 - q} is exact near q = 1):
 * {@code sim <= 0.0} iff {@code g >= 25}; {@code sim > 0.0} iff {@code g < 25};
 * {@code sim >= FLOWING_UPDATE_SIMULARITY} (= similarity(100, 144)) iff {@code g <= 44}.
 */
public final class AquiferSim {
    public static final int SIZE = 4096;
    /** Smallest gap with {@code similarity <= 0.0}. */
    public static final int NON_POSITIVE_GAP = 25;
    /** Largest gap with {@code similarity >= FLOWING_UPDATE_SIMULARITY}. */
    public static final int FLOWING_MAX_GAP = 44;
    public static final double[] SIM = new double[SIZE];

    static {
        for (int g = 0; g < SIZE; g++) {
            SIM[g] = similarity(0, g);
        }
    }

    /** Vanilla's expression, verbatim. */
    public static double similarity(final int distanceSqr1, final int distanceSqr2) {
        return 1.0 - (distanceSqr2 - distanceSqr1) / 25.0;
    }

    private AquiferSim() {
    }
}
