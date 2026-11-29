package dev.terrium.mod.mixin.density;

import dev.terrium.mod.density.EdgeCache;
import dev.terrium.mod.density.EdgePlanHolder;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Bit-exact block-step trilinear interpolation, column by column.
 *
 * <p>Vanilla walks cell by cell and, per output column of a cell, recomputes the
 * bottom value {@code v_0_} and top value {@code v_1_} with the same lerps. The top
 * value of cell Y is the bottom value of cell Y+1 (same corner floats, same ops), so
 * here every output column first computes one value per corner level
 * ({@code lerp(alphaX, lerp(alphaZ, c00, c01), lerp(alphaZ, c10, c11))}, exactly
 * vanilla's expression) and then emits each cell's run with vanilla's
 * {@code valueStep = (top - bottom) * cellSizeYInv}, {@code value = bottom + valueStep * y0}
 * and serial {@code value += valueStep}. Every output float is produced by the same
 * float operations on the same inputs; only the loop order changes, and every output
 * index is written exactly once (cells are disjoint), so the buffer is identical.
 * The cell buffer is sampled exactly as vanilla does.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.densityfunction.op.InterpolatedFunction$Sampler")
abstract class InterpolatedSamplerMixin implements EdgePlanHolder {
    @Shadow @Final private DensitySampler input;
    @Shadow @Final private int cellSizeXz;
    @Shadow @Final private int cellSizeY;
    @Shadow @Final private float cellSizeXzInv;
    @Shadow @Final private float cellSizeYInv;
    @Unique private volatile EdgeCache.Plan terrium$edgePlan;

    /** This sampler's cross-chunk corner-plane cache (one per sampler, so per RandomState). */
    @Override
    public EdgeCache.Plan terrium$edgePlan() {
        EdgeCache.Plan plan = this.terrium$edgePlan;
        if (plan == null) {
            synchronized (this) {
                plan = this.terrium$edgePlan;
                if (plan == null) {
                    plan = new EdgeCache.Plan();
                    this.terrium$edgePlan = plan;
                }
            }
        }

        return plan;
    }

    /**
     * @author terrium
     * @reason per-column level values shared between vertically adjacent cells; identical output
     */
    // Public: an access widener may widen the target, and Mixin refuses a less visible overwrite (docs/knowledge.md "Mixin rules").
    @Overwrite
    public void sampleWithBlockStep(final SamplerContext context, final DensityBuffer outputBuffer, final DensityVolume volume) {
        final int cellSizeXz = this.cellSizeXz;
        final int cellSizeY = this.cellSizeY;
        final float cellSizeXzInv = this.cellSizeXzInv;
        final float cellSizeYInv = this.cellSizeYInv;
        int minCellX = Mth.floorDiv(volume.minBlockX(), cellSizeXz);
        int minCellY = Mth.floorDiv(volume.minBlockY(), cellSizeY);
        int minCellZ = Mth.floorDiv(volume.minBlockZ(), cellSizeXz);
        int maxCellX = Mth.floorDiv(volume.maxBlockX(), cellSizeXz);
        int maxCellY = Mth.floorDiv(volume.maxBlockY(), cellSizeY);
        int maxCellZ = Mth.floorDiv(volume.maxBlockZ(), cellSizeXz);
        int cellCountX = maxCellX - minCellX + 1;
        int cellCountY = maxCellY - minCellY + 1;
        int cellCountZ = maxCellZ - minCellZ + 1;
        DensityVolume cellVolume = new DensityVolume(
            Math.floorMod(volume.maxBlockX(), cellSizeXz) == 0 ? cellCountX : cellCountX + 1,
            Math.floorMod(volume.maxBlockY(), cellSizeY) == 0 ? cellCountY : cellCountY + 1,
            Math.floorMod(volume.maxBlockZ(), cellSizeXz) == 0 ? cellCountZ : cellCountZ + 1,
            minCellX * cellSizeXz,
            minCellY * cellSizeY,
            minCellZ * cellSizeXz,
            cellSizeXz,
            cellSizeY,
            cellSizeXz
        );

        try (ScopedDensityBuffer cellBuffer = context.acquireBuffer(cellVolume)) {
            EdgeCache.sampleCorners(this.terrium$edgePlan(), this.input, context, cellBuffer, cellVolume, cellSizeXz, false);

            final int levels = cellVolume.sizeY();
            final int outSizeX = volume.sizeX();
            final int outSizeY = volume.sizeY();
            final int outSizeZ = volume.sizeZ();
            final int outMinX = volume.minBlockX();
            final int outMinY = volume.minBlockY();
            final int outMinZ = volume.minBlockZ();
            final float[] level = new float[levels];
            // per cell Y: first output y (relative to the volume), first and last local y
            final int[] runOutY = new int[cellCountY];
            final int[] runY0 = new int[cellCountY];
            final int[] runY1 = new int[cellCountY];
            final int[] upper = new int[cellCountY];

            for (int cellY = 0; cellY < cellCountY; cellY++) {
                int cellOutputY = cellVolume.blockY(cellY) - outMinY;
                runOutY[cellY] = cellOutputY;
                runY0[cellY] = Math.max(0, -cellOutputY);
                runY1[cellY] = Math.min(cellSizeY, outSizeY - cellOutputY) - 1;
                upper[cellY] = Math.min(cellY + 1, levels - 1);
            }

            for (int cellZ = 0; cellZ < cellCountZ; cellZ++) {
                int nextCellZ = Math.min(cellZ + 1, cellVolume.sizeZ() - 1);
                int cellOutputZ = cellVolume.blockZ(cellZ) - outMinZ;
                int z0 = Math.max(0, -cellOutputZ);
                int z1 = Math.min(cellSizeXz, outSizeZ - cellOutputZ) - 1;

                for (int cellX = 0; cellX < cellCountX; cellX++) {
                    int nextCellX = Math.min(cellX + 1, cellVolume.sizeX() - 1);
                    int cellOutputX = cellVolume.blockX(cellX) - outMinX;
                    int x0 = Math.max(0, -cellOutputX);
                    int x1 = Math.min(cellSizeXz, outSizeX - cellOutputX) - 1;
                    // corner columns: (cellX, cellZ), (cellX, nextCellZ), (nextCellX, cellZ), (nextCellX, nextCellZ)
                    int base00 = cellVolume.indexUnchecked(cellX, 0, cellZ);
                    int base01 = cellVolume.indexUnchecked(cellX, 0, nextCellZ);
                    int base10 = cellVolume.indexUnchecked(nextCellX, 0, cellZ);
                    int base11 = cellVolume.indexUnchecked(nextCellX, 0, nextCellZ);

                    for (int z = z0; z <= z1; z++) {
                        int outputZ = cellOutputZ + z;
                        float alphaZ = z * cellSizeXzInv;

                        for (int x = x0; x <= x1; x++) {
                            int outputX = cellOutputX + x;
                            float alphaX = x * cellSizeXzInv;

                            for (int k = 0; k < levels; k++) {
                                float v00 = Mth.lerp(alphaZ, cellBuffer.get(base00 + k), cellBuffer.get(base01 + k));
                                float v10 = Mth.lerp(alphaZ, cellBuffer.get(base10 + k), cellBuffer.get(base11 + k));
                                level[k] = Mth.lerp(alphaX, v00, v10);
                            }

                            int columnBase = volume.indexUnchecked(outputX, 0, outputZ);

                            int cellY = 0;

                            // Four vertically adjacent full cells at a time: four independent
                            // serial chains, so the float adds overlap (each chain is vanilla's).
                            for (; cellY + 3 < cellCountY; cellY += 4) {
                                if (runY0[cellY] != 0 || runY1[cellY] != cellSizeY - 1 || runY1[cellY + 3] != cellSizeY - 1) {
                                    break;
                                }

                                float b0 = level[cellY];
                                float b1 = level[cellY + 1];
                                float b2 = level[cellY + 2];
                                float b3 = level[cellY + 3];
                                float b4 = level[upper[cellY + 3]];
                                float s0 = (b1 - b0) * cellSizeYInv;
                                float s1 = (b2 - b1) * cellSizeYInv;
                                float s2 = (b3 - b2) * cellSizeYInv;
                                float s3 = (b4 - b3) * cellSizeYInv;
                                float q0 = b0 + s0 * 0;
                                float q1 = b1 + s1 * 0;
                                float q2 = b2 + s2 * 0;
                                float q3 = b3 + s3 * 0;
                                int i0 = columnBase + runOutY[cellY];
                                int i1 = i0 + cellSizeY;
                                int i2 = i1 + cellSizeY;
                                int i3 = i2 + cellSizeY;

                                for (int y = 0; y < cellSizeY; y++) {
                                    outputBuffer.set(i0 + y, q0);
                                    q0 += s0;
                                    outputBuffer.set(i1 + y, q1);
                                    q1 += s1;
                                    outputBuffer.set(i2 + y, q2);
                                    q2 += s2;
                                    outputBuffer.set(i3 + y, q3);
                                    q3 += s3;
                                }
                            }

                            for (; cellY < cellCountY; cellY++) {
                                float bottom = level[cellY];
                                float top = level[upper[cellY]];
                                float valueStep = (top - bottom) * cellSizeYInv;
                                int y0 = runY0[cellY];
                                int y1 = runY1[cellY];
                                float value = bottom + valueStep * y0;
                                int outputIndex = columnBase + runOutY[cellY] + y0;

                                for (int y = y0; y <= y1; y++) {
                                    outputBuffer.set(outputIndex++, value);
                                    value += valueStep;
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
