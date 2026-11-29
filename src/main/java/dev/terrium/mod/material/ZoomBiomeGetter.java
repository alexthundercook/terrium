package dev.terrium.mod.material;

import dev.terrium.mod.region.CornerBiomes;
import dev.terrium.mod.region.RegionChunks;
import java.util.Arrays;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.LinearCongruentialGenerator;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import org.jspecify.annotations.Nullable;

/**
 * The biome getter of buildSurface's rule context: {@code apply} gives exactly vanilla's
 * {@code biomeManager::getBiome}, with per-corner work done once per context. It also knows the
 * grid of quart corners the zoomed lookup can pick from for the blocks of the context volume,
 * read lazily per corner layer.
 *
 * <p>{@code BiomeManager.getBiome(x, y, z)} always returns the noise biome of one of the 8 corners
 * of quart cell {@code ((x-2)>>2, (y-2)>>2, (z-2)>>2)}. So if no corner of that cell is in a
 * biome set, the block's biome is not either, and if all are, it is. The noise biomes are read
 * from a {@link WorldGenRegion}. A corner is read as vanilla's {@code LevelReader.getNoiseBiome}
 * does: the chunk {@code getChunk(sectionX, sectionZ, BIOMES, false)} returns and that chunk's
 * {@code getNoiseBiome}. The getter is made only when every chunk under the volume's corner grid is
 * one the region returns at BIOMES ({@link RegionChunks#terrium$visibleChunk}); those chunks are
 * found once at creation, and the extra corner reads are plain array reads with no effect. For a
 * chunk's own volume the grid spans the chunk and its eight neighbours, the BIOMES radius TERRAIN
 * depends on; for a volume whose grid reaches a chunk the region would refuse, {@link #create}
 * declines and vanilla's getter runs (and throws, or not, as vanilla does).
 *
 * <p>Corners are tracked by holder index: bit {@code i < 63} of a "present" mask is holder
 * {@code i}, bit 63 stands for every holder past the 63rd (treated as both in and out of any set).
 *
 * <p>One instance per buildSurface call; confined to that call's thread.
 */
public final class ZoomBiomeGetter implements Function<BlockPos, Holder<Biome>> {
    private static final int OTHER = 63;

    private final BiomeManager manager;
    private final long zoomSeed;
    final int qxLo;
    final int qyLo;
    final int qzLo;
    final int nx;
    final int ny;
    final int nz;
    /** Section (chunk) X of the grid's first corner column. */
    private final int sectionXLo;
    /** Section (chunk) Z of the grid's first corner column. */
    private final int sectionZLo;
    /** Number of sections the grid spans along Z. */
    private final int sectionsZ;
    /** The chunk of each section under the grid, index {@code (sectionX - sectionXLo) * sectionsZ + (sectionZ - sectionZLo)}. */
    private final ChunkAccess[] chunks;
    /** Per corner layer: noise biome per corner, index {@code ix * nz + iz}; null = not read. */
    private final Holder<Biome>[][] layers;
    /** Per corner layer: holder index (0..63) per corner. */
    private final byte[][] layerIndex;
    /** Per cell layer (lower corner layer): present mask of the 8 corners per cell, index {@code px * (nz-1) + pz}. */
    private final long[][] cellPresent;
    /** Per corner layer: fiddles of each corner, interleaved x, y, z. */
    private final double[][] fiddleLayers;
    @SuppressWarnings("unchecked") // reason: generic array creation; the array only ever holds Holder<Biome>
    private Holder<Biome>[] holders = new Holder[8];
    private int holderCount;
    private Holder<Biome> lastHolder;
    private int lastHolderIndex = -1;
    @SuppressWarnings("unchecked") // reason: generic array creation; the array only ever holds HolderSet<Biome>
    private HolderSet<Biome>[] cellKeys = new HolderSet[4];
    private Cells[] cellValues = new Cells[4];
    private int cellCount;

    @SuppressWarnings("unchecked") // reason: generic array creation; the layers only ever hold Holder<Biome>
    private ZoomBiomeGetter(
        final BiomeManager manager,
        final int qxLo,
        final int qyLo,
        final int qzLo,
        final int nx,
        final int ny,
        final int nz,
        final int sectionXLo,
        final int sectionZLo,
        final int sectionsZ,
        final ChunkAccess[] chunks
    ) {
        this.manager = manager;
        this.zoomSeed = manager.biomeZoomSeed;
        this.qxLo = qxLo;
        this.qyLo = qyLo;
        this.qzLo = qzLo;
        this.nx = nx;
        this.ny = ny;
        this.nz = nz;
        this.sectionXLo = sectionXLo;
        this.sectionZLo = sectionZLo;
        this.sectionsZ = sectionsZ;
        this.chunks = chunks;
        this.layers = new Holder[ny][];
        this.layerIndex = new byte[ny][];
        this.cellPresent = new long[ny - 1][];
        this.fiddleLayers = new double[ny][];
    }

    /**
     * A getter for this exact BiomeManager over a region, or null to keep the vanilla getter: null
     * also when a chunk under the volume's corner grid is one the region's {@code getChunk(x, z,
     * BIOMES, false)} would refuse.
     */
    public static @Nullable ZoomBiomeGetter create(final BiomeManager manager, final DensityVolume volume) {
        // Exact class: a subclass of WorldGenRegion (another mod's) may override getNoiseBiome.
        if (manager.getClass() != BiomeManager.class
            || manager.noiseBiomeSource == null
            || manager.noiseBiomeSource.getClass() != WorldGenRegion.class) {
            return null;
        }
        if (volume.sizeX() <= 0 || volume.sizeY() <= 0 || volume.sizeZ() <= 0) {
            return null;
        }
        // Quart corners the zoomed lookup can pick for the volume's blocks: those of cells
        // (b - 2) >> 2 .. ((b - 2) >> 2) + 1 per axis.
        int qxLo = (volume.minBlockX() - 2) >> 2;
        int qyLo = (volume.minBlockY() - 2) >> 2;
        int qzLo = (volume.minBlockZ() - 2) >> 2;
        int nx = ((volume.maxBlockX() - 2) >> 2) + 2 - qxLo;
        int ny = ((volume.maxBlockY() - 2) >> 2) + 2 - qyLo;
        int nz = ((volume.maxBlockZ() - 2) >> 2) + 2 - qzLo;
        // QuartPos.toSection, as LevelReader.getNoiseBiome picks the chunk of a corner.
        int sectionXLo = qxLo >> 2;
        int sectionZLo = qzLo >> 2;
        int sectionXHi = (qxLo + nx - 1) >> 2;
        int sectionZHi = (qzLo + nz - 1) >> 2;
        // Every section under the grid must be one the region returns at BIOMES. The region's
        // chunks form a square, so the two opposite corners being among them bounds the grid (and
        // every array sized from it) by the region before anything is allocated; no width limit is
        // needed. The loop then checks each section's status.
        RegionChunks region = (RegionChunks) manager.noiseBiomeSource;
        if (region.terrium$visibleChunk(sectionXLo, sectionZLo, ChunkStatus.BIOMES) == null
            || region.terrium$visibleChunk(sectionXHi, sectionZHi, ChunkStatus.BIOMES) == null) {
            return null;
        }
        int sectionsX = sectionXHi - sectionXLo + 1;
        int sectionsZ = sectionZHi - sectionZLo + 1;
        ChunkAccess[] chunks = new ChunkAccess[sectionsX * sectionsZ];
        for (int sx = 0; sx < sectionsX; sx++) {
            for (int sz = 0; sz < sectionsZ; sz++) {
                ChunkAccess chunk = region.terrium$visibleChunk(sectionXLo + sx, sectionZLo + sz, ChunkStatus.BIOMES);
                if (chunk == null) {
                    return null;
                }
                chunks[sx * sectionsZ + sz] = chunk;
            }
        }
        return new ZoomBiomeGetter(manager, qxLo, qyLo, qzLo, nx, ny, nz, sectionXLo, sectionZLo, sectionsZ, chunks);
    }

    @Override
    public Holder<Biome> apply(final BlockPos pos) {
        return this.getBiome(pos.getX(), pos.getY(), pos.getZ());
    }

    /**
     * Same result as {@code manager.getBiome(x, y, z)}. Inside the grid: when the 8 corners of the
     * block's quart cell hold the identical holder, that is the answer (the search can only pick
     * one of them); otherwise vanilla's search runs with each corner's fiddles computed once per
     * context (same LCG steps, same double operations in the same order, strict {@code >}), and the
     * picked corner's noise biome comes from the corner grid. Outside the grid: vanilla.
     */
    public Holder<Biome> getBiome(final int x, final int y, final int z) {
        int absX = x - 2;
        int absY = y - 2;
        int absZ = z - 2;
        int parentX = absX >> 2;
        int parentY = absY >> 2;
        int parentZ = absZ >> 2;
        int ix = parentX - this.qxLo;
        int iy = parentY - this.qyLo;
        int iz = parentZ - this.qzLo;
        int nz = this.nz;
        if (ix < 0 || iy < 0 || iz < 0 || ix + 1 >= this.nx || iy + 1 >= this.ny || iz + 1 >= nz) {
            return this.manager.getBiome(x, y, z);
        }
        long present = this.cellLayer(iy)[ix * (nz - 1) + iz];
        Holder<Biome>[] lower = this.layers[iy];
        Holder<Biome>[] upper = this.layers[iy + 1];
        int c = ix * nz + iz;
        if ((present & (present - 1)) == 0L && present != 1L << OTHER) {
            return lower[c];
        }

        double[] lowerF = this.fiddles(iy);
        double[] upperF = this.fiddles(iy + 1);
        double fractX = (absX & 3) / 4.0;
        double fractY = (absY & 3) / 4.0;
        double fractZ = (absZ & 3) / 4.0;
        int minI = 0;
        double minFiddledDistance = Double.POSITIVE_INFINITY;
        for (int i = 0; i < 8; i++) {
            boolean xEven = (i & 4) == 0;
            boolean yEven = (i & 2) == 0;
            boolean zEven = (i & 1) == 0;
            double distanceX = xEven ? fractX : fractX - 1.0;
            double distanceY = yEven ? fractY : fractY - 1.0;
            double distanceZ = zEven ? fractZ : fractZ - 1.0;
            double[] f = yEven ? lowerF : upperF;
            int o = (c + (xEven ? 0 : nz) + (zEven ? 0 : 1)) * 3;
            double dz = distanceZ + f[o + 2];
            double dy = distanceY + f[o + 1];
            double dx = distanceX + f[o];
            double next = dz * dz + dy * dy + dx * dx;
            if (minFiddledDistance > next) {
                minI = i;
                minFiddledDistance = next;
            }
        }
        Holder<Biome>[] layer = (minI & 2) == 0 ? lower : upper;
        return layer[c + ((minI & 4) == 0 ? 0 : nz) + ((minI & 1) == 0 ? 0 : 1)];
    }

    /** fiddleX, fiddleY, fiddleZ of each corner of layer {@code cy}, interleaved, index {@code ix * nz + iz}. */
    private double[] fiddles(final int cy) {
        double[] f = this.fiddleLayers[cy];
        if (f == null) {
            long seed = this.zoomSeed;
            long yRandom = this.qyLo + cy;
            f = new double[this.nx * this.nz * 3];
            int o = 0;
            for (int ix = 0; ix < this.nx; ix++) {
                long xRandom = this.qxLo + ix;
                for (int iz = 0; iz < this.nz; iz++) {
                    long zRandom = this.qzLo + iz;
                    // BiomeManager.getFiddledDistance
                    long rval = seed;
                    rval = LinearCongruentialGenerator.next(rval, xRandom);
                    rval = LinearCongruentialGenerator.next(rval, yRandom);
                    rval = LinearCongruentialGenerator.next(rval, zRandom);
                    rval = LinearCongruentialGenerator.next(rval, xRandom);
                    rval = LinearCongruentialGenerator.next(rval, yRandom);
                    rval = LinearCongruentialGenerator.next(rval, zRandom);
                    f[o] = getFiddle(rval);
                    rval = LinearCongruentialGenerator.next(rval, seed);
                    f[o + 1] = getFiddle(rval);
                    rval = LinearCongruentialGenerator.next(rval, seed);
                    f[o + 2] = getFiddle(rval);
                    o += 3;
                }
            }
            this.fiddleLayers[cy] = f;
        }
        return f;
    }

    private static double getFiddle(final long rval) {
        double uniform = Math.floorMod(rval >> 24, 1024) / 1024.0;
        return (uniform - 0.5) * 0.9;
    }

    private int holderIndex(final Holder<Biome> holder) {
        if (holder == this.lastHolder) {
            return this.lastHolderIndex;
        }
        int index = -1;
        Holder<Biome>[] holders = this.holders;
        int count = this.holderCount;
        for (int i = 0; i < count; i++) {
            if (holders[i] == holder) {
                index = i;
                break;
            }
        }
        if (index < 0) {
            if (count == OTHER) {
                index = OTHER;
            } else {
                if (count == holders.length) {
                    this.holders = holders = Arrays.copyOf(holders, count * 2);
                }
                holders[count] = holder;
                this.holderCount = count + 1;
                index = count;
            }
        }
        this.lastHolder = holder;
        this.lastHolderIndex = index;
        return index;
    }

    /** Reads corner layer {@code cy} (quart Y {@code qyLo + cy}) if not read yet. */
    private void readLayer(final int cy) {
        if (this.layers[cy] != null) {
            return;
        }
        int n = this.nx * this.nz;
        @SuppressWarnings("unchecked") // reason: generic array creation; the layer only ever holds Holder<Biome>
        Holder<Biome>[] layer = new Holder[n];
        byte[] index = new byte[n];
        ChunkAccess[] chunks = this.chunks;
        int sectionsZ = this.sectionsZ;
        int quartY = this.qyLo + cy;
        for (int ix = 0; ix < this.nx; ix++) {
            int quartX = this.qxLo + ix;
            int row = ((quartX >> 2) - this.sectionXLo) * sectionsZ - this.sectionZLo;
            for (int iz = 0; iz < this.nz; iz++) {
                int quartZ = this.qzLo + iz;
                int c = ix * this.nz + iz;
                Holder<Biome> holder = CornerBiomes.read(chunks[row + (quartZ >> 2)], quartX, quartY, quartZ);
                layer[c] = holder;
                index[c] = (byte)this.holderIndex(holder);
            }
        }
        this.layerIndex[cy] = index;
        this.layers[cy] = layer;
    }

    /** Present masks of the cells with lower corner layer {@code py}; reads both corner layers. */
    private long[] cellLayer(final int py) {
        long[] cells = this.cellPresent[py];
        if (cells == null) {
            this.readLayer(py);
            this.readLayer(py + 1);
            byte[] lower = this.layerIndex[py];
            byte[] upper = this.layerIndex[py + 1];
            int nz = this.nz;
            int cz = nz - 1;
            cells = new long[(this.nx - 1) * cz];
            for (int px = 0; px < this.nx - 1; px++) {
                for (int pz = 0; pz < cz; pz++) {
                    int c = px * nz + pz;
                    cells[px * cz + pz] = 1L << lower[c] | 1L << lower[c + 1] | 1L << lower[c + nz] | 1L << lower[c + nz + 1]
                        | 1L << upper[c] | 1L << upper[c + 1] | 1L << upper[c + nz] | 1L << upper[c + nz + 1];
                }
            }
            this.cellPresent[py] = cells;
        }
        return cells;
    }

    /**
     * Per-set map of the quart cells in which a biome of {@code biomes} may (or must) be picked.
     * Shared by every condition on the same set within this context.
     */
    public Cells cells(final HolderSet<Biome> biomes) {
        HolderSet<Biome>[] keys = this.cellKeys;
        for (int i = 0; i < this.cellCount; i++) {
            if (keys[i] == biomes) {
                return this.cellValues[i];
            }
        }
        Cells cells = new Cells(this, biomes);
        if (this.cellCount == keys.length) {
            this.cellKeys = keys = Arrays.copyOf(keys, keys.length * 2);
            this.cellValues = Arrays.copyOf(this.cellValues, keys.length);
        }
        keys[this.cellCount] = biomes;
        this.cellValues[this.cellCount++] = cells;
        return cells;
    }

    public static final class Cells {
        private final ZoomBiomeGetter grid;
        private final HolderSet<Biome> biomes;
        /** Holder indices whose membership is known: 0 .. known-1. */
        private int known;
        /** Bits of the holders in the set (bit 63 always). */
        private long inSet = 1L << OTHER;
        /** Bits of the holders not in the set (bit 63 always). */
        private long outSet = 1L << OTHER;

        Cells(final ZoomBiomeGetter grid, final HolderSet<Biome> biomes) {
            this.grid = grid;
            this.biomes = biomes;
        }

        /** Brings membership up to every holder the grid has seen so far. */
        private void update() {
            int count = this.grid.holderCount;
            if (this.known < count) {
                Holder<Biome>[] holders = this.grid.holders;
                for (int i = this.known; i < count; i++) {
                    if (this.biomes.contains(holders[i])) {
                        this.inSet |= 1L << i;
                    } else {
                        this.outSet |= 1L << i;
                    }
                }
                this.known = count;
            }
        }

        /**
         * {@code biomes.contains(getBiome(x, y, z))} decided from the 8 corners of the block's quart
         * cell alone: 0 when none matches, 1 when all match, -1 when it depends on the corner the
         * zoomed lookup picks (or the block is outside the grid).
         */
        public int decide(final int blockX, final int blockY, final int blockZ) {
            ZoomBiomeGetter grid = this.grid;
            int px = ((blockX - 2) >> 2) - grid.qxLo;
            int py = ((blockY - 2) >> 2) - grid.qyLo;
            int pz = ((blockZ - 2) >> 2) - grid.qzLo;
            int cz = grid.nz - 1;
            if (px < 0 || px >= grid.nx - 1 || pz < 0 || pz >= cz || py < 0 || py >= grid.ny - 1) {
                return -1;
            }
            long[] cells = grid.cellPresent[py];
            if (cells == null) {
                cells = grid.cellLayer(py);
            }
            long present = cells[px * cz + pz];
            if (this.known < grid.holderCount) {
                this.update();
            }
            if ((present & this.inSet) == 0L) {
                return 0;
            }
            if ((present & this.outSet) == 0L) {
                return 1;
            }
            return -1;
        }

        /**
         * For a block where {@link #decide} gave {@code decided} (0 or 1): the lowest block Y such
         * that every block of column (blockX, blockZ) from there up to blockY lies in a quart cell
         * that decides the same. It starts at the bottom of the block's cell ({@code 4*qy + 2}) and
         * extends over lower cells while they decide the same (-1, outside the grid included, stops
         * it) and the bottom is still above {@code limitY}. Reads only what decide reads.
         */
        public int stableBottom(final int blockX, final int blockY, final int blockZ, final int decided, final int limitY) {
            int bottom = (((blockY - 2) >> 2) << 2) + 2;
            while (bottom > limitY && this.decide(blockX, bottom - 1, blockZ) == decided) {
                bottom -= 4;
            }
            return bottom;
        }
    }
}
