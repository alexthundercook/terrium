package dev.terrium.mod.mixin.density;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/**
 * {@code CubicSpline$Multipoint.findIntervalStart} without the capturing
 * {@code IntPredicate} lambda vanilla allocates on every spline node visit.
 *
 * <p>The body is {@code Mth.binarySearch(0, locations.length, i -> input < locations[i]) - 1}
 * with the predicate inlined: the same probes in the same order, so the result is
 * identical for any locations array (sorted or not) and any input, NaN included.
 */
@Mixin(targets = "net.minecraft.util.CubicSpline$Multipoint")
abstract class CubicSplineMultipointMixin {
    /**
     * @author terrium
     * @reason allocation-free copy of Mth.binarySearch with the predicate inlined
     */
    // Public: an access widener may widen the target, and Mixin refuses a less visible overwrite (docs/knowledge.md "Mixin rules").
    @Overwrite
    public static int findIntervalStart(final float[] locations, final float input) {
        int from = 0;
        int len = locations.length;

        while (len > 0) {
            int half = len / 2;
            int middle = from + half;
            if (input < locations[middle]) {
                len = half;
            } else {
                from = middle + 1;
                len -= half + 1;
            }
        }

        return from - 1;
    }
}
