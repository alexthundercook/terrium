package dev.terrium.mod.aquifer;

import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.op.SliceFunction;
import org.jspecify.annotations.Nullable;

/**
 * Per-RandomState table of the aquifer's preliminary surface level ({@code floor} of the
 * {@code surface_level} density function at a quart column, y = 0), one byte per quart column.
 *
 * <p><b>What a byte means.</b> {@code 0} is absent. Otherwise the byte is
 * {@code ((v + 64) >> 3) + 1} for a value {@code v} with {@code (v & 7) == 0} and
 * {@code -64 <= v <= 320}; any other value is never stored (its quart is evaluated every time).
 * There is no clamping and no rounding, so a present byte decodes to exactly the int vanilla's
 * {@code Mth.floor(surfaceLevel.sampleValue(qx, 0, qz))} returns.
 *
 * <p><b>Why a value can be shared.</b> The store is used only for a {@code surface_level} whose
 * {@link DensityFunction} tree passed {@link PslWhitelist} (pure 2D nodes whose volume and point
 * paths compute the same floats up to the sign of a zero, which no {@code floor} sees; no
 * blender, no beardifier, no 3D cache) and only by aquifers whose own context carries no blender
 * field. Then the floor of the value at a quart is a pure function of the quart and the
 * RandomState, whatever the evaluation path (volume of any extent or point) and whatever the
 * cache cells of the evaluating context hold.
 *
 * <p><b>Keying.</b> One store per compiled {@code FindTopSurfaceFunction$Sampler}, held in a
 * field of that sampler (see {@code FindTopSurfaceSamplerMixin}); one compiler per RandomState,
 * so a store never sees two seeds or two dimensions, and it dies with the RandomState. The store
 * remembers the compiled root it was created for, and an aquifer bound to any other root bypasses.
 *
 * <p><b>Thread safety.</b> A tile reaches other threads only through the
 * {@link ConcurrentHashMap}, which publishes it safely: every thread sees at least the zeroed
 * array. Element stores are plain and racy, but all writers of one element write the same byte
 * (the value is a pure function of the quart and the RandomState) and byte array elements do not
 * tear (JLS 17.6), so a reader sees {@code 0} or the value; {@code 0} only means it evaluates the
 * quart itself and stores the same byte again. Clearing at the cap is exact for the same reason:
 * absent means "evaluate", and an aquifer still holding a dropped tile reads and writes correct
 * values in it. The lazy creation on the sampler is double-checked under the sampler's monitor.
 */
public final class SurfaceTiles {
    /** Marker held by a sampler whose function was rejected by the whitelist. */
    public static final SurfaceTiles BYPASS = new SurfaceTiles(null);
    /** 256 tiles of 16 KiB: 4 MiB per dimension, 512x512 chunks. */
    private static final int CAP = 256;
    public static final int TILE_SHIFT = 7;
    public static final int TILE_MASK = 127;
    /** No tile key equals this: tile coordinates are at most about 2^16 in magnitude. */
    public static final long NO_KEY = Long.MIN_VALUE;

    private final ConcurrentHashMap<Long, byte[]> tiles = new ConcurrentHashMap<>();
    private final @Nullable Object root;

    private SurfaceTiles(final @Nullable Object root) {
        this.root = root;
    }

    public static long key(final int quartX, final int quartZ) {
        return ((long)(quartX >> TILE_SHIFT) << 32) | ((quartZ >> TILE_SHIFT) & 0xFFFFFFFFL);
    }

    public static int index(final int quartX, final int quartZ) {
        return ((quartZ & TILE_MASK) << TILE_SHIFT) | (quartX & TILE_MASK);
    }

    /** The byte for {@code v}, or 0 when {@code v} cannot be stored. */
    public static byte encode(final int v) {
        return (v & 7) == 0 && v >= -64 && v <= 320 ? (byte)(((v + 64) >> 3) + 1) : 0;
    }

    public static int decode(final int b) {
        return ((b - 1) << 3) - 64;
    }

    /** The tile with this key, created (and the map cleared at the cap) when absent. */
    public byte[] tile(final long key) {
        Long boxed = key;
        byte[] tile = this.tiles.get(boxed);
        if (tile == null) {
            if (this.tiles.size() >= CAP) {
                this.tiles.clear();
            }

            tile = this.tiles.computeIfAbsent(boxed, k -> new byte[1 << (2 * TILE_SHIFT)]);
        }

        return tile;
    }

    public int size() {
        return this.tiles.size();
    }

    /**
     * The store an aquifer may use for its {@code surface_level} bound, or null when it must run
     * vanilla's code: a blender in the aquifer's own context, a compiled root that is not a slice
     * chain over a {@code FindTopSurfaceFunction$Sampler}, a function the whitelist rejects, or a
     * store created for another root.
     */
    public static @Nullable SurfaceTiles resolve(final DensityFunction function, final DensitySampler.Bound bound) {
        SamplerContext context = bound.context();
        if (context.getField(Blender.CONTEXT_KEY) != null
            || context.getField(Blender.ALPHA_KEY) != null
            || context.getField(Blender.OFFSET_KEY) != null) {
            return null;
        }

        DensitySampler root = bound.sampler();
        DensitySampler sampler = root;
        while (sampler instanceof SliceFunction.YSampler slice) {
            sampler = slice.input();
        }

        if (!(sampler instanceof SurfaceTilesHolder holder)) {
            return null;
        }

        SurfaceTiles tiles = holder.terrium$surfaceTiles();
        if (tiles == null) {
            synchronized (holder) {
                tiles = holder.terrium$surfaceTiles();
                if (tiles == null) {
                    tiles = PslWhitelist.accepts(function) ? new SurfaceTiles(root) : BYPASS;
                    holder.terrium$setSurfaceTiles(tiles);
                }
            }
        }

        return tiles == BYPASS || tiles.root != root ? null : tiles;
    }
}
