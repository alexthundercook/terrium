package dev.terrium.mod.material;

/**
 * The stability horizon of one rule evaluation: {@link #lo} is the lowest Y of the current stone
 * run down to which every test (condition, mask or plan decision) the evaluation made provably
 * keeps its result, so evaluating any Y in {@code [lo, blockY]} would test the same things with
 * the same results, return the same state, draw no random and make no first-time lazy call.
 *
 * <p>The buffered walk sets {@link #lo} to the run's lower limit before an evaluation; each node
 * of this mod only ever raises it ({@link #raise}). A node that draws a random, reads a per-Y
 * value that is not linear in Y, or is of an unknown type raises it to the block's Y. Elsewhere
 * (per-block paths) the value is written and never read.
 *
 * <p>One per rule context, so one per buildSurface call and thread.
 */
public final class Horizon {
    /**
     * Starts far above any block Y (and small enough that {@code lo - baseY} cannot overflow), so
     * on paths that never reset it no bound raises it and no stretch scan runs.
     */
    public int lo = Integer.MAX_VALUE / 2;

    /** {@code lo = max(lo, bound)}; bounds below the int range never raise. */
    public void raise(final long bound) {
        if (bound > this.lo) {
            this.lo = (int)bound;
        }
    }

    /** Raises to {@code y}: nothing below {@code y} is known to repeat this evaluation. */
    public void clamp(final int y) {
        if (y > this.lo) {
            this.lo = y;
        }
    }

    /** Implemented by {@code MaterialRuleContext} (mixin): the context's horizon. */
    public interface Holder {
        Horizon terrium$horizon();
    }
}
