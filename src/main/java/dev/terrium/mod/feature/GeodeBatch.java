package dev.terrium.mod.feature;

import com.mojang.datafixers.util.Pair;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.GeodeBlockSettings;
import net.minecraft.world.level.levelgen.feature.GeodeFeature;
import net.minecraft.world.level.levelgen.synth.GradientNoise;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NoiseStack;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.material.FluidState;

/**
 * {@code GeodeFeature.place}'s main loop (the {@code betweenClosed} box), row by row.
 *
 * <p>Per row of constant (y, z), in {@code betweenClosed} order (x fastest, then y, then z):
 * <ol>
 *   <li>a side-effect-free pass computes each lane's {@code noise.get(x, y, z)}. For a
 *   {@code NoiseStack$Perlin} (every layer an exact {@code PerlinNoise}) this is
 *   {@code NoiseStack.get}'s sum, per lane, layer by layer in order, {@code value += amplitude *
 *   perlin(x * f, y * f, z * f)} in float, with each layer's Perlin evaluated with
 *   {@code PerlinNoise.get}'s exact operations; only lane-invariant values (the y/z lattice
 *   coordinate, fraction and fade) are hoisted, and the 8 corner hashes are reused while the
 *   lattice x stays the same (they depend on the lattice coordinates only). Other noises are
 *   called per point;</li>
 *   <li>then, per lane in x order, vanilla's statements: the shell sum over the points in list
 *   order ({@code += Mth.invSqrt(distSqr + offset) + noiseOffset}, {@code distSqr} as
 *   {@code Vec3i.distToLowCornerSqr}'s double expression), and the branches with their exact
 *   calls, random draws and block writes. The crack sum is computed only where vanilla computes
 *   it, and only tested when {@code shouldGenerateCrack}.</li>
 * </ol>
 * The noise reads nothing from the level and draws no randomness, so moving it ahead of the
 * row's side effects changes nothing. Scratch arrays are per thread.
 */
public final class GeodeBatch {
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final float[] GX = {1, -1, 1, -1, 1, -1, 1, -1, 0, 0, 0, 0, 1, 0, -1, 0};
    private static final float[] GY = {1, 1, -1, -1, 0, 0, 0, 0, 1, -1, 1, -1, 1, -1, 1, -1};
    private static final float[] GZ = {0, 0, 0, 0, 1, 1, -1, -1, 1, 1, -1, -1, 0, 1, 0, -1};
    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private GeodeBatch() {
    }

    private static final class Scratch {
        float[] noise = new float[64];
        int[] px = new int[8];
        int[] py = new int[8];
        int[] pz = new int[8];
        int[] off = new int[8];
        int[] cx = new int[4];
        int[] cy = new int[4];
        int[] cz = new int[4];

        void ensure(final int width, final int points, final int cracks) {
            if (this.noise.length < width) {
                this.noise = new float[width];
            }
            if (this.px.length < points) {
                this.px = new int[points];
                this.py = new int[points];
                this.pz = new int[points];
                this.off = new int[points];
            }
            if (this.cx.length < cracks) {
                this.cx = new int[cracks];
                this.cy = new int[cracks];
                this.cz = new int[cracks];
            }
        }
    }

    public static void run(
        final GeodeFeature self,
        final WorldGenLevel level,
        final RandomSource random,
        final BlockPos a,
        final BlockPos b,
        final List<Pair<BlockPos, Integer>> points,
        final Noise noise,
        final List<BlockPos> crackPoints,
        final double innerAir,
        final double innermostBlockLayer,
        final double innerCrust,
        final double outerCrust,
        final double crackSize,
        final boolean shouldGenerateCrack,
        final Predicate<BlockState> canReplace,
        final List<BlockPos> potentialCrystalPlacements
    ) {
        int minX = Math.min(a.getX(), b.getX());
        int minY = Math.min(a.getY(), b.getY());
        int minZ = Math.min(a.getZ(), b.getZ());
        int maxX = Math.max(a.getX(), b.getX());
        int maxY = Math.max(a.getY(), b.getY());
        int maxZ = Math.max(a.getZ(), b.getZ());
        int width = maxX - minX + 1;
        int nPoints = points.size();
        int nCracks = crackPoints.size();
        Scratch s = SCRATCH.get();
        s.ensure(width, nPoints, nCracks);
        float[] row = s.noise;
        int[] px = s.px;
        int[] py = s.py;
        int[] pz = s.pz;
        int[] off = s.off;
        int[] cx = s.cx;
        int[] cy = s.cy;
        int[] cz = s.cz;
        int k = 0;
        for (Pair<BlockPos, Integer> point : points) {
            BlockPos p = point.getFirst();
            px[k] = p.getX();
            py[k] = p.getY();
            pz[k] = p.getZ();
            off[k] = point.getSecond().intValue();
            k++;
        }
        k = 0;
        for (BlockPos p : crackPoints) {
            cx[k] = p.getX();
            cy[k] = p.getY();
            cz[k] = p.getZ();
            k++;
        }

        NoiseStack.Layer[] layers = noise.getClass() == NoiseStack.Perlin.class ? ((NoiseStack)noise).layers : null;
        double noiseMultiplier = self.noiseMultiplier();
        int crackPointOffset = self.crackSettings().crackPointOffset;
        double useAlternateLayer0Chance = self.useAlternateLayer0Chance();
        boolean placementsRequireLayer0Alternate = self.placementsRequireLayer0Alternate();
        double usePotentialPlacementsChance = self.usePotentialPlacementsChance();
        GeodeBlockSettings blocks = self.blockSettings();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        // Guard against an infinite or empty box exactly as betweenClosed: its iteration count is
        // width * height * depth in int arithmetic; a non-positive dimension yields nothing.
        if (maxX < minX || maxY < minY || maxZ < minZ) {
            return;
        }

        for (int z = minZ; z <= maxZ; z++) {
            for (int y = minY; y <= maxY; y++) {
                if (layers != null) {
                    rowNoise(layers, minX, width, y, z, row);
                } else {
                    for (int i = 0; i < width; i++) {
                        row[i] = noise.get(minX + i, y, z);
                    }
                }

                for (int i = 0; i < width; i++) {
                    int x = minX + i;
                    double noiseOffset = row[i] * noiseMultiplier;
                    double distSumShell = 0.0;
                    for (int j = 0; j < nPoints; j++) {
                        double dx = x - (double)px[j];
                        double dy = y - (double)py[j];
                        double dz = z - (double)pz[j];
                        distSumShell += Mth.invSqrt(dx * dx + dy * dy + dz * dz + off[j]) + noiseOffset;
                    }

                    if (!(distSumShell < outerCrust)) {
                        cursor.set(x, y, z);
                        if (distSumShell >= innerAir) {
                            self.safeSetBlock(level, cursor, blocks.fillingProvider().value().getState(level, random, cursor), canReplace);
                        } else {
                            double distSumCrack = 0.0;
                            for (int j = 0; j < nCracks; j++) {
                                double dx = x - (double)cx[j];
                                double dy = y - (double)cy[j];
                                double dz = z - (double)cz[j];
                                distSumCrack += Mth.invSqrt(dx * dx + dy * dy + dz * dz + crackPointOffset) + noiseOffset;
                            }

                            if (shouldGenerateCrack && distSumCrack >= crackSize) {
                                self.safeSetBlock(level, cursor, Blocks.AIR.defaultBlockState(), canReplace);

                                for (Direction direction : DIRECTIONS) {
                                    BlockPos adjacentPos = cursor.relative(direction);
                                    FluidState adjacentFluidState = level.getFluidState(adjacentPos);
                                    if (!adjacentFluidState.isEmpty()) {
                                        level.scheduleTick(adjacentPos, adjacentFluidState.getType(), 0);
                                    }
                                }
                            } else if (distSumShell >= innermostBlockLayer) {
                                boolean useAlternateLayer = random.nextFloat() < useAlternateLayer0Chance;
                                if (useAlternateLayer) {
                                    self.safeSetBlock(level, cursor, blocks.alternateInnerLayerProvider().value().getState(level, random, cursor), canReplace);
                                } else {
                                    self.safeSetBlock(level, cursor, blocks.innerLayerProvider().value().getState(level, random, cursor), canReplace);
                                }

                                if ((!placementsRequireLayer0Alternate || useAlternateLayer) && random.nextFloat() < usePotentialPlacementsChance) {
                                    potentialCrystalPlacements.add(cursor.immutable());
                                }
                            } else if (distSumShell >= innerCrust) {
                                self.safeSetBlock(level, cursor, blocks.middleLayerProvider().value().getState(level, random, cursor), canReplace);
                            } else if (distSumShell >= outerCrust) {
                                self.safeSetBlock(level, cursor, blocks.outerLayerProvider().value().getState(level, random, cursor), canReplace);
                            }
                        }
                    }
                }
            }
        }
    }

    /** {@code row[i] = noise.get(minX + i, y, z)} for a {@code NoiseStack$Perlin}, bit-exact per lane. */
    public static void rowNoise(final NoiseStack.Layer[] layers, final int minX, final int width, final int y, final int z, final float[] row) {
        for (int i = 0; i < width; i++) {
            row[i] = 0.0F;
        }

        for (NoiseStack.Layer layer : layers) {
            double frequency = layer.frequency();
            float amplitude = layer.amplitude();
            PerlinNoise perlin = (PerlinNoise)layer.noise();
            byte[] p = perlin.perms;
            double offsetX = perlin.offsetX;
            // PerlinNoise.get(x * f, y * f, z * f): the y and z parts are the same for every lane
            double yy = GradientNoise.wrap(y * frequency) + perlin.offsetY;
            double zz = GradientNoise.wrap(z * frequency) + perlin.offsetZ;
            int floorY = Mth.floor(yy);
            int floorZ = Mth.floor(zz);
            float ry = (float)(yy - floorY);
            float rz = (float)(zz - floorZ);
            float ry1 = ry - 1.0F;
            float rz1 = rz - 1.0F;
            float sy = Mth.smoothstep(ry);
            float sz = Mth.smoothstep(rz);
            int lastFloorX = 0;
            boolean haveHashes = false;
            int h000 = 0, h100 = 0, h010 = 0, h110 = 0, h001 = 0, h101 = 0, h011 = 0, h111 = 0;
            for (int i = 0; i < width; i++) {
                double xx = GradientNoise.wrap((minX + i) * frequency) + offsetX;
                int floorX = Mth.floor(xx);
                float rx = (float)(xx - floorX);
                if (!haveHashes || floorX != lastFloorX) {
                    int x0 = p[floorX & 0xFF] & 0xFF;
                    int x1 = p[floorX + 1 & 0xFF] & 0xFF;
                    int xy00 = p[x0 + floorY & 0xFF] & 0xFF;
                    int xy01 = p[x0 + floorY + 1 & 0xFF] & 0xFF;
                    int xy10 = p[x1 + floorY & 0xFF] & 0xFF;
                    int xy11 = p[x1 + floorY + 1 & 0xFF] & 0xFF;
                    h000 = p[xy00 + floorZ & 0xFF] & 15;
                    h100 = p[xy10 + floorZ & 0xFF] & 15;
                    h010 = p[xy01 + floorZ & 0xFF] & 15;
                    h110 = p[xy11 + floorZ & 0xFF] & 15;
                    h001 = p[xy00 + floorZ + 1 & 0xFF] & 15;
                    h101 = p[xy10 + floorZ + 1 & 0xFF] & 15;
                    h011 = p[xy01 + floorZ + 1 & 0xFF] & 15;
                    h111 = p[xy11 + floorZ + 1 & 0xFF] & 15;
                    lastFloorX = floorX;
                    haveHashes = true;
                }

                float rx1 = rx - 1.0F;
                float d000 = GX[h000] * rx + GY[h000] * ry + GZ[h000] * rz;
                float d100 = GX[h100] * rx1 + GY[h100] * ry + GZ[h100] * rz;
                float d010 = GX[h010] * rx + GY[h010] * ry1 + GZ[h010] * rz;
                float d110 = GX[h110] * rx1 + GY[h110] * ry1 + GZ[h110] * rz;
                float d001 = GX[h001] * rx + GY[h001] * ry + GZ[h001] * rz1;
                float d101 = GX[h101] * rx1 + GY[h101] * ry + GZ[h101] * rz1;
                float d011 = GX[h011] * rx + GY[h011] * ry1 + GZ[h011] * rz1;
                float d111 = GX[h111] * rx1 + GY[h111] * ry1 + GZ[h111] * rz1;
                row[i] += amplitude * Mth.lerp3(Mth.smoothstep(rx), sy, sz, d000, d100, d010, d110, d001, d101, d011, d111);
            }
        }
    }
}
