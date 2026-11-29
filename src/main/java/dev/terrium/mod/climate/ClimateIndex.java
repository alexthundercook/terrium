package dev.terrium.mod.climate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Exact minimum-fitness search over climate parameter points (7 dimensions: temperature,
 * humidity, continentalness, erosion, depth, weirdness, offset), returning the minimum fitness
 * {@code m} and the lowest-ranked point with fitness {@code m}. The caller supplies the points
 * in rank order.
 *
 * <p><b>Depth grouping.</b> A point's depth term depends only on its depth interval, and real
 * parameter lists have few distinct depth intervals. Within one group the points tied at the
 * minimum total fitness are exactly those tied at the minimum non-depth fitness, so per group
 * one search over the six non-depth dimensions gives the group's minimum and its lowest-ranked
 * minimiser, for any depth. Those per-group results are cached per thread, keyed on the
 * non-depth target values (constant along a column in vanilla), so a cell in a cached column
 * costs one addition and compare per group. Lists with many depth groups, and threads whose
 * lookups keep missing the cache, use one flat BVH over all 7 dimensions instead.
 *
 * <p>Immutable after construction (the flat BVH is built lazily and published through a
 * volatile field); per-thread state lives in {@link Query}.
 */
public final class ClimateIndex {
    public static final int DIMS = 7;
    public static final int DEPTH = 4;
    private static final int MAX_GROUPS = 48;
    /** Values beyond this (in quantized units) fall back to vanilla, so no fitness can overflow. */
    public static final long LIMIT = 100_000_000L;

    private static final int CACHE_BITS = 8;
    private static final int CACHE_SLOTS = 1 << CACHE_BITS;
    private static final int GUARD_WINDOW = 8192;

    private final int pointCount;
    /** Point boxes in rank order, {@code [p * DIMS + d]}. */
    private final long[] pMin;
    private final long[] pMax;

    private final int groups;
    private final long[] gDepthMin;
    private final long[] gDepthMax;
    private final ClimateBvh[] gBvh;
    /** Per group: local point index to rank (ascending). */
    private final int[][] gRank;
    private volatile ClimateBvh flat;

    /**
     * Whether {@code v} is within {@code [-LIMIT, LIMIT]}. Two compares rather than
     * {@code Math.abs(v) > LIMIT}, which is false for {@code Long.MIN_VALUE} (its absolute value
     * overflows to itself), the value vanilla's {@code quantizeCoord} gives for {@code -Infinity}.
     */
    public static boolean inRange(final long v) {
        return v >= -LIMIT && v <= LIMIT;
    }

    /** Returns null when the values are too large to search safely without overflow. */
    public static ClimateIndex create(long[] mins, long[] maxs) {
        for (int i = 0; i < mins.length; i++) {
            if (!inRange(mins[i]) || !inRange(maxs[i]) || mins[i] > maxs[i]) {
                return null;
            }
        }
        return new ClimateIndex(mins, maxs);
    }

    private ClimateIndex(long[] mins, long[] maxs) {
        pMin = mins.clone();
        pMax = maxs.clone();
        pointCount = mins.length / DIMS;
        if (pointCount == 0) {
            throw new IllegalArgumentException("empty");
        }
        Map<List<Long>, List<Integer>> byDepth = new LinkedHashMap<>();
        for (int p = 0; p < pointCount; p++) {
            byDepth.computeIfAbsent(List.of(pMin[p * DIMS + DEPTH], pMax[p * DIMS + DEPTH]), k -> new ArrayList<>()).add(p);
        }
        if (byDepth.size() > MAX_GROUPS) {
            groups = 0;
            gDepthMin = gDepthMax = null;
            gBvh = null;
            gRank = null;
            flatBvh();
            return;
        }
        groups = byDepth.size();
        gDepthMin = new long[groups];
        gDepthMax = new long[groups];
        gBvh = new ClimateBvh[groups];
        gRank = new int[groups][];
        int g = 0;
        for (Map.Entry<List<Long>, List<Integer>> e : byDepth.entrySet()) {
            List<Integer> pts = e.getValue();
            gDepthMin[g] = e.getKey().get(0);
            gDepthMax[g] = e.getKey().get(1);
            int n = pts.size();
            long[] lmin = new long[n * 6];
            long[] lmax = new long[n * 6];
            int[] rank = new int[n];
            for (int i = 0; i < n; i++) {
                int p = pts.get(i);
                rank[i] = p;
                int k = 0;
                for (int d = 0; d < DIMS; d++) {
                    if (d != DEPTH) {
                        lmin[i * 6 + k] = pMin[p * DIMS + d];
                        lmax[i * 6 + k] = pMax[p * DIMS + d];
                        k++;
                    }
                }
            }
            gBvh[g] = new ClimateBvh(6, lmin, lmax);
            gRank[g] = rank;
            g++;
        }
    }

    private ClimateBvh flatBvh() {
        ClimateBvh f = flat;
        if (f == null) {
            synchronized (this) {
                f = flat;
                if (f == null) {
                    f = new ClimateBvh(DIMS, pMin, pMax);
                    flat = f;
                }
            }
        }
        return f;
    }

    public int pointCount() {
        return pointCount;
    }

    public int groupCount() {
        return groups;
    }

    /** Fitness of the point with rank {@code p}; identical to vanilla's. */
    public long fitness(int p, long[] target) {
        long f = 0;
        int base = p * DIMS;
        for (int d = 0; d < DIMS; d++) {
            long x = ClimateBvh.dist(target[d], pMin[base + d], pMax[base + d]);
            f += x * x;
        }
        return f;
    }

    /** Per-thread query state. Fill {@link #target} (7 values), then call {@link #search}. */
    public static final class Query {
        public final long[] target = new long[DIMS];
        /** Result: minimum fitness and the lowest rank with it. */
        public long minFit;
        public int best;
        /** The caller's last answer and its rank (-1 if unknown), for the warm-start check. */
        public Object lastLeaf;
        public int lastRank = -1;

        final ClimateBvh.Scratch scratch = new ClimateBvh.Scratch();
        final long[] local = new long[6];
        // Direct-mapped column cache: 5 key longs (temperature, humidity, continentalness,
        // erosion, weirdness; offset is always 0 in vanilla targets but is checked too) per slot.
        long[] keys;
        /** Per slot: 0 empty, 1 key only, 2 key and group results. */
        byte[] state;
        long[] gFit;
        int[] gBest;
        /** Last local winner per group (and of the flat BVH): seeds the next search's bound. */
        int[] gHint;
        int flatHint = -1;
        boolean flatMode;
        int lookups;
        int misses;
        // Stats (tests / debugging only).
        public long statLookups;
        public long statMisses;
    }

    public Query newQuery() {
        Query q = new Query();
        if (groups > 0) {
            q.keys = new long[CACHE_SLOTS * 6];
            q.state = new byte[CACHE_SLOTS];
            q.gFit = new long[CACHE_SLOTS * groups];
            q.gBest = new int[CACHE_SLOTS * groups];
            q.gHint = new int[groups];
            java.util.Arrays.fill(q.gHint, -1);
        }
        return q;
    }

    /** Exact search for {@code q.target}: sets {@code q.minFit} and {@code q.best}. */
    public void search(Query q) {
        long[] t = q.target;
        if (groups == 0) {
            flatSearch(q);
            return;
        }
        long t0 = t[0], t1 = t[1], t2 = t[2], t3 = t[3], t5 = t[5], t6 = t[6];
        long h = t0 * 0x9E3779B97F4A7C15L;
        h = (h ^ t1) * 0xC2B2AE3D27D4EB4FL;
        h = (h ^ t2) * 0x165667B19E3779F9L;
        h = (h ^ t3) * 0x9E3779B97F4A7C15L;
        h = (h ^ t5) * 0xC2B2AE3D27D4EB4FL;
        h = (h ^ t6) * 0x165667B19E3779F9L;
        int slot = (int) (h >>> (64 - CACHE_BITS));
        long[] keys = q.keys;
        int kb = slot * 6;
        int gb = slot * groups;
        byte[] state = q.state;
        q.statLookups++;
        if (state[slot] == 0 || keys[kb] != t0 || keys[kb + 1] != t1 || keys[kb + 2] != t2
                || keys[kb + 3] != t3 || keys[kb + 4] != t5 || keys[kb + 5] != t6) {
            q.statMisses++;
            q.misses++;
            keys[kb] = t0;
            keys[kb + 1] = t1;
            keys[kb + 2] = t2;
            keys[kb + 3] = t3;
            keys[kb + 4] = t5;
            keys[kb + 5] = t6;
            state[slot] = 1;
        }
        if (++q.lookups >= GUARD_WINDOW) {
            // Climate that varies within columns (datapacks) makes the cache useless: use the
            // flat BVH on this thread until the hit rate recovers. Keys are still tracked.
            q.flatMode = q.misses * 2 > q.lookups;
            q.lookups = 0;
            q.misses = 0;
        }
        if (q.flatMode) {
            flatSearch(q);
            return;
        }
        if (state[slot] != 2) {
            long[] local = q.local;
            local[0] = t0;
            local[1] = t1;
            local[2] = t2;
            local[3] = t3;
            local[4] = t5;
            local[5] = t6;
            ClimateBvh.Scratch s = q.scratch;
            for (int g = 0; g < groups; g++) {
                gBvh[g].search(local, s, q.gHint[g]);
                q.gHint[g] = s.best;
                q.gFit[gb + g] = s.bestFit;
                q.gBest[gb + g] = gRank[g][s.best];
            }
            state[slot] = 2;
        }
        long depth = t[DEPTH];
        long[] gFit = q.gFit;
        int[] gBest = q.gBest;
        long bestFit = Long.MAX_VALUE;
        int best = Integer.MAX_VALUE;
        for (int g = 0; g < groups; g++) {
            long x = ClimateBvh.dist(depth, gDepthMin[g], gDepthMax[g]);
            long f = gFit[gb + g] + x * x;
            int r = gBest[gb + g];
            if (f < bestFit || (f == bestFit && r < best)) {
                bestFit = f;
                best = r;
            }
        }
        q.minFit = bestFit;
        q.best = best;
    }

    private void flatSearch(Query q) {
        ClimateBvh f = flatBvh();
        f.search(q.target, q.scratch, q.flatHint);
        q.flatHint = q.scratch.best;
        q.minFit = q.scratch.bestFit;
        q.best = q.scratch.best;
    }

    /** Reference: lowest rank with minimum fitness, by brute force. */
    public int bruteForce(long[] target) {
        long bestFit = Long.MAX_VALUE;
        int best = -1;
        for (int p = 0; p < pointCount; p++) {
            long f = fitness(p, target);
            if (f < bestFit) {
                bestFit = f;
                best = p;
            }
        }
        return best;
    }
}
