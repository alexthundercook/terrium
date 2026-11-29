package dev.terrium.mod.feature;

import dev.terrium.mod.chunk.SectionWriter;
import dev.terrium.mod.region.RegionWriteZone;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jspecify.annotations.Nullable;

/**
 * Per-thread, reusable replacement for the body of {@code OreFeature.place}/{@code doPlace}.
 *
 * <p>Exactness: the same random draws in the same order (3 in place, {@code size} doubles,
 * then per tested block the rule tests' draws in target order with break, and
 * {@code shouldSkipAirCheck}'s draw only after a passing test), the same tested-set
 * semantics, the same reads and writes in the same x -> y -> z order, and the same sections
 * acquired (and released at the end) as {@code BulkSectionAccess}.
 */
public final class OreVein {
    private static final ThreadLocal<OreVein> LOCAL = ThreadLocal.withInitial(OreVein::new);

    public static OreVein get() {
        return LOCAL.get();
    }

    // ---- reusable buffers ----
    private long[] tested = new long[256];
    private int testedDirty; // words [0, testedDirty) may be non-zero
    private double[] data = new double[64 * 4];
    private double[] yTable = new double[32];
    private double[] zTable = new double[32];
    private boolean[] yOutside = new boolean[32];
    private final ChunkAccess[] probeChunks = new ChunkAccess[9];
    private final Heightmap[] probeMaps = new Heightmap[9];

    // ---- per-vein state ----
    private final BlockPos.MutableBlockPos orePos = new BlockPos.MutableBlockPos();
    private final Long2IntOpenHashMap acquired = new Long2IntOpenHashMap();
    private LevelChunkSection[] accSections = new LevelChunkSection[16];
    private SectionWriter[] accWriters = new SectionWriter[16];
    private int accCount;
    private SectionWriter lastWriter;
    private int lastSlot;
    // per acquired section (order-free path): verdict per palette id, and the Data it belongs to
    private byte[][] accVerdicts = new byte[16][];
    private Object[] accTokens = new Object[16];
    private double[] xTable = new double[32];
    private final SectionWriter.StateVerdict pureVerdict = state -> (this.verdicts.get(state, this.random).bits & 1L) != 0L;
    // per-thread writer cache, identity-keyed by section
    private static final int WRITER_CACHE = 32;
    private final LevelChunkSection[] wcSections = new LevelChunkSection[WRITER_CACHE];
    private final SectionWriter[] wcWriters = new SectionWriter[WRITER_CACHE];
    private int wcNext;
    // row-layout tested bitmap: one word per (x, y) row, bit = z - zStart
    private long[] rows = new long[512];
    private WorldGenLevel level;
    private RandomSource random;
    private OrePlan plan;
    private float discard;
    private LevelChunkSection lastSection;
    private int lastSx;
    private int lastSy;
    private int lastSz;
    // per-target verdict cache, 4 entries per target, identity-keyed by BlockState
    private VerdictTable verdicts;
    private BlockState lastTestedState;
    private VerdictTable.Entry lastEntry;
    private int vMinY;
    private int vHeight;
    private boolean regionFast;
    private int minSectionY;
    private int sectionsCount;

    // ---- development counters (gate of the probe bound) ----
    static final boolean STATS = false;
    private static final java.util.concurrent.atomic.LongAdder S_PROBES = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder S_DECIDED = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder S_COLS_DECIDED = new java.util.concurrent.atomic.LongAdder();
    public static final java.util.concurrent.atomic.LongAdder S_COLS_READ = new java.util.concurrent.atomic.LongAdder();

    private static void stat(final boolean decided, final int sizeXZ) {
        S_PROBES.increment();
        if (decided) {
            S_DECIDED.increment();
            S_COLS_DECIDED.add((long) (sizeXZ + 1) * (sizeXZ + 1));
        }

        if ((S_PROBES.sum() & 0xFFFF) == 0) {
            org.slf4j.LoggerFactory.getLogger("terrium-stats").info(
                "probe-bound: probes={} decided={} colsSkipped={} colsReadAfter={} bad={}",
                S_PROBES.sum(), S_DECIDED.sum(), S_COLS_DECIDED.sum(), S_COLS_READ.sum(), S_BAD.sum());
        }
    }

    public static final java.util.concurrent.atomic.LongAdder S_BAD = new java.util.concurrent.atomic.LongAdder();

    private static void checkBound(final Heightmap map) {
        int bound = ((HeightBound) map).terrium$upperBound();
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                if (map.getFirstAvailable(x, z) > bound) {
                    S_BAD.increment();
                    org.slf4j.LoggerFactory.getLogger("terrium-stats").error("probe-bound: STALE bound {} < {}", bound, map.getFirstAvailable(x, z));
                    return;
                }
            }
        }
    }

    private OreVein() {
        this.acquired.defaultReturnValue(-1);
    }

    // ---- OreFeature.place's draws and box ({@link #placeDraws}) ----
    public double gx0;
    public double gx1;
    public double gz0;
    public double gz1;
    public double gy0;
    public double gy1;
    public int gxStart;
    public int gyStart;
    public int gzStart;
    public int gSizeXZ;
    public int gSizeY;
    // union row range of the last {@link #unionRows}
    private int uRowLo;
    private int uRowHi;

    /**
     * Vanilla {@code OreFeature.place} up to the probe: its three draws ({@code nextFloat},
     * {@code nextInt(3)}, {@code nextInt(3)}) and the box, into the {@code g*} fields. The one
     * implementation of these draws for both the live path ({@code OreFeatureMixin}) and the
     * plan build ({@link OrePlanner}).
     */
    public void placeDraws(final int size, final RandomSource random, final BlockPos origin) {
        float dir = random.nextFloat() * (float) Math.PI;
        float spreadXY = size / 8.0F;
        int maxRadius = Mth.ceil((size / 16.0F * 2.0F + 1.0F) / 2.0F);
        this.gx0 = origin.getX() + Math.sin(dir) * spreadXY;
        this.gx1 = origin.getX() - Math.sin(dir) * spreadXY;
        this.gz0 = origin.getZ() + Math.cos(dir) * spreadXY;
        this.gz1 = origin.getZ() - Math.cos(dir) * spreadXY;
        this.gy0 = origin.getY() + random.nextInt(3) - 2;
        this.gy1 = origin.getY() + random.nextInt(3) - 2;
        this.gxStart = origin.getX() - Mth.ceil(spreadXY) - maxRadius;
        this.gyStart = origin.getY() - 2 - maxRadius;
        this.gzStart = origin.getZ() - Mth.ceil(spreadXY) - maxRadius;
        this.gSizeXZ = 2 * (Mth.ceil(spreadXY) + maxRadius);
        this.gSizeY = 2 * (2 + maxRadius);
    }

    /**
     * The probe answer predicted from {@code chunk}'s own {@code OCEAN_FLOOR_WG} columns only:
     * true iff some box column inside the chunk has {@code yStart <= getFirstAvailable} (what
     * the region's {@code getHeight} returns). A prediction, never a proof: the real probe also
     * reads the neighbours' columns, and the FEATURES side validates it.
     */
    public static boolean predictProbe(final ChunkAccess chunk, final int xStart, final int yStart, final int zStart, final int sizeXZ) {
        Heightmap map = chunk.heightmaps.get(Heightmap.Types.OCEAN_FLOOR_WG);
        if (map == null) {
            return false;
        }
        int bx = chunk.getPos().x() << 4;
        int bz = chunk.getPos().z() << 4;
        int x0 = Math.max(xStart, bx);
        int x1 = Math.min(xStart + sizeXZ, bx + 15);
        int z0 = Math.max(zStart, bz);
        int z1 = Math.min(zStart + sizeXZ, bz + 15);
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                if (yStart <= map.getFirstAvailable(x & 15, z & 15)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** An order-free vein's union rows, planned by {@link #planVein}; immutable. */
    public static final class PlannedVein {
        final int xStart;
        final int yStart;
        final int zStart;
        final int sizeXZ;
        final int sizeY;
        final int rowLo;
        final int rowHi;
        /** rows[rowLo .. rowHi], indexed from rowLo; x bits below sizeXZ <= 32, so an int each. */
        final int[] rows;

        PlannedVein(final int xStart, final int yStart, final int zStart, final int sizeXZ, final int sizeY, final int rowLo, final int rowHi, final int[] rows) {
            this.xStart = xStart;
            this.yStart = yStart;
            this.zStart = zStart;
            this.sizeXZ = sizeXZ;
            this.sizeY = sizeY;
            this.rowLo = rowLo;
            this.rowHi = rowHi;
            this.rows = rows;
        }
    }

    /**
     * The pool-built plan ({@link OrePlanner}) of one vein after {@link #placeDraws}: the {@code size} draws and dedup
     * ({@link #spheres}) and the union rows ({@link #unionRows}), the code {@link #doPlace} runs.
     * Null when {@link #fitsRows} fails or the box is wider than 32 (the caller drops the feature).
     * The plan lives from the chunk's terrain to its features, so its rows are kept as ints: every
     * row bit is an x offset below {@code sizeXZ}. Writes nothing.
     */
    @Nullable PlannedVein planVein(final int size, final RandomSource random, final WorldGenLevel level) {
        double[] data = this.data;
        if (data.length < size * 4) {
            data = this.data = new double[size * 4];
        }
        spheres(data, size, random, this.gx0, this.gx1, this.gz0, this.gz1, this.gy0, this.gy1);
        int xStart = this.gxStart;
        int yStart = this.gyStart;
        int zStart = this.gzStart;
        int sizeXZ = this.gSizeXZ;
        int sizeY = this.gSizeY;
        if (sizeXZ > 32 || !fitsRows(data, size, xStart, yStart, zStart, sizeXZ, sizeY)) {
            return null;
        }
        this.unionRows(data, size, level, xStart, yStart, zStart, sizeXZ, sizeY);
        int lo = this.uRowLo;
        int hi = this.uRowHi;
        int n = hi < 0 ? 0 : hi - lo + 1;
        int[] rows = new int[n];
        for (int q = 0; q < n; q++) {
            rows[q] = (int) this.rows[lo + q];
        }
        return new PlannedVein(xStart, yStart, zStart, sizeXZ, sizeY, lo, hi, rows);
    }

    /**
     * Applies a planned vein exactly as {@link #doPlace} applies an order-free vein in the write
     * zone (begin, the per-section apply of {@link #unionApply}, end), from its rows widened back
     * into the per-thread row buffer. The caller has checked {@link #orderFree}, the region and the
     * write zone. Returns whether any position passed.
     */
    boolean applyPlanned(final OrePlan plan, final float discard, final WorldGenLevel level, final RandomSource random, final PlannedVein v) {
        if (v.rowHi < 0) {
            return false;
        }
        int n = v.rows.length;
        if (this.rows.length < n) {
            this.rows = new long[n];
        }
        final long[] rows = this.rows;
        for (int q = 0; q < n; q++) {
            rows[q] = v.rows[q] & 0xFFFFFFFFL;
        }
        this.begin(plan, discard, level, random);
        try {
            return this.applyRows(rows, v.rowLo, v.rowLo, v.rowHi, v.xStart, v.yStart, v.zStart, v.sizeXZ, v.sizeY) > 0;
        } finally {
            this.end();
        }
    }

    /** {@code doPlace}'s {@code size} draws and vanilla's dedup into {@code data}; shared by the live path and the pool-built plan. */
    static void spheres(final double[] data, final int size, final RandomSource random, final double x0, final double x1, final double z0, final double z1,
        final double y0, final double y1) {
        for (int i = 0; i < size; i++) {
            float step = (float)i / size;
            double xx = Mth.lerp(step, x0, x1);
            double yy = Mth.lerp(step, y0, y1);
            double zz = Mth.lerp(step, z0, z1);
            double ss = random.nextDouble() * size / 16.0;
            double r = ((Mth.sin((float) Math.PI * step) + 1.0F) * ss + 1.0) / 2.0;
            data[i * 4 + 0] = xx;
            data[i * 4 + 1] = yy;
            data[i * 4 + 2] = zz;
            data[i * 4 + 3] = r;
        }

        // Vanilla's dedup. Once sphere i1 is set to -1, every later iteration of vanilla's inner
        // loop has dr = -1 - r2 < 0, so all it can do is set i1 to -1 again: break instead.
        for (int i1 = 0; i1 < size - 1; i1++) {
            double r1 = data[i1 * 4 + 3];
            if (!(r1 <= 0.0)) {
                double cx1 = data[i1 * 4 + 0];
                double cy1 = data[i1 * 4 + 1];
                double cz1 = data[i1 * 4 + 2];
                for (int i2 = i1 + 1; i2 < size; i2++) {
                    double r2 = data[i2 * 4 + 3];
                    if (!(r2 <= 0.0)) {
                        double dx = cx1 - data[i2 * 4 + 0];
                        double dy = cy1 - data[i2 * 4 + 1];
                        double dz = cz1 - data[i2 * 4 + 2];
                        double dr = r1 - r2;
                        if (dr * dr > dx * dx + dy * dy + dz * dz) {
                            if (dr > 0.0) {
                                data[i2 * 4 + 3] = -1.0;
                            } else {
                                data[i1 * 4 + 3] = -1.0;
                                break;
                            }
                        }
                    }
                }
            }
        }

    }

    // ------------------------------------------------------------------------------------
    // place: OCEAN_FLOOR_WG probe
    // ------------------------------------------------------------------------------------

    /**
     * Same as vanilla's probe loop: true iff some column in x -> z order has
     * {@code yStart <= level.getHeight(OCEAN_FLOOR_WG, x, z)}; stops at the first such column.
     * For a WorldGenRegion, the chunk is looked up once per chunk instead of per column.
     */
    public boolean probe(final WorldGenLevel level, final int xStart, final int yStart, final int zStart, final int sizeXZ) {
        if (level.getClass() != WorldGenRegion.class || sizeXZ > 32 || sizeXZ < 0) {
            for (int xprobe = xStart; xprobe <= xStart + sizeXZ; xprobe++) {
                for (int zprobe = zStart; zprobe <= zStart + sizeXZ; zprobe++) {
                    if (yStart <= level.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, xprobe, zprobe)) {
                        return true;
                    }
                }
            }
            return false;
        }
        WorldGenRegion region = (WorldGenRegion) level;
        ChunkAccess[] chunks = this.probeChunks;
        Heightmap[] maps = this.probeMaps;
        int baseCx = SectionPos.blockToSectionCoord(xStart);
        int baseCz = SectionPos.blockToSectionCoord(zStart);
        try {
            // Bound test: if yStart is above an upper bound of every stored height of every
            // chunk the box touches, no column passes. The chunks are looked up as the loop
            // would (warn first, per chunk); a chunk without a plain heightmap runs the loop.
            int lastCx = SectionPos.blockToSectionCoord(xStart + sizeXZ);
            int lastCz = SectionPos.blockToSectionCoord(zStart + sizeXZ);
            boolean decided = true;
            for (int cx = baseCx; cx <= lastCx && decided; cx++) {
                for (int cz = baseCz; cz <= lastCz; cz++) {
                    int slot = (cx - baseCx) * 3 + (cz - baseCz);
                    region.warnIfReadOutsideWriteZone(cx, cz);
                    ChunkAccess chunk = region.getChunk(cx, cz);
                    chunks[slot] = chunk;
                    Class<?> c = chunk.getClass();
                    if (c == ProtoChunk.class || c == LevelChunk.class) {
                        Heightmap map = chunk.heightmaps.get(Heightmap.Types.OCEAN_FLOOR_WG);
                        maps[slot] = map;
                        if (STATS && map != null) {
                            checkBound(map);
                        }
                        if (map == null || yStart <= ((HeightBound) map).terrium$upperBound()) {
                            decided = false;
                            break;
                        }
                    } else {
                        decided = false;
                        break;
                    }
                }
            }

            if (STATS) {
                stat(decided, sizeXZ);
            }

            if (decided) {
                return false;
            }

            for (int xprobe = xStart; xprobe <= xStart + sizeXZ; xprobe++) {
                int cx = SectionPos.blockToSectionCoord(xprobe);
                int rowSlot = (cx - baseCx) * 3;
                for (int zprobe = zStart; zprobe <= zStart + sizeXZ; zprobe++) {
                    int cz = SectionPos.blockToSectionCoord(zprobe);
                    int slot = rowSlot + (cz - baseCz);
                    ChunkAccess chunk = chunks[slot];
                    if (chunk == null) {
                        // logging only; vanilla repeats it for every column of the chunk
                        region.warnIfReadOutsideWriteZone(cx, cz);
                        chunk = region.getChunk(cx, cz);
                        chunks[slot] = chunk;
                        Class<?> c = chunk.getClass();
                        if (c == ProtoChunk.class || c == LevelChunk.class) {
                            // ChunkAccess.getHeight without the override: map.getFirstAvailable - 1
                            maps[slot] = chunk.heightmaps.get(Heightmap.Types.OCEAN_FLOOR_WG);
                        }
                    }
                    Heightmap map = maps[slot];
                    if (STATS) {
                        S_COLS_READ.increment();
                    }
                    int height = map != null
                        ? map.getFirstAvailable(xprobe & 15, zprobe & 15)
                        : chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, xprobe & 15, zprobe & 15) + 1;
                    if (yStart <= height) {
                        return true;
                    }
                }
            }
            return false;
        } finally {
            Arrays.fill(chunks, null);
            Arrays.fill(maps, null);
        }
    }

    // ------------------------------------------------------------------------------------
    // doPlace
    // ------------------------------------------------------------------------------------

    public boolean doPlace(
        final OrePlan plan,
        final int size,
        final float discard,
        final WorldGenLevel level,
        final RandomSource random,
        final double x0,
        final double x1,
        final double z0,
        final double z1,
        final double y0,
        final double y1,
        final int xStart,
        final int yStart,
        final int zStart,
        final int sizeXZ,
        final int sizeY
    ) {
        int placed = 0;
        double[] data = this.data;
        if (data.length < size * 4) {
            data = this.data = new double[size * 4];
        }

        spheres(data, size, random, x0, x1, z0, z1, y0, y1);

        this.begin(plan, discard, level, random);
        try {
            if (fitsRows(data, size, xStart, yStart, zStart, sizeXZ, sizeY)) {
                if (orderFree(plan, discard) && this.regionFast
                    && ((RegionWriteZone) level).terrium$canWriteAll(xStart >> 4, zStart >> 4, (xStart + sizeXZ - 1) >> 4, (zStart + sizeXZ - 1) >> 4)) {
                    return this.unionApply(data, size, level, xStart, yStart, zStart, sizeXZ, sizeY) > 0;
                }
                return this.sphereRows(data, size, level, xStart, yStart, zStart, sizeXZ, sizeY) > 0;
            }
            final int plane = sizeXZ * sizeY;
            for (int i = 0; i < size; i++) {
                double r = data[i * 4 + 3];
                if (!(r < 0.0)) {
                    double xx = data[i * 4 + 0];
                    double yy = data[i * 4 + 1];
                    double zz = data[i * 4 + 2];
                    int xMin = Math.max(Mth.floor(xx - r), xStart);
                    int yMin = Math.max(Mth.floor(yy - r), yStart);
                    int zMin = Math.max(Mth.floor(zz - r), zStart);
                    int xMax = Math.max(Mth.floor(xx + r), xMin);
                    int yMax = Math.max(Mth.floor(yy + r), yMin);
                    int zMax = Math.max(Mth.floor(zz + r), zMin);

                    int ny = yMax - yMin + 1;
                    int nz = zMax - zMin + 1;
                    if (this.yTable.length < ny) {
                        this.yTable = new double[ny];
                        this.yOutside = new boolean[ny];
                    }
                    if (this.zTable.length < nz) {
                        this.zTable = new double[nz];
                    }
                    final double[] yt = this.yTable;
                    final boolean[] yo = this.yOutside;
                    final double[] zt = this.zTable;
                    for (int y = yMin; y <= yMax; y++) {
                        double yd = (y + 0.5 - yy) / r;
                        yt[y - yMin] = yd * yd;
                        yo[y - yMin] = level.isOutsideBuildHeight(y);
                    }
                    for (int z = zMin; z <= zMax; z++) {
                        double zd = (z + 0.5 - zz) / r;
                        zt[z - zMin] = zd * zd;
                    }
                    long maxIndex = (long) (xMax - xStart) + (long) (yMax - yStart) * sizeXZ + (long) (zMax - zStart) * plane;
                    if (maxIndex > Integer.MAX_VALUE - 64) {
                        throw new IllegalStateException("ore vein index overflow");
                    }
                    this.ensureTested((int) maxIndex);
                    final long[] bits = this.tested;

                    for (int x = xMin; x <= xMax; x++) {
                        double xd = (x + 0.5 - xx) / r;
                        double xd2 = xd * xd;
                        if (xd2 < 1.0) {
                            for (int y = yMin; y <= yMax; y++) {
                                double s = xd2 + yt[y - yMin];
                                if (s < 1.0 && !yo[y - yMin]) {
                                    int base = x - xStart + (y - yStart) * sizeXZ;
                                    for (int z = zMin; z <= zMax; z++) {
                                        if (s + zt[z - zMin] < 1.0) {
                                            int bitSetIndex = base + (z - zStart) * plane;
                                            int w = bitSetIndex >>> 6;
                                            long m = 1L << bitSetIndex;
                                            long word = bits[w];
                                            if ((word & m) == 0L) {
                                                bits[w] = word | m;
                                                placed += this.testBlock(x, y, z);
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            this.end();
        }

        return placed > 0;
    }

    /**
     * True when every live step's box lies inside [start, start + size) on all three axes and
     * a z-row fits one long. Then vanilla's index {@code dx + dy*sizeXZ + dz*sizeXZ*sizeY} is a
     * bijection of the box, so a (dx, dy)-row/z-bit layout records the same tested set.
     */
    private static boolean fitsRows(final double[] data, final int size, final int xStart, final int yStart, final int zStart, final int sizeXZ, final int sizeY) {
        if (sizeXZ <= 0 || sizeXZ > 64 || sizeY <= 0 || (long) sizeXZ * sizeY > (1 << 16)) {
            return false;
        }
        for (int i = 0; i < size; i++) {
            double r = data[i * 4 + 3];
            if (!(r < 0.0)) {
                double xx = data[i * 4 + 0];
                double yy = data[i * 4 + 1];
                double zz = data[i * 4 + 2];
                int xMin = Math.max(Mth.floor(xx - r), xStart);
                int yMin = Math.max(Mth.floor(yy - r), yStart);
                int zMin = Math.max(Mth.floor(zz - r), zStart);
                int xMax = Math.max(Mth.floor(xx + r), xMin);
                int yMax = Math.max(Mth.floor(yy + r), yMin);
                int zMax = Math.max(Mth.floor(zz + r), zMin);
                if (xMax - xStart >= sizeXZ || yMax - yStart >= sizeY || zMax - zStart >= sizeXZ) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * True when the vein's writes do not depend on the order of the tested positions: one target
     * whose test reads the state only and draws nothing (PURE), and no air-exposure discard
     * ({@code shouldSkipAirCheck} is then true without a draw and no neighbour is read). Each
     * tested position is then written iff its state before the vein passes the test, a write
     * changes only its own position, and nothing is drawn after the {@code size} doubles.
     */
    static boolean orderFree(final OrePlan plan, final float discard) {
        return plan.count == 1 && plan.kinds[0] == OrePlan.PURE && discard <= 0.0F;
    }

    /**
     * Order-free veins (see {@link #orderFree}) inside the region's write zone, with
     * {@link #fitsRows}: first the union of the spheres' tested sets, one long of x bits per
     * (z, y) row, using vanilla's predicate {@code (xd*xd + yd*yd) + zd*zd < 1.0} (its two outer
     * tests are implied: adding a non-negative double never lowers a sum) and its clamps; rows
     * outside the build height are dropped as vanilla's {@code isOutsideBuildHeight} test does.
     * Then each non-empty row is applied per section it crosses ({@link SectionWriter#applyRow}),
     * the section looked up and acquired as {@code BulkSectionAccess} does. Returns the passes.
     */
    private int unionApply(final double[] data, final int size, final WorldGenLevel level, final int xStart, final int yStart, final int zStart, final int sizeXZ, final int sizeY) {
        this.unionRows(data, size, level, xStart, yStart, zStart, sizeXZ, sizeY);
        if (this.uRowHi < 0) {
            return 0;
        }
        return this.applyRows(this.rows, 0, this.uRowLo, this.uRowHi, xStart, yStart, zStart, sizeXZ, sizeY);
    }

    /**
     * The union half of {@link #unionApply}: {@code this.rows[0, sizeXZ * sizeY)} receives the
     * union of the spheres' tested sets, {@code uRowLo}/{@code uRowHi} its non-empty row range
     * ({@code uRowHi < 0}: empty). Shared by the live path and the pool-built plan.
     */
    private void unionRows(final double[] data, final int size, final WorldGenLevel level, final int xStart, final int yStart, final int zStart, final int sizeXZ, final int sizeY) {
        int nRows = sizeXZ * sizeY;
        if (this.rows.length < nRows) {
            this.rows = new long[nRows];
        }
        final long[] rows = this.rows;
        Arrays.fill(rows, 0, nRows, 0L);
        int rowLo = Integer.MAX_VALUE;
        int rowHi = -1;
        for (int i = 0; i < size; i++) {
            double r = data[i * 4 + 3];
            if (!(r < 0.0)) {
                double xx = data[i * 4 + 0];
                double yy = data[i * 4 + 1];
                double zz = data[i * 4 + 2];
                int xMin = Math.max(Mth.floor(xx - r), xStart);
                int yMin = Math.max(Mth.floor(yy - r), yStart);
                int zMin = Math.max(Mth.floor(zz - r), zStart);
                int xMax = Math.max(Mth.floor(xx + r), xMin);
                int yMax = Math.max(Mth.floor(yy + r), yMin);
                int zMax = Math.max(Mth.floor(zz + r), zMin);

                int nx = xMax - xMin + 1;
                int ny = yMax - yMin + 1;
                if (this.yTable.length < ny) {
                    this.yTable = new double[ny];
                    this.yOutside = new boolean[ny];
                }
                if (this.xTable.length < nx) {
                    this.xTable = new double[nx];
                }
                final double[] yt = this.yTable;
                final boolean[] yo = this.yOutside;
                final double[] xt = this.xTable;
                for (int y = yMin; y <= yMax; y++) {
                    double yd = (y + 0.5 - yy) / r;
                    yt[y - yMin] = yd * yd;
                    yo[y - yMin] = level.isOutsideBuildHeight(y);
                }
                for (int x = xMin; x <= xMax; x++) {
                    double xd = (x + 0.5 - xx) / r;
                    xt[x - xMin] = xd * xd;
                }
                final int xShift = xMin - xStart;
                for (int z = zMin; z <= zMax; z++) {
                    double zd = (z + 0.5 - zz) / r;
                    double zd2 = zd * zd;
                    if (!(zd2 < 1.0)) {
                        continue;
                    }
                    int rowBase = (z - zStart) * sizeY - yStart;
                    for (int y = yMin; y <= yMax; y++) {
                        double yd2 = yt[y - yMin];
                        if (!(yd2 < 1.0) || yo[y - yMin]) {
                            continue;
                        }
                        long mask = rowMask(xt, nx, yd2, zd2, xx, r, xMin);
                        if (mask != 0L) {
                            int row = rowBase + y;
                            rows[row] |= mask << xShift;
                            if (row < rowLo) {
                                rowLo = row;
                            }
                            if (row > rowHi) {
                                rowHi = row;
                            }
                        }
                    }
                }
            }
        }

        this.uRowLo = rowLo;
        this.uRowHi = rowHi;
    }

    /**
     * The per-section apply half of {@link #unionApply} over the non-empty row range
     * {@code [rowLo, rowHi]}; row {@code q} is {@code rows[q - rowOff]}. Between {@link #begin} and {@link #end}.
     */
    private int applyRows(final long[] rows, final int rowOff, final int rowLo, final int rowHi, final int xStart, final int yStart, final int zStart, final int sizeXZ, final int sizeY) {
        int placed = 0;
        final BlockState target = this.plan.states[0];
        // Apply per section: x-section outer, then y-bands of one section, then z, then y, so
        // consecutive rows hit the same section until z crosses a chunk border (order is free).
        final int dzLo = rowLo / sizeY;
        final int dzHi = rowHi / sizeY;
        final int sxLo = xStart >> 4;
        final int sxHi = (xStart + sizeXZ - 1) >> 4;
        for (int sx = sxLo; sx <= sxHi; sx++) {
            final int off = (sx << 4) - xStart;
            for (int yb = yStart; yb < yStart + sizeY; yb = ((yb >> 4) + 1) << 4) {
                final int dyLo = yb - yStart;
                final int dyHi = Math.min(yStart + sizeY, ((yb >> 4) + 1) << 4) - yStart;
                for (int dz = dzLo; dz <= dzHi; dz++) {
                    final int z = zStart + dz;
                    final int rowBase = dz * sizeY;
                    for (int dy = dyLo; dy < dyHi; dy++) {
                        int row = rowBase + dy;
                        if (row < rowLo || row > rowHi) {
                            continue;
                        }
                        long m = rows[row - rowOff];
                        if (m == 0L) {
                            continue;
                        }
                        int part = (int) ((off >= 0 ? m >>> off : m << -off) & 0xFFFFL);
                        if (part == 0) {
                            continue;
                        }
                        int y = yStart + dy;
                        LevelChunkSection section = this.getSection(sx << 4, y, z);
                        if (section == null) {
                            continue;
                        }
                        int slot = this.lastSlot;
                        SectionWriter writer = this.lastWriter;
                        Object token = writer.dataToken();
                        byte[] verdicts = this.accVerdicts[slot];
                        if (this.accTokens[slot] != token) {
                            Arrays.fill(verdicts, (byte) 0);
                        }
                        placed += writer.applyRow(y & 15, z & 15, part, target, verdicts, this.pureVerdict);
                        this.accTokens[slot] = writer.dataToken();
                    }
                }
            }
        }
        return placed;
    }

    /**
     * Bits j in [0, nx) with {@code (xt[j] + yd2) + zd2 < 1.0}, xt[j] = ((xMin + j + 0.5 - xx) / r)^2.
     *
     * <p>Every operation is weakly monotone in |xMin + j + 0.5 - xx| (the subtraction, the division
     * by r > 0, the square, the two additions of non-negative constants), so the passing j form one
     * contiguous interval around the centre. A square-root guess of its ends is then fixed with the
     * exact predicate: shrunk to the passing j it contains, then grown while the neighbour passes.
     * A guess that holds no passing j falls back to testing every j.
     */
    private static long rowMask(final double[] xt, final int nx, final double yd2, final double zd2, final double xx, final double r, final int xMin) {
        if (nx <= 4) {
            long mask = 0L;
            for (int j = 0; j < nx; j++) {
                if (xt[j] + yd2 + zd2 < 1.0) {
                    mask |= 1L << j;
                }
            }
            return mask;
        }
        double rem = 1.0 - yd2 - zd2;
        int lo;
        int hi;
        if (rem > 0.0) {
            double w = r * Math.sqrt(rem);
            double c = xx - 0.5 - xMin;
            lo = Math.max(0, (int) Math.ceil(c - w));
            hi = Math.min(nx - 1, (int) Math.floor(c + w));
        } else {
            lo = 0;
            hi = -1;
        }
        while (lo <= hi && !(xt[lo] + yd2 + zd2 < 1.0)) {
            lo++;
        }
        while (hi >= lo && !(xt[hi] + yd2 + zd2 < 1.0)) {
            hi--;
        }
        if (lo > hi) {
            long mask = 0L;
            for (int j = 0; j < nx; j++) {
                if (xt[j] + yd2 + zd2 < 1.0) {
                    mask |= 1L << j;
                }
            }
            return mask;
        }
        while (lo > 0 && xt[lo - 1] + yd2 + zd2 < 1.0) {
            lo--;
        }
        while (hi < nx - 1 && xt[hi + 1] + yd2 + zd2 < 1.0) {
            hi++;
        }
        return (-1L >>> (63 - hi)) & (-1L << lo);
    }

    /** The sphere loop with one tested word per (x, y) row; same visit order as vanilla. */
    private int sphereRows(final double[] data, final int size, final WorldGenLevel level, final int xStart, final int yStart, final int zStart, final int sizeXZ, final int sizeY) {
        int nRows = sizeXZ * sizeY;
        if (this.rows.length < nRows) {
            this.rows = new long[nRows];
        }
        final long[] rows = this.rows;
        Arrays.fill(rows, 0, nRows, 0L);
        int placed = 0;
        for (int i = 0; i < size; i++) {
            double r = data[i * 4 + 3];
            if (!(r < 0.0)) {
                double xx = data[i * 4 + 0];
                double yy = data[i * 4 + 1];
                double zz = data[i * 4 + 2];
                int xMin = Math.max(Mth.floor(xx - r), xStart);
                int yMin = Math.max(Mth.floor(yy - r), yStart);
                int zMin = Math.max(Mth.floor(zz - r), zStart);
                int xMax = Math.max(Mth.floor(xx + r), xMin);
                int yMax = Math.max(Mth.floor(yy + r), yMin);
                int zMax = Math.max(Mth.floor(zz + r), zMin);

                int ny = yMax - yMin + 1;
                int nz = zMax - zMin + 1;
                if (this.yTable.length < ny) {
                    this.yTable = new double[ny];
                    this.yOutside = new boolean[ny];
                }
                if (this.zTable.length < nz) {
                    this.zTable = new double[nz];
                }
                final double[] yt = this.yTable;
                final boolean[] yo = this.yOutside;
                final double[] zt = this.zTable;
                for (int y = yMin; y <= yMax; y++) {
                    double yd = (y + 0.5 - yy) / r;
                    yt[y - yMin] = yd * yd;
                    yo[y - yMin] = level.isOutsideBuildHeight(y);
                }
                for (int z = zMin; z <= zMax; z++) {
                    double zd = (z + 0.5 - zz) / r;
                    zt[z - zMin] = zd * zd;
                }
                final int zShift = zMin - zStart;

                for (int x = xMin; x <= xMax; x++) {
                    double xd = (x + 0.5 - xx) / r;
                    double xd2 = xd * xd;
                    if (xd2 < 1.0) {
                        int rowBase = (x - xStart) * sizeY - yStart;
                        for (int y = yMin; y <= yMax; y++) {
                            double s = xd2 + yt[y - yMin];
                            if (s < 1.0 && !yo[y - yMin]) {
                                long mask = 0L;
                                for (int j = 0; j < nz; j++) {
                                    if (s + zt[j] < 1.0) {
                                        mask |= 1L << j;
                                    }
                                }
                                mask <<= zShift;
                                int row = rowBase + y;
                                long old = rows[row];
                                long fresh = mask & ~old;
                                if (fresh != 0L) {
                                    rows[row] = old | fresh;
                                    do {
                                        int bit = Long.numberOfTrailingZeros(fresh);
                                        placed += this.testBlock(x, y, zStart + bit);
                                        fresh &= fresh - 1L;
                                    } while (fresh != 0L);
                                }
                            }
                        }
                    }
                }
            }
        }
        return placed;
    }

    private void ensureTested(final int maxIndex) {
        int words = (maxIndex >>> 6) + 1;
        if (words > this.tested.length) {
            this.tested = Arrays.copyOf(this.tested, Math.max(words, this.tested.length * 2));
        }
        if (words > this.testedDirty) {
            this.testedDirty = words;
        }
    }

    private void begin(final OrePlan plan, final float discard, final WorldGenLevel level, final RandomSource random) {
        this.plan = plan;
        this.discard = discard;
        this.level = level;
        this.random = random;
        this.lastSection = null;
        this.verdicts = plan.tables.get();
        int height = Math.max(0, level.getHeight());
        this.verdicts.prepare(level.getMinY(), height);
        this.vMinY = this.verdicts.minY();
        this.vHeight = this.verdicts.height();
        this.lastTestedState = null;
        this.regionFast = level.getClass() == WorldGenRegion.class;
        this.minSectionY = level.getMinSectionY();
        this.sectionsCount = level.getSectionsCount();
    }

    private void end() {
        try {
            for (int i = 0; i < this.accCount; i++) {
                this.accSections[i].release();
            }
        } finally {
            this.acquired.clear();
            Arrays.fill(this.accSections, 0, this.accCount, null);
            Arrays.fill(this.accWriters, 0, this.accCount, null);
            Arrays.fill(this.accTokens, 0, this.accCount, null);
            this.accCount = 0;
            this.lastWriter = null;
            Arrays.fill(this.tested, 0, this.testedDirty, 0L);
            this.testedDirty = 0;
            this.lastSection = null;
            this.level = null;
            this.random = null;
            this.plan = null;
            this.verdicts = null;
            this.lastTestedState = null;
            this.lastEntry = null;
        }
    }

    /** Vanilla's body for one newly tested position; returns 1 if an ore was placed. */
    private int testBlock(final int x, final int y, final int z) {
        BlockPos.MutableBlockPos pos = this.orePos;
        pos.set(x, y, z);
        if (!this.level.ensureCanWrite(pos)) {
            return 0;
        }
        LevelChunkSection section = this.getSection(x, y, z);
        if (section == null) {
            return 0;
        }
        int lx = x & 15;
        int ly = y & 15;
        int lz = z & 15;
        SectionWriter writer = this.lastWriter;
        BlockState blockState = read(writer, section, lx, ly, lz);
        OrePlan plan = this.plan;
        RandomSource random = this.random;
        VerdictTable.Entry entry;
        if (blockState == this.lastTestedState) {
            entry = this.lastEntry;
        } else {
            entry = this.verdicts.get(blockState, random);
            this.lastTestedState = blockState;
            this.lastEntry = entry;
        }
        long verdicts = entry.bits;
        for (int k = 0; k < plan.count; k++) {
            boolean pass;
            byte kind = plan.kinds[k];
            if (kind == OrePlan.OPAQUE) {
                pass = plan.tests[k].test(blockState, pos, random);
            } else if (kind == OrePlan.YDEP) {
                int j = y - this.vMinY;
                if (j >= 0 && j < this.vHeight) {
                    pass = (entry.ymaps[k][j >> 6] & (1L << j)) != 0L;
                } else {
                    pass = plan.tests[k].test(blockState, pos, random);
                }
            } else if ((verdicts & (1L << k)) == 0L) {
                pass = false;
            } else if (kind == OrePlan.PURE) {
                pass = true;
            } else {
                pass = plan.tests[k].test(blockState, pos, random);
            }
            if (!pass) {
                continue;
            }
            // shouldSkipAirCheck(random, discard) ? true : !isAdjacentToAir(...)
            float discard = this.discard;
            boolean ok;
            if (discard <= 0.0F) {
                ok = true;
            } else if (discard >= 1.0F) {
                ok = !this.adjacentToAir(writer, section, x, y, z, lx, ly, lz);
            } else {
                ok = random.nextFloat() >= discard || !this.adjacentToAir(writer, section, x, y, z, lx, ly, lz);
            }
            if (ok) {
                writer.set(lx, ly, lz, plan.states[k]);
                return 1;
            }
        }
        return 0;
    }

    /** {@code checkNeighbors(sectionGetter::getBlockState, pos, BlockState::isAir)}, Direction.values() order. */
    private boolean adjacentToAir(final SectionWriter w, final LevelChunkSection section, final int x, final int y, final int z, final int lx, final int ly, final int lz) {
        // DOWN
        if (ly > 0 ? read(w, section, lx, ly - 1, lz).isAir() : this.neighbourState(x, y - 1, z).isAir()) {
            return true;
        }
        // UP
        if (ly < 15 ? read(w, section, lx, ly + 1, lz).isAir() : this.neighbourState(x, y + 1, z).isAir()) {
            return true;
        }
        // NORTH
        if (lz > 0 ? read(w, section, lx, ly, lz - 1).isAir() : this.neighbourState(x, y, z - 1).isAir()) {
            return true;
        }
        // SOUTH
        if (lz < 15 ? read(w, section, lx, ly, lz + 1).isAir() : this.neighbourState(x, y, z + 1).isAir()) {
            return true;
        }
        // WEST
        if (lx > 0 ? read(w, section, lx - 1, ly, lz).isAir() : this.neighbourState(x - 1, y, z).isAir()) {
            return true;
        }
        // EAST
        return lx < 15 ? read(w, section, lx + 1, ly, lz).isAir() : this.neighbourState(x + 1, y, z).isAir();
    }

    /** {@code BulkSectionAccess.getBlockState}. */
    private BlockState neighbourState(final int x, final int y, final int z) {
        LevelChunkSection section = this.getSection(x, y, z);
        if (section == null) {
            return net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
        }
        return read(this.lastWriter, section, x & 15, y & 15, z & 15);
    }

    /** {@code BulkSectionAccess.getSection}: same lookups, each section acquired once. */
    private LevelChunkSection getSection(final int x, final int y, final int z) {
        int sx = x >> 4;
        int sy = y >> 4;
        int sz = z >> 4;
        LevelChunkSection last = this.lastSection;
        if (last != null && sx == this.lastSx && sy == this.lastSy && sz == this.lastSz) {
            return last;
        }
        WorldGenLevel level = this.level;
        int sectionIndex = this.regionFast ? sy - this.minSectionY : level.getSectionIndex(y);
        if (sectionIndex < 0 || sectionIndex >= (this.regionFast ? this.sectionsCount : level.getSectionsCount())) {
            return null;
        }
        long key = SectionPos.asLong(sx, sy, sz);
        int idx = this.acquired.get(key);
        LevelChunkSection section;
        SectionWriter writer;
        if (idx >= 0) {
            section = this.accSections[idx];
            writer = this.accWriters[idx];
            this.lastSlot = idx;
        } else {
            ChunkAccess chunk = level.getChunk(sx, sz);
            section = chunk.getSection(sectionIndex);
            section.acquire();
            writer = this.writerFor(section);
            int n = this.accCount;
            if (n == this.accSections.length) {
                this.accSections = Arrays.copyOf(this.accSections, n * 2);
                this.accWriters = Arrays.copyOf(this.accWriters, n * 2);
                this.accVerdicts = Arrays.copyOf(this.accVerdicts, n * 2);
                this.accTokens = Arrays.copyOf(this.accTokens, n * 2);
            }
            this.accSections[n] = section;
            this.accWriters[n] = writer;
            this.accTokens[n] = null;
            if (this.accVerdicts[n] == null) {
                this.accVerdicts[n] = new byte[256];
            }
            this.lastSlot = n;
            this.accCount = n + 1;
            this.acquired.put(key, n);
        }
        this.lastWriter = writer;
        this.lastSection = section;
        this.lastSx = sx;
        this.lastSy = sy;
        this.lastSz = sz;
        return section;
    }

    private SectionWriter writerFor(final LevelChunkSection section) {
        LevelChunkSection[] secs = this.wcSections;
        for (int i = 0; i < WRITER_CACHE; i++) {
            if (secs[i] == section) {
                return this.wcWriters[i];
            }
        }
        SectionWriter writer = new SectionWriter(section);
        int slot = this.wcNext;
        secs[slot] = section;
        this.wcWriters[slot] = writer;
        this.wcNext = (slot + 1) & (WRITER_CACHE - 1);
        return writer;
    }

    /** {@code section.getBlockState(lx, ly, lz)} through the section's writer. */
    private static BlockState read(final SectionWriter writer, final LevelChunkSection section, final int lx, final int ly, final int lz) {
        if (writer.readable()) {
            return writer.valueFor(writer.idAt(lx, ly, lz));
        }
        return section.getBlockState(lx, ly, lz);
    }
}
