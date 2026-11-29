package dev.terrium.mod.density;

import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/**
 * Bit-exact body of {@code Beardifier.sampleVolume} for a volume that intersects the affected
 * box: per (x, z) column, one counted, call-free Y loop per candidate piece or junction, with no
 * per-point type switch and no per-point range checks.
 *
 * <p>Per column, pass 1 gives each candidate the Y range where its term can be nonzero, or drops
 * it, and pass 2 adds the terms into the buffer column, pieces in list order and then junctions,
 * as {@code DensityBuffer.addTo} would. Every term uses vanilla's formula
 * ({@code getBuryContribution}, {@code getBeardContribution} with {@code Mth.fastInvSqrt} written
 * out verbatim, the {@code 0.8F} / {@code 0.4F} factors) in the same float/double types and with
 * the same int-to-float conversions.
 *
 * <p>Ranges and skips, each exact (the dropped terms are exactly {@code +0.0F}):
 * <ul>
 * <li>beard terms ({@code BEARD_THIN}, {@code BEARD_BOX}, junctions): vanilla returns {@code 0.0F}
 * unless the kernel indices are in {@code [0, 24)}; the range is exactly where {@code yi} is;</li>
 * <li>bury terms ({@code BURY}, {@code ENCAPSULATE}): {@code d = (fx*fx + fy*fy) + fz*fz} with
 * {@code d >= 36.0F} giving {@code 0.0F}. Float rounding is monotone and {@code fy*fy >= 0}, so
 * {@code d >= (fx*fx + 0.0F) + fz*fz}: a candidate whose horizontal part alone reaches 36 is
 * zero at every Y and is dropped; and {@code |dy| >= 12} gives {@code fy*fy >= 36} so
 * {@code d >= 36}: the range is {@code |dy| <= 11}.</li>
 * <li>{@code ENCAPSULATE} inside the box's Y span has {@code dy = 0} at every row, so its term is
 * one value per column, computed once with the same expression ({@code fy = 0 / 2.0F}).</li>
 * </ul>
 *
 * <p>Why the sums are vanilla's: vanilla sets each point to {@code 0.0F + t_0 + t_1 + ...} over
 * all pieces then all junctions. The buffer holds {@code +0.0F} (the caller's fill) and receives
 * the same terms in the same order, minus terms that are exactly {@code +0.0F}; the running sum
 * starts at {@code +0.0F} and is never {@code -0.0F} (round-to-nearest gives {@code -0.0F} only
 * for {@code -0.0F + -0.0F}), so leaving out a {@code +0.0F} term changes nothing.
 *
 * <p>Scratch is thread-local; nothing here calls out, so it cannot re-enter.
 */
public final class BeardLanes {
    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private static final class Scratch {
        int[] index = new int[0];
        int[] dx = new int[0];
        int[] dz = new int[0];
        int[] start = new int[0];
        int[] end = new int[0];

        void ensure(final int n) {
            if (this.index.length < n) {
                this.index = new int[n];
                this.dx = new int[n];
                this.dz = new int[n];
                this.start = new int[n];
                this.end = new int[n];
            }
        }
    }

    /** Per-cell terms; computed once from vanilla's formulas and {@code BEARD_KERNEL} (identical if raced). */
    private static volatile Tables tables;

    /**
     * The terms that are pure functions of small integer offsets, each computed with vanilla's
     * expression: {@code beard[zi * 576 + xi * 24 + yi] = getBeardContribution(dx, dy, dz, dy)}
     * ({@code value * BEARD_KERNEL[..]}, before the caller's factor) for
     * {@code (dx, dy, dz) = (xi, yi, zi) - 12}; {@code bury[(dx * 6 + dz) * 23 + dy + 11] =
     * getBuryContribution(dx, dy / 2.0F, dz)} for {@code dx, dz in [0, 6)}, {@code dy in [-11, 11]};
     * {@code encapsulate[(dx * 12 + dz) * 12 + dy] = getBuryContribution(dx / 2.0F, dy / 2.0F,
     * dz / 2.0F) * 0.8F} for {@code dx, dz, dy in [0, 12)}.
     */
    private static final class Tables {
        final float[] beard = new float[24 * 24 * 24];
        final float[] bury = new float[6 * 6 * 23];
        final float[] encapsulate = new float[12 * 12 * 12];

        Tables(final float[] kernel) {
            for (int zi = 0; zi < 24; zi++) {
                for (int xi = 0; xi < 24; xi++) {
                    for (int yi = 0; yi < 24; yi++) {
                        final int dx = xi - 12;
                        final int dy = yi - 12;
                        final int dz = zi - 12;
                        // getBeardContribution(dx, dy, dz, yToGround = dy), indices in range
                        final float dyWithOffset = dy + 0.5F;
                        final float distanceSqr = lengthSquared(dx, dyWithOffset, dz);
                        final float value = -dyWithOffset * (float)fastInvSqrt(distanceSqr / 2.0F) / 2.0F;
                        this.beard[zi * 24 * 24 + xi * 24 + yi] = value * kernel[zi * 24 * 24 + xi * 24 + yi];
                    }
                }
            }

            for (int dx = 0; dx < 6; dx++) {
                for (int dz = 0; dz < 6; dz++) {
                    for (int dy = -11; dy <= 11; dy++) {
                        this.bury[(dx * 6 + dz) * 23 + dy + 11] = buryContribution(dx, dy / 2.0F, dz);
                    }
                }
            }

            for (int dx = 0; dx < 12; dx++) {
                for (int dz = 0; dz < 12; dz++) {
                    for (int dy = 0; dy < 12; dy++) {
                        this.encapsulate[(dx * 12 + dz) * 12 + dy] = buryContribution(dx / 2.0F, dy / 2.0F, dz / 2.0F) * 0.8F;
                    }
                }
            }
        }
    }

    private BeardLanes() {
    }

    private static Tables tables(final float[] kernel) {
        Tables t = tables;
        if (t == null) {
            t = new Tables(kernel);
            tables = t;
        }

        return t;
    }

    /** {@code Mth.lengthSquared(float, float, float)}. */
    private static float lengthSquared(final float x, final float y, final float z) {
        return x * x + y * y + z * z;
    }

    /** {@code Beardifier.getBuryContribution}, verbatim ({@code Mth.sqrt(f) = (float)Math.sqrt(f)}). */
    private static float buryContribution(final float dx, final float dy, final float dz) {
        float distanceSq = lengthSquared(dx, dy, dz);
        return distanceSq >= 36.0F ? 0.0F : 1.0F - (float)Math.sqrt(distanceSq) / 6.0F;
    }

    /**
     * Adds the beardifier terms of {@code volume} into {@code values}, which must hold {@code +0.0F}
     * everywhere; {@code box} must intersect the volume. {@code kernel} is {@code Beardifier.BEARD_KERNEL}.
     */
    public static void sample(final BeardPacked p, final float[] kernel, final BoundingBox box, final float[] values, final DensityVolume volume) {
        final int stepX = volume.stepBlockX();
        final int stepY = volume.stepBlockY();
        final int stepZ = volume.stepBlockZ();
        final int volMinX = volume.minBlockX();
        final int volMinY = volume.minBlockY();
        final int volMinZ = volume.minBlockZ();
        final int minX = Math.floorDiv(Math.max(0, box.minX() - volMinX), stepX);
        final int minY = Math.floorDiv(Math.max(0, box.minY() - volMinY), stepY);
        final int minZ = Math.floorDiv(Math.max(0, box.minZ() - volMinZ), stepZ);
        final int maxX = Math.min(volume.sizeX() - 1, Math.floorDiv(box.maxX() - volMinX, stepX));
        final int maxY = Math.min(volume.sizeY() - 1, Math.floorDiv(box.maxY() - volMinY, stepY));
        final int maxZ = Math.min(volume.sizeZ() - 1, Math.floorDiv(box.maxZ() - volMinZ, stepZ));
        if (minY > maxY) {
            return;
        }

        final int pieceCount = p.pieceCount;
        final int junctionCount = p.junctionCount;
        final Tables tab = tables(kernel);
        final float[] beardTable = tab.beard;
        final float[] buryTable = tab.bury;
        final float[] encapsulateTable = tab.encapsulate;
        final Scratch s = SCRATCH.get();
        s.ensure(pieceCount + junctionCount);
        final int[] cIndex = s.index;
        final int[] cDx = s.dx;
        final int[] cDz = s.dz;
        final int[] cStart = s.start;
        final int[] cEnd = s.end;
        final int[] type = p.type;
        final int[] pMinX = p.minX;
        final int[] pMaxX = p.maxX;
        final int[] pMinY = p.minY;
        final int[] pMaxY = p.maxY;
        final int[] pMinZ = p.minZ;
        final int[] pMaxZ = p.maxZ;
        final int[] pGround = p.groundY;
        final int[] jx = p.jx;
        final int[] jy = p.jy;
        final int[] jz = p.jz;

        for (int z = minZ; z <= maxZ; z++) {
            final int blockZ = volume.blockZ(z);

            for (int x = minX; x <= maxX; x++) {
                final int blockX = volume.blockX(x);
                final int base = volume.indexUnchecked(x, 0, z);
                int count = 0;

                // pass 1: candidates of this column with their Y index ranges, in vanilla order
                for (int i = 0; i < pieceCount; i++) {
                    final int t = type[i];
                    if (t == BeardPacked.T_NONE) {
                        continue;
                    }

                    final int dx = Math.max(0, Math.max(pMinX[i] - blockX, blockX - pMaxX[i]));
                    final int dz = Math.max(0, Math.max(pMinZ[i] - blockZ, blockZ - pMaxZ[i]));
                    final int g = pGround[i];
                    final int blockLo;
                    final int blockHi;
                    switch (t) {
                        case BeardPacked.T_BURY -> {
                            final float fdx = dx;
                            final float fdz = dz;
                            if (fdx * fdx + 0.0F + fdz * fdz >= 36.0F) {
                                continue;
                            }

                            blockLo = g - 11;
                            blockHi = g + 11;
                        }
                        case BeardPacked.T_ENCAPSULATE -> {
                            final float fdx = dx / 2.0F;
                            final float fdz = dz / 2.0F;
                            if (fdx * fdx + 0.0F + fdz * fdz >= 36.0F) {
                                continue;
                            }

                            blockLo = pMinY[i] - 11;
                            blockHi = pMaxY[i] + 11;
                        }
                        case BeardPacked.T_BEARD_THIN -> {
                            if (dx >= 12 || dz >= 12) {
                                continue;
                            }

                            blockLo = g - 12;
                            blockHi = g + 11;
                        }
                        default -> {
                            // BEARD_BOX: yi = dy + 12, dy = max(0, g - blockY, blockY - maxY)
                            if (dx >= 12 || dz >= 12) {
                                continue;
                            }

                            blockLo = g - 11;
                            blockHi = pMaxY[i] + 11;
                        }
                    }

                    final int ys = Math.max(minY, Math.ceilDiv(blockLo - volMinY, stepY));
                    final int ye = Math.min(maxY, Math.floorDiv(blockHi - volMinY, stepY));
                    if (ys <= ye) {
                        cIndex[count] = i;
                        cDx[count] = dx;
                        cDz[count] = dz;
                        cStart[count] = ys;
                        cEnd[count] = ye;
                        count++;
                    }
                }

                final int pieceCandidates = count;
                for (int i = 0; i < junctionCount; i++) {
                    final int dx = blockX - jx[i];
                    final int dz = blockZ - jz[i];
                    if (dx < -12 || dx >= 12 || dz < -12 || dz >= 12) {
                        continue;
                    }

                    // yi = blockY - srcY + 12 in [0, 24)
                    final int srcY = jy[i];
                    final int ys = Math.max(minY, Math.ceilDiv(srcY - 12 - volMinY, stepY));
                    final int ye = Math.min(maxY, Math.floorDiv(srcY + 11 - volMinY, stepY));
                    if (ys <= ye) {
                        cIndex[count] = i;
                        cDx[count] = dx;
                        cDz[count] = dz;
                        cStart[count] = ys;
                        cEnd[count] = ye;
                        count++;
                    }
                }

                // pass 2: terms in vanilla order
                for (int c = 0; c < count; c++) {
                    final int i = cIndex[c];
                    final int dx = cDx[c];
                    final int dz = cDz[c];
                    final int ys = cStart[c];
                    final int ye = cEnd[c];
                    if (c >= pieceCandidates) {
                        final int srcY = jy[i];
                        beard(values, beardTable, base, ys, ye, volMinY, stepY, (dz + 12) * 24 * 24 + (dx + 12) * 24 + 12 - srcY, 0.4F);
                        continue;
                    }

                    final int g = pGround[i];
                    switch (type[i]) {
                        case BeardPacked.T_BURY -> bury(values, buryTable, base, ys, ye, volMinY, stepY, (dx * 6 + dz) * 23 + 11 - g);
                        case BeardPacked.T_BEARD_THIN -> beard(values, beardTable, base, ys, ye, volMinY, stepY, (dz + 12) * 24 * 24 + (dx + 12) * 24 + 12 - g, 0.8F);
                        case BeardPacked.T_BEARD_BOX -> beardBox(values, kernel, base, ys, ye, volMinY, stepY, g, pMaxY[i], dx, dz);
                        default -> encapsulate(values, encapsulateTable, base, ys, ye, volMinY, stepY, pMinY[i], pMaxY[i], (dx * 12 + dz) * 12);
                    }
                }
            }
        }
    }

    /** {@code getBuryContribution(dx, dyToGround / 2.0F, dz)}: {@code table[tableBase + blockY]}, |dyToGround| <= 11. */
    private static void bury(
        final float[] values, final float[] table, final int base, final int ys, final int ye, final int volMinY, final int stepY, final int tableBase
    ) {
        for (int y = ys; y <= ye; y++) {
            values[base + y] += table[tableBase + volMinY + y * stepY];
        }
    }

    /**
     * {@code getBuryContribution(dx / 2.0F, dy / 2.0F, dz / 2.0F) * 0.8F} with {@code dy = max(0,
     * boxMinY - blockY, blockY - boxMaxY)} in [0, 12): {@code table[tableBase + dy]}.
     */
    private static void encapsulate(
        final float[] values, final float[] table, final int base, final int ys, final int ye, final int volMinY, final int stepY, final int boxMinY,
        final int boxMaxY, final int tableBase
    ) {
        for (int y = ys; y <= ye; y++) {
            final int blockY = volMinY + y * stepY;
            final int dy = Math.max(0, Math.max(boxMinY - blockY, blockY - boxMaxY));
            values[base + y] += table[tableBase + dy];
        }
    }

    /**
     * {@code getBeardContribution(dx, dy, dz, dy) * factor} with {@code dy = blockY - groundY}:
     * {@code table[tableBase + blockY] * factor} (every row of the range is in kernel range).
     */
    private static void beard(
        final float[] values, final float[] table, final int base, final int ys, final int ye, final int volMinY, final int stepY, final int tableBase,
        final float factor
    ) {
        for (int y = ys; y <= ye; y++) {
            values[base + y] += table[tableBase + volMinY + y * stepY] * factor;
        }
    }

    /** {@code getBeardContribution(dx, dy, dz, dyToGround) * 0.8F} with dy measured outside [groundY, boxMaxY]. */
    private static void beardBox(
        final float[] values, final float[] kernel, final int base, final int ys, final int ye, final int volMinY, final int stepY, final int groundY,
        final int boxMaxY, final int dx, final int dz
    ) {
        final float fdx = dx;
        final float fdz = dz;
        final int rowBase = (dz + 12) * 24 * 24 + (dx + 12) * 24 + 12;
        for (int y = ys; y <= ye; y++) {
            final int blockY = volMinY + y * stepY;
            final int dyToGround = blockY - groundY;
            final int dy = Math.max(0, Math.max(groundY - blockY, blockY - boxMaxY));
            final float dyWithOffset = dyToGround + 0.5F;
            final float distanceSqr = fdx * fdx + dyWithOffset * dyWithOffset + fdz * fdz;
            final float value = -dyWithOffset * (float)fastInvSqrt(distanceSqr / 2.0F) / 2.0F;
            values[base + y] += value * kernel[rowBase + dy] * 0.8F;
        }
    }

    /** {@code Mth.fastInvSqrt(double)}, verbatim. */
    private static double fastInvSqrt(double x) {
        double xhalf = 0.5 * x;
        long i = Double.doubleToRawLongBits(x);
        i = 6910469410427058090L - (i >> 1);
        x = Double.longBitsToDouble(i);
        return x * (1.5 - xhalf * x * x);
    }
}
