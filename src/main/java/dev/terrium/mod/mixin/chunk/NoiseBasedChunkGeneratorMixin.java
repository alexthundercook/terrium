package dev.terrium.mod.mixin.chunk;

import dev.terrium.mod.chunk.SectionWriter;
import dev.terrium.mod.chunk.TerrainBuffer;
import dev.terrium.mod.density.FusedTail;
import dev.terrium.mod.density.SkyStats;
import dev.terrium.mod.material.SurfacePass;
import dev.terrium.mod.mixin.aquifer.AquiferCapAccessor;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Tighter {@code doFill} loop with the same writes in the same order.
 *
 * <ul>
 *   <li>The column's section is looked up only when the section index changes.</li>
 *   <li>{@code defaultBlock()} is read once per chunk (it is a settings constant).</li>
 *   <li>WG heightmaps: the column is filled top-down. Once {@code update} has seen a
 *       state its heightmap counts as opaque at {@code y}, the stored height is at
 *       least {@code y + 1}, so every later (lower) {@code update} in the column hits
 *       the {@code localY <= firstAvailable - 2} early return and changes nothing.
 *       Those calls are skipped; every earlier one is made exactly as vanilla.</li>
 *   <li>Block writes go through {@link SectionWriter} (cached palette ids, direct
 *       bit-storage writes, exact counter deltas).</li>
 * </ul>
 *
 * Priority below default so other mixins that wrap calls inside doFill (the
 * harness canaries) apply on top of this body: it keeps every call they target. The sky-capped
 * fill without the buffer makes its calls from {@code terrium$fillBelowSky}.
 */
@Mixin(value = NoiseBasedChunkGenerator.class, priority = 500)
abstract class NoiseBasedChunkGeneratorMixin {
    @Shadow @Final private static BlockState AIR;
    @Shadow @Final private Holder<NoiseGeneratorSettings> settings;
    @Shadow @Final private Supplier<Aquifer.FluidPicker> globalFluidPicker;

    @Shadow
    private BlockState debugPreliminarySurfaceLevel(final NoiseChunk noiseChunk, final int posX, final int posY, final int posZ, BlockState state) {
        throw new AssertionError();
    }

    /**
     * @author terrium
     * @reason fewer section lookups and no-op heightmap updates; identical output
     */
    // Public: an access widener may widen the target, and Mixin refuses a less visible overwrite (docs/knowledge.md "Mixin rules").
    @Overwrite
    public void doFill(final NoiseChunk noiseChunk, final ChunkAccess chunk) {
        Heightmap oceanFloor = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG);
        Heightmap worldSurface = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);
        Predicate<BlockState> oceanFloorOpaque = Heightmap.Types.OCEAN_FLOOR_WG.isOpaque();
        Predicate<BlockState> worldSurfaceOpaque = Heightmap.Types.WORLD_SURFACE_WG.isOpaque();
        Aquifer aquifer = noiseChunk.aquifer();
        BlockPos.MutableBlockPos blockPos = new BlockPos.MutableBlockPos();
        DensityVolume volume = noiseChunk.volume();
        NoiseGeneratorSettings settings = this.settings.value();
        DensitySampler.Bound finalDensity = noiseChunk.cachingSamplers().get(settings.noiseRouter().finalDensity());
        BlockState defaultBlock = settings.defaultBlock();
        int sizeX = volume.sizeX();
        int sizeY = volume.sizeY();
        int sizeZ = volume.sizeZ();
        LevelChunkSection[] chunkSections = chunk.getSections();
        SectionWriter[] writers = new SectionWriter[chunkSections.length];
        // The buffer is read back by MaterialSystemMixin's buildSurface; when vanilla's body runs
        // instead (SurfacePass), the blocks go to the sections as they are written.
        TerrainBuffer buffer = SurfacePass.MODE == SurfacePass.WHOLE ? TerrainBuffer.begin(chunk) : null;
        int oceanFloorSlot = -1;
        int worldSurfaceSlot = -1;
        if (buffer != null) {
            oceanFloorSlot = buffer.predicateSlot(oceanFloorOpaque);
            worldSurfaceSlot = buffer.predicateSlot(worldSurfaceOpaque);
            if (oceanFloorSlot < 0 || worldSurfaceSlot < 0
                || sizeX > 16 || sizeZ > 16
                || sizeY > 0 && (volume.blockY(0) < chunk.getMinY() || volume.blockY(sizeY - 1) > chunk.getMaxY())
                || sizeY > 1 && volume.blockY(1) - volume.blockY(0) != 1) {
                buffer = null;
                TerrainBuffer.abandon();
            }
        }

        final int[] info = buffer != null ? buffer.info : null;
        final int oceanFloorBit = buffer != null ? TerrainBuffer.I_PRED << oceanFloorSlot : 0;
        final int worldSurfaceBit = buffer != null ? TerrainBuffer.I_PRED << worldSurfaceSlot : 0;

        // Sky cap: final_density below the cap only, or null (then the full-volume path below).
        // It is about densities and the aquifer, not about how blocks are written: it runs with
        // or without the buffer.
        ScopedDensityBuffer skyCapped = null;
        if (!SharedConstants.DEBUG_AQUIFERS && !SharedConstants.DEBUG_DISABLE_FLUID_GENERATION
            && aquifer.getClass() == Aquifer.NoiseBasedAquifer.class
            && finalDensity.sampler() instanceof FusedTail tail
            && ((AquiferCapAccessor)aquifer).terrium$globalFluidPicker() == this.globalFluidPicker.get()) {
            int floorY = (int)Math.max(Math.min((long)((AquiferCapAccessor)aquifer).terrium$skipSamplingAboveY() + 1L, Integer.MAX_VALUE), settings.seaLevel());
            skyCapped = tail.sampleBelowSky(finalDensity.context(), volume, floorY);
        }

        if (SkyStats.ON) {
            SkyStats.fill();
            if (skyCapped == null) {
                SkyStats.declined(finalDensity.sampler() instanceof FusedTail ? SkyStats.NOT_ELIGIBLE : SkyStats.NOT_FUSED);
            }
        }

        if (buffer != null || skyCapped != null) {
            // Vanilla's doFill calls chunk.getSection(chunk.getSectionIndex(blockY)) for every
            // block, column by column, top to bottom in each column. This loop keeps the call, not
            // its count or order: every section the volume spans is requested here, inside doFill,
            // top to bottom, before anything is written to it. A mixin that wraps getSection inside
            // doFill therefore still applies and sees each of those sections, as the class comment
            // requires (every call such a mixin targets is kept); it sees fewer calls. The buffered
            // path writes no section until the buffer is materialized and the sky-capped path
            // requests only the sections under the cap when it writes, so without this loop a
            // wrapper would never see the others.
            int top = sizeY > 0 ? chunk.getSectionIndex(volume.blockY(sizeY - 1)) : -1;
            int bottom = sizeY > 0 ? chunk.getSectionIndex(volume.blockY(0)) : 0;
            for (int index = top; index >= bottom; index--) {
                chunk.getSection(index);
            }
        }

        if (skyCapped != null && buffer == null) {
            this.terrium$fillBelowSky(skyCapped, chunk, aquifer, volume, defaultBlock, writers, oceanFloor, worldSurface, blockPos);
            return;
        }

        if (skyCapped != null) {
            // Every block above the cap has final_density <= 0 at or above the aquifer's cutoff and
            // the sea level: vanilla's computeSubstance returns AIR there and nothing is written.
            try (ScopedDensityBuffer densityBuffer = skyCapped) {
                final int cappedY = densityBuffer.size() / (sizeX * sizeZ);
                // Call-free solid blocks: density > 0 makes computeSubstance return null (and clear
                // shouldScheduleFluidUpdate, which is only read right after a later call), so the
                // default block is written straight into the buffer; ids start zeroed (AIR) and each
                // index is written once, so set()'s delta is info[id] & I_NON_EMPTY. No mark.
                final boolean defaultWrites = defaultBlock != AIR;
                final char[] ids = buffer.ids;
                final int[] nonEmpty = buffer.nonEmpty;
                final int bufferMinY = buffer.minY;
                int defaultId = -1;
                int defaultBits = 0;
                for (int z = 0; z < sizeZ; z++) {
                    int blockZ = volume.blockZ(z);

                    for (int x = 0; x < sizeX; x++) {
                        int blockX = volume.blockX(x);
                        int columnBase = (x + z * sizeX) * cappedY;
                        boolean oceanFloorSettled = false;
                        boolean worldSurfaceSettled = false;

                        for (int y = cappedY - 1; y >= 0; y--) {
                            int blockY = volume.blockY(y);
                            float density = densityBuffer.get(columnBase + y);
                            if (density > 0.0F) {
                                if (defaultWrites) {
                                    if (defaultId < 0) {
                                        defaultId = buffer.idOf(defaultBlock);
                                        defaultBits = info[defaultId];
                                    }

                                    int index = (blockY - bufferMinY) << 8 | z << 4 | x;
                                    ids[index] = (char)defaultId;
                                    nonEmpty[index >>> 12] += defaultBits & TerrainBuffer.I_NON_EMPTY;
                                    if (!oceanFloorSettled) {
                                        buffer.updateHeightmap(oceanFloor, oceanFloorSlot, x, blockY, z, defaultId);
                                        oceanFloorSettled = (defaultBits & oceanFloorBit) != 0;
                                    }

                                    if (!worldSurfaceSettled) {
                                        buffer.updateHeightmap(worldSurface, worldSurfaceSlot, x, blockY, z, defaultId);
                                        worldSurfaceSettled = (defaultBits & worldSurfaceBit) != 0;
                                    }
                                }

                                continue;
                            }

                            BlockState state = aquifer.computeSubstance(blockX, blockY, blockZ, density);
                            if (state == null) {
                                state = defaultBlock;
                            }

                            if (state != AIR) {
                                int id = buffer.idOf(state);
                                buffer.set(x, blockY, z, id);
                                int bits = info[id];
                                if (!oceanFloorSettled) {
                                    buffer.updateHeightmap(oceanFloor, oceanFloorSlot, x, blockY, z, id);
                                    oceanFloorSettled = (bits & oceanFloorBit) != 0;
                                }

                                if (!worldSurfaceSettled) {
                                    buffer.updateHeightmap(worldSurface, worldSurfaceSlot, x, blockY, z, id);
                                    worldSurfaceSettled = (bits & worldSurfaceBit) != 0;
                                }

                                if (aquifer.shouldScheduleFluidUpdate() && (bits & TerrainBuffer.I_HAS_FLUID) != 0) {
                                    blockPos.set(blockX, blockY, blockZ);
                                    chunk.markPosForPostProcessing(blockPos);
                                }
                            }
                        }
                    }
                }
            }

            return;
        }

        try (ScopedDensityBuffer densityBuffer = finalDensity.sampleVolume(volume)) {
            for (int z = 0; z < sizeZ; z++) {
                int blockZ = volume.blockZ(z);

                for (int x = 0; x < sizeX; x++) {
                    int blockX = volume.blockX(x);
                    int columnBase = volume.indexUnchecked(x, 0, z);
                    boolean oceanFloorSettled = false;
                    boolean worldSurfaceSettled = false;
                    int sectionIndex = Integer.MIN_VALUE;
                    LevelChunkSection section = null;
                    SectionWriter writer = null;

                    for (int y = sizeY - 1; y >= 0; y--) {
                        int blockY = volume.blockY(y);
                        if (buffer == null) {
                            int index = chunk.getSectionIndex(blockY);
                            if (index != sectionIndex) {
                                section = chunk.getSection(index);
                                sectionIndex = index;
                                writer = writers[index];
                                if (writer == null || !writer.writes(section)) {
                                    writer = new SectionWriter(section);
                                    writers[index] = writer;
                                }
                            }
                        }

                        float density = densityBuffer.get(columnBase + y);
                        BlockState state = aquifer.computeSubstance(blockX, blockY, blockZ, density);
                        if (state == null) {
                            state = defaultBlock;
                        }

                        if (SharedConstants.DEBUG_AQUIFERS) {
                            state = this.debugPreliminarySurfaceLevel(noiseChunk, blockX, blockY, blockZ, state);
                        }

                        if (state != AIR) {
                            if (buffer != null) {
                                int id = buffer.idOf(state);
                                buffer.set(x, blockY, z, id);
                                int bits = info[id];
                                if (!oceanFloorSettled) {
                                    buffer.updateHeightmap(oceanFloor, oceanFloorSlot, x, blockY, z, id);
                                    oceanFloorSettled = (bits & oceanFloorBit) != 0;
                                }

                                if (!worldSurfaceSettled) {
                                    buffer.updateHeightmap(worldSurface, worldSurfaceSlot, x, blockY, z, id);
                                    worldSurfaceSettled = (bits & worldSurfaceBit) != 0;
                                }

                                if (aquifer.shouldScheduleFluidUpdate() && (bits & TerrainBuffer.I_HAS_FLUID) != 0) {
                                    blockPos.set(blockX, blockY, blockZ);
                                    chunk.markPosForPostProcessing(blockPos);
                                }

                                continue;
                            }

                            writer.set(x, SectionPos.sectionRelative(blockY), z, state);
                            if (!oceanFloorSettled) {
                                oceanFloor.update(x, blockY, z, state);
                                oceanFloorSettled = oceanFloorOpaque.test(state);
                            }

                            if (!worldSurfaceSettled) {
                                worldSurface.update(x, blockY, z, state);
                                worldSurfaceSettled = worldSurfaceOpaque.test(state);
                            }

                            if (aquifer.shouldScheduleFluidUpdate() && !state.getFluidState().isEmpty()) {
                                blockPos.set(blockX, blockY, blockZ);
                                chunk.markPosForPostProcessing(blockPos);
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * The sky-capped fill without the buffer: the same writes as doFill's full-volume loop, for
     * the levels under the cap only. Above the cap every block has final_density <= 0 at or above
     * the aquifer's cutoff and the sea level, so vanilla's computeSubstance returns AIR there and
     * nothing is written or updated. Every non-AIR block goes through {@link SectionWriter#set}
     * (the section's own setBlockState when other mods hook it), in vanilla's order.
     */
    @Unique
    private void terrium$fillBelowSky(final ScopedDensityBuffer skyCapped, final ChunkAccess chunk, final Aquifer aquifer,
                                      final DensityVolume volume, final BlockState defaultBlock, final SectionWriter[] writers,
                                      final Heightmap oceanFloor, final Heightmap worldSurface, final BlockPos.MutableBlockPos blockPos) {
        Predicate<BlockState> oceanFloorOpaque = Heightmap.Types.OCEAN_FLOOR_WG.isOpaque();
        Predicate<BlockState> worldSurfaceOpaque = Heightmap.Types.WORLD_SURFACE_WG.isOpaque();
        int sizeX = volume.sizeX();
        int sizeZ = volume.sizeZ();
        // Call-free solid blocks: density > 0 makes computeSubstance return null (and clear
        // shouldScheduleFluidUpdate, which is only read right after a later call), so the default
        // block is written with no call and no mark.
        boolean defaultWrites = defaultBlock != AIR;
        try (ScopedDensityBuffer densityBuffer = skyCapped) {
            final int cappedY = densityBuffer.size() / (sizeX * sizeZ);
            for (int z = 0; z < sizeZ; z++) {
                int blockZ = volume.blockZ(z);

                for (int x = 0; x < sizeX; x++) {
                    int blockX = volume.blockX(x);
                    int columnBase = (x + z * sizeX) * cappedY;
                    boolean oceanFloorSettled = false;
                    boolean worldSurfaceSettled = false;
                    int sectionIndex = Integer.MIN_VALUE;
                    SectionWriter writer = null;

                    for (int y = cappedY - 1; y >= 0; y--) {
                        int blockY = volume.blockY(y);
                        int index = chunk.getSectionIndex(blockY);
                        if (index != sectionIndex) {
                            LevelChunkSection section = chunk.getSection(index);
                            sectionIndex = index;
                            writer = writers[index];
                            if (writer == null || !writer.writes(section)) {
                                writer = new SectionWriter(section);
                                writers[index] = writer;
                            }
                        }

                        float density = densityBuffer.get(columnBase + y);
                        boolean solid = density > 0.0F;
                        BlockState state;
                        if (solid) {
                            if (!defaultWrites) {
                                continue;
                            }

                            state = defaultBlock;
                        } else {
                            state = aquifer.computeSubstance(blockX, blockY, blockZ, density);
                            if (state == null) {
                                state = defaultBlock;
                            }

                            if (state == AIR) {
                                continue;
                            }
                        }

                        writer.set(x, SectionPos.sectionRelative(blockY), z, state);
                        if (!oceanFloorSettled) {
                            oceanFloor.update(x, blockY, z, state);
                            oceanFloorSettled = oceanFloorOpaque.test(state);
                        }

                        if (!worldSurfaceSettled) {
                            worldSurface.update(x, blockY, z, state);
                            worldSurfaceSettled = worldSurfaceOpaque.test(state);
                        }

                        if (!solid && aquifer.shouldScheduleFluidUpdate() && !state.getFluidState().isEmpty()) {
                            blockPos.set(blockX, blockY, blockZ);
                            chunk.markPosForPostProcessing(blockPos);
                        }
                    }
                }
            }
        }
    }
}

