package dev.terrium.mod.density;

import java.util.concurrent.atomic.LongAdder;
import org.slf4j.Logger;
import com.mojang.logging.LogUtils;

/** Debug counters of the sky cap; compiled out unless {@link #ON}. Logged from the worker thread. */
public final class SkyStats {
    public static final boolean ON = false;
    /** Declined: the sampler is a fused tail, but the cap does not apply to this fill. */
    public static final int NOT_ELIGIBLE = 0;
    /** Declined: the final density's sampler is not a fused tail. */
    public static final int NOT_FUSED = 1;
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final LongAdder FILLS = new LongAdder();
    private static final LongAdder CAPPED = new LongAdder();
    private static final LongAdder SKIPPED = new LongAdder();
    private static final LongAdder BY_CORNERS = new LongAdder();
    private static final LongAdder FULL = new LongAdder();
    private static final LongAdder[] DECLINED = new LongAdder[2];
    private static final LongAdder[] EXTRA = new LongAdder[16];

    static {
        for (int i = 0; i < DECLINED.length; i++) {
            DECLINED[i] = new LongAdder();
        }

        for (int i = 0; i < EXTRA.length; i++) {
            EXTRA[i] = new LongAdder();
        }
    }

    private SkyStats() {
    }

    static void capped(final int skipped, final int minK, final int k) {
        if (ON) {
            CAPPED.increment();
            SKIPPED.add(skipped);
            if (k > minK) {
                BY_CORNERS.increment();
            }

            if (skipped == 0) {
                FULL.increment();
            }
        }
    }

    public static void declined(final int reason) {
        if (ON) {
            DECLINED[reason].increment();
        }
    }

    public static void add(final int counter, final long n) {
        if (ON) {
            EXTRA[counter].add(n);
        }
    }

    /** Once per doFill, on the worker thread. */
    public static void fill() {
        if (ON) {
            FILLS.increment();
            long n = FILLS.sum();
            if ((n & 2047) == 0) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < DECLINED.length; i++) {
                    sb.append(' ').append(DECLINED[i].sum());
                }

                StringBuilder ex = new StringBuilder();
                for (int i = 0; i < EXTRA.length; i++) {
                    ex.append(' ').append(EXTRA[i].sum());
                }

                long c = Math.max(1, CAPPED.sum());
                LOGGER.info(
                    "terrium-sky: fills={} capped={} skippedLayers/capped={} byCorners={} uncapped={} declined[{} ] extra[{} ]",
                    n, CAPPED.sum(), (double)SKIPPED.sum() / c, BY_CORNERS.sum(), FULL.sum(), sb, ex
                );
            }
        }
    }
}
