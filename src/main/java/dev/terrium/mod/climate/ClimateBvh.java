package dev.terrium.mod.climate;

import java.util.Arrays;

/**
 * Binary bounding-volume hierarchy over axis-aligned boxes in {@code dims} dimensions, with an
 * exact branch-and-bound nearest search under vanilla's climate fitness (sum over dimensions of
 * the squared distance from the target coordinate to the closed interval). Ties go to the lowest
 * point index. Immutable after construction; per-thread scratch lives in {@link Scratch}.
 *
 * <p>All values must be small enough that a fitness cannot overflow (the caller checks).
 */
final class ClimateBvh {
    private static final int LEAF_SIZE = 4;

    private final int dims;
    private final int pointCount;
    private final long[] pMin;
    private final long[] pMax;

    private final long[] nMin;
    private final long[] nMax;
    private final int[] nLeft;
    private final int[] nRight;
    private final int[] nStart;
    private final int[] nCount;
    /** Lowest point index in each node's subtree. */
    private final int[] nMinIdx;
    /** Point indices, grouped so each leaf node covers a contiguous range. */
    private final int[] order;
    private int nodeCount;

    /** Boxes as {@code [point * dims + d]}. */
    ClimateBvh(int dims, long[] mins, long[] maxs) {
        this.dims = dims;
        this.pointCount = mins.length / dims;
        if (pointCount == 0) {
            throw new IllegalArgumentException("empty");
        }
        this.pMin = mins.clone();
        this.pMax = maxs.clone();
        int maxNodes = 2 * pointCount;
        nMin = new long[maxNodes * dims];
        nMax = new long[maxNodes * dims];
        nLeft = new int[maxNodes];
        nRight = new int[maxNodes];
        nStart = new int[maxNodes];
        nCount = new int[maxNodes];
        nMinIdx = new int[maxNodes];
        order = new int[pointCount];
        for (int i = 0; i < pointCount; i++) {
            order[i] = i;
        }
        build(0, pointCount);
        buildStab();
    }

    // Stab index: per dimension, the sorted distinct interval endpoints split the axis into
    // elementary sets (each endpoint alone, and the open gaps between them), on each of which
    // "interval contains t" is constant. Per dimension and elementary set, a bitset of the points
    // whose interval contains it. The AND over dimensions is the set of points with fitness 0; its
    // lowest set bit is the canonical answer whenever some point contains the target.
    private static final int STAB_MIN_POINTS = 16;
    private static final long STAB_MAX_LONGS = 1L << 21;
    private long[][] stabEnds;
    private long[][] stabBits;
    private int stabWords;

    private void buildStab() {
        if (pointCount < STAB_MIN_POINTS) {
            return;
        }
        int words = (pointCount + 63) >>> 6;
        long[][] ends = new long[dims][];
        long total = 0;
        for (int d = 0; d < dims; d++) {
            java.util.TreeSet<Long> set = new java.util.TreeSet<>();
            for (int p = 0; p < pointCount; p++) {
                set.add(pMin[p * dims + d]);
                set.add(pMax[p * dims + d]);
            }
            ends[d] = set.stream().mapToLong(Long::longValue).toArray();
            total += (2L * ends[d].length + 1) * words;
        }
        if (total > STAB_MAX_LONGS) {
            return;
        }
        long[][] bits = new long[dims][];
        for (int d = 0; d < dims; d++) {
            long[] e = ends[d];
            long[] b = new long[(2 * e.length + 1) * words];
            for (int p = 0; p < pointCount; p++) {
                int lo = 2 * Arrays.binarySearch(e, pMin[p * dims + d]) + 1;
                int hi = 2 * Arrays.binarySearch(e, pMax[p * dims + d]) + 1;
                long bit = 1L << (p & 63);
                int w = p >>> 6;
                for (int c = lo; c <= hi; c++) {
                    b[c * words + w] |= bit;
                }
            }
            bits[d] = b;
        }
        stabWords = words;
        stabEnds = ends;
        stabBits = bits;
    }

    /** Elementary set of {@code t} among sorted distinct endpoints {@code e}. */
    private static int cell(long[] e, long t) {
        int lo = 0;
        int hi = e.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (e[mid] < t) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo < e.length && e[lo] == t ? 2 * lo + 1 : 2 * lo;
    }

    /** Lowest-index point containing the target in every dimension, or -1 (or no stab index). */
    private int stab(long[] target, int[] base) {
        long[][] bits = stabBits;
        int words = stabWords;
        for (int d = 0; d < dims; d++) {
            base[d] = cell(stabEnds[d], target[d]) * words;
        }
        if (dims == 6) {
            long[] b0 = bits[0], b1 = bits[1], b2 = bits[2], b3 = bits[3], b4 = bits[4], b5 = bits[5];
            int o0 = base[0], o1 = base[1], o2 = base[2], o3 = base[3], o4 = base[4], o5 = base[5];
            for (int w = 0; w < words; w++) {
                long x = b0[o0 + w] & b1[o1 + w] & b2[o2 + w] & b3[o3 + w] & b4[o4 + w] & b5[o5 + w];
                if (x != 0) {
                    return (w << 6) + Long.numberOfTrailingZeros(x);
                }
            }
            return -1;
        }
        for (int w = 0; w < words; w++) {
            long x = -1L;
            for (int d = 0; d < dims && x != 0; d++) {
                x &= bits[d][base[d] + w];
            }
            if (x != 0) {
                return (w << 6) + Long.numberOfTrailingZeros(x);
            }
        }
        return -1;
    }

    int pointCount() {
        return pointCount;
    }

    private int build(int start, int count) {
        int node = nodeCount++;
        long[] lo = new long[dims];
        long[] hi = new long[dims];
        Arrays.fill(lo, Long.MAX_VALUE);
        Arrays.fill(hi, Long.MIN_VALUE);
        int minIdx = Integer.MAX_VALUE;
        for (int i = start; i < start + count; i++) {
            int p = order[i];
            minIdx = Math.min(minIdx, p);
            for (int d = 0; d < dims; d++) {
                lo[d] = Math.min(lo[d], pMin[p * dims + d]);
                hi[d] = Math.max(hi[d], pMax[p * dims + d]);
            }
        }
        System.arraycopy(lo, 0, nMin, node * dims, dims);
        System.arraycopy(hi, 0, nMax, node * dims, dims);
        nStart[node] = start;
        nCount[node] = count;
        nMinIdx[node] = minIdx;
        nLeft[node] = -1;
        nRight[node] = -1;
        if (count <= LEAF_SIZE) {
            return node;
        }
        // Median split along the dimension that minimises the children's summed normalised extents.
        int half = count / 2;
        double bestCost = Double.MAX_VALUE;
        Integer[] slice = new Integer[count];
        Integer[] bestSlice = null;
        for (int d = 0; d < dims; d++) {
            final int dim = d;
            for (int i = 0; i < count; i++) {
                slice[i] = order[start + i];
            }
            Arrays.sort(slice, (x, y) -> {
                int c = Long.compare(center(x, dim), center(y, dim));
                return c != 0 ? c : Integer.compare(x, y);
            });
            double cost = extentCost(slice, 0, half, lo, hi) + extentCost(slice, half, count, lo, hi);
            if (cost < bestCost) {
                bestCost = cost;
                bestSlice = slice.clone();
            }
        }
        for (int i = 0; i < count; i++) {
            order[start + i] = bestSlice[i];
        }
        int left = build(start, half);
        int right = build(start + half, count - half);
        nLeft[node] = left;
        nRight[node] = right;
        return node;
    }

    private double extentCost(Integer[] slice, int from, int to, long[] parentLo, long[] parentHi) {
        double cost = 0;
        for (int d = 0; d < dims; d++) {
            long l = Long.MAX_VALUE;
            long h = Long.MIN_VALUE;
            for (int i = from; i < to; i++) {
                int p = slice[i];
                l = Math.min(l, pMin[p * dims + d]);
                h = Math.max(h, pMax[p * dims + d]);
            }
            long span = parentHi[d] - parentLo[d];
            cost += span == 0 ? 0 : (double) (h - l) / span;
        }
        return cost;
    }

    private long center(int p, int d) {
        return (pMin[p * dims + d] >> 1) + (pMax[p * dims + d] >> 1);
    }

    static long dist(long t, long lo, long hi) {
        long a = t - hi;
        long b = lo - t;
        return a > 0 ? a : Math.max(b, 0);
    }

    long fitness(int p, long[] target) {
        long f = 0;
        int base = p * dims;
        for (int d = 0; d < dims; d++) {
            long x = dist(target[d], pMin[base + d], pMax[base + d]);
            f += x * x;
        }
        return f;
    }

    private long nodeBound(int n, long[] target) {
        long f = 0;
        int base = n * dims;
        for (int d = 0; d < dims; d++) {
            long x = dist(target[d], nMin[base + d], nMax[base + d]);
            f += x * x;
        }
        return f;
    }

    /** Per-thread search scratch. */
    static final class Scratch {
        int[] stack = new int[64];
        long[] stackBound = new long[64];
        final int[] base = new int[ClimateIndex.DIMS];
        /** Result: lowest-index point with minimum fitness, and that fitness. */
        int best;
        long bestFit;
    }

    /**
     * Exact nearest point, lowest index on ties; result in {@code s.best} / {@code s.bestFit}.
     * {@code hint} (a point index, or -1) only seeds the bound; it never changes the answer.
     */
    void search(long[] target, Scratch s, int hint) {
        if (stabBits != null) {
            int p = stab(target, s.base);
            if (p >= 0) {
                s.best = p;
                s.bestFit = 0;
                return;
            }
        }
        long bestFit = Long.MAX_VALUE;
        int best = Integer.MAX_VALUE;
        if (hint >= 0 && hint < pointCount) {
            best = hint;
            bestFit = fitness(hint, target);
        }
        int[] stack = s.stack;
        long[] stackBound = s.stackBound;
        int sp = 0;
        stack[sp] = 0;
        stackBound[sp++] = nodeBound(0, target);
        while (sp > 0) {
            int n = stack[--sp];
            long nb = stackBound[sp];
            if (nb > bestFit || (nb == bestFit && nMinIdx[n] > best)) {
                continue;
            }
            int left = nLeft[n];
            if (left >= 0) {
                if (sp + 2 > stack.length) {
                    s.stack = stack = Arrays.copyOf(stack, stack.length * 2);
                    s.stackBound = stackBound = Arrays.copyOf(stackBound, stackBound.length * 2);
                }
                int right = nRight[n];
                long lb = nodeBound(left, target);
                long rb = nodeBound(right, target);
                // Closer child on top.
                if (lb <= rb) {
                    stack[sp] = right;
                    stackBound[sp++] = rb;
                    stack[sp] = left;
                    stackBound[sp++] = lb;
                } else {
                    stack[sp] = left;
                    stackBound[sp++] = lb;
                    stack[sp] = right;
                    stackBound[sp++] = rb;
                }
                continue;
            }
            for (int i = nStart[n], end = i + nCount[n]; i < end; i++) {
                int p = order[i];
                long f = fitness(p, target);
                if (f < bestFit || (f == bestFit && p < best)) {
                    bestFit = f;
                    best = p;
                }
            }
        }
        s.best = best;
        s.bestFit = bestFit;
    }
}
