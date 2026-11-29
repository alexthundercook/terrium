package dev.terrium.mod.noise;

import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.synth.GradientNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;

/**
 * Bit-exact per-point {@code PerlinNoise.get} kernel.
 *
 * <p>Same float/double operations in the same order as vanilla's {@code get} and
 * {@code sampleAndLerp}; the only difference is that the gradient dot products read flat float
 * tables (int to float is exact, and {@code gx * x + gy * y + gz * z} is the same expression as
 * {@code Gradient.dot}) instead of going through {@code Gradient} records.
 */
public final class FastPerlinPoint {
    private static final float[] GX = {1, -1, 1, -1, 1, -1, 1, -1, 0, 0, 0, 0, 1, 0, -1, 0};
    private static final float[] GY = {1, 1, -1, -1, 0, 0, 0, 0, 1, -1, 1, -1, 1, -1, 1, -1};
    private static final float[] GZ = {0, 0, 0, 0, 1, 1, -1, -1, 1, 1, -1, -1, 0, 1, 0, -1};

    private FastPerlinPoint() {
    }

    /** {@code PerlinNoise.get(x, y, z)} of an exact-class {@code PerlinNoise}. */
    public static float get(final PerlinNoise noise, final double _x, final double _y, final double _z) {
        return sample(noise.perms, noise.offsetX, noise.offsetY, noise.offsetZ, _x, _y, _z);
    }

    public static float sample(
        final byte[] perms, final double offsetX, final double offsetY, final double offsetZ, final double _x, final double _y, final double _z
    ) {
        double x = GradientNoise.wrap(_x) + offsetX;
        double y = GradientNoise.wrap(_y) + offsetY;
        double z = GradientNoise.wrap(_z) + offsetZ;
        int floorX = Mth.floor(x);
        int floorY = Mth.floor(y);
        int floorZ = Mth.floor(z);
        return lerp(perms, floorX, floorY, floorZ, (float)(x - floorX), (float)(y - floorY), (float)(z - floorZ));
    }

    private static float lerp(final byte[] p, final int x, final int y, final int z, final float rx, final float ry, final float rz) {
        int x0 = p[x & 0xFF] & 0xFF;
        int x1 = p[x + 1 & 0xFF] & 0xFF;
        int xy00 = p[x0 + y & 0xFF] & 0xFF;
        int xy01 = p[x0 + y + 1 & 0xFF] & 0xFF;
        int xy10 = p[x1 + y & 0xFF] & 0xFF;
        int xy11 = p[x1 + y + 1 & 0xFF] & 0xFF;
        float rx1 = rx - 1.0F;
        float ry1 = ry - 1.0F;
        float rz1 = rz - 1.0F;
        int h;
        h = p[xy00 + z & 0xFF] & 15;
        float d000 = GX[h] * rx + GY[h] * ry + GZ[h] * rz;
        h = p[xy10 + z & 0xFF] & 15;
        float d100 = GX[h] * rx1 + GY[h] * ry + GZ[h] * rz;
        h = p[xy01 + z & 0xFF] & 15;
        float d010 = GX[h] * rx + GY[h] * ry1 + GZ[h] * rz;
        h = p[xy11 + z & 0xFF] & 15;
        float d110 = GX[h] * rx1 + GY[h] * ry1 + GZ[h] * rz;
        h = p[xy00 + z + 1 & 0xFF] & 15;
        float d001 = GX[h] * rx + GY[h] * ry + GZ[h] * rz1;
        h = p[xy10 + z + 1 & 0xFF] & 15;
        float d101 = GX[h] * rx1 + GY[h] * ry + GZ[h] * rz1;
        h = p[xy01 + z + 1 & 0xFF] & 15;
        float d011 = GX[h] * rx + GY[h] * ry1 + GZ[h] * rz1;
        h = p[xy11 + z + 1 & 0xFF] & 15;
        float d111 = GX[h] * rx1 + GY[h] * ry1 + GZ[h] * rz1;
        return Mth.lerp3(Mth.smoothstep(rx), Mth.smoothstep(ry), Mth.smoothstep(rz), d000, d100, d010, d110, d001, d101, d011, d111);
    }

    /** Flattened layers of a {@code NoiseStack$Perlin} (every layer is an exact-class PerlinNoise). */
    public static final class Stack {
        private final int count;
        private final double[] frequency;
        private final float[] amplitude;
        private final double[] offsetX;
        private final double[] offsetY;
        private final double[] offsetZ;
        private final byte[][] perms;

        public Stack(final double[] frequency, final float[] amplitude, final PerlinNoise[] noises) {
            this.count = noises.length;
            this.frequency = frequency;
            this.amplitude = amplitude;
            this.offsetX = new double[this.count];
            this.offsetY = new double[this.count];
            this.offsetZ = new double[this.count];
            this.perms = new byte[this.count][];

            for (int i = 0; i < this.count; i++) {
                PerlinNoise n = noises[i];
                this.offsetX[i] = n.offsetX;
                this.offsetY[i] = n.offsetY;
                this.offsetZ[i] = n.offsetZ;
                this.perms[i] = n.perms;
            }
        }

        /** {@code NoiseStack$Perlin.get(x, y, z)}: same per-layer ops and summation order. */
        public float get(final double x, final double y, final double z) {
            float value = 0.0F;

            for (int i = 0; i < this.count; i++) {
                double f = this.frequency[i];
                value += this.amplitude[i] * sample(this.perms[i], this.offsetX[i], this.offsetY[i], this.offsetZ[i], x * f, y * f, z * f);
            }

            return value;
        }
    }
}
