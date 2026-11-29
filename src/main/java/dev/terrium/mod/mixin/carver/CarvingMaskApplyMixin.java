package dev.terrium.mod.mixin.carver;

import java.util.EnumSet;
import java.util.Map;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;

/**
 * {@code applyCarvingMask} with cheaper block I/O and the same calls in the same order.
 *
 * <ul>
 *   <li>Reads of the carved position go straight to the column's section, returning
 *       exactly what {@code ProtoChunk.getBlockState} returns (AIR for an air-only
 *       section; the mask's Y range is inside the build height, checked anyway).</li>
 *   <li>The {@code UNCARVABLE} tag test is memoised for the last state seen in this
 *       call (tag membership does not change during a call).</li>
 *   <li>Writes of the aquifer's state do what {@code ProtoChunk.setBlockState} does
 *       before INITIALIZE_LIGHT (no light branch): the air-into-empty-section early
 *       return, the section write (unchecked: no ThreadingDetector lock), and
 *       {@code Heightmap.update} for every heightmap of the persisted status, in its
 *       EnumSet order. If the chunk is not a plain ProtoChunk, is at/after
 *       INITIALIZE_LIGHT, or lacks one of those heightmaps (vanilla would prime it),
 *       every write takes the vanilla {@code chunk.setBlockState} path.</li>
 * </ul>
 * The rare grass/dirt top-material path, the aquifer calls, the post-processing marks
 * and the filter are unchanged.
 */
@Mixin(NoiseBasedChunkGenerator.class)
abstract class CarvingMaskApplyMixin {
    /**
     * @author terrium
     * @reason direct section reads/writes and a memoised tag test; identical output
     */
    // Public: an access widener may widen the target, and Mixin refuses a less visible overwrite (docs/knowledge.md "Mixin rules").
    @Overwrite
    public void applyCarvingMask(
        final ChunkAccess chunk,
        final CarvingMask mask,
        final RandomState randomState,
        final MaterialRule materialRule,
        final WorldGenerationContext context,
        final NoiseChunk noiseChunk,
        final Function<BlockPos, Holder<Biome>> biomeGetter,
        final CarvingMask.@Nullable Filter filter
    ) {
        ChunkPos chunkPos = chunk.getPos();
        BlockPos.MutableBlockPos blockPos = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos helperPos = new BlockPos.MutableBlockPos();
        Aquifer aquifer = noiseChunk.aquifer();
        Heightmap[] heightmaps = terrium$fastWriteHeightmaps(chunk);
        LevelChunkSection[] sections = chunk.getSections();
        int chunkMinY = chunk.getMinY();
        int chunkMaxY = chunk.getMaxY();
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState voidAir = Blocks.VOID_AIR.defaultBlockState();
        BlockState[] memoState = new BlockState[1];
        boolean[] memoUncarvable = new boolean[1];

        mask.visit(
            (x, z, bottomY, topY) -> {
                boolean hasGrass = false;
                int worldX = chunkPos.getBlockX(x);
                int worldZ = chunkPos.getBlockZ(z);

                for (int worldY = topY; worldY >= bottomY; worldY--) {
                    if (filter == null || filter.test(x, worldY, z)) {
                        blockPos.set(worldX, worldY, worldZ);
                        BlockState blockState;
                        if (worldY < chunkMinY || worldY > chunkMaxY) {
                            blockState = voidAir;
                        } else {
                            LevelChunkSection section = sections[chunk.getSectionIndex(worldY)];
                            blockState = section.hasOnlyAir() ? air : section.getBlockState(x, worldY & 15, z);
                        }

                        boolean uncarvable;
                        if (blockState == memoState[0]) {
                            uncarvable = memoUncarvable[0];
                        } else {
                            uncarvable = blockState.is(BlockTags.UNCARVABLE);
                            memoState[0] = blockState;
                            memoUncarvable[0] = uncarvable;
                        }

                        if (!uncarvable) {
                            if (blockState.is(Blocks.GRASS_BLOCK) || blockState.is(Blocks.MYCELIUM)) {
                                hasGrass = true;
                            }

                            BlockState state = aquifer.computeSubstance(worldX, worldY, worldZ, 0.0);
                            if (state != null) {
                                if (heightmaps != null && worldY >= chunkMinY && worldY <= chunkMaxY) {
                                    LevelChunkSection section = sections[chunk.getSectionIndex(worldY)];
                                    if (!(section.hasOnlyAir() && state.is(Blocks.AIR))) {
                                        section.setBlockState(x, worldY & 15, z, state, false);

                                        for (Heightmap heightmap : heightmaps) {
                                            heightmap.update(x, worldY, z, state);
                                        }
                                    }
                                } else {
                                    chunk.setBlockState(blockPos, state);
                                }

                                if (aquifer.shouldScheduleFluidUpdate() && !state.getFluidState().isEmpty()) {
                                    chunk.markPosForPostProcessing(blockPos);
                                }

                                if (hasGrass) {
                                    helperPos.setWithOffset(blockPos, Direction.DOWN);
                                    if (chunk.getBlockState(helperPos).is(Blocks.DIRT)) {
                                        randomState.surfaceSystem()
                                            .topMaterial(
                                                materialRule,
                                                randomState,
                                                context,
                                                biomeGetter,
                                                chunk,
                                                noiseChunk.cachingSamplers(),
                                                helperPos,
                                                !state.getFluidState().isEmpty()
                                            )
                                            .ifPresent(topMaterial -> {
                                                chunk.setBlockState(helperPos, topMaterial);
                                                if (!topMaterial.getFluidState().isEmpty()) {
                                                    chunk.markPosForPostProcessing(helperPos);
                                                }
                                            });
                                    }
                                }
                            }
                        }
                    }
                }
            }
        );
    }

    /**
     * The heightmaps {@code ProtoChunk.setBlockState} would update, in its iteration
     * order, or null when every write must take the vanilla path.
     */
    @Unique
    private static Heightmap @Nullable [] terrium$fastWriteHeightmaps(final ChunkAccess chunk) {
        if (chunk.getClass() != ProtoChunk.class) {
            return null;
        }

        ChunkStatus status = chunk.getPersistedStatus();
        if (status.isOrAfter(ChunkStatus.INITIALIZE_LIGHT)) {
            return null;
        }

        EnumSet<Heightmap.Types> types = status.heightmapsAfter();
        Map<Heightmap.Types, Heightmap> heightmaps = chunk.heightmaps;
        Heightmap[] result = new Heightmap[types.size()];
        int i = 0;

        for (Heightmap.Types type : types) {
            Heightmap heightmap = heightmaps.get(type);
            if (heightmap == null) {
                return null;
            }

            result[i++] = heightmap;
        }

        return i == result.length ? result : null;
    }
}
