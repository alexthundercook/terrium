package dev.terrium.mod.feature;

import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Thread-confined identity table: BlockState -> {@link Entry} with the verdicts of the plan's
 * cacheable tests. PURE/GUARDED: bit k set iff {@code plan.cacheTests[k]} accepts the state.
 * YDEP: a bitmap over y in [minY, minY + height) of the test's verdict at that y. All of
 * these tests are RNG-free and read at most pos.getY(), so evaluating them eagerly changes
 * nothing.
 */
final class VerdictTable {
    private static final int MAX_CAPACITY = 1 << 13;

    static final class Entry {
        final long bits;
        final long[][] ymaps;

        Entry(final long bits, final long[][] ymaps) {
            this.bits = bits;
            this.ymaps = ymaps;
        }
    }

    private final OrePlan plan;
    private Object[] keys = new Object[64];
    private Entry[] vals = new Entry[64];
    private int size;
    private int minY;
    private int height = -1;
    private int tagEpoch;

    VerdictTable(final OrePlan plan) {
        this.plan = plan;
    }

    /**
     * Binds the y range of YDEP bitmaps; drops all entries when it changes, and when block
     * tags were rebound since the entries were computed (a {@code TagMatchTest} verdict is a
     * function of the state's current tags, which a data pack reload replaces).
     */
    void prepare(final int minY, final int height) {
        int epoch = TagEpoch.current();
        if (epoch != this.tagEpoch || this.plan.hasYdep && (minY != this.minY || height != this.height)) {
            this.clear();
        }
        this.tagEpoch = epoch;
        this.minY = minY;
        this.height = height;
    }

    int minY() {
        return this.minY;
    }

    int height() {
        return this.height;
    }

    Entry get(final BlockState state, final RandomSource random) {
        Object[] k = this.keys;
        int m = k.length - 1;
        int i = mix(System.identityHashCode(state)) & m;
        while (true) {
            Object key = k[i];
            if (key == state) {
                return this.vals[i];
            }
            if (key == null) {
                break;
            }
            i = (i + 1) & m;
        }
        Entry e = this.compute(state, random);
        if ((this.size + 1) * 2 > k.length) {
            if (k.length >= MAX_CAPACITY) {
                this.clear();
            } else {
                this.rehash(k.length * 2);
            }
        }
        this.insert(state, e);
        return e;
    }

    private void clear() {
        this.keys = new Object[64];
        this.vals = new Entry[64];
        this.size = 0;
    }

    private Entry compute(final BlockState state, final RandomSource random) {
        OrePlan plan = this.plan;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        long v = 0L;
        long[][] ymaps = null;
        for (int k = 0; k < plan.count; k++) {
            byte kind = plan.kinds[k];
            if (kind == OrePlan.PURE || kind == OrePlan.GUARDED) {
                if (plan.cacheTests[k].test(state, pos, random)) {
                    v |= 1L << k;
                }
            } else if (kind == OrePlan.YDEP) {
                if (ymaps == null) {
                    ymaps = new long[plan.count][];
                }
                long[] map = new long[(this.height + 63) >> 6];
                for (int j = 0; j < this.height; j++) {
                    pos.set(0, this.minY + j, 0);
                    if (plan.cacheTests[k].test(state, pos, random)) {
                        map[j >> 6] |= 1L << j;
                    }
                }
                ymaps[k] = map;
            }
        }
        return new Entry(v, ymaps);
    }

    private void insert(final Object state, final Entry e) {
        Object[] k = this.keys;
        int m = k.length - 1;
        int i = mix(System.identityHashCode(state)) & m;
        while (k[i] != null) {
            i = (i + 1) & m;
        }
        k[i] = state;
        this.vals[i] = e;
        this.size++;
    }

    private void rehash(final int capacity) {
        Object[] oldKeys = this.keys;
        Entry[] oldVals = this.vals;
        this.keys = new Object[capacity];
        this.vals = new Entry[capacity];
        this.size = 0;
        for (int i = 0; i < oldKeys.length; i++) {
            if (oldKeys[i] != null) {
                this.insert(oldKeys[i], oldVals[i]);
            }
        }
    }

    private static int mix(final int h) {
        int x = h * 0x9E3779B9;
        return x ^ (x >>> 16);
    }
}
