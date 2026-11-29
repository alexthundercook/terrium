package dev.terrium.mod.climate;

import com.mojang.logging.LogUtils;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.level.biome.Climate;
import org.slf4j.Logger;

/**
 * Vanilla-exact replacement for {@code Climate.RTree.search} with the default metric.
 *
 * <p>Vanilla's search is a function of the target and the calling thread's {@code lastResult}
 * (warm-start leaf) of that tree: it is exact (the node boxes are true bounds and every compare
 * is strict), and on an exact tie it keeps the warm-start leaf if that is tied, else returns the
 * first tied leaf in the tree's depth-first leaf order. Here the points are ranked by that DFS
 * order (read from the real tree), {@link ClimateIndex} finds the minimum fitness and the
 * lowest-ranked point with it, and the warm-start rule is applied on vanilla's own
 * {@code lastResult} ThreadLocal, which is read and written exactly as vanilla does. Any
 * interleaving with calls that still take the vanilla path therefore gives vanilla's answers.
 */
public final class ClimateLookup {
    private static final Logger LOGGER = LogUtils.getLogger();
    public static final boolean ENABLED = !"false".equals(System.getProperty("terrium.climateIndex"));
    /** Returned by {@link #find} when the caller must take the vanilla path. */
    public static final Object FALLBACK = new Object();
    /** Marker for lists that use vanilla (disabled, or the index refused the values). */
    public static final ClimateLookup DISABLED = new ClimateLookup();

    private final ClimateIndex index;
    private final Climate.RTree.Leaf<?>[] leaves;
    private final ThreadLocal<Climate.RTree.Leaf<?>> lastResult;
    private final ThreadLocal<ClimateIndex.Query> queries;

    private ClimateLookup() {
        index = null;
        leaves = null;
        lastResult = null;
        queries = null;
    }

    @SuppressWarnings({"unchecked", "rawtypes"}) // reason: vanilla's lastResult is a ThreadLocal of the tree's Leaf<T>, held here for any T
    private ClimateLookup(ClimateIndex index, Climate.RTree.Leaf<?>[] leaves, ThreadLocal lastResult) {
        this.index = index;
        this.leaves = leaves;
        this.lastResult = lastResult;
        this.queries = ThreadLocal.withInitial(index::newQuery);
    }

    /** Builds the lookup for {@code tree}, or returns {@link #DISABLED}. */
    public static ClimateLookup build(Climate.RTree<?> tree) {
        if (!ENABLED) {
            return DISABLED;
        }
        try {
            List<Climate.RTree.Leaf<?>> out = new ArrayList<>();
            collect(tree.root, out);
            int n = out.size();
            long[] mins = new long[n * ClimateIndex.DIMS];
            long[] maxs = new long[n * ClimateIndex.DIMS];
            for (int p = 0; p < n; p++) {
                Climate.Parameter[] ps = out.get(p).parameterSpace;
                if (ps.length != ClimateIndex.DIMS) {
                    return DISABLED;
                }
                for (int d = 0; d < ClimateIndex.DIMS; d++) {
                    mins[p * ClimateIndex.DIMS + d] = ps[d].min();
                    maxs[p * ClimateIndex.DIMS + d] = ps[d].max();
                }
            }
            ClimateIndex index = ClimateIndex.create(mins, maxs);
            if (index == null) {
                return DISABLED;
            }
            return new ClimateLookup(index, out.toArray(new Climate.RTree.Leaf<?>[0]), tree.lastResult);
        } catch (RuntimeException e) {
            LOGGER.warn("terrium: climate index not built, using vanilla search", e);
            return DISABLED;
        }
    }

    /** Leaves in the order vanilla's {@code SubTree.search} visits them. */
    private static void collect(Climate.RTree.Node<?> node, List<Climate.RTree.Leaf<?>> out) {
        if (node instanceof Climate.RTree.Leaf<?> leaf) {
            out.add(leaf);
        } else if (node instanceof Climate.RTree.SubTree<?> sub) {
            for (Climate.RTree.Node<?> child : sub.children) {
                collect(child, out);
            }
        } else {
            throw new IllegalStateException("unknown RTree node " + node);
        }
    }

    public Object find(Climate.TargetPoint target) {
        return find(queries.get(), target.temperature(), target.humidity(), target.continentalness(),
            target.erosion(), target.depth(), target.weirdness());
    }

    /**
     * The value vanilla's {@code RTree.search} returns for this target on this thread, with the
     * same {@code lastResult} update; or {@link #FALLBACK} (nothing read or written) when a
     * value is out of the safe range.
     */
    private Object find(ClimateIndex.Query q, long temperature, long humidity, long continentalness,
                       long erosion, long depth, long weirdness) {
        if (!ClimateIndex.inRange(temperature) || !ClimateIndex.inRange(humidity) || !ClimateIndex.inRange(continentalness)
                || !ClimateIndex.inRange(erosion) || !ClimateIndex.inRange(depth) || !ClimateIndex.inRange(weirdness)) {
            return FALLBACK;
        }
        long[] t = q.target;
        t[0] = temperature;
        t[1] = humidity;
        t[2] = continentalness;
        t[3] = erosion;
        t[4] = depth;
        t[5] = weirdness;
        t[6] = 0L;
        index.search(q);
        int best = q.best;
        Climate.RTree.Leaf<?> winner = leaves[best];
        int winnerRank = best;
        ThreadLocal<Climate.RTree.Leaf<?>> lr = lastResult;
        Climate.RTree.Leaf<?> c = lr.get();
        if (c != null && c != winner) {
            long fc;
            int cRank = c == q.lastLeaf ? q.lastRank : -1;
            if (cRank >= 0) {
                fc = index.fitness(cRank, t);
            } else {
                fc = leafFitness(c, t);
            }
            if (fc == q.minFit) {
                winner = c;
                winnerRank = cRank;
            }
        }
        lr.set(winner);
        q.lastLeaf = winner;
        q.lastRank = winnerRank;
        return winner.value;
    }

    /** {@code RTree.Node.distance}, from the leaf's own boxes. */
    private static long leafFitness(Climate.RTree.Leaf<?> leaf, long[] t) {
        Climate.Parameter[] ps = leaf.parameterSpace;
        long f = 0;
        for (int i = 0; i < 7; i++) {
            long x = ps[i].distance(t[i]);
            f += x * x;
        }
        return f;
    }
}
