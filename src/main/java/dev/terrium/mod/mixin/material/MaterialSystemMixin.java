package dev.terrium.mod.mixin.material;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import dev.terrium.mod.chunk.AirLikeFloor;
import dev.terrium.mod.chunk.TerrainBuffer;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.BlockColumn;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.MaterialSystem;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import org.jspecify.annotations.Nullable;
import dev.terrium.mod.material.BandMemo;
import dev.terrium.mod.material.DirectColumns;
import dev.terrium.mod.material.Horizon;
import dev.terrium.mod.material.RuleMasks;
import dev.terrium.mod.material.MarkLog;
import dev.terrium.mod.material.PrefillPool;
import dev.terrium.mod.material.SurfaceColumns;
import dev.terrium.mod.material.SurfacePass;
import dev.terrium.mod.material.ZoomBiomeGetter;
import net.minecraft.world.level.levelgen.synth.Noise;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Faster {@link MaterialSystem#buildSurface}: same algorithm and the same rule
 * evaluation order as vanilla, with each column walked on the terrain
 * {@link TerrainBuffer} defers, or on a column snapshot with lock-free section
 * writes ({@link DirectColumns}). Anything unusual (not a plain
 * {@code ProtoChunk}, light already initialised, a heightmap the write would
 * have to prime, an upgrade height accessor) runs the vanilla code path instead.
 *
 * <p>How much of it runs is {@link SurfacePass#MODE}. With no other mod's mixin on the class, its
 * rule context or its {@code BlockColumn} ({@link SurfacePass#WHOLE}) a HEAD inject runs the
 * replacement in place of vanilla's body. With other mods' handlers outside vanilla's per-block walk
 * ({@link SurfacePass#COLUMNS}) vanilla's body runs with them, and {@link #terrium$columns} walks
 * each column with the snapshot and lock-free writes where vanilla's walk begins. Otherwise
 * vanilla's body runs alone. {@code getBand}'s replacement is a HEAD inject that cancels only
 * while {@link SurfacePass#BAND}. Vanilla's bodies stay in place, so other mods' injectors apply
 * to them.
 */
@Mixin(MaterialSystem.class)
public abstract class MaterialSystemMixin {

    @Shadow @Final private BlockState[] clayBands;
    @Shadow @Final private Noise clayBandsOffsetNoise;

    @Shadow
    private void erodedBadlandsExtension(
        final BlockColumn column, final int blockX, final int blockZ, final int height, final LevelHeightAccessor protoChunk
    ) {
        throw new AssertionError();
    }

    @Shadow
    private void frozenOceanExtension(
        final int minSurfaceLevel,
        final Biome surfaceBiome,
        final BlockColumn column,
        final BlockPos.MutableBlockPos blockPos,
        final int blockX,
        final int blockZ,
        final int height
    ) {
        throw new AssertionError();
    }

    @Shadow
    private static int getSurfaceGradientX(final ChunkAccess protoChunk, final int x, final int z) {
        throw new AssertionError();
    }

    @Shadow
    private static int getSurfaceGradientZ(final ChunkAccess protoChunk, final int x, final int z) {
        throw new AssertionError();
    }

    @Shadow
    private boolean isStone(final BlockState state) {
        throw new AssertionError();
    }

    /**
     * Runs {@link #terrium$buildSurface} in place of vanilla's body when no other mod's mixin is
     * on the class, its rule context or its {@code BlockColumn} ({@link SurfacePass#WHOLE});
     * otherwise vanilla's body runs. The rule evaluators this mod compiles take their prefill buffers from a
     * {@link PrefillPool} scope held for exactly this call.
     */
    @Inject(method = "buildSurface", at = @At("HEAD"), cancellable = true)
    private void terrium$fastSurface(
        final RandomState randomState,
        final BiomeManager biomeManager,
        final WorldGenerationContext generationContext,
        final ChunkAccess protoChunk,
        final NoiseChunk noiseChunk,
        final MaterialRule ruleSource,
        final @Nullable Set<Holder<Biome>> possibleBiomes,
        final CallbackInfo ci
    ) {
        if (SurfacePass.MODE == SurfacePass.WHOLE) {
            PrefillPool.begin();
            this.terrium$buildSurface(randomState, biomeManager, generationContext, protoChunk, noiseChunk, ruleSource, possibleBiomes);
            PrefillPool.end();
            ci.cancel();
        }
    }

    /**
     * Vanilla's {@code buildSurface} with the column snapshot and lock-free writes; output
     * identical to vanilla. The rule context's biome getter is a {@link ZoomBiomeGetter} where
     * one applies: the same lookup as {@code biomeManager::getBiome}, plus the corner grid that
     * lets biome conditions rule out whole quart cells.
     */
    @Unique
    private void terrium$buildSurface(
        final RandomState randomState,
        final BiomeManager biomeManager,
        final WorldGenerationContext generationContext,
        final ChunkAccess protoChunk,
        final NoiseChunk noiseChunk,
        final MaterialRule ruleSource,
        final @Nullable Set<Holder<Biome>> possibleBiomes
    ) {
        TerrainBuffer buffer = TerrainBuffer.pending(protoChunk);
        Heightmap[] bufferHeightmaps = null;
        int[] bufferSlots = null;
        if (buffer != null) {
            bufferHeightmaps = DirectColumns.writeHeightmaps(protoChunk, protoChunk.getHeightAccessorForGeneration());
            bufferSlots = bufferHeightmaps != null ? terrium$predicateSlots(buffer, protoChunk, bufferHeightmaps.length) : null;
            if (bufferSlots == null) {
                buffer.materialize();
                buffer = null;
            }
        }

        final BlockPos.MutableBlockPos columnPos = new BlockPos.MutableBlockPos();
        final ChunkPos chunkPos = protoChunk.getPos();
        int minBlockX = chunkPos.getMinBlockX();
        int minBlockZ = chunkPos.getMinBlockZ();
        LevelHeightAccessor heightAccessor = protoChunk.getHeightAccessorForGeneration();
        final int minY = heightAccessor.getMinY();
        final int maxY = heightAccessor.getMaxY();
        BlockColumn column = new BlockColumn() {
            @Override
            public BlockState getBlock(final int blockY) {
                return protoChunk.getBlockState(columnPos.setY(blockY));
            }

            @Override
            public void setBlock(final int blockY, final BlockState state) {
                if (blockY >= minY && blockY <= maxY) {
                    protoChunk.setBlockState(columnPos.setY(blockY), state);
                    if (!state.getFluidState().isEmpty()) {
                        protoChunk.markPosForPostProcessing(columnPos);
                    }
                }
            }

            @Override
            public String toString() {
                return "ChunkBlockColumn " + chunkPos;
            }
        };
        int highestFilledSectionIndex = buffer != null ? buffer.highestFilledSectionIndex() : protoChunk.getHighestFilledSectionIndex();
        int maxBlockY = protoChunk.getSectionYFromSectionIndex(highestFilledSectionIndex) * 16 + 15;
        DensityVolume fullVolume = noiseChunk.volume();
        DensityVolume narrowedVolume = new DensityVolume(
            fullVolume.sizeX(),
            Math.max(maxBlockY - fullVolume.minBlockY() + 1, 1),
            fullVolume.sizeZ(),
            fullVolume.minBlockX(),
            fullVolume.minBlockY(),
            fullVolume.minBlockZ()
        );
        ZoomBiomeGetter zoomGetter = ZoomBiomeGetter.create(biomeManager, narrowedVolume);
        Function<BlockPos, Holder<Biome>> biomeGetter = zoomGetter != null ? zoomGetter : biomeManager::getBiome;
        MaterialRuleContext context = new MaterialRuleContext(
            (MaterialSystem)(Object)this, randomState, narrowedVolume, noiseChunk.cachingSamplers(), biomeGetter, generationContext, possibleBiomes
        );
        RuleEvaluator rule = ruleSource.compile(context);
        BlockPos.MutableBlockPos blockPos = new BlockPos.MutableBlockPos();
        if (buffer != null) {
            this.terrium$buildSurfaceBuffered(buffer, bufferHeightmaps, bufferSlots, biomeManager, protoChunk, context, rule, minY, maxY);
            return;
        }

        this.terrium$buildSurfaceDirect(biomeManager, protoChunk, heightAccessor, column, columnPos, blockPos, context, rule, minBlockX, minBlockZ, minY, maxY);
    }

    /**
     * The main loop of {@link #terrium$buildSurface} for a chunk whose blocks are in its
     * sections, in vanilla's order: with the column snapshot and lock-free writes when
     * {@link DirectColumns#writeHeightmaps} accepts the chunk, else with vanilla's reads and
     * writes through {@code column} ({@link #terrium$walkVanilla}).
     */
    @Unique
    private void terrium$buildSurfaceDirect(
        final BiomeManager biomeManager,
        final ChunkAccess protoChunk,
        final LevelHeightAccessor heightAccessor,
        final BlockColumn column,
        final BlockPos.MutableBlockPos columnPos,
        final BlockPos.MutableBlockPos blockPos,
        final MaterialRuleContext context,
        final RuleEvaluator rule,
        final int minBlockX,
        final int minBlockZ,
        final int minY,
        final int maxY
    ) {
        // Fast path setup: all decided once, before any write of this call.
        Heightmap[] writeHeightmaps = DirectColumns.writeHeightmaps(protoChunk, heightAccessor);
        final DirectColumns direct = writeHeightmaps != null ? new DirectColumns(protoChunk, writeHeightmaps) : null;

        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int blockX = minBlockX + x;
                int blockZ = minBlockZ + z;
                int startingHeight = protoChunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, x, z) + 1;
                columnPos.setX(blockX).setZ(blockZ);
                Holder<Biome> surfaceBiome = biomeManager.getBiome(blockPos.set(blockX, startingHeight, blockZ));
                if (surfaceBiome.is(Biomes.ERODED_BADLANDS)) {
                    this.erodedBadlandsExtension(column, blockX, blockZ, startingHeight, protoChunk);
                }

                int height = protoChunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, x, z) + 1;
                int gradientX = getSurfaceGradientX(protoChunk, x, z);
                int gradientZ = getSurfaceGradientZ(protoChunk, x, z);
                context.updateXZ(blockX, blockZ, gradientX, gradientZ);
                int endY = protoChunk.getMinY();

                if (direct != null) {
                    direct.walk(protoChunk, context, rule, columnPos, x, z, blockX, blockZ, height, endY, minY, maxY);
                } else {
                    this.terrium$walkVanilla(column, context, rule, blockX, blockZ, height, endY, minY, maxY);
                }

                if (surfaceBiome.is(Biomes.FROZEN_OCEAN) || surfaceBiome.is(Biomes.DEEP_FROZEN_OCEAN)) {
                    this.frozenOceanExtension(context.getMinSurfaceLevel(), surfaceBiome.value(), column, blockPos, blockX, blockZ, startingHeight);
                }
            }
        }
    }

    /**
     * The column walk of vanilla's {@code buildSurface} body under {@link SurfacePass#COLUMNS}:
     * at {@code endY = protoChunk.getMinY()}, where vanilla's walk of the column begins, walks the
     * column with {@link DirectColumns#walk} and returns {@code height + 1} as {@code endY}, so
     * vanilla's {@code for (y = height; y >= endY; y--)} has no block left. Everything around the
     * walk is vanilla's body, so other mods' handlers there run as they do without this mod (their
     * handlers in the walk, or reading its locals, make the pass {@link SurfacePass#VANILLA}). The walk makes the
     * same {@code updateY} and {@code tryApply} calls as vanilla's, in order; only its block reads
     * and writes take the snapshot and the lock-free path. Whether that path applies is decided
     * at the first column, (0, 0), before this walk's first write; where it does not, and in any
     * other pass, vanilla's walk runs.
     */
    @WrapOperation(method = "buildSurface", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/ChunkAccess;getMinY()I"))
    private int terrium$columns(
        final ChunkAccess protoChunk,
        final Operation<Integer> original,
        @Local(name = "heightAccessor") final LevelHeightAccessor heightAccessor,
        @Local(name = "columnPos") final BlockPos.MutableBlockPos columnPos,
        @Local(name = "context") final MaterialRuleContext context,
        @Local(name = "rule") final RuleEvaluator rule,
        @Local(name = "minY") final int minY,
        @Local(name = "maxY") final int maxY,
        @Local(name = "x") final int x,
        @Local(name = "z") final int z,
        @Local(name = "blockX") final int blockX,
        @Local(name = "blockZ") final int blockZ,
        @Local(name = "height") final int height,
        @Share("terrium$direct") final LocalRef<DirectColumns> direct
    ) {
        int endY = original.call(protoChunk);
        if (SurfacePass.MODE != SurfacePass.COLUMNS) {
            return endY;
        }
        if (x == 0 && z == 0) {
            Heightmap[] heightmaps = DirectColumns.writeHeightmaps(protoChunk, heightAccessor);
            direct.set(heightmaps != null ? new DirectColumns(protoChunk, heightmaps) : null);
        }
        DirectColumns columns = direct.get();
        if (columns == null) {
            return endY;
        }
        columns.walk(protoChunk, context, rule, columnPos, x, z, blockX, blockZ, height, endY, minY, maxY);
        return height + 1;
    }

    /**
     * Vanilla's walk down one column of {@code buildSurface}, from {@code height} to
     * {@code endY}: every read and write through {@code column}, as vanilla makes them.
     */
    @Unique
    private void terrium$walkVanilla(
        final BlockColumn column,
        final MaterialRuleContext context,
        final RuleEvaluator rule,
        final int blockX,
        final int blockZ,
        final int height,
        final int endY,
        final int minY,
        final int maxY
    ) {
        int stoneAboveDepth = 0;
        int waterHeight = Integer.MIN_VALUE;
        int nextCeilingStoneY = Integer.MAX_VALUE;
        for (int y = height; y >= endY; y--) {
            BlockState old = column.getBlock(y);
            if (old.isAir()) {
                stoneAboveDepth = 0;
                waterHeight = Integer.MIN_VALUE;
            } else if (!old.getFluidState().isEmpty()) {
                if (waterHeight == Integer.MIN_VALUE) {
                    waterHeight = y + 1;
                }
            } else {
                if (nextCeilingStoneY >= y) {
                    nextCeilingStoneY = DimensionType.WAY_BELOW_MIN_Y;

                    for (int lookaheadY = y - 1; lookaheadY >= endY - 1; lookaheadY--) {
                        BlockState nextState = column.getBlock(lookaheadY);
                        if (!this.isStone(nextState)) {
                            nextCeilingStoneY = lookaheadY + 1;
                            break;
                        }
                    }
                }

                stoneAboveDepth++;
                int stoneBelowDepth = y - nextCeilingStoneY + 1;
                context.updateY(stoneAboveDepth, stoneBelowDepth, waterHeight, y);
                if (y >= minY && y <= maxY) {
                    BlockState state = rule.tryApply(blockX, y, blockZ);
                    if (state != null) {
                        column.setBlock(y, state);
                    }
                }
            }
        }
    }

    /**
     * The main loop of {@link #buildSurface} for a chunk whose blocks are still in its
     * {@link TerrainBuffer}: every read ({@code ProtoChunk.getBlockState}) and write
     * ({@code ProtoChunk.setBlockState} and its heightmap updates) goes to the buffer,
     * in vanilla's order. The extensions get a buffer-backed column.
     */
    @Unique
    private void terrium$buildSurfaceBuffered(
        final TerrainBuffer buffer,
        final Heightmap[] heightmaps,
        final int[] slots,
        final BiomeManager biomeManager,
        final ChunkAccess protoChunk,
        final MaterialRuleContext context,
        final RuleEvaluator rule,
        final int minY,
        final int maxY
    ) {
        final ChunkPos chunkPos = protoChunk.getPos();
        final int minBlockX = chunkPos.getMinBlockX();
        final int minBlockZ = chunkPos.getMinBlockZ();
        final BlockPos.MutableBlockPos columnPos = new BlockPos.MutableBlockPos();
        final BlockPos.MutableBlockPos blockPos = new BlockPos.MutableBlockPos();
        final int[] local = new int[2];
        // Per-column stored height (firstAvailable) of each heightmap, or null when a heightmap
        // is not this chunk's (updateHeightmap's slow path). Every write of this pass goes through
        // terrium$bufferedSetBlock with this array, which re-reads after each update that changed it.
        final int[] firstAvailable = terrium$cachedHeightmaps(heightmaps, protoChunk);
        // Columns run z-outer / x-inner (memory order of the buffer); marks are replayed in
        // vanilla's x-outer order at the end.
        final MarkLog marks = new MarkLog();
        BlockColumn column = new BlockColumn() {
            @Override
            public BlockState getBlock(final int blockY) {
                return buffer.stateAt(local[0], blockY, local[1]);
            }

            @Override
            public void setBlock(final int blockY, final BlockState state) {
                if (blockY >= minY && blockY <= maxY) {
                    terrium$bufferedSetBlock(buffer, heightmaps, slots, firstAvailable, protoChunk, columnPos, local[0], blockY, local[1], state, marks);
                }
            }

            @Override
            public String toString() {
                return "ChunkBlockColumn " + chunkPos;
            }
        };

        SurfaceColumns s = new SurfaceColumns(
            buffer, heightmaps, slots, biomeManager, protoChunk, context, rule, minY, maxY, minBlockX, minBlockZ, columnPos, blockPos, local, firstAvailable, marks
        );
        s.column = column;
        // Warm-up calls (see terrium$column and SeqRule.tryApply): each takes its rare branch and
        // returns before reading or writing any state, so C2 sees both sides of those branches
        // every chunk and compiles them as branches instead of unstable_if traps.
        this.terrium$column(s, -1, 0);
        if (rule instanceof RuleMasks.SeqRule seq) {
            seq.tryApply(0, RuleMasks.SeqRule.SENTINEL_Y, 0);
        }

        // z-outer / x-inner: 16 consecutive columns share each line of buffer.ids. Exact while
        // no air-like state other than AIR passes OCEAN_FLOOR_WG's predicate (AirLikeFloor;
        // WORLD_SURFACE_WG's NOT_AIR passes none) and none is in the chunk when the pass starts:
        // - the only cross-column reads are the gradient stencil's WORLD_SURFACE_WG at
        //   (x+-1, z) and (x, z+-1) (clamped reads are the column's own entry, read before its
        //   writes); in both orders (x-1, z) and (x, z-1) run before (x, z) and (x+1, z),
        //   (x, z+1) after it, so every read sees the same heights;
        // - the extensions read and write only their own column (plus positional noise/random);
        //   frozenOceanExtension's getMinSurfaceLevel runs while the context is on its column;
        // - context, biome and band caches memoise by key; firstAvailable is per column;
        // - the section non-empty count ignores air-like states and is shared by the 256
        //   columns; where it is 0, a read sees AIR in place of an air-like block and an AIR
        //   write is skipped. With none in the chunk at the start, an air-like block other than
        //   AIR exists only where this pass wrote it; the pass reads its own writes only through
        //   isAir() and the heightmap predicates (the same answer for AIR, given AirLikeFloor),
        //   and writes AIR only over a non-air block (count above 0) or, in
        //   erodedBadlandsExtension, before the column's other writes;
        // - post-processing marks are replayed in vanilla's order by MarkLog.
        // Otherwise the columns run in vanilla's x-outer order.
        if (AirLikeFloor.accepted() || buffer.holdsAirLike()) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    this.terrium$column(s, x, z);
                }
            }
        } else {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    this.terrium$column(s, x, z);
                }
            }
        }

        marks.replay(protoChunk, minBlockX, minBlockZ);
    }

    /**
     * One column of {@link #terrium$buildSurfaceBuffered}, in vanilla's order: surface biome, the
     * eroded-badlands extension, the walk, the frozen-ocean extension. Columns whose biome needs
     * an extension go through {@link #terrium$rareColumn}; {@code x < 0} is the per-chunk warm-up
     * call, which takes that branch with a null biome and touches nothing.
     */
    @Unique
    private void terrium$column(final SurfaceColumns s, final int x, final int z) {
        final Holder<Biome> surfaceBiome;
        final int startingHeight;
        final boolean rare;
        if (x < 0) {
            surfaceBiome = null;
            startingHeight = 0;
            rare = true;
        } else {
            int blockX = s.minBlockX + x;
            int blockZ = s.minBlockZ + z;
            s.local[0] = x;
            s.local[1] = z;
            if (s.firstAvailable != null) {
                terrium$readFirstAvailable(s.buffer, s.heightmaps, s.firstAvailable, x, z);
            }
            startingHeight = s.protoChunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, x, z) + 1;
            s.columnPos.setX(blockX).setZ(blockZ);
            surfaceBiome = s.biomeManager.getBiome(s.blockPos.set(blockX, startingHeight, blockZ));
            // Holder.is is a key comparison: evaluating all three (non-short-circuit) is pure
            rare = surfaceBiome.is(Biomes.ERODED_BADLANDS) | surfaceBiome.is(Biomes.FROZEN_OCEAN) | surfaceBiome.is(Biomes.DEEP_FROZEN_OCEAN);
        }

        if (rare) {
            this.terrium$rareColumn(s, x, z, surfaceBiome, startingHeight);
        } else {
            terrium$walk(s, x, z);
        }
    }

    /** A column with an extension (vanilla's order), or the warm-up call ({@code surfaceBiome == null}: no-op). */
    @Unique
    private void terrium$rareColumn(final SurfaceColumns s, final int x, final int z, final @Nullable Holder<Biome> surfaceBiome, final int startingHeight) {
        if (surfaceBiome == null) {
            return;
        }

        int blockX = s.minBlockX + x;
        int blockZ = s.minBlockZ + z;
        if (surfaceBiome.is(Biomes.ERODED_BADLANDS)) {
            this.erodedBadlandsExtension(s.column, blockX, blockZ, startingHeight, s.protoChunk);
        }

        terrium$walk(s, x, z);
        if (surfaceBiome.is(Biomes.FROZEN_OCEAN) || surfaceBiome.is(Biomes.DEEP_FROZEN_OCEAN)) {
            this.frozenOceanExtension(s.context.getMinSurfaceLevel(), surfaceBiome.value(), s.column, s.blockPos, blockX, blockZ, startingHeight);
        }
    }

    /** The rule walk of column (x, z): from {@code WORLD_SURFACE_WG + 1} down to the bottom, as vanilla. */
    @Unique
    private static void terrium$walk(final SurfaceColumns s, final int x, final int z) {
        final TerrainBuffer buffer = s.buffer;
        final ChunkAccess protoChunk = s.protoChunk;
        final MaterialRuleContext context = s.context;
        final RuleEvaluator rule = s.rule;
        final int[] info = buffer.info;
        final int chunkMinY = buffer.minY;
        final int chunkMaxY = buffer.maxY;
        final int minY = s.minY;
        final int maxY = s.maxY;
        final int blockX = s.minBlockX + x;
        final int blockZ = s.minBlockZ + z;
        int height = protoChunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, x, z) + 1;
        int gradientX = getSurfaceGradientX(protoChunk, x, z);
        int gradientZ = getSurfaceGradientZ(protoChunk, x, z);
        context.updateXZ(blockX, blockZ, gradientX, gradientZ);
        int stoneAboveDepth = 0;
        int waterHeight = Integer.MIN_VALUE;
        int endY = chunkMinY;

        for (int y = height; y >= endY; y--) {
            int bits = y > chunkMaxY ? TerrainBuffer.I_IS_AIR : info[buffer.idAt(x, y, z)];
            if ((bits & TerrainBuffer.I_IS_AIR) != 0) {
                stoneAboveDepth = 0;
                waterHeight = Integer.MIN_VALUE;
            } else if ((bits & TerrainBuffer.I_HAS_FLUID) != 0) {
                if (waterHeight == Integer.MIN_VALUE) {
                    waterHeight = y + 1;
                }
            } else {
                // y is the top of a stone run (runs are processed whole below), so vanilla's
                // lookahead runs here: it finds the run's bottom.
                int bottom = DimensionType.WAY_BELOW_MIN_Y;
                for (int lookaheadY = y - 1; lookaheadY >= endY - 1; lookaheadY--) {
                    int next = lookaheadY < chunkMinY ? TerrainBuffer.I_IS_AIR : info[buffer.idAt(x, lookaheadY, z)];
                    if ((next & (TerrainBuffer.I_IS_AIR | TerrainBuffer.I_HAS_FLUID)) != 0) {
                        bottom = lookaheadY + 1;
                        break;
                    }
                }

                stoneAboveDepth = terrium$run(s, x, z, y, bottom, stoneAboveDepth, waterHeight);
                // vanilla repeats the lookahead at the run's bottom block (nextCeilingStoneY >= y
                // there) and finds the same bottom; the next block read is bottom - 1
                y = bottom;
            }
        }
    }

    /**
     * Vanilla's walk over one stone run [bottom, top] of column (x, z), top down, as a counted
     * loop: the run's blocks are stone (the lookahead just read them, and a write at y never
     * changes a block below y), so each is evaluated with stoneAboveDepth counting on and
     * stoneBelowDepth = y - bottom + 1, as vanilla's per-block path (whose repeated lookahead
     * at the bottom block returns the same bottom).
     *
     * <p>Interior skip: once the column's preliminary surface level is computed (vanilla's own
     * first getMinSurfaceLevel call has run), a Y below it where every child of the top
     * sequence that may fire is a PrelimRule ({@link RuleMasks.SeqRule#prelimOnlyTable}) has the
     * plan's constant tail as its result, with no side effect, so its updateY and evaluation
     * are skipped. Nothing reads the context between such a Y and the next real updateY (the
     * walk itself reads nothing; frozenOceanExtension's getMinSurfaceLevel is XZ-keyed), and a
     * later updateY rewrites every Y field, and its counter still advances to a fresh value, so
     * lazy caches keyed by the counter stay exact. Ore layers, gradient bands and every Y with
     * another kind of active child take the evaluator per block, in order.
     * Returns stoneAboveDepth after the run.
     */
    @Unique
    private static int terrium$run(
        final SurfaceColumns s, final int x, final int z, final int top, final int bottom, int stoneAboveDepth, final int waterHeight
    ) {
        final TerrainBuffer buffer = s.buffer;
        final MaterialRuleContext context = s.context;
        final RuleEvaluator rule = s.rule;
        final RuleMasks.SeqRule seq = s.top;
        final int minY = s.minY;
        final int maxY = s.maxY;
        final int blockX = s.minBlockX + x;
        final int blockZ = s.minBlockZ + z;
        final int baseY = seq != null ? seq.baseY() : 0;
        final int sizeY = seq != null ? seq.sizeY() : 0;
        final byte[] prelimOnly = seq != null ? seq.prelimOnlyTable() : null;
        final BlockState[] tails = seq != null ? seq.tailTable() : null;
        final Horizon horizon = s.horizon;
        // lowest Y a horizon skip may reach: the run's bottom, inside the build height
        final int lowLimit = Math.max(bottom, minY);
        // Y below which the interior skip applies: Integer.MIN_VALUE until the column's
        // preliminary surface level is known (or with no top sequence)
        int skipBelow = Integer.MIN_VALUE;
        for (int y = top; y >= bottom; y--) {
            stoneAboveDepth++;
            if (skipBelow == Integer.MIN_VALUE && seq != null && context.lastMinSurfaceLevelUpdate == context.lastUpdateXZ) {
                skipBelow = context.minSurfaceLevel;
            }
            BlockState state;
            int iy = y - baseY;
            int v = 2;
            if (y < skipBelow && iy + Integer.MIN_VALUE < sizeY + Integer.MIN_VALUE && y >= minY && y <= maxY) {
                v = prelimOnly[iy];
                if (v == 0) {
                    v = seq.classify(iy);
                }
            }
            if (v == 1) {
                state = tails[iy];
                // extend down over the skipped Ys with the same result: one run write
                int lo = y;
                while (lo > bottom && lo - 1 >= minY && lo - 1 - baseY >= 0) {
                    int j = lo - 1 - baseY;
                    int w = prelimOnly[j];
                    if (w == 0) {
                        w = seq.classify(j);
                    }
                    if (w != 1 || tails[j] != state) {
                        break;
                    }
                    lo--;
                }
                stoneAboveDepth += y - lo;
                if (state != null) {
                    terrium$bufferedSetBlockRun(s, x, y, lo, z, state);
                }
                y = lo;
                continue;
            } else {
                context.updateY(stoneAboveDepth, y - bottom + 1, waterHeight, y);
                if (y < minY || y > maxY) {
                    continue;
                }
                if (horizon != null) {
                    // horizon evaluation: every Y in [lo, y] tests the same with the same results
                    horizon.lo = lowLimit;
                    state = rule.tryApply(blockX, y, blockZ);
                    int lo = Math.min(horizon.lo, y);
                    if (lo < y) {
                        stoneAboveDepth += y - lo;
                        if (state != null) {
                            terrium$bufferedSetBlockRun(s, x, y, lo, z, state);
                        }
                        y = lo;
                        continue;
                    }
                } else {
                    state = rule.tryApply(blockX, y, blockZ);
                }
            }
            if (state != null) {
                terrium$bufferedSetBlock(buffer, s.heightmaps, s.slots, s.firstAvailable, s.protoChunk, s.columnPos, x, y, z, state, s.marks);
            }
        }
        return stoneAboveDepth;
    }

    /** A per-heightmap firstAvailable array, or null when some heightmap is not {@code chunk}'s own. */
    @Unique
    private static int @Nullable [] terrium$cachedHeightmaps(final Heightmap[] heightmaps, final ChunkAccess chunk) {
        for (Heightmap heightmap : heightmaps) {
            if (heightmap.chunk != chunk) {
                return null;
            }
        }

        return new int[heightmaps.length];
    }

    /** {@code Heightmap.getFirstAvailable(x, z)} of each heightmap, as {@code TerrainBuffer.updateHeightmap} reads it. */
    @Unique
    private static void terrium$readFirstAvailable(final TerrainBuffer buffer, final Heightmap[] heightmaps, final int[] firstAvailable, final int x, final int z) {
        final int column = x + z * 16;
        final int minY = buffer.minY;
        for (int i = 0; i < heightmaps.length; i++) {
            firstAvailable[i] = heightmaps[i].data.get(column) + minY;
        }
    }

    /** Predicate slot of each heightmap {@code ProtoChunk.setBlockState} updates, in order, or null. */
    @Unique
    private static int @Nullable [] terrium$predicateSlots(final TerrainBuffer buffer, final ChunkAccess chunk, final int count) {
        int[] slots = new int[count];
        int i = 0;
        for (Heightmap.Types type : chunk.getPersistedStatus().heightmapsAfter()) {
            if (i == count) {
                return null;
            }

            int slot = buffer.predicateSlot(type.isOpaque());
            if (slot < 0) {
                return null;
            }

            slots[i++] = slot;
        }

        return i == count ? slots : null;
    }

    /**
     * {@link #terrium$bufferedSetBlock} of {@code state} at every y from {@code top} down to {@code lo}
     * of column (x, z), in that order. When some write could reach a heightmap (no cached
     * firstAvailable, or {@code top > firstAvailable - 2} for some heightmap) or the state is
     * AIR (empty-section skip), it is literally that loop. Otherwise every write is
     * {@code y <= top <= firstAvailable - 2}, where updateHeightmap returns false with no change
     * (so firstAvailable stays current), and the writes reduce to the id stores with their
     * nonEmpty deltas, plus the fluid marks per block in order.
     */
    @Unique
    private static void terrium$bufferedSetBlockRun(final SurfaceColumns s, final int x, final int top, final int lo, final int z, final BlockState state) {
        final TerrainBuffer buffer = s.buffer;
        final int[] firstAvailable = s.firstAvailable;
        boolean slow = firstAvailable == null || state.is(Blocks.AIR);
        if (!slow) {
            for (int i = 0; i < firstAvailable.length; i++) {
                if (top > firstAvailable[i] - 2) {
                    slow = true;
                    break;
                }
            }
        }
        if (slow) {
            for (int y = top; y >= lo; y--) {
                terrium$bufferedSetBlock(buffer, s.heightmaps, s.slots, firstAvailable, s.protoChunk, s.columnPos, x, y, z, state, s.marks);
            }
            return;
        }

        final int id = buffer.idOf(state);
        final char[] ids = buffer.ids;
        final int[] info = buffer.info;
        final int[] nonEmpty = buffer.nonEmpty;
        final int newNonEmpty = info[id] & TerrainBuffer.I_NON_EMPTY;
        int index = TerrainBuffer.index(buffer.minY, x, top, z);
        for (int y = top; y >= lo; y--, index -= 256) {
            int old = ids[index];
            if (old != id) {
                ids[index] = (char)id;
                int delta = newNonEmpty - (info[old] & TerrainBuffer.I_NON_EMPTY);
                if (delta != 0) {
                    nonEmpty[index >>> 12] += delta;
                }
            }
        }

        if ((info[id] & TerrainBuffer.I_HAS_FLUID) != 0) {
            for (int y = top; y >= lo; y--) {
                s.marks.add(x, y, z);
            }
        }
    }

    /**
     * {@code BlockColumn.setBlock} (y inside the build height) for a buffered chunk:
     * {@code ProtoChunk.setBlockState}'s empty-section skip, the write, its heightmap
     * updates in order, then the post-processing mark of a fluid.
     */
    @Unique
    private static void terrium$bufferedSetBlock(
        final TerrainBuffer buffer,
        final Heightmap[] heightmaps,
        final int[] slots,
        final int @Nullable [] firstAvailable,
        final ChunkAccess chunk,
        final BlockPos.MutableBlockPos columnPos,
        final int localX,
        final int y,
        final int localZ,
        final BlockState state,
        final MarkLog marks
    ) {
        int id = buffer.idOf(state);
        if (buffer.nonEmpty[(y - buffer.minY) >> 4] == 0 && state.is(Blocks.AIR)) {
            return;
        }

        buffer.set(localX, y, localZ, id);
        if (firstAvailable == null) {
            for (int i = 0; i < heightmaps.length; i++) {
                buffer.updateHeightmap(heightmaps[i], slots[i], localX, y, localZ, id);
            }
        } else {
            // updateHeightmap returns false without a change when y <= firstAvailable - 2,
            // and firstAvailable is current: only updateHeightmap writes these columns here.
            for (int i = 0; i < heightmaps.length; i++) {
                if (y > firstAvailable[i] - 2 && buffer.updateHeightmap(heightmaps[i], slots[i], localX, y, localZ, id)) {
                    firstAvailable[i] = heightmaps[i].data.get(localX + localZ * 16) + buffer.minY;
                }
            }
        }

        if ((buffer.info[id] & TerrainBuffer.I_HAS_FLUID) != 0) {
            marks.add(localX, y, localZ);
        }
    }

    /**
     * Vanilla's {@code getBand} with the offset from {@link BandMemo}: the band offset
     * depends on (x, z) only, and a per-thread one-entry memo skips re-sampling the offset
     * noise for consecutive blocks of a column. Same formula, same result. Vanilla's body
     * runs instead when another mod's handler may be in it ({@link SurfacePass#BAND}).
     */
    @Inject(method = "getBand", at = @At("HEAD"), cancellable = true)
    private void terrium$band(final int worldX, final int y, final int worldZ, final CallbackInfoReturnable<BlockState> cir) {
        if (SurfacePass.BAND) {
            int offset = BandMemo.offset(this.clayBandsOffsetNoise, worldX, worldZ);
            cir.setReturnValue(this.clayBands[(y + offset + this.clayBands.length) % this.clayBands.length]);
        }
    }
}
