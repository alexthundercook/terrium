package dev.terrium.mod.aquifer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;

/**
 * Allocation-free aquifer cell location for {@code XoroshiroPositionalRandomFactory}.
 *
 * <p>Vanilla does {@code factory.at(gx, gy, gz)}, which allocates an
 * {@code XoroshiroRandomSource} and an {@code Xoroshiro128PlusPlus}, then draws
 * {@code nextInt(10)}, {@code nextInt(9)}, {@code nextInt(10)}. This class repeats the
 * same arithmetic on local longs: {@code Mth.getSeed}, the seed xor, the zero-seed
 * substitution of the Xoroshiro128PlusPlus constructor, {@code nextLong}, and
 * {@code XoroshiroRandomSource.nextInt(bound)}'s rejection loop, bit for bit. Any other
 * factory class (or a failed field lookup) returns {@link Long#MAX_VALUE} and the caller
 * uses the vanilla path.
 */
public final class AquiferRandom {
    private static final VarHandle SEED_LO;
    private static final VarHandle SEED_HI;

    static {
        VarHandle lo = null;
        VarHandle hi = null;
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(XoroshiroRandomSource.XoroshiroPositionalRandomFactory.class, MethodHandles.lookup());
            lo = lookup.findVarHandle(XoroshiroRandomSource.XoroshiroPositionalRandomFactory.class, "seedLo", long.class);
            hi = lookup.findVarHandle(XoroshiroRandomSource.XoroshiroPositionalRandomFactory.class, "seedHi", long.class);
        } catch (ReflectiveOperationException | RuntimeException e) {
            lo = null;
            hi = null;
        }

        SEED_LO = lo;
        SEED_HI = hi;
    }

    private AquiferRandom() {
    }

    /** True when {@link #location} can serve this factory. */
    public static boolean supports(final PositionalRandomFactory factory) {
        return SEED_LO != null && factory.getClass() == XoroshiroRandomSource.XoroshiroPositionalRandomFactory.class;
    }

    public static long seedLo(final PositionalRandomFactory factory) {
        return (long)SEED_LO.get((XoroshiroRandomSource.XoroshiroPositionalRandomFactory)factory);
    }

    public static long seedHi(final PositionalRandomFactory factory) {
        return (long)SEED_HI.get((XoroshiroRandomSource.XoroshiroPositionalRandomFactory)factory);
    }

    /**
     * The packed cell location vanilla computes as
     * {@code BlockPos.asLong((gx << 4) + r.nextInt(10), gy * 12 + r.nextInt(9), (gz << 4) + r.nextInt(10))}
     * with {@code r = factory.at(gx, gy, gz)}.
     */
    public static long location(final long seedLo, final long seedHi, final int gx, final int gy, final int gz) {
        long lo = Mth.getSeed(gx, gy, gz) ^ seedLo;
        long hi = seedHi;
        if ((lo | hi) == 0L) {
            lo = -7046029254386353131L;
            hi = 7640891576956012809L;
        }

        // nextInt(10)
        long r = Long.rotateLeft(lo + hi, 17) + lo;
        hi ^= lo;
        lo = Long.rotateLeft(lo, 49) ^ hi ^ hi << 21;
        hi = Long.rotateLeft(hi, 28);
        long m = Integer.toUnsignedLong((int)r) * 10L;
        if ((m & 4294967295L) < 10L) {
            int threshold = Integer.remainderUnsigned(-10, 10);
            while ((m & 4294967295L) < threshold) {
                r = Long.rotateLeft(lo + hi, 17) + lo;
                hi ^= lo;
                lo = Long.rotateLeft(lo, 49) ^ hi ^ hi << 21;
                hi = Long.rotateLeft(hi, 28);
                m = Integer.toUnsignedLong((int)r) * 10L;
            }
        }

        int ox = (int)(m >> 32);

        // nextInt(9)
        r = Long.rotateLeft(lo + hi, 17) + lo;
        hi ^= lo;
        lo = Long.rotateLeft(lo, 49) ^ hi ^ hi << 21;
        hi = Long.rotateLeft(hi, 28);
        m = Integer.toUnsignedLong((int)r) * 9L;
        if ((m & 4294967295L) < 9L) {
            int threshold = Integer.remainderUnsigned(-9, 9);
            while ((m & 4294967295L) < threshold) {
                r = Long.rotateLeft(lo + hi, 17) + lo;
                hi ^= lo;
                lo = Long.rotateLeft(lo, 49) ^ hi ^ hi << 21;
                hi = Long.rotateLeft(hi, 28);
                m = Integer.toUnsignedLong((int)r) * 9L;
            }
        }

        int oy = (int)(m >> 32);

        // nextInt(10)
        r = Long.rotateLeft(lo + hi, 17) + lo;
        hi ^= lo;
        lo = Long.rotateLeft(lo, 49) ^ hi ^ hi << 21;
        hi = Long.rotateLeft(hi, 28);
        m = Integer.toUnsignedLong((int)r) * 10L;
        if ((m & 4294967295L) < 10L) {
            int threshold = Integer.remainderUnsigned(-10, 10);
            while ((m & 4294967295L) < threshold) {
                r = Long.rotateLeft(lo + hi, 17) + lo;
                hi ^= lo;
                lo = Long.rotateLeft(lo, 49) ^ hi ^ hi << 21;
                hi = Long.rotateLeft(hi, 28);
                m = Integer.toUnsignedLong((int)r) * 10L;
            }
        }

        int oz = (int)(m >> 32);
        return BlockPos.asLong((gx << 4) + ox, gy * 12 + oy, (gz << 4) + oz);
    }
}
