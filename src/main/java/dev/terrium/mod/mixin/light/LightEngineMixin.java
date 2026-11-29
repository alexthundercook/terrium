package dev.terrium.mod.mixin.light;

import dev.terrium.mod.light.LightStateReader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.lighting.LightEngine;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Block reads for light propagation. {@code getState} is {@code getChunk(cx, cz)} then
 * {@code chunk.getBlockState(pos)}; for an exact {@code ProtoChunk} that is
 * VOID_AIR outside build height, AIR for a {@code hasOnlyAir} section, else the section's
 * state. The (chunk, section Y) -> section resolution is memoised (a chunk's height
 * range and section array are fixed); {@code hasOnlyAir} and the state itself are read
 * live on every call. Other chunk types (LevelChunk, ImposterProtoChunk) use vanilla.
 * The memo is per engine, like vanilla's chunk cache, and dropped with it.
 */
@Mixin(LightEngine.class)
abstract class LightEngineMixin implements LightStateReader {
    @Shadow
    protected abstract @Nullable LightChunk getChunk(int chunkX, int chunkZ);

    @Unique private @Nullable ProtoChunk terrium$chunk;
    @Unique private int terrium$sectionY;
    /** 0: read {@link #terrium$section}; 1: whole section outside build height; 2: vanilla. */
    @Unique private int terrium$mode;
    @Unique private @Nullable LevelChunkSection terrium$section;

    @Inject(method = "clearChunkCache", at = @At("HEAD"))
    private void terrium$clearSectionMemo(final CallbackInfo ci) {
        this.terrium$chunk = null;
        this.terrium$section = null;
    }

    @Override
    public BlockState terrium$getState(final int x, final int y, final int z, final BlockPos.MutableBlockPos scratch) {
        LightChunk chunk = this.getChunk(SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(z));
        if (chunk == null) {
            return Blocks.BEDROCK.defaultBlockState();
        }

        int sectionY = SectionPos.blockToSectionCoord(y);
        if (chunk != this.terrium$chunk || sectionY != this.terrium$sectionY) {
            if (chunk.getClass() != ProtoChunk.class) {
                return chunk.getBlockState(scratch.set(x, y, z));
            }

            this.terrium$resolve((ProtoChunk)chunk, sectionY);
        }

        int mode = this.terrium$mode;
        if (mode == 0) {
            LevelChunkSection section = this.terrium$section;
            return section.hasOnlyAir() ? Blocks.AIR.defaultBlockState() : section.getBlockState(x & 15, y & 15, z & 15);
        }

        if (mode == 1) {
            return Blocks.VOID_AIR.defaultBlockState();
        }

        return chunk.getBlockState(scratch.set(x, y, z));
    }

    @Unique
    private void terrium$resolve(final ProtoChunk chunk, final int sectionY) {
        int bottomY = SectionPos.sectionToBlockCoord(sectionY);
        int topY = bottomY + 15;
        boolean bottomOut = chunk.isOutsideBuildHeight(bottomY);
        boolean topOut = chunk.isOutsideBuildHeight(topY);
        LevelChunkSection section = null;
        int mode;
        if (bottomOut && topOut) {
            mode = 1;
        } else if (!bottomOut && !topOut) {
            mode = 0;
            section = chunk.getSection(chunk.getSectionIndex(bottomY));
        } else {
            mode = 2;
        }

        this.terrium$chunk = chunk;
        this.terrium$sectionY = sectionY;
        this.terrium$mode = mode;
        this.terrium$section = section;
    }
}
