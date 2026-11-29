package dev.terrium.mod.mixin.feature;

import dev.terrium.mod.feature.AirTargetedOres;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * {@code ChunkSkyLightSources.fillFrom} for a {@link ProtoChunk} that holds a {@code WORLD_SURFACE}
 * heightmap: each column's edge scan starts at that height {@code h} instead of the top of the
 * highest filled section.
 *
 * <p>Every state at or above {@code h} is {@code isAir()}: {@code WORLD_SURFACE} is "highest
 * non-air plus one", kept exact by {@code Heightmap.update} since it was primed at the end of TERRAIN,
 * through every write but {@code OreFeature}'s, which goes straight into the sections (as
 * vanilla's {@code BulkSectionAccess} does). An ore writes only where a target accepts the state
 * there, so it writes above {@code h} only if a target can accept an {@code isAir()} state; while
 * some {@code OreFeature} of this server has such a target ({@link AirTargetedOres}, decided from
 * every ore before any chunk is generated or loaded) vanilla's body runs. Another mod's feature
 * that writes sections directly, or a chunk whose ores ran under other ore definitions (a saved
 * world reopened with other data packs), is outside this premise.
 *
 * <p>{@code isEdgeOccluded(top, bottom)} is true only for a bottom with light dampening, or for
 * occluding face shapes, and reads the top only through its occlusion shape. When every
 * {@code isAir()} state the chunk's non-air sections hold is <em>inert</em> (dampening 0 and an empty
 * occlusion shape, as AIR is) no edge above {@code h} is occluded, and the edge {@code (h, h - 1)}
 * gives the same answer with AIR on top as with the real air-like state there. So vanilla's scan
 * reaches {@code (h, h - 1)} with nothing found and continues exactly as this one does (same
 * {@code hasOnlyAir} handling, same stored value). A chunk with a non-inert air-like palette
 * entry, without the heightmap, or with no filled section runs vanilla's body.
 */
@Mixin(ChunkSkyLightSources.class)
abstract class ChunkSkyLightSourcesMixin {
    @Shadow @Final private int minY;

    @Shadow
    private void set(final int index, final int value) {
        throw new AssertionError();
    }

    @Shadow
    private static boolean isEdgeOccluded(final BlockState topState, final BlockState bottomState) {
        throw new AssertionError();
    }

    @Inject(method = "fillFrom", at = @At("HEAD"), cancellable = true)
    private void terrium$fillFromSurface(final ChunkAccess chunk, final CallbackInfo ci) {
        if (chunk.getClass() == ProtoChunk.class && this.terrium$fillFast(chunk)) {
            ci.cancel();
        }
    }

    /** False, with nothing written, when vanilla must run. */
    @Unique
    private boolean terrium$fillFast(final ChunkAccess chunk) {
        Heightmap surface = chunk.heightmaps.get(Heightmap.Types.WORLD_SURFACE);
        if (surface == null || AirTargetedOres.any()) {
            return false;
        }

        int maxSectionIndex = chunk.getHighestFilledSectionIndex();
        if (maxSectionIndex == -1) {
            return false;
        }

        LevelChunkSection[] sections = chunk.getSections();
        for (int s = maxSectionIndex; s >= 0; s--) {
            LevelChunkSection section = sections[s];
            if (!section.hasOnlyAir() && !terrium$airInert(section.getStates().data.palette())) {
                return false;
            }
        }

        int chunkMinY = chunk.getMinY();
        int minY = this.minY;
        BlockState air = Blocks.AIR.defaultBlockState();
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int h = surface.getFirstAvailable(x, z);
                int result = minY;
                if (h > chunkMinY) {
                    result = this.terrium$scanFrom(chunk, sections, x, z, h, air);
                }

                this.set(x + z * 16, Math.max(result, minY));
            }
        }

        return true;
    }

    /** Vanilla's {@code findLowestSourceY} from the edge {@code (h, h - 1)} down, AIR on top. */
    @Unique
    private int terrium$scanFrom(final ChunkAccess chunk, final LevelChunkSection[] sections, final int x, final int z, final int h, final BlockState air) {
        int bottomY = h - 1;
        int sectionIndex = chunk.getSectionIndex(bottomY);
        int topY = h;
        BlockState topState = air;
        int ly = bottomY & 15;
        for (; sectionIndex >= 0; sectionIndex--) {
            LevelChunkSection section = sections[sectionIndex];
            if (section.hasOnlyAir()) {
                topState = air;
                topY = chunk.getMinY() + (sectionIndex << 4);
            } else {
                for (; ly >= 0; ly--) {
                    BlockState bottomState = section.getBlockState(x, ly, z);
                    if (isEdgeOccluded(topState, bottomState)) {
                        return topY;
                    }

                    topState = bottomState;
                    topY--;
                }
            }

            ly = 15;
        }

        return this.minY;
    }

    /** Every {@code isAir()} entry has dampening 0 and an empty occlusion shape (false for a palette too large to list). */
    @Unique
    private static boolean terrium$airInert(final Palette<BlockState> palette) {
        int size = palette.getSize();
        if (size > 256) {
            return false;
        }

        for (int i = 0; i < size; i++) {
            BlockState state = palette.valueFor(i);
            if (state.isAir() && (state.getLightDampening() != 0 || state.canOcclude() && state.useShapeForLightOcclusion())) {
                return false;
            }
        }

        return true;
    }
}
