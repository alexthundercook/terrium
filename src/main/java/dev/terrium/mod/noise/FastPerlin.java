package dev.terrium.mod.noise;

import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.synth.GradientNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;

/**
 * Bit-exact replacements for {@code PerlinNoise.addToVolume} and
 * {@code SmearedPerlinNoise.addToVolume}.
 *
 * <p>Vanilla recomputes the Y-only terms (wrap, floor, relative Y, smoothstep and, for the
 * smeared noise, the fudge division) and the X-only terms (wrap, floor, permute,
 * smoothstep) for every column of the volume. They depend on one axis only, so they are
 * computed once per call here. Every value written goes through exactly the same float and
 * double operations, in the same order, as in vanilla, so the output is identical.
 *
 * <p>Scratch arrays are thread-local; the kernel never calls out to other density code, so
 * it cannot re-enter on the same thread.
 */
public final class FastPerlin {
    /** Gradient table of {@code GradientNoise.GRADIENT}, as floats (int to float is exact). */
    private static final float[] GX = {1, -1, 1, -1, 1, -1, 1, -1, 0, 0, 0, 0, 1, 0, -1, 0};
    private static final float[] GY = {1, 1, -1, -1, 0, 0, 0, 0, 1, -1, 1, -1, 1, -1, 1, -1};
    private static final float[] GZ = {0, 0, 0, 0, 1, 1, -1, -1, 1, 1, -1, -1, 0, 1, 0, -1};

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private static final class Scratch {
        int[] floorY = new int[0];
        float[] alphaY = new float[0];
        float[] ry = new float[0];
        float[] rym1 = new float[0];
        int[] x0 = new int[0];
        int[] x1 = new int[0];
        float[] rx = new float[0];
        float[] rxm1 = new float[0];
        float[] alphaX = new float[0];
        int[] floorZ = new int[0];
        float[] rz = new float[0];
        float[] rzm1 = new float[0];
        float[] alphaZ = new float[0];
        int[] runEnd = new int[0];

        void ensureZ(final int n) {
            if (this.floorZ.length < n) {
                this.floorZ = new int[n];
                this.rz = new float[n];
                this.rzm1 = new float[n];
                this.alphaZ = new float[n];
            }
        }

        void ensureRuns(final int n) {
            if (this.runEnd.length < n) {
                this.runEnd = new int[n];
            }
        }

        void ensureY(final int n) {
            if (this.floorY.length < n) {
                this.floorY = new int[n];
                this.alphaY = new float[n];
                this.ry = new float[n];
                this.rym1 = new float[n];
            }
        }

        void ensureX(final int n) {
            if (this.x0.length < n) {
                this.x0 = new int[n];
                this.x1 = new int[n];
                this.rx = new float[n];
                this.rxm1 = new float[n];
                this.alphaX = new float[n];
            }
        }
    }

    private FastPerlin() {
    }

    public static void addToVolume(
        final PerlinNoise noise, final DensityBuffer buffer, final DensityVolume volume, final double xzScale, final double yScale, final float amplitude
    ) {
        Scratch s = SCRATCH.get();
        int sizeY = volume.sizeY();
        s.ensureY(sizeY);
        int[] floorYs = s.floorY;
        float[] alphaYs = s.alphaY;
        float[] rys = s.ry;
        float[] rym1s = s.rym1;
        double offsetY = noise.offsetY;

        for (int indexY = 0; indexY < sizeY; indexY++) {
            double y = GradientNoise.wrap(volume.blockY(indexY) * yScale) + offsetY;
            int floorY = Mth.floor(y);
            float relativeY = (float)(y - floorY);
            floorYs[indexY] = floorY;
            alphaYs[indexY] = Mth.smoothstep(relativeY);
            rys[indexY] = relativeY;
            rym1s[indexY] = relativeY - 1.0F;
        }

        kernel(noise, buffer, volume, xzScale, amplitude, s);
    }

    /** {@link #addToVolume}, but only the points with {@code need[index]} are computed and added. */
    public static void addToVolumeMasked(
        final PerlinNoise noise, final DensityBuffer buffer, final DensityVolume volume, final double xzScale, final double yScale, final float amplitude,
        final boolean[] need
    ) {
        Scratch s = SCRATCH.get();
        int sizeY = volume.sizeY();
        s.ensureY(sizeY);
        int[] floorYs = s.floorY;
        float[] alphaYs = s.alphaY;
        float[] rys = s.ry;
        float[] rym1s = s.rym1;
        double offsetY = noise.offsetY;

        for (int indexY = 0; indexY < sizeY; indexY++) {
            double y = GradientNoise.wrap(volume.blockY(indexY) * yScale) + offsetY;
            int floorY = Mth.floor(y);
            float relativeY = (float)(y - floorY);
            floorYs[indexY] = floorY;
            alphaYs[indexY] = Mth.smoothstep(relativeY);
            rys[indexY] = relativeY;
            rym1s[indexY] = relativeY - 1.0F;
        }

        maskedKernel(noise, buffer, volume, xzScale, amplitude, s, need);
    }

    public static void addToVolumeSmeared(
        final SmearedPerlinNoise noise, final DensityBuffer buffer, final DensityVolume volume, final double xzScale, final double yScale, final float amplitude
    ) {
        Scratch s = SCRATCH.get();
        int sizeY = volume.sizeY();
        s.ensureY(sizeY);
        int[] floorYs = s.floorY;
        float[] alphaYs = s.alphaY;
        float[] rys = s.ry;
        float[] rym1s = s.rym1;
        double offsetY = noise.offsetY;
        double fudgeYScale = noise.fudgeYScale;

        for (int indexY = 0; indexY < sizeY; indexY++) {
            double originalY = volume.blockY(indexY) * yScale;
            double y = GradientNoise.wrap(originalY) + offsetY;
            int floorY = Mth.floor(y);
            double relativeY = y - floorY;
            float alphaY = Mth.smoothstep((float)relativeY);
            // SmearedPerlinNoise.computeFudgeY(originalY, relativeY), verbatim
            double fudgeLimit;
            if (originalY >= 0.0 && originalY < relativeY) {
                fudgeLimit = originalY;
            } else {
                fudgeLimit = relativeY;
            }

            double fudgeY = Mth.floor(fudgeLimit / fudgeYScale + 1.0E-7F) * fudgeYScale;
            float fudgedRelativeY = (float)(relativeY - fudgeY);
            floorYs[indexY] = floorY;
            alphaYs[indexY] = alphaY;
            rys[indexY] = fudgedRelativeY;
            rym1s[indexY] = fudgedRelativeY - 1.0F;
        }

        kernel(noise, buffer, volume, xzScale, amplitude, s);
    }

    /** {@link #addToVolumeSmeared}, but only the points with {@code need[index]} are computed and added. */
    public static void addToVolumeSmearedMasked(
        final SmearedPerlinNoise noise, final DensityBuffer buffer, final DensityVolume volume, final double xzScale, final double yScale, final float amplitude,
        final boolean[] need
    ) {
        Scratch s = SCRATCH.get();
        prepareSmearedY(noise, volume, yScale, s);
        maskedKernel(noise, buffer, volume, xzScale, amplitude, s, need);
    }

    private static void prepareSmearedY(final SmearedPerlinNoise noise, final DensityVolume volume, final double yScale, final Scratch s) {
        int sizeY = volume.sizeY();
        s.ensureY(sizeY);
        int[] floorYs = s.floorY;
        float[] alphaYs = s.alphaY;
        float[] rys = s.ry;
        float[] rym1s = s.rym1;
        double offsetY = noise.offsetY;
        double fudgeYScale = noise.fudgeYScale;

        for (int indexY = 0; indexY < sizeY; indexY++) {
            double originalY = volume.blockY(indexY) * yScale;
            double y = GradientNoise.wrap(originalY) + offsetY;
            int floorY = Mth.floor(y);
            double relativeY = y - floorY;
            float alphaY = Mth.smoothstep((float)relativeY);
            // SmearedPerlinNoise.computeFudgeY(originalY, relativeY), verbatim
            double fudgeLimit;
            if (originalY >= 0.0 && originalY < relativeY) {
                fudgeLimit = originalY;
            } else {
                fudgeLimit = relativeY;
            }

            double fudgeY = Mth.floor(fudgeLimit / fudgeYScale + 1.0E-7F) * fudgeYScale;
            float fudgedRelativeY = (float)(relativeY - fudgeY);
            floorYs[indexY] = floorY;
            alphaYs[indexY] = alphaY;
            rys[indexY] = fudgedRelativeY;
            rym1s[indexY] = fudgedRelativeY - 1.0F;
        }
    }

    /**
     * {@link #kernel} restricted to the points with {@code need[index]}. Every computed point goes
     * through exactly the same operations as in {@link #kernel}; the per-(x, floorY, z) corner terms
     * depend only on those three values, so recomputing them whenever floorY differs from the last
     * computed point's gives the same terms. Skipped points are left untouched.
     */
    private static void maskedKernel(
        final PerlinNoise noise, final DensityBuffer buffer, final DensityVolume volume, final double xzScale, final float amplitude, final Scratch s,
        final boolean[] need
    ) {
        final byte[] perms = noise.perms;
        final int sizeX = volume.sizeX();
        final int sizeY = volume.sizeY();
        final int sizeZ = volume.sizeZ();
        s.ensureX(sizeX);
        final int[] x0s = s.x0;
        final int[] x1s = s.x1;
        final float[] rxs = s.rx;
        final float[] rxm1s = s.rxm1;
        final float[] alphaXs = s.alphaX;
        final double offsetX = noise.offsetX;
        final double offsetZ = noise.offsetZ;

        for (int indexX = 0; indexX < sizeX; indexX++) {
            double x = GradientNoise.wrap(volume.blockX(indexX) * xzScale) + offsetX;
            int floorX = Mth.floor(x);
            float relativeX = (float)(x - floorX);
            x0s[indexX] = perms[floorX & 0xFF] & 0xFF;
            x1s[indexX] = perms[floorX + 1 & 0xFF] & 0xFF;
            rxs[indexX] = relativeX;
            rxm1s[indexX] = relativeX - 1.0F;
            alphaXs[indexX] = Mth.smoothstep(relativeX);
        }

        final int[] floorYs = s.floorY;
        final float[] alphaYs = s.alphaY;
        final float[] rys = s.ry;
        final float[] rym1s = s.rym1;
        final float[] gx = GX;
        final float[] gy = GY;
        final float[] gz = GZ;
        float d000xz = 0.0F;
        float d100xz = 0.0F;
        float d010xz = 0.0F;
        float d110xz = 0.0F;
        float d001xz = 0.0F;
        float d101xz = 0.0F;
        float d011xz = 0.0F;
        float d111xz = 0.0F;
        float g000y = 0.0F;
        float g100y = 0.0F;
        float g010y = 0.0F;
        float g110y = 0.0F;
        float g001y = 0.0F;
        float g101y = 0.0F;
        float g011y = 0.0F;
        float g111y = 0.0F;
        int columnBase = 0;

        for (int indexZ = 0; indexZ < sizeZ; indexZ++) {
            double z = GradientNoise.wrap(volume.blockZ(indexZ) * xzScale) + offsetZ;
            int floorZ = Mth.floor(z);
            float relativeZ = (float)(z - floorZ);
            float relativeZm1 = relativeZ - 1.0F;
            float alphaZ = Mth.smoothstep(relativeZ);

            for (int indexX = 0; indexX < sizeX; indexX++, columnBase += sizeY) {
                int x0 = x0s[indexX];
                int x1 = x1s[indexX];
                float relativeX = rxs[indexX];
                float relativeXm1 = rxm1s[indexX];
                float alphaX = alphaXs[indexX];
                int lastFloorY = Integer.MIN_VALUE;

                for (int indexY = 0; indexY < sizeY; indexY++) {
                    int index = columnBase + indexY;
                    if (!need[index]) {
                        continue;
                    }

                    int floorY = floorYs[indexY];
                    if (lastFloorY != floorY) {
                        int xy00 = perms[x0 + floorY & 0xFF] & 0xFF;
                        int xy01 = perms[x0 + floorY + 1 & 0xFF] & 0xFF;
                        int xy10 = perms[x1 + floorY & 0xFF] & 0xFF;
                        int xy11 = perms[x1 + floorY + 1 & 0xFF] & 0xFF;
                        int h = perms[xy00 + floorZ & 0xFF] & 15;
                        d000xz = gx[h] * relativeX + gz[h] * relativeZ;
                        g000y = gy[h];
                        h = perms[xy10 + floorZ & 0xFF] & 15;
                        d100xz = gx[h] * relativeXm1 + gz[h] * relativeZ;
                        g100y = gy[h];
                        h = perms[xy01 + floorZ & 0xFF] & 15;
                        d010xz = gx[h] * relativeX + gz[h] * relativeZ;
                        g010y = gy[h];
                        h = perms[xy11 + floorZ & 0xFF] & 15;
                        d110xz = gx[h] * relativeXm1 + gz[h] * relativeZ;
                        g110y = gy[h];
                        h = perms[xy00 + floorZ + 1 & 0xFF] & 15;
                        d001xz = gx[h] * relativeX + gz[h] * relativeZm1;
                        g001y = gy[h];
                        h = perms[xy10 + floorZ + 1 & 0xFF] & 15;
                        d101xz = gx[h] * relativeXm1 + gz[h] * relativeZm1;
                        g101y = gy[h];
                        h = perms[xy01 + floorZ + 1 & 0xFF] & 15;
                        d011xz = gx[h] * relativeX + gz[h] * relativeZm1;
                        g011y = gy[h];
                        h = perms[xy11 + floorZ + 1 & 0xFF] & 15;
                        d111xz = gx[h] * relativeXm1 + gz[h] * relativeZm1;
                        g111y = gy[h];
                        lastFloorY = floorY;
                    }

                    float ry = rys[indexY];
                    float rym1 = rym1s[indexY];
                    buffer.addTo(
                        index,
                        amplitude
                            * Mth.lerp3(
                                alphaX,
                                alphaYs[indexY],
                                alphaZ,
                                d000xz + g000y * ry,
                                d100xz + g100y * ry,
                                d010xz + g010y * rym1,
                                d110xz + g110y * rym1,
                                d001xz + g001y * ry,
                                d101xz + g101y * ry,
                                d011xz + g011y * rym1,
                                d111xz + g111y * rym1
                            )
                    );
                }
            }
        }
    }

    private static void kernel(
        final PerlinNoise noise, final DensityBuffer buffer, final DensityVolume volume, final double xzScale, final float amplitude, final Scratch s
    ) {
        final byte[] perms = noise.perms;
        final int sizeX = volume.sizeX();
        final int sizeY = volume.sizeY();
        final int sizeZ = volume.sizeZ();
        s.ensureX(sizeX);
        final int[] x0s = s.x0;
        final int[] x1s = s.x1;
        final float[] rxs = s.rx;
        final float[] rxm1s = s.rxm1;
        final float[] alphaXs = s.alphaX;
        final double offsetX = noise.offsetX;
        final double offsetZ = noise.offsetZ;

        for (int indexX = 0; indexX < sizeX; indexX++) {
            double x = GradientNoise.wrap(volume.blockX(indexX) * xzScale) + offsetX;
            int floorX = Mth.floor(x);
            float relativeX = (float)(x - floorX);
            x0s[indexX] = perms[floorX & 0xFF] & 0xFF;
            x1s[indexX] = perms[floorX + 1 & 0xFF] & 0xFF;
            rxs[indexX] = relativeX;
            rxm1s[indexX] = relativeX - 1.0F;
            alphaXs[indexX] = Mth.smoothstep(relativeX);
        }

        final int[] floorYs = s.floorY;
        final float[] alphaYs = s.alphaY;
        final float[] rys = s.ry;
        final float[] rym1s = s.rym1;
        final float[] gx = GX;
        final float[] gy = GY;
        final float[] gz = GZ;

        s.ensureZ(sizeZ);
        final int[] floorZs = s.floorZ;
        final float[] rzs = s.rz;
        final float[] rzm1s = s.rzm1;
        final float[] alphaZs = s.alphaZ;

        for (int indexZ = 0; indexZ < sizeZ; indexZ++) {
            double z = GradientNoise.wrap(volume.blockZ(indexZ) * xzScale) + offsetZ;
            int floorZ = Mth.floor(z);
            float relativeZ = (float)(z - floorZ);
            floorZs[indexZ] = floorZ;
            rzs[indexZ] = relativeZ;
            rzm1s[indexZ] = relativeZ - 1.0F;
            alphaZs[indexZ] = Mth.smoothstep(relativeZ);
        }

        // Maximal runs of equal floorY: the corner terms depend on (x, floorY, z) only.
        s.ensureRuns(sizeY);
        final int[] runEnd = s.runEnd;
        int runCount = 0;
        for (int indexY = 1; indexY < sizeY; indexY++) {
            if (floorYs[indexY] != floorYs[indexY - 1]) {
                runEnd[runCount++] = indexY;
            }
        }

        if (sizeY > 0) {
            runEnd[runCount++] = sizeY;
        }

        // Loop order X, run, Z ("share"): the 4 xy hashes are computed once per
        // (x, run) instead of once per (x, z, run). Every point still gets exactly
        // one add with the same float expression; only the order of independent
        // point updates changes.
        final int zStride = sizeX * sizeY;

        for (int indexX = 0; indexX < sizeX; indexX++) {
            final int x0 = x0s[indexX];
            final int x1 = x1s[indexX];
            final float relativeX = rxs[indexX];
            final float relativeXm1 = rxm1s[indexX];
            final float alphaX = alphaXs[indexX];
            final int columnBase = indexX * sizeY;
            int runStart = 0;

            for (int run = 0; run < runCount; run++) {
                final int runStop = runEnd[run];
                final int floorY = floorYs[runStart];
                final int xy00 = perms[x0 + floorY & 0xFF] & 0xFF;
                final int xy01 = perms[x0 + floorY + 1 & 0xFF] & 0xFF;
                final int xy10 = perms[x1 + floorY & 0xFF] & 0xFF;
                final int xy11 = perms[x1 + floorY + 1 & 0xFF] & 0xFF;
                int lastFloorZ = 0;
                int h000 = 0;
                int h100 = 0;
                int h010 = 0;
                int h110 = 0;
                int h001 = 0;
                int h101 = 0;
                int h011 = 0;
                int h111 = 0;

                for (int indexZ = 0; indexZ < sizeZ; indexZ++) {
                    final int floorZ = floorZs[indexZ];
                    final float relativeZ = rzs[indexZ];
                    final float relativeZm1 = rzm1s[indexZ];
                    final float alphaZ = alphaZs[indexZ];
                    if (indexZ == 0 || floorZ != lastFloorZ) {
                        // The 8 corner hashes depend on (xy, floorZ) only.
                        h000 = perms[xy00 + floorZ & 0xFF] & 15;
                        h100 = perms[xy10 + floorZ & 0xFF] & 15;
                        h010 = perms[xy01 + floorZ & 0xFF] & 15;
                        h110 = perms[xy11 + floorZ & 0xFF] & 15;
                        h001 = perms[xy00 + floorZ + 1 & 0xFF] & 15;
                        h101 = perms[xy10 + floorZ + 1 & 0xFF] & 15;
                        h011 = perms[xy01 + floorZ + 1 & 0xFF] & 15;
                        h111 = perms[xy11 + floorZ + 1 & 0xFF] & 15;
                        lastFloorZ = floorZ;
                    }

                    final float d000xz = gx[h000] * relativeX + gz[h000] * relativeZ;
                    final float g000y = gy[h000];
                    final float d100xz = gx[h100] * relativeXm1 + gz[h100] * relativeZ;
                    final float g100y = gy[h100];
                    final float d010xz = gx[h010] * relativeX + gz[h010] * relativeZ;
                    final float g010y = gy[h010];
                    final float d110xz = gx[h110] * relativeXm1 + gz[h110] * relativeZ;
                    final float g110y = gy[h110];
                    final float d001xz = gx[h001] * relativeX + gz[h001] * relativeZm1;
                    final float g001y = gy[h001];
                    final float d101xz = gx[h101] * relativeXm1 + gz[h101] * relativeZm1;
                    final float g101y = gy[h101];
                    final float d011xz = gx[h011] * relativeX + gz[h011] * relativeZm1;
                    final float g011y = gy[h011];
                    final float d111xz = gx[h111] * relativeXm1 + gz[h111] * relativeZm1;
                    final float g111y = gy[h111];
                    final int base = indexZ * zStride + columnBase;

                    for (int indexY = runStart; indexY < runStop; indexY++) {
                        float ry = rys[indexY];
                        float rym1 = rym1s[indexY];
                        buffer.addTo(
                            base + indexY,
                            amplitude
                                * Mth.lerp3(
                                    alphaX,
                                    alphaYs[indexY],
                                    alphaZ,
                                    d000xz + g000y * ry,
                                    d100xz + g100y * ry,
                                    d010xz + g010y * rym1,
                                    d110xz + g110y * rym1,
                                    d001xz + g001y * ry,
                                    d101xz + g101y * ry,
                                    d011xz + g011y * rym1,
                                    d111xz + g111y * rym1
                                )
                        );
                    }
                }

                runStart = runStop;
            }
        }
    }
}
