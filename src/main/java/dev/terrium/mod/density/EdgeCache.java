package dev.terrium.mod.density;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.CachingDensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;

/**
 * Cross-chunk sharing of the cell-corner planes of an {@code interpolated} node's input.
 *
 * <p>For a 16-wide chunk, {@code InterpolatedFunction$Sampler.sampleWithBlockStep} samples its
 * input on a corner volume C of n x sizeY x n columns (n = 16 / cellXz + 1). C's x = 0 and
 * x = 16 planes are the west and east neighbours' x = 16 and x = 0 planes, likewise in z, so
 * 4n - 4 of its n^2 columns are also computed by a neighbour. Each chunk publishes its four
 * full-length boundary planes (n columns each) and takes the ones its neighbours already
 * published. The columns left over always form one rectangle, sampled in a single call (a call
 * has a large fixed cost: per-row noise setup). A plane has two users, so the second one drops it.
 *
 * <p><b>Values.</b> Every density node is evaluated element-wise over its volume: a value at a
 * block depends on the block and the seed, not on the volume's extent. The experiment E2 compared
 * strips sampled alone, and neighbours' shared planes, bitwise with the full volume. A
 * context-bound sampler whose context field is set (beardifier, blender alpha/offset) is chunk
 * dependent: reaching one aborts, and C is then sampled exactly as vanilla does. Blended chunks
 * (blender in the context) always take vanilla's path.
 *
 * <p><b>Cache cells.</b> Vanilla's sample of C leaves every cache node it reaches holding
 * (V, values over V), V being the volume the node was reached with, and later point reads can
 * hit those buffers. During the split sample, caches never touch the context's cells: they use a
 * private store keyed by (cache id, volume). Afterwards every cache that vanilla's sample of C
 * reaches gets exactly vanilla's cell (V, values), and no other cell is touched.
 * <ul>
 *   <li>Volume transform: a cache is reached with a volume whose axes are the sampled region's
 *   own (identity) or collapsed to one fixed coordinate (slices). Each cache id's transform is
 *   learned and checked on every reach; any other shape, or one id seen with two transforms,
 *   disables the plan for good (vanilla from then on). V = transform(C).</li>
 *   <li>Which caches vanilla reaches depends on the data: a spline samples a coordinate only if
 *   some element needs it. Need is element-wise, so the set R(C) vanilla reaches is the union of
 *   the sets reached over the parts of C, closed under "a reached cache's input, evaluated over
 *   its whole V, reaches more". Every store entry made here carries the exact set its evaluation
 *   reached. A published plane carries its producer's whole set R(C') instead, a superset of what
 *   the plane's own columns reach. The result is exact when every used plane's superset is
 *   already inside the set found from exact information; otherwise that plane's columns are
 *   sampled again, exactly, and the check repeats.</li>
 *   <li>A cached point read inside the split sample (none in vanilla's trees) aborts.</li>
 * </ul>
 * The context and store belong to one thread; planes are immutable once published through a
 * concurrent map. A chunk claims the planes it is about to compute; a neighbour that finds the
 * claim leaves that plane out of its box and, after its box, waits a bounded time for it, else
 * samples the plane's columns itself (exactly, like a conflicting plane). Nothing is handed to
 * another thread: each chunk only ever computes its own columns or reuses finished ones.
 *
 * <p><b>Level bands</b> ({@link Bands}). Inside the split, a lerp or range choice whose other side
 * is unread on whole levels evaluates it on one level sub-range; store entries may then cover
 * fewer levels than their part (a request inside an evaluated entry is served from it). A cell
 * gets the levels every part has and is marked partial in {@link BandState}: any later read
 * first completes it to exactly vanilla's (volume, values).
 */
public final class EdgeCache {
    private static final int MAX_PLANES = 4096;
    /** Whether a chunk claims the planes it computes so a neighbour can wait for them. */
    static final boolean CLAIMS = true;
    /** Development counters, logged periodically. */
    static final boolean STATS = false;
    private static final org.slf4j.Logger LOGGER = com.mojang.logging.LogUtils.getLogger();
    private static final java.util.concurrent.atomic.LongAdder[] COUNTERS = new java.util.concurrent.atomic.LongAdder[17];
    private static final String[] COUNTER_NAMES = {
        "fusedCalls", "plainCalls", "eligible", "splitOk", "aborts", "cornerColumns", "boxColumns", "planesFetched",
        "planesPending", "pendingTimeouts", "conflicts", "planesPublished", "splitNanos", "vanillaNanos", "vanillaCalls", "reached", "waitNanos"
    };
    private static final java.util.concurrent.atomic.AtomicLong LOG_TICK = new java.util.concurrent.atomic.AtomicLong();
    static final int C_FUSED = 0, C_PLAIN = 1, C_ELIGIBLE = 2, C_OK = 3, C_ABORT = 4, C_COLS = 5, C_BOX = 6, C_FETCHED = 7;
    static final int C_PENDING = 8, C_TIMEOUT = 9, C_CONFLICT = 10, C_PUBLISHED = 11, C_SPLIT_NS = 12, C_VAN_NS = 13, C_VAN_CALLS = 14, C_REACHED = 15, C_WAIT_NS = 16;

    static {
        for (int i = 0; i < COUNTERS.length; i++) {
            COUNTERS[i] = new java.util.concurrent.atomic.LongAdder();
        }
    }

    static void count(final int c, final long n) {
        if (STATS) {
            COUNTERS[c].add(n);
        }
    }

    private static void maybeLog() {
        if (STATS && LOG_TICK.incrementAndGet() % 20000 == 0) {
            StringBuilder b = new StringBuilder("terrium edge stats:");
            for (int i = 0; i < COUNTERS.length; i++) {
                b.append(' ').append(COUNTER_NAMES[i]).append('=').append(COUNTERS[i].sum());
            }

            Bands.append(b);

            LOGGER.info(b.toString());
        }
    }
    private static final int IDENT = 0;
    private static final int COLLAPSE = 1;
    private static final int AMBIG = 2;
    private static final int BAD = 3;

    private EdgeCache() {
    }

    /** Per interpolated sampler (and so per RandomState): published planes and learned transforms. */
    public static final class Plan {
        /** Plane key to a published {@link Plane} or the {@link Claim} of the chunk computing it. */
        final ConcurrentHashMap<Long, Object> planes = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Integer, Xf> transforms = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Integer, CachingDensitySampler> caches = new ConcurrentHashMap<>();
        volatile boolean disabled;
    }

    /** Learned volume transform of one cache id, relative to the region it is reached from. */
    record Xf(int modeX, int coordX, int modeY, int coordY, int modeZ, int coordZ) {
        /** Y is never split, so an AMBIG Y gives the same volume either way. */
        boolean resolved() {
            return this.modeX != AMBIG && this.modeZ != AMBIG;
        }

        DensityVolume apply(final DensityVolume s) {
            return new DensityVolume(
                this.modeX == IDENT ? s.sizeX() : 1,
                this.modeY == IDENT ? s.sizeY() : 1,
                this.modeZ == IDENT ? s.sizeZ() : 1,
                this.modeX == IDENT ? s.minBlockX() : this.coordX,
                this.modeY == IDENT ? s.minBlockY() : this.coordY,
                this.modeZ == IDENT ? s.minBlockZ() : this.coordZ,
                s.stepBlockX(),
                s.stepBlockY(),
                s.stepBlockZ()
            );
        }
    }

    /**
     * A published boundary plane: the input's values over its columns, and for every cache of its
     * producer's set {@code reached} that cache's values over the plane's transform.
     */
    static final class Plane {
        final DensityVolume volume;
        final float[] out;
        final long[] reached;
        final int[] ids;
        /** Volume of each id's values: its transform of the plane, possibly on fewer levels (bands). */
        final DensityVolume[] vols;
        final float[][] vals;

        Plane(final DensityVolume volume, final float[] out, final long[] reached, final int[] ids, final DensityVolume[] vols, final float[][] vals) {
            this.volume = volume;
            this.out = out;
            this.reached = reached;
            this.ids = ids;
            this.vols = vols;
            this.vals = vals;
        }

        int index(final int id) {
            for (int i = 0; i < this.ids.length; i++) {
                if (this.ids[i] == id) {
                    return i;
                }
            }

            return -1;
        }
    }

    /**
     * A plane being computed by the chunk that claimed it. Its other user leaves the plane out of
     * its own sample and waits briefly for the result; without one in time it samples the plane
     * itself.
     */
    static final class Claim {
        volatile Plane result;
        volatile boolean done;
    }

    /** Longest wait for a claimed plane; the owner normally finishes first (it started first). */
    private static final long WAIT_NS = 300_000L;

    private static Plane await(final Claim claim) {
        if (claim.done) {
            return claim.result;
        }

        long deadline = System.nanoTime() + WAIT_NS;
        int spins = 0;
        while (!claim.done) {
            Thread.onSpinWait();
            if ((++spins & 63) == 0 && System.nanoTime() > deadline) {
                return null;
            }
        }

        return claim.result;
    }

    /**
     * One stored cache result. {@code deps} is the exact set of caches reached while its input
     * was evaluated over its volume (transitively), or null for values copied from a plane.
     */
    static final class Entry {
        final int id;
        final DensityVolume volume;
        final float[] values;
        final int plane;
        long[] deps;
        Entry next;

        Entry(final int id, final DensityVolume volume, final float[] values, final long[] deps, final int plane) {
            this.id = id;
            this.volume = volume;
            this.values = values;
            this.deps = deps;
            this.plane = plane;
        }
    }

    /** State of one split corner sample; installed on the context while it samples. */
    public static final class Side {
        final Plan plan;
        final SamplerContext context;
        final HashMap<Integer, Entry> store = new HashMap<>();
        final ArrayList<ScopedDensityBuffer> owned = new ArrayList<>();
        DensityVolume region;
        long[] reached = new long[2];
        boolean abort;

        Side(final Plan plan, final SamplerContext context) {
            this.plan = plan;
            this.context = context;
        }

        public void abort() {
            this.abort = true;
        }

        Entry find(final int id, final DensityVolume volume) {
            for (Entry e = this.store.get(id); e != null; e = e.next) {
                if (e.volume.equals(volume)) {
                    return e;
                }
            }

            return null;
        }

        /**
         * The entry over {@code volume}, else the one over the most of its levels (a band entry:
         * same columns, a level sub-range), or null.
         */
        Entry findCover(final int id, final DensityVolume volume) {
            Entry best = null;
            for (Entry e = this.store.get(id); e != null; e = e.next) {
                if (e.volume.equals(volume)) {
                    return e;
                }

                if (Bands.levelsWithin(e.volume, volume) && (best == null || e.volume.sizeY() > best.volume.sizeY())) {
                    best = e;
                }
            }

            return best;
        }

        /** An evaluated entry whose levels include all of {@code volume}'s (same columns). */
        private Entry findContaining(final int id, final DensityVolume volume) {
            for (Entry e = this.store.get(id); e != null; e = e.next) {
                if (e.deps != null && Bands.levelsWithin(volume, e.volume)) {
                    return e;
                }
            }

            return null;
        }

        /**
         * Whether an operator reached with {@code volume} may evaluate a side on a level band: it is
         * evaluating the region being sampled (or the current band), with at least 4 levels.
         */
        public boolean bandable(final DensityVolume volume) {
            DensityVolume r = this.region;
            return !this.abort && r != null && volume.sizeY() >= 4 && volume.equals(r);
        }

        void add(final Entry entry) {
            entry.next = this.store.get(entry.id);
            this.store.put(entry.id, entry);
        }

        void dropPlane(final int plane) {
            for (var it = this.store.entrySet().iterator(); it.hasNext(); ) {
                var slot = it.next();
                Entry head = null;
                Entry tail = null;
                for (Entry e = slot.getValue(); e != null; ) {
                    Entry next = e.next;
                    if (e.plane != plane) {
                        e.next = null;
                        if (head == null) {
                            head = e;
                        } else {
                            tail.next = e;
                        }

                        tail = e;
                    }

                    e = next;
                }

                if (head == null) {
                    it.remove();
                } else {
                    slot.setValue(head);
                }
            }
        }

        /** {@code CachingDensitySampler.sampleVolume} while this side is installed. */
        public void sampleCached(final CachingDensitySampler cache, final DensityBuffer output, final DensityVolume volume) {
            int id = cache.id();
            if (!this.abort) {
                this.observe(cache, volume);
            }

            this.mark(id);
            Entry entry = this.find(id, volume);
            if (entry == null && volume.sizeY() >= 2) {
                // a band's sub-volume of an evaluated entry: its levels' values (extent independence)
                Entry outer = this.findContaining(id, volume);
                if (outer != null) {
                    this.markAll(outer.deps);
                    Bands.copyColumns(outer.values, outer.volume, output.values, volume);
                    return;
                }
            }

            if (entry == null || entry.deps == null) {
                // a plane's values carry no dependency set: evaluate (identical values) to get it
                ScopedDensityBuffer buffer = this.context.acquireBuffer(volume);
                this.owned.add(buffer);
                long[] outer = this.reached;
                this.reached = new long[outer.length];
                try {
                    cache.input().sampleVolume(this.context, buffer, volume);
                } finally {
                    long[] deps = this.reached;
                    this.reached = outer;
                    if (entry == null) {
                        entry = new Entry(id, volume, buffer.values, deps, -1);
                        this.add(entry);
                    } else {
                        entry.deps = deps;
                    }
                }
            }

            this.markAll(entry.deps);
            System.arraycopy(entry.values, 0, output.values, 0, output.size());
        }

        private void mark(final int id) {
            if ((id >>> 6) >= this.reached.length) {
                this.reached = Arrays.copyOf(this.reached, (id >>> 6) + 2);
            }

            setBit(this.reached, id);
        }

        private void markAll(final long[] bits) {
            if (bits.length > this.reached.length) {
                this.reached = Arrays.copyOf(this.reached, bits.length);
            }

            for (int i = 0; i < bits.length; i++) {
                this.reached[i] |= bits[i];
            }
        }

        private void observe(final CachingDensitySampler cache, final DensityVolume w) {
            int id = cache.id();
            DensityVolume s = this.region;
            int mx = mode(s.minBlockX(), s.sizeX(), s.stepBlockX(), w.minBlockX(), w.sizeX(), w.stepBlockX());
            int my = mode(s.minBlockY(), s.sizeY(), s.stepBlockY(), w.minBlockY(), w.sizeY(), w.stepBlockY());
            int mz = mode(s.minBlockZ(), s.sizeZ(), s.stepBlockZ(), w.minBlockZ(), w.sizeZ(), w.stepBlockZ());
            if (mx == BAD || my == BAD || mz == BAD) {
                this.disable();
                return;
            }

            Xf seen = new Xf(mx, mx == IDENT ? 0 : w.minBlockX(), my, my == IDENT ? 0 : w.minBlockY(), mz, mz == IDENT ? 0 : w.minBlockZ());
            Xf known = this.plan.transforms.get(id);
            if (known == null || !known.equals(seen)) {
                final Plan plan = this.plan;
                plan.transforms.compute(id, (k, a) -> {
                    if (a == null) {
                        return seen;
                    }

                    Xf m = merge(a, seen);
                    if (m == null) {
                        plan.disabled = true;
                        return a;
                    }

                    return m;
                });
                if (plan.disabled) {
                    this.abort = true;
                    return;
                }
            }

            if (!this.plan.caches.containsKey(id)) {
                this.plan.caches.putIfAbsent(id, cache);
            }
        }

        private void disable() {
            this.plan.disabled = true;
            this.abort = true;
        }
    }

    private static int mode(final int sMin, final int sSize, final int sStep, final int wMin, final int wSize, final int wStep) {
        if (wStep != sStep) {
            return BAD;
        }

        if (sSize >= 2) {
            if (wMin == sMin && wSize == sSize) {
                return IDENT;
            }

            return wSize == 1 ? COLLAPSE : BAD;
        }

        if (wSize != 1) {
            return BAD;
        }

        return wMin != sMin ? COLLAPSE : AMBIG;
    }

    /** Combines two observations of one id (each relative to its own region); null on conflict. */
    private static Xf merge(final Xf a, final Xf b) {
        int[] x = mergeAxis(a.modeX, a.coordX, b.modeX, b.coordX);
        int[] y = mergeAxis(a.modeY, a.coordY, b.modeY, b.coordY);
        int[] z = mergeAxis(a.modeZ, a.coordZ, b.modeZ, b.coordZ);
        if (x == null || y == null || z == null) {
            return null;
        }

        if (x[0] == a.modeX && x[1] == a.coordX && y[0] == a.modeY && y[1] == a.coordY && z[0] == a.modeZ && z[1] == a.coordZ) {
            return a;
        }

        return new Xf(x[0], x[1], y[0], y[1], z[0], z[1]);
    }

    /**
     * An AMBIG observation (1-wide region, 1-wide volume at the region's own coordinate) is
     * consistent with IDENT and with COLLAPSE at that coordinate. Its coordinate is the region's,
     * so it is kept as a COLLAPSE candidate only to check against later observations.
     */
    private static int[] mergeAxis(final int ma, final int ca, final int mb, final int cb) {
        if (ma == AMBIG && mb == AMBIG) {
            return ca == cb ? new int[] {AMBIG, ca} : new int[] {IDENT, 0};
        }

        if (ma == AMBIG || mb == AMBIG) {
            int m = ma == AMBIG ? mb : ma;
            int c = ma == AMBIG ? cb : ca;
            int ac = ma == AMBIG ? ca : cb;
            if (m == IDENT) {
                return new int[] {IDENT, 0};
            }

            return c == ac ? new int[] {COLLAPSE, c} : null;
        }

        if (ma != mb) {
            return null;
        }

        if (ma == COLLAPSE && ca != cb) {
            return null;
        }

        return new int[] {ma, ma == IDENT ? 0 : ca};
    }

    private static void setBit(final long[] bits, final int id) {
        bits[id >>> 6] |= 1L << id;
    }

    private static boolean bit(final long[] bits, final int id) {
        return (id >>> 6) < bits.length && (bits[id >>> 6] & (1L << id)) != 0;
    }

    private static long[] or(final long[] a, final long[] b) {
        long[] r = b.length > a.length ? Arrays.copyOf(a, b.length) : a;
        for (int i = 0; i < b.length; i++) {
            r[i] |= b[i];
        }

        return r;
    }

    private static boolean subset(final long[] a, final long[] of) {
        for (int i = 0; i < a.length; i++) {
            long rest = i < of.length ? a[i] & ~of[i] : a[i];
            if (rest != 0) {
                return false;
            }
        }

        return true;
    }

    private static boolean isEmpty(final long[] bits) {
        for (long b : bits) {
            if (b != 0) {
                return false;
            }
        }

        return true;
    }

    private static long planeKey(final int axis, final int blockX, final int blockZ) {
        return ((long)axis << 62) | (((long)(blockX >> 4) & 0x7FFFFFFL) << 28) | ((long)(blockZ >> 4) & 0xFFFFFFFL);
    }

    /** Copies {@code from}'s values over {@code sub} (block-aligned inside {@code from}'s volume) into {@code dst}. */
    private static void extract(final float[] src, final DensityVolume from, final float[] dst, final DensityVolume sub) {
        int sy = sub.sizeY();
        int y0 = (sub.minBlockY() - from.minBlockY()) / from.stepBlockY();
        for (int iz = 0; iz < sub.sizeZ(); iz++) {
            int fz = (sub.blockZ(iz) - from.minBlockZ()) / from.stepBlockZ();
            for (int ix = 0; ix < sub.sizeX(); ix++) {
                int fx = (sub.blockX(ix) - from.minBlockX()) / from.stepBlockX();
                System.arraycopy(src, from.indexUnchecked(fx, y0, fz), dst, sub.indexUnchecked(ix, 0, iz), sy);
            }
        }
    }

    /** Copies values over {@code part} into {@code dst} laid out over {@code whole} (part inside whole). */
    private static void insert(final float[] src, final DensityVolume part, final float[] dst, final DensityVolume whole) {
        int sy = part.sizeY();
        int y0 = (part.minBlockY() - whole.minBlockY()) / whole.stepBlockY();
        for (int iz = 0; iz < part.sizeZ(); iz++) {
            int wz = (part.blockZ(iz) - whole.minBlockZ()) / whole.stepBlockZ();
            for (int ix = 0; ix < part.sizeX(); ix++) {
                int wx = (part.blockX(ix) - whole.minBlockX()) / whole.stepBlockX();
                System.arraycopy(src, part.indexUnchecked(ix, 0, iz), dst, whole.indexUnchecked(wx, y0, wz), sy);
            }
        }
    }

    /**
     * The corner-input sample of {@code sampleWithBlockStep} (a hook other corner-sample code can
     * call too): fills {@code output} with {@code input} over {@code corners} exactly as
     * {@code input.sampleVolume(context, output, corners)} does, cache cells included.
     */
    public static void sampleCorners(
        final Plan plan, final DensitySampler input, final SamplerContext context, final DensityBuffer output, final DensityVolume corners, final int cellXz,
        final boolean fused
    ) {
        if (STATS) {
            count(fused ? C_FUSED : C_PLAIN, 1);
            maybeLog();
        }

        if (plan == null || plan.disabled || !eligible(context, corners, cellXz)) {
            if (STATS) {
                long t0 = System.nanoTime();
                input.sampleVolume(context, output, corners);
                count(C_VAN_NS, System.nanoTime() - t0);
                count(C_VAN_CALLS, 1);
            } else {
                input.sampleVolume(context, output, corners);
            }

            return;
        }

        long t0 = STATS ? System.nanoTime() : 0L;
        count(C_ELIGIBLE, 1);
        count(C_COLS, (long)corners.sizeX() * corners.sizeZ());
        if (!sampleSplit(plan, input, context, output, corners)) {
            // Every abort reason is structural (cached point read, context-bound field, volume
            // shape): stop trying for this sampler.
            count(C_ABORT, 1);
            plan.disabled = true;
            input.sampleVolume(context, output, corners);
        } else {
            count(C_OK, 1);
        }

        if (STATS) {
            count(C_SPLIT_NS, System.nanoTime() - t0);
        }
    }

    private static boolean eligible(final SamplerContext context, final DensityVolume c, final int cellXz) {
        if (cellXz <= 0 || 16 % cellXz != 0) {
            return false;
        }

        int n = 16 / cellXz + 1;
        return n >= 3
            && c.sizeX() == n
            && c.sizeZ() == n
            && c.stepBlockX() == cellXz
            && c.stepBlockZ() == cellXz
            && (c.minBlockX() & 15) == 0
            && (c.minBlockZ() & 15) == 0
            && ((EdgeContext)context).terrium$edgeSide() == null
            && context.getField(Blender.CONTEXT_KEY) == null
            && context.getCacheCell(0) != null
            && notCompleting(context);
    }

    private static boolean notCompleting(final SamplerContext context) {
        BandState bands = ((BandContext)context).terrium$bands(false);
        return bands == null || bands.through == 0;
    }

    /** Smallest band: keeps every band's Y extent at 2+ levels so cache transforms stay unambiguous. */
    private static final int MIN_BAND = 2;

    /**
     * {@code LerpFunction$ConstFirstSampler.sampleVolume} inside a corner sample (the caller checked
     * {@link Side#bandable} and that {@code second} is band-exact): {@code second} is evaluated
     * only on the level extent where some alpha is not 0. Same output as vanilla's loop.
     */
    public static void sampleConstFirstBands(
        final Side side, final DensitySampler alpha, final float first, final DensitySampler second, final SamplerContext context, final DensityBuffer output,
        final DensityVolume volume
    ) {
        alpha.sampleVolume(context, output, volume);
        final int sy = volume.sizeY();
        final int columns = volume.sizeX() * volume.sizeZ();
        final float[] a = output.values;
        int lo = sy;
        int hi = -1;
        for (int c = 0, base = 0; c < columns; c++, base += sy) {
            for (int y = 0; y < sy; y++) {
                if (a[base + y] != 0.0F) {
                    lo = Math.min(lo, y);
                    hi = Math.max(hi, y);
                }
            }
        }

        if (hi < lo) {
            lo = 0;
            hi = 0;
        }

        while (hi - lo + 1 < MIN_BAND) {
            if (hi + 1 < sy) {
                hi++;
            } else {
                lo--;
            }
        }

        final int rows = hi - lo + 1;
        if (STATS) {
            Bands.count(Bands.B_LERP, 1);
            Bands.count(Bands.B_LERP_LEVELS, sy);
            Bands.count(Bands.B_LERP_SKIP, sy - rows);
        }

        final DensityVolume sub = rows == sy ? volume : Bands.levels(volume, lo, rows);
        final DensityVolume saved = side.region;
        side.region = sub;
        try (ScopedDensityBuffer secondBuffer = context.acquireBuffer(sub)) {
            second.sampleVolume(context, secondBuffer, sub);
            final float[] b = secondBuffer.values;
            for (int c = 0, base = 0, sbase = -lo; c < columns; c++, base += sy, sbase += rows) {
                for (int y = 0; y < sy; y++) {
                    float al = a[base + y];
                    if (al == 0.0F) {
                        a[base + y] = first;
                    } else if (al == 1.0F) {
                        a[base + y] = b[sbase + y];
                    } else {
                        a[base + y] = net.minecraft.util.Mth.lerp(al, first, b[sbase + y]);
                    }
                }
            }
        } finally {
            side.region = saved;
        }
    }

    /**
     * {@code RangeChoiceFunction$Sampler.sampleVolume} inside a corner sample (the caller checked
     * {@link Side#bandable} and that a branch is band-exact). A band-exact branch is evaluated only
     * on the level extent where some element selects it. When the in-range branch is banded the
     * selector is evaluated first; the order of evaluations is not observable inside a corner
     * sample (caches go to the private store, keyed by volume). Same output as vanilla's loop.
     */
    public static void sampleRangeChoiceBands(
        final Side side, final DensitySampler input, final float minInclusive, final float maxExclusive, final DensitySampler whenIn, final DensitySampler whenOut,
        final boolean inBand, final boolean outBand, final SamplerContext context, final DensityBuffer output, final DensityVolume volume
    ) {
        if (!inBand) {
            whenIn.sampleVolume(context, output, volume);
        }

        final int sy = volume.sizeY();
        final int columns = volume.sizeX() * volume.sizeZ();
        try (ScopedDensityBuffer inputBuffer = context.acquireBuffer(volume)) {
            input.sampleVolume(context, inputBuffer, volume);
            final float[] in = inputBuffer.values;
            int outLo = sy;
            int outHi = -1;
            int inLo = sy;
            int inHi = -1;
            for (int c = 0, base = 0; c < columns; c++, base += sy) {
                for (int y = 0; y < sy; y++) {
                    float v = in[base + y];
                    if (!(v >= minInclusive) || !(v < maxExclusive)) {
                        outLo = Math.min(outLo, y);
                        outHi = Math.max(outHi, y);
                    } else {
                        inLo = Math.min(inLo, y);
                        inHi = Math.max(inHi, y);
                    }
                }
            }

            if (inBand) {
                final float[] o = output.values;
                sampleBand(side, whenIn, context, volume, inLo, inHi, Bands.B_RC_IN, (b, lo, rows) -> {
                    for (int c = 0, base = 0, sbase = -lo; c < columns; c++, base += sy, sbase += rows) {
                        for (int y = 0; y < sy; y++) {
                            float v = in[base + y];
                            if (v >= minInclusive && v < maxExclusive) {
                                o[base + y] = b[sbase + y];
                            }
                        }
                    }
                });
            }

            if (!outBand) {
                try (ScopedDensityBuffer outBuffer = context.acquireBuffer(volume)) {
                    whenOut.sampleVolume(context, outBuffer, volume);
                    final float[] o = output.values;
                    final float[] b = outBuffer.values;
                    for (int i = 0; i < columns * sy; i++) {
                        float v = in[i];
                        if (!(v >= minInclusive) || !(v < maxExclusive)) {
                            o[i] = b[i];
                        }
                    }
                }

                return;
            }

            final float[] o = output.values;
            sampleBand(side, whenOut, context, volume, outLo, outHi, Bands.B_RC, (b, lo, rows) -> {
                for (int c = 0, base = 0, sbase = -lo; c < columns; c++, base += sy, sbase += rows) {
                    for (int y = 0; y < sy; y++) {
                        float v = in[base + y];
                        if (!(v >= minInclusive) || !(v < maxExclusive)) {
                            o[base + y] = b[sbase + y];
                        }
                    }
                }
            });
        }
    }

    interface BandSink {
        void accept(float[] values, int lo, int rows);
    }

    /** Evaluates {@code branch} on levels lo..hi of {@code volume} (widened to {@link #MIN_BAND}) and hands the values to {@code sink}. */
    private static void sampleBand(
        final Side side, final DensitySampler branch, final SamplerContext context, final DensityVolume volume, int lo, int hi, final int counter, final BandSink sink
    ) {
        final int sy = volume.sizeY();
        if (hi < lo) {
            lo = 0;
            hi = 0;
        }

        while (hi - lo + 1 < MIN_BAND) {
            if (hi + 1 < sy) {
                hi++;
            } else {
                lo--;
            }
        }

        final int rows = hi - lo + 1;
        if (STATS) {
            Bands.count(counter, 1);
            Bands.count(counter + 1, sy);
            Bands.count(counter + 2, sy - rows);
        }

        final DensityVolume sub = rows == sy ? volume : Bands.levels(volume, lo, rows);
        final DensityVolume saved = side.region;
        side.region = sub;
        try (ScopedDensityBuffer buffer = context.acquireBuffer(sub)) {
            branch.sampleVolume(context, buffer, sub);
            sink.accept(buffer.values, lo, rows);
        } finally {
            side.region = saved;
        }
    }

    private static DensityVolume region(final DensityVolume c, final int x0, final int sx, final int z0, final int sz) {
        return new DensityVolume(sx, c.sizeY(), sz, c.blockX(x0), c.minBlockY(), c.blockZ(z0), c.stepBlockX(), c.stepBlockY(), c.stepBlockZ());
    }

    private static Xf transform(final Plan plan, final HashMap<Integer, Xf> xfs, final int id) {
        Xf xf = xfs.get(id);
        if (xf == null) {
            xf = plan.transforms.get(id);
            if (xf == null || !xf.resolved()) {
                return null;
            }

            xfs.put(id, xf);
        }

        return xf;
    }

    private static boolean sampleSplit(final Plan plan, final DensitySampler input, final SamplerContext context, final DensityBuffer output, final DensityVolume c) {
        final int n = c.sizeX();
        // boundary planes, full length: 0 x = 0, 1 x = 16, 2 z = 0, 3 z = 16
        final DensityVolume[] planes = {region(c, 0, 1, 0, n), region(c, n - 1, 1, 0, n), region(c, 0, n, 0, 1), region(c, 0, n, n - 1, 1)};
        final long[] keys = {
            planeKey(0, c.minBlockX(), c.minBlockZ()),
            planeKey(0, c.minBlockX() + 16, c.minBlockZ()),
            planeKey(1, c.minBlockX(), c.minBlockZ()),
            planeKey(1, c.minBlockX(), c.minBlockZ() + 16)
        };

        final Plane[] fetched = new Plane[4];
        final Claim[] pending = new Claim[4];
        final Claim[] owned = new Claim[4];
        // planes outside the box: taken from a neighbour, or sampled on their own
        final boolean[] use = new boolean[4];
        for (int r = 0; r < 4; r++) {
            Object v = plan.planes.get(keys[r]);
            if (v == null) {
                Claim claim = new Claim();
                v = CLAIMS ? plan.planes.putIfAbsent(keys[r], claim) : null;
                if (v == null) {
                    owned[r] = claim;
                    continue;
                }
            }

            if (v instanceof Plane p) {
                if (p.volume.equals(planes[r]) && plan.planes.remove(keys[r], p)) {
                    fetched[r] = p;
                    use[r] = true;
                    count(C_FETCHED, 1);
                }
            } else if (v instanceof Claim claim) {
                pending[r] = claim;
                use[r] = true;
                count(C_PENDING, 1);
            }
        }

        try {
            return sampleSplit(plan, input, context, output, c, planes, keys, fetched, pending, owned, use);
        } finally {
            for (int r = 0; r < 4; r++) {
                Claim claim = owned[r];
                if (claim != null && !claim.done) {
                    claim.done = true;
                    plan.planes.remove(keys[r], claim);
                }
            }
        }
    }

    private static boolean sampleSplit(
        final Plan plan,
        final DensitySampler input,
        final SamplerContext context,
        final DensityBuffer output,
        final DensityVolume c,
        final DensityVolume[] planes,
        final long[] keys,
        final Plane[] fetched,
        final Claim[] pending,
        final Claim[] owned,
        final boolean[] use
    ) {
        final int n = c.sizeX();
        final int bx0 = use[0] ? 1 : 0;
        final int bx1 = use[1] ? n - 2 : n - 1;
        final int bz0 = use[2] ? 1 : 0;
        final int bz1 = use[3] ? n - 2 : n - 1;
        final DensityVolume box = region(c, bx0, bx1 - bx0 + 1, bz0, bz1 - bz0 + 1);
        count(C_BOX, (long)box.sizeX() * box.sizeZ());
        // parts of C: the box, then the used planes (overlapping at corners)
        final DensityVolume[] parts = {box, planes[0], planes[1], planes[2], planes[3]};
        final boolean[] exact = {true, false, false, false, false};

        final Side side = new Side(plan, context);
        final EdgeContext edge = (EdgeContext)context;
        final HashMap<Integer, Xf> xfs = new HashMap<>();
        final float[] out = output.values;
        long[] union;
        boolean ok = false;
        edge.terrium$setEdgeSide(side);
        try {
            ScopedDensityBuffer boxBuffer = context.acquireBuffer(box);
            side.owned.add(boxBuffer);
            side.region = box;
            side.reached = new long[2];
            input.sampleVolume(context, boxBuffer, box);
            if (side.abort) {
                return false;
            }

            union = side.reached;
            insert(boxBuffer.values, box, out, c);
            for (int r = 0; r < 4; r++) {
                if (pending[r] != null) {
                    long w0 = STATS ? System.nanoTime() : 0L;
                    Plane p = await(pending[r]);
                    if (STATS) {
                        count(C_WAIT_NS, System.nanoTime() - w0);
                    }

                    if (p != null && p.volume.equals(planes[r])) {
                        plan.planes.remove(keys[r], p);
                        fetched[r] = p;
                    } else {
                        // not there in time: sample its columns here, exactly
                        count(C_TIMEOUT, 1);
                        exact[r + 1] = true;
                        ScopedDensityBuffer strip = context.acquireBuffer(planes[r]);
                        side.owned.add(strip);
                        side.region = planes[r];
                        side.reached = new long[2];
                        input.sampleVolume(context, strip, planes[r]);
                        if (side.abort) {
                            return false;
                        }

                        union = or(union, side.reached);
                        insert(strip.values, planes[r], out, c);
                    }
                }

                if (fetched[r] != null) {
                    insert(fetched[r].out, planes[r], out, c);
                }
            }

            while (true) {
                // Closure: vanilla evaluates every reached cache over its whole V, i.e. over the
                // transform of every part of C.
                boolean changed = true;
                while (changed) {
                    changed = false;
                    for (int id = 0; id < union.length * 64; id++) {
                        if (!bit(union, id)) {
                            continue;
                        }

                        Xf xf = transform(plan, xfs, id);
                        if (xf == null) {
                            side.abort();
                            return false;
                        }

                        for (int k = 0; k < 5; k++) {
                            if (k > 0 && !use[k - 1]) {
                                continue;
                            }

                            DensityVolume w = xf.apply(parts[k]);
                            Entry e = side.findCover(id, w);
                            if (e == null && !exact[k]) {
                                Plane p = fetched[k - 1];
                                int pi = p.index(id);
                                if (pi >= 0 && p.vols[pi] != null && Bands.levelsWithin(p.vols[pi], w)) {
                                    e = new Entry(id, p.vols[pi], p.vals[pi], null, k - 1);
                                    side.add(e);
                                }
                            }

                            long[] add;
                            if (e != null) {
                                add = e.deps;
                            } else {
                                CachingDensitySampler cache = plan.caches.get(id);
                                if (cache == null) {
                                    side.abort();
                                    return false;
                                }

                                side.region = parts[k];
                                side.reached = new long[2];
                                try (ScopedDensityBuffer discard = context.acquireBuffer(w)) {
                                    side.sampleCached(cache, discard, w);
                                }

                                if (side.abort) {
                                    return false;
                                }

                                add = side.reached;
                            }

                            if (add != null && !subset(add, union)) {
                                union = or(union, add);
                                changed = true;
                            }
                        }
                    }
                }

                // A plane's superset inside the exact set adds nothing; otherwise sample its
                // columns exactly and close again.
                int conflict = -1;
                for (int r = 0; r < 4; r++) {
                    if (fetched[r] != null && !exact[r + 1] && !subset(fetched[r].reached, union)) {
                        conflict = r;
                        break;
                    }
                }

                if (conflict < 0) {
                    break;
                }

                count(C_CONFLICT, 1);
                side.dropPlane(conflict);
                exact[conflict + 1] = true;
                side.region = planes[conflict];
                side.reached = new long[2];
                try (ScopedDensityBuffer discard = context.acquireBuffer(planes[conflict])) {
                    input.sampleVolume(context, discard, planes[conflict]);
                }

                if (side.abort) {
                    return false;
                }

                union = or(union, side.reached);
            }

            ok = true;
        } finally {
            edge.terrium$setEdgeSide(null);
            if (!ok) {
                release(side);
            }
        }

        try {
            // cache cells exactly as vanilla's sample of C leaves them
            int count = 0;
            for (int id = 0; id < union.length * 64; id++) {
                if (bit(union, id)) {
                    count++;
                }
            }

            count(C_REACHED, count);

            final int[] ids = new int[count];
            final DensityVolume[] cellVolumes = new DensityVolume[count];
            final float[][] cellValues = new float[count][];
            final Entry[] cover = new Entry[5];
            final BandState bands = BandState.of(context);
            int k = 0;
            for (int id = 0; id < union.length * 64; id++) {
                if (!bit(union, id)) {
                    continue;
                }

                Xf xf = xfs.get(id);
                DensityVolume v = xf.apply(c);
                // levels every part has (all of them unless a band skipped some)
                int lo = v.minBlockY();
                int hi = v.blockY(v.sizeY() - 1);
                for (int part = 0; part < 5; part++) {
                    cover[part] = null;
                    if (part > 0 && !use[part - 1]) {
                        continue;
                    }

                    Entry e = side.findCover(id, xf.apply(parts[part]));
                    cover[part] = e;
                    lo = Math.max(lo, e.volume.minBlockY());
                    hi = Math.min(hi, e.volume.blockY(e.volume.sizeY() - 1));
                }

                SamplerContext.CacheCell cell = context.getCacheCell(id);
                if (cell.buffer != null) {
                    cell.buffer.close();
                    cell.buffer = null;
                }

                Bands.count(Bands.B_CELLS, 1);
                DensityVolume cv;
                if (lo == v.minBlockY() && hi == v.blockY(v.sizeY() - 1)) {
                    cv = v;
                    bands.clear(id);
                } else {
                    // partial: holds these levels, completed to v before any read
                    Bands.count(Bands.B_PARTIAL, 1);
                    bands.mark(id, v);
                    cv = hi < lo ? null : Bands.levels(v, (lo - v.minBlockY()) / v.stepBlockY(), (hi - lo) / v.stepBlockY() + 1);
                }

                ScopedDensityBuffer buffer = null;
                if (cv != null) {
                    buffer = context.acquireBuffer(cv);
                    for (int part = 0; part < 5; part++) {
                        if (cover[part] != null) {
                            Bands.copyColumns(cover[part].values, cover[part].volume, buffer.values, cv);
                        }
                    }
                }

                cell.volume = cv;
                cell.buffer = buffer;
                v = cv;
                ids[k] = id;
                cellVolumes[k] = v;
                cellValues[k] = buffer != null ? buffer.values : null;
                k++;
            }

            // publish the planes this chunk claimed
            for (int r = 0; r < 4; r++) {
                Claim claim = owned[r];
                if (claim == null) {
                    continue;
                }

                DensityVolume pv = planes[r];
                float[] pout = new float[pv.size()];
                extract(out, c, pout, pv);
                float[][] vals = new float[count][];
                DensityVolume[] vols = new DensityVolume[count];
                for (int i = 0; i < count; i++) {
                    DensityVolume cv = cellVolumes[i];
                    if (cv == null) {
                        // no level in common: the neighbour evaluates this cache itself
                        continue;
                    }

                    DensityVolume w = xfs.get(ids[i]).apply(pv);
                    w = new DensityVolume(w.sizeX(), cv.sizeY(), w.sizeZ(), w.minBlockX(), cv.minBlockY(), w.minBlockZ(), w.stepBlockX(), w.stepBlockY(), w.stepBlockZ());
                    vols[i] = w;
                    vals[i] = new float[w.size()];
                    extract(cellValues[i], cv, vals[i], w);
                }

                Plane plane = new Plane(pv, pout, union.clone(), ids, vols, vals);
                if (plan.planes.size() >= MAX_PLANES) {
                    plan.planes.clear();
                }

                if (!plan.planes.replace(keys[r], claim, plane)) {
                    plan.planes.putIfAbsent(keys[r], plane);
                }

                claim.result = plane;
                claim.done = true;
                count(C_PUBLISHED, 1);
            }
        } finally {
            release(side);
        }

        if (isEmpty(union)) {
            // no cache below: the split costs more than the cheap columns it saves
            plan.disabled = true;
        }

        return true;
    }

    private static void release(final Side side) {
        for (ScopedDensityBuffer buffer : side.owned) {
            buffer.close();
        }

        side.owned.clear();
        side.store.clear();
    }
}
