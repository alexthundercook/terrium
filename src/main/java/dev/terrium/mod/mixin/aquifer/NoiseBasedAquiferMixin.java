package dev.terrium.mod.mixin.aquifer;

import dev.terrium.mod.aquifer.AquiferRandom;
import dev.terrium.mod.aquifer.AquiferSim;
import dev.terrium.mod.aquifer.SurfaceTiles;
import dev.terrium.mod.compat.LoadConflicts;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import net.minecraft.core.QuartPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import org.apache.commons.lang3.mutable.MutableDouble;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Bit-exact rewrite of {@code Aquifer$NoiseBasedAquifer.computeSubstance}.
 *
 * <p>The 12 candidate aquifer cells around a block depend only on the three grid
 * anchors, and for a fixed block column their horizontal distance to the block is
 * fixed too. Callers (doFill, carvers, base-height probes) walk columns, so the
 * candidate index, the cell's Y and the horizontal squared distance are cached per
 * (blockX, blockZ, yAnchor) in this instance and reused for every block of the
 * column that shares the anchor. The candidate order and the {@code >=} tie
 * breaking of the nearest-4 search are vanilla's, and int addition is associative,
 * so the selected cells are identical. Cell locations are still computed lazily from
 * the same positional random and stored in {@code aquiferLocationCache}. The cache is
 * per aquifer instance, and an aquifer belongs to one NoiseChunk on one thread, like
 * its other caches.
 *
 * <p>Uniform anchor boxes. All blocks with the same three anchors (a 16 x 12 x 16 box)
 * share the same 12 candidates; only their order by distance differs. When the 12
 * statuses are all equal to one status S, vanilla's answer after its early returns
 * (density, sampling cutoff, global lava) is S.at(blockY) with the flag false:
 * <ul>
 * <li>gap12 >= 25: vanilla returns closestStatus1.at(blockY), and its flag is
 *     {@code !closestStatus1.equals(closestStatus2)}, false (or false outright past 44);
 * <li>gap12 < 25: calculatePressure of two equal statuses returns 0.0 at its
 *     {@code fluidYDiff == 0} test, before reading the barrier noise, so no barrier
 *     test passes for density <= 0 and the barrier noise is sampled exactly as vanilla
 *     samples it (not at all); every mayFlow term and the final flag compare equal
 *     statuses, so the flag is false;
 * <li>the one exception is vanilla's water-over-lava test (S water and blockY below its
 *     level): it reads the global picker at blockY - 1 and, on lava, sets the flag. That
 *     test is repeated here; a hit takes the full search, a miss gives the answer above.
 * </ul>
 * The per-box result (S or not uniform) is memoised by box index. Proving a box asks
 * getAquiferStatus for all 12 cells, some of which vanilla might never ask for at that
 * box. A status is a function of its cell alone: computeFluid reads the cell's position,
 * the global picker, the preliminary surface level (a pure value whether read from the
 * cache, the tiles or a new evaluation) and point samples of the aquifer's noises,
 * none of which depend on what was computed before. So a status computed early is the
 * one vanilla computes, and {@code aquiferCache} holds vanilla's value for every entry.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.Aquifer$NoiseBasedAquifer")
abstract class NoiseBasedAquiferMixin {
    @Shadow @Final private PositionalRandomFactory positionalRandomFactory;
    @Shadow @Final private Aquifer.FluidStatus[] aquiferCache;
    @Shadow @Final private long[] aquiferLocationCache;
    @Shadow @Final private Aquifer.FluidPicker globalFluidPicker;
    @Shadow private boolean shouldScheduleFluidUpdate;
    @Shadow @Final private int skipSamplingAboveY;
    @Shadow @Final private int minGridX;
    @Shadow @Final private int minGridY;
    @Shadow @Final private int minGridZ;
    @Shadow @Final private int gridSizeX;
    @Shadow @Final private int gridSizeZ;

    @Shadow
    private Aquifer.FluidStatus getAquiferStatus(final int index) {
        throw new AssertionError();
    }

    @Shadow
    private double calculatePressure(
        final int blockX,
        final int blockY,
        final int blockZ,
        final MutableDouble barrierNoiseValue,
        final Aquifer.FluidStatus statusClosest1,
        final Aquifer.FluidStatus statusClosest2
    ) {
        throw new AssertionError();
    }

    /** No other mod's mixin handler on this class: computeSubstance may be answered here. */
    @Unique private static final boolean terrium$alone = LoadConflicts.alone(Aquifer.NoiseBasedAquifer.class);

    @Unique private int terrium$colX;
    @Unique private int terrium$colZ;
    @Unique private int terrium$yAnchor;
    @Unique private boolean terrium$valid;
    @Unique private final int[] terrium$index = new int[12];
    /** Per candidate k: {@code (horizontalDistanceSqr << 4) | (11 - k)}. */
    @Unique private final int[] terrium$base = new int[12];
    @Unique private final int[] terrium$cellY = new int[12];
    /** 0 = not checked yet, 1 = inline Xoroshiro cell locations, 2 = vanilla random. */
    @Unique private int terrium$rngMode;
    @Unique private long terrium$seedLo;
    @Unique private long terrium$seedHi;
    @Unique private final MutableDouble terrium$barrierNoiseValue = new MutableDouble(Double.NaN);

    /** Last global-picker status seen, and whether its fluid type is lava (identity memo). */
    @Unique private Aquifer.@Nullable FluidStatus terrium$lavaStatus;
    @Unique private boolean terrium$lavaType;
    /** Last closest-cell status seen, and whether its fluid type is water (identity memo). */
    @Unique private Aquifer.@Nullable FluidStatus terrium$waterStatus;
    @Unique private boolean terrium$waterType;

    /** Marks a box whose 12 candidate statuses are not all equal. Never returned or stored elsewhere. */
    @Unique private static final Aquifer.FluidStatus MIXED = new Aquifer.FluidStatus(Integer.MIN_VALUE, Blocks.AIR.defaultBlockState());
    /**
     * Per box index (see computeSubstance): null = not proven yet, {@link #MIXED}, or the status all
     * 12 candidates share. Same size and lifetime as {@code aquiferCache}.
     */
    @Unique private Aquifer.FluidStatus @Nullable [] terrium$boxStatus;

    /**
     * The status shared by the 12 candidates in {@code terrium$index}, or {@link #MIXED}. Statuses
     * already in {@code aquiferCache} are compared first, so a box they already show to be mixed costs
     * no new status; the others come from vanilla's getAquiferStatus, which caches them as vanilla
     * would, and the proof stops at the first unequal one.
     */
    @Unique
    private Aquifer.FluidStatus terrium$proveBox(final int blockX, final int blockZ, final int xAnchor, final int yAnchor, final int zAnchor) {
        if (!this.terrium$valid || blockX != this.terrium$colX || blockZ != this.terrium$colZ || yAnchor != this.terrium$yAnchor) {
            this.terrium$fillCandidates(blockX, blockZ, xAnchor, yAnchor, zAnchor);
        }

        final int[] indices = this.terrium$index;
        final Aquifer.FluidStatus[] statuses = this.aquiferCache;
        Aquifer.FluidStatus first = null;
        for (int k = 0; k < 12; k++) {
            Aquifer.FluidStatus status = statuses[indices[k]];
            if (status != null) {
                if (first == null) {
                    first = status;
                } else if (!first.equals(status)) {
                    return MIXED;
                }
            }
        }

        for (int k = 0; k < 12; k++) {
            if (statuses[indices[k]] == null) {
                Aquifer.FluidStatus status = this.getAquiferStatus(indices[k]);
                if (first == null) {
                    first = status;
                } else if (!first.equals(status)) {
                    return MIXED;
                }
            }
        }

        return first;
    }

    @Unique
    private void terrium$fillCandidates(final int blockX, final int blockZ, final int xAnchor, final int yAnchor, final int zAnchor) {
        final long[] locations = this.aquiferLocationCache;
        final int[] indices = this.terrium$index;
        final int[] base = this.terrium$base;
        final int[] cellY = this.terrium$cellY;
        int rngMode = this.terrium$rngMode;
        if (rngMode == 0) {
            if (AquiferRandom.supports(this.positionalRandomFactory)) {
                this.terrium$seedLo = AquiferRandom.seedLo(this.positionalRandomFactory);
                this.terrium$seedHi = AquiferRandom.seedHi(this.positionalRandomFactory);
                rngMode = 1;
            } else {
                rngMode = 2;
            }

            this.terrium$rngMode = rngMode;
        }

        int k = 0;

        for (int x1 = 0; x1 <= 1; x1++) {
            for (int y1 = -1; y1 <= 1; y1++) {
                for (int z1 = 0; z1 <= 1; z1++) {
                    int spacedGridX = xAnchor + x1;
                    int spacedGridY = yAnchor + y1;
                    int spacedGridZ = zAnchor + z1;
                    int index = ((spacedGridY - this.minGridY) * this.gridSizeZ + (spacedGridZ - this.minGridZ)) * this.gridSizeX
                        + (spacedGridX - this.minGridX);
                    long location = locations[index];
                    if (location == Long.MAX_VALUE && rngMode == 1) {
                        location = AquiferRandom.location(this.terrium$seedLo, this.terrium$seedHi, spacedGridX, spacedGridY, spacedGridZ);
                        locations[index] = location;
                    } else if (location == Long.MAX_VALUE) {
                        RandomSource random = this.positionalRandomFactory.at(spacedGridX, spacedGridY, spacedGridZ);
                        location = BlockPos.asLong(
                            (spacedGridX << 4) + random.nextInt(10), spacedGridY * 12 + random.nextInt(9), (spacedGridZ << 4) + random.nextInt(10)
                        );
                        locations[index] = location;
                    }

                    int dx = BlockPos.getX(location) - blockX;
                    int dz = BlockPos.getZ(location) - blockZ;
                    indices[k] = index;
                    base[k] = (dx * dx + dz * dz) << 4 | (11 - k);
                    cellY[k] = BlockPos.getY(location);
                    k++;
                }
            }
        }

        this.terrium$colX = blockX;
        this.terrium$colZ = blockZ;
        this.terrium$yAnchor = yAnchor;
        this.terrium$valid = true;
    }

    /**
     * {@code computeSubstance} answered by {@link #terrium$computeSubstance}. A HEAD inject that
     * cancels, not an overwrite, so vanilla's body stays in place for other mods' hooks; it cancels
     * only when no other mod has a mixin handler on this class, and otherwise vanilla's body runs
     * with theirs, as it does without this mod. The handler stays small so that the callback object
     * does not escape.
     */
    @Inject(method = "computeSubstance", at = @At("HEAD"), cancellable = true)
    private void terrium$computeSubstanceHead(final int blockX, final int blockY, final int blockZ, final double density,
            final CallbackInfoReturnable<@Nullable BlockState> cir) {
        if (terrium$alone) {
            cir.setReturnValue(this.terrium$computeSubstance(blockX, blockY, blockZ, density));
        }
    }

    /** Per-column candidate cache and uniform-box answers for the nearest-aquifer search; output identical to vanilla's body. */
    @Unique
    private @Nullable BlockState terrium$computeSubstance(final int blockX, final int blockY, final int blockZ, final double density) {
        if (density > 0.0) {
            this.shouldScheduleFluidUpdate = false;
            return null;
        }

        Aquifer.FluidStatus globalFluid = this.globalFluidPicker.computeFluid(blockX, blockY, blockZ);
        if (blockY > this.skipSamplingAboveY) {
            this.shouldScheduleFluidUpdate = false;
            return globalFluid.at(blockY);
        }

        // globalFluid.at(blockY).is(LAVA) == (blockY < fluidLevel && fluidType is lava): at() is
        // "blockY < fluidLevel ? fluidType : AIR" and AIR is never lava. The type flag is memoised
        // per aquifer by status identity (a record's fields are final, a state's block never
        // changes) and recomputed for any other object. Inline: this body is too big for C2
        // to inline small helpers.
        if (globalFluid != this.terrium$lavaStatus) {
            this.terrium$lavaType = globalFluid.fluidType().is(Blocks.LAVA);
            this.terrium$lavaStatus = globalFluid;
        }

        if (this.terrium$lavaType && blockY < globalFluid.fluidLevel()) {
            this.shouldScheduleFluidUpdate = false;
            return SharedConstants.DEBUG_DISABLE_FLUID_GENERATION ? Blocks.AIR.defaultBlockState() : Blocks.LAVA.defaultBlockState();
        }

        int xAnchor = (blockX + -5) >> 4;
        int yAnchor = Math.floorDiv(blockY + 1, 12);
        int zAnchor = (blockZ + -5) >> 4;

        // The 12 candidate indices are box + x1 + gridSizeX * (z1 + gridSizeZ * y1), so the box index
        // (the index of candidate (0, 0, 0)) names the candidate set exactly.
        int box = ((yAnchor - this.minGridY) * this.gridSizeZ + (zAnchor - this.minGridZ)) * this.gridSizeX + (xAnchor - this.minGridX);
        Aquifer.FluidStatus[] boxStatus = this.terrium$boxStatus;
        if (boxStatus == null) {
            boxStatus = new Aquifer.FluidStatus[this.aquiferCache.length];
            this.terrium$boxStatus = boxStatus;
        }

        Aquifer.FluidStatus uniform = boxStatus[box];
        if (uniform == null) {
            uniform = this.terrium$proveBox(blockX, blockZ, xAnchor, yAnchor, zAnchor);
            boxStatus[box] = uniform;
        }

        if (uniform != MIXED) {
            // closestStatus1.at(blockY).is(WATER), memoised like the lava test above.
            if (uniform != this.terrium$waterStatus) {
                this.terrium$waterType = uniform.fluidType().is(Blocks.WATER);
                this.terrium$waterStatus = uniform;
            }

            boolean answered = !this.terrium$waterType || blockY >= uniform.fluidLevel();
            if (!answered) {
                // Vanilla's water-over-lava test, on the global picker one block down: only a hit can
                // set the flag (and only when gap12 < 25, which needs the search); a miss gives the
                // answer below whatever the gap. The picker is a pure function of the position.
                Aquifer.FluidStatus below = this.globalFluidPicker.computeFluid(blockX, blockY - 1, blockZ);
                if (below != this.terrium$lavaStatus) {
                    this.terrium$lavaType = below.fluidType().is(Blocks.LAVA);
                    this.terrium$lavaStatus = below;
                }

                answered = !this.terrium$lavaType || blockY - 1 >= below.fluidLevel();
            }

            if (answered) {
                this.shouldScheduleFluidUpdate = false;
                return SharedConstants.DEBUG_DISABLE_FLUID_GENERATION ? Blocks.AIR.defaultBlockState() : uniform.at(blockY);
            }
        }

        return this.terrium$nearestSubstance(blockX, blockY, blockZ, density, xAnchor, yAnchor, zAnchor);
    }

    /** The nearest-four search of {@code computeSubstance}, past its early returns and the uniform-box answer. */
    @Unique
    private @Nullable BlockState terrium$nearestSubstance(final int blockX, final int blockY, final int blockZ, final double density,
            final int xAnchor, final int yAnchor, final int zAnchor) {
        if (!this.terrium$valid || blockX != this.terrium$colX || blockZ != this.terrium$colZ || yAnchor != this.terrium$yAnchor) {
            this.terrium$fillCandidates(blockX, blockZ, xAnchor, yAnchor, zAnchor);
        }

        // Nearest four of the 12 candidates. Key = distanceSqr << 4 | (11 - k), so ascending
        // key order is ascending distance with the later candidate first on ties: exactly
        // the order vanilla's ">=" insertion cascade produces. Distances stay below 2^12
        // (|dx|,|dz| <= 20, |dy| <= 22), so keys never overflow. The four smallest keys
        // are kept sorted with min/max only (no data-dependent branches).
        final int[] base = this.terrium$base;
        final int[] cellY = this.terrium$cellY;
        int k1 = Integer.MAX_VALUE;
        int k2 = Integer.MAX_VALUE;
        int k3 = Integer.MAX_VALUE;
        int k4 = Integer.MAX_VALUE;

        for (int k = 0; k < 12; k++) {
            int dy = cellY[k] - blockY;
            int key = base[k] + (dy * dy << 4);
            int t = Math.min(k1, key);
            key = Math.max(k1, key);
            k1 = t;
            t = Math.min(k2, key);
            key = Math.max(k2, key);
            k2 = t;
            t = Math.min(k3, key);
            key = Math.max(k3, key);
            k3 = t;
            k4 = Math.min(k4, key);
        }

        final int[] indices = this.terrium$index;
        int distanceSqr1 = k1 >> 4;
        int distanceSqr2 = k2 >> 4;
        int distanceSqr3 = k3 >> 4;
        int distanceSqr4 = k4 >> 4;
        int closestIndex1 = indices[11 - (k1 & 15)];
        int closestIndex2 = indices[11 - (k2 & 15)];
        int closestIndex3 = indices[11 - (k3 & 15)];
        int closestIndex4 = indices[11 - (k4 & 15)];

        Aquifer.FluidStatus closestStatus1 = this.getAquiferStatus(closestIndex1);
        int gap12 = distanceSqr2 - distanceSqr1;
        BlockState fluidState = closestStatus1.at(blockY);
        BlockState actualFluidState = SharedConstants.DEBUG_DISABLE_FLUID_GENERATION ? Blocks.AIR.defaultBlockState() : fluidState;
        if (gap12 >= AquiferSim.NON_POSITIVE_GAP) {
            if (gap12 <= AquiferSim.FLOWING_MAX_GAP) {
                Aquifer.FluidStatus closestStatus2 = this.getAquiferStatus(closestIndex2);
                this.shouldScheduleFluidUpdate = !closestStatus1.equals(closestStatus2);
            } else {
                this.shouldScheduleFluidUpdate = false;
            }

            return actualFluidState;
        }

        return this.terrium$barrierSubstance(blockX, blockY, blockZ, density, closestStatus1, actualFluidState,
            distanceSqr1, distanceSqr2, distanceSqr3, distanceSqr4, closestIndex2, closestIndex3, closestIndex4);
    }

    /** The rest of {@code computeSubstance} when the two nearest cells are close (gap12 below the no-barrier gap): barriers and the flow flag. */
    @Unique
    private @Nullable BlockState terrium$barrierSubstance(final int blockX, final int blockY, final int blockZ, final double density,
            final Aquifer.FluidStatus closestStatus1, final BlockState actualFluidState, final int distanceSqr1, final int distanceSqr2,
            final int distanceSqr3, final int distanceSqr4, final int closestIndex2, final int closestIndex3, final int closestIndex4) {
        // Similarities by exact table and integer thresholds (AquiferSim): gaps are >= 0 because
        // the four keys are sorted, and below 2^12.
        final double[] sim = AquiferSim.SIM;
        int gap12 = distanceSqr2 - distanceSqr1;

        // closestStatus1.at(blockY).is(WATER), memoised like the lava test above.
        if (closestStatus1 != this.terrium$waterStatus) {
            this.terrium$waterType = closestStatus1.fluidType().is(Blocks.WATER);
            this.terrium$waterStatus = closestStatus1;
        }

        if (this.terrium$waterType && blockY < closestStatus1.fluidLevel()) {
            Aquifer.FluidStatus below = this.globalFluidPicker.computeFluid(blockX, blockY - 1, blockZ);
            if (below != this.terrium$lavaStatus) {
                this.terrium$lavaType = below.fluidType().is(Blocks.LAVA);
                this.terrium$lavaStatus = below;
            }

            if (this.terrium$lavaType && blockY - 1 < below.fluidLevel()) {
                this.shouldScheduleFluidUpdate = true;
                return actualFluidState;
            }
        }

        // One memo per aquifer, reset to NaN as vanilla's fresh one: calculatePressure only reads
        // it (NaN = not sampled yet) and sets it within this call; nothing keeps a reference.
        MutableDouble barrierNoiseValue = this.terrium$barrierNoiseValue;
        barrierNoiseValue.setValue(Double.NaN);
        Aquifer.FluidStatus closestStatus2 = this.getAquiferStatus(closestIndex2);
        double similarity12 = sim[gap12];
        double barrier12 = similarity12 * this.calculatePressure(blockX, blockY, blockZ, barrierNoiseValue, closestStatus1, closestStatus2);
        if (density + barrier12 > 0.0) {
            this.shouldScheduleFluidUpdate = false;
            return null;
        }

        Aquifer.FluidStatus closestStatus3 = this.getAquiferStatus(closestIndex3);
        int gap13 = distanceSqr3 - distanceSqr1;
        if (gap13 < AquiferSim.NON_POSITIVE_GAP) {
            double barrier13 = similarity12 * sim[gap13] * this.calculatePressure(blockX, blockY, blockZ, barrierNoiseValue, closestStatus1, closestStatus3);
            if (density + barrier13 > 0.0) {
                this.shouldScheduleFluidUpdate = false;
                return null;
            }
        }

        int gap23 = distanceSqr3 - distanceSqr2;
        if (gap23 < AquiferSim.NON_POSITIVE_GAP) {
            double barrier23 = similarity12 * sim[gap23] * this.calculatePressure(blockX, blockY, blockZ, barrierNoiseValue, closestStatus2, closestStatus3);
            if (density + barrier23 > 0.0) {
                this.shouldScheduleFluidUpdate = false;
                return null;
            }
        }

        boolean mayFlow12 = !closestStatus1.equals(closestStatus2);
        boolean mayFlow23 = gap23 <= AquiferSim.FLOWING_MAX_GAP && !closestStatus2.equals(closestStatus3);
        boolean mayFlow13 = gap13 <= AquiferSim.FLOWING_MAX_GAP && !closestStatus1.equals(closestStatus3);
        if (!mayFlow12 && !mayFlow23 && !mayFlow13) {
            this.shouldScheduleFluidUpdate = gap13 <= AquiferSim.FLOWING_MAX_GAP
                && distanceSqr4 - distanceSqr1 <= AquiferSim.FLOWING_MAX_GAP
                && !closestStatus1.equals(this.getAquiferStatus(closestIndex4));
        } else {
            this.shouldScheduleFluidUpdate = true;
        }

        return actualFluidState;
    }

    // ---------------------------------------------------------------------------------------
    // Preliminary surface level from SurfaceTiles.
    //
    // An aquifer whose surface_level passed the whitelist and whose own context has no blender
    // (decided once, in the constructor, by terrium$bindSurfaceLevel) reads floor(PSL) per quart
    // column from the RandomState's SurfaceTiles and evaluates only absent quarts, exactly as
    // vanilla does (this.surfaceLevel at (quartX << 2, 0, quartZ << 2)). Every other aquifer runs
    // vanilla's bodies. The int returned is vanilla's: a present byte is the exact floor of the
    // same pure value (SurfaceTiles class comment).
    //
    // Cache cells that skipped evaluations no longer fill. Vanilla's PSL evaluations write the
    // SamplerContext cache cells of the PSL tree's 2D cache nodes (offset, factor, continents,
    // erosion, ridges, shift_x, shift_z) as a side effect; with tiles some of those writes do
    // not happen, or happen for a smaller volume. Nobody can observe it:
    // - EdgeCache's eligibility reads the volume shape, the blender field, whether cells exist
    //   and BandState, never cell contents, and its split overwrites every reached cell with
    //   vanilla's (volume, values);
    // - sampleVolumeCached reuses a cell only for an equal volume, and returns the same floats
    //   whether it reuses or recomputes (path independence of these 2D functions);
    // - sampleValueCached (later far points, exclusion in computeSurfaceLevel) serves the memo,
    //   the buffer or a fresh computation: the same float in all three cases;
    // - BandState completes partial cells only, and 2D cells are never partial;
    // - the cell release at NoiseChunk.close closes whatever buffers exist.
    // NoiseMemo sees fewer entries (pure values keyed by exact coordinates) and the buffer pool
    // hands out buffers in another order (every reader writes before it reads).
    // ---------------------------------------------------------------------------------------

    @Shadow @Final private DensitySampler.Bound surfaceLevel;
    @Shadow @Final private Long2IntMap surfaceLevelCache;
    /** The tile store, or null: vanilla's code. Set in the constructor before maxSurfaceLevel. */
    @Unique private @Nullable SurfaceTiles terrium$tiles;
    /** The last tile this aquifer used, and its key. */
    @Unique private long terrium$tileKey = SurfaceTiles.NO_KEY;
    @Unique private byte[] terrium$tile;

    /** Aquifer.java:142, the sixth get of the constructor: decides tile mode for this aquifer. */
    @WrapOperation(
        method = "<init>",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/levelgen/densityfunction/DensitySamplerSet;get(Lnet/minecraft/world/level/levelgen/densityfunction/DensityFunction;)Lnet/minecraft/world/level/levelgen/densityfunction/DensitySampler$Bound;",
            ordinal = 5
        )
    )
    private DensitySampler.Bound terrium$bindSurfaceLevel(
        final DensitySamplerSet samplers,
        final DensityFunction function,
        final Operation<DensitySampler.Bound> original,
        @Local(argsOnly = true) final Aquifer.Config config
    ) {
        DensitySampler.Bound bound = original.call(samplers, function);
        if (function == config.surfaceLevel()) {
            this.terrium$tiles = SurfaceTiles.resolve(function, bound);
        }

        return bound;
    }

    @Unique
    private byte[] terrium$tileFor(final SurfaceTiles tiles, final long key) {
        byte[] tile = tiles.tile(key);
        this.terrium$tileKey = key;
        this.terrium$tile = tile;
        return tile;
    }

    /**
     * @author terrium
     * @reason far points read the RandomState's surface tiles; vanilla's body otherwise
     */
    // Public, as maxSurfaceLevel: an access widener may widen the target, and Mixin refuses a less visible overwrite.
    @Overwrite
    public int surfaceLevel(final int blockX, final int blockZ) {
        SurfaceTiles tiles = this.terrium$tiles;
        if (tiles == null) {
            int quantizedX = QuartPos.toBlock(QuartPos.fromBlock(blockX));
            int quantizedZ = QuartPos.toBlock(QuartPos.fromBlock(blockZ));
            return this.surfaceLevelCache
                .computeIfAbsent(ChunkPos.pack(quantizedX, quantizedZ), k -> Mth.floor(this.surfaceLevel.sampleValue(quantizedX, 0, quantizedZ)));
        }

        int quartX = QuartPos.fromBlock(blockX);
        int quartZ = QuartPos.fromBlock(blockZ);
        long key = SurfaceTiles.key(quartX, quartZ);
        byte[] tile = key == this.terrium$tileKey ? this.terrium$tile : this.terrium$tileFor(tiles, key);
        int index = SurfaceTiles.index(quartX, quartZ);
        int b = tile[index];
        return b != 0 ? SurfaceTiles.decode(b) : this.terrium$surfaceLevelMiss(tile, index, quartX, quartZ);
    }

    @Unique
    private int terrium$surfaceLevelMiss(final byte[] tile, final int index, final int quartX, final int quartZ) {
        int quantizedX = QuartPos.toBlock(quartX);
        int quantizedZ = QuartPos.toBlock(quartZ);
        int value = Mth.floor(this.surfaceLevel.sampleValue(quantizedX, 0, quantizedZ));
        tile[index] = SurfaceTiles.encode(value);
        return value;
    }

    /**
     * @author terrium
     * @reason in tile mode the window's columns come from the surface tiles and one volume of the
     *     bounding rectangle of the absent ones; vanilla's body otherwise
     */
    @Overwrite
    public int maxSurfaceLevel(final int minBlockX, final int minBlockZ, final int maxBlockX, final int maxBlockZ) {
        SurfaceTiles tiles = this.terrium$tiles;
        int minQuartX = QuartPos.fromBlock(minBlockX);
        int maxQuartX = QuartPos.fromBlock(maxBlockX);
        int minQuartZ = QuartPos.fromBlock(minBlockZ);
        int maxQuartZ = QuartPos.fromBlock(maxBlockZ);
        if (tiles != null) {
            return this.terrium$maxSurfaceLevelTiled(tiles, minQuartX, minQuartZ, maxQuartX, maxQuartZ);
        }

        DensityVolume volume = new DensityVolume(
            maxQuartX - minQuartX + 1, 1, maxQuartZ - minQuartZ + 1, QuartPos.toBlock(minQuartX), 0, QuartPos.toBlock(minQuartZ), 4, 1, 4
        );

        try (ScopedDensityBuffer buffer = this.surfaceLevel.sampleVolume(volume)) {
            int maxY = Integer.MIN_VALUE;

            for (int z = 0; z < volume.sizeZ(); z++) {
                for (int x = 0; x < volume.sizeX(); x++) {
                    int surfaceLevel = Mth.floor(buffer.get(volume.indexUnchecked(x, 0, z)));
                    this.surfaceLevelCache.put(ChunkPos.pack(volume.blockX(x), volume.blockZ(z)), surfaceLevel);
                    if (surfaceLevel > maxY) {
                        maxY = surfaceLevel;
                    }
                }
            }

            return maxY;
        }
    }

    /**
     * The maximum of floor(PSL) over the quart window, exactly vanilla's: present columns are
     * decoded from the tiles; the absent ones are evaluated by one volume over their bounding
     * rectangle (the same step-4 lattice at y = 0 as vanilla's window volume, so the same floats)
     * and stored. Present columns inside the rectangle are evaluated again and give the same value.
     */
    @Unique
    private int terrium$maxSurfaceLevelTiled(final SurfaceTiles tiles, final int minQuartX, final int minQuartZ, final int maxQuartX, final int maxQuartZ) {
        int maxY = Integer.MIN_VALUE;
        int absentMinX = Integer.MAX_VALUE;
        int absentMaxX = Integer.MIN_VALUE;
        int absentMinZ = Integer.MAX_VALUE;
        int absentMaxZ = Integer.MIN_VALUE;

        for (int quartZ = minQuartZ; quartZ <= maxQuartZ; quartZ++) {
            for (int quartX = minQuartX; quartX <= maxQuartX; quartX++) {
                long key = SurfaceTiles.key(quartX, quartZ);
                byte[] tile = key == this.terrium$tileKey ? this.terrium$tile : this.terrium$tileFor(tiles, key);
                int b = tile[SurfaceTiles.index(quartX, quartZ)];
                if (b != 0) {
                    int surfaceLevel = SurfaceTiles.decode(b);
                    if (surfaceLevel > maxY) {
                        maxY = surfaceLevel;
                    }
                } else {
                    absentMinX = Math.min(absentMinX, quartX);
                    absentMaxX = Math.max(absentMaxX, quartX);
                    absentMinZ = Math.min(absentMinZ, quartZ);
                    absentMaxZ = Math.max(absentMaxZ, quartZ);
                }
            }
        }

        if (absentMinX > absentMaxX) {
            return maxY;
        }

        DensityVolume volume = new DensityVolume(
            absentMaxX - absentMinX + 1,
            1,
            absentMaxZ - absentMinZ + 1,
            QuartPos.toBlock(absentMinX),
            0,
            QuartPos.toBlock(absentMinZ),
            4,
            1,
            4
        );

        try (ScopedDensityBuffer buffer = this.surfaceLevel.sampleVolume(volume)) {
            for (int z = 0; z < volume.sizeZ(); z++) {
                int quartZ = absentMinZ + z;

                for (int x = 0; x < volume.sizeX(); x++) {
                    int quartX = absentMinX + x;
                    int surfaceLevel = Mth.floor(buffer.get(volume.indexUnchecked(x, 0, z)));
                    long key = SurfaceTiles.key(quartX, quartZ);
                    byte[] tile = key == this.terrium$tileKey ? this.terrium$tile : this.terrium$tileFor(tiles, key);
                    tile[SurfaceTiles.index(quartX, quartZ)] = SurfaceTiles.encode(surfaceLevel);
                    if (surfaceLevel > maxY) {
                        maxY = surfaceLevel;
                    }
                }
            }
        }

        return maxY;
    }
}
