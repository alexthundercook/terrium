package dev.terrium.mod.mixin.region;

import dev.terrium.mod.region.ChunkHeights;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.blending.BlendingData;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * ProtoChunk block and fluid reads with the build height read once at construction instead of
 * through {@code levelHeightAccessor.getMinY()/getHeight()} (for a level, {@code Level.dimensionType}
 * and {@code Holder.value()}) up to four times per read. {@code levelHeightAccessor} is final and a
 * level's height is fixed, so the values are those vanilla computes on every call. Subclasses
 * that override the reads (ImposterProtoChunk) are unaffected. The vanilla methods stay in place
 * (only their two height calls are redirected), so other mods keep their injection targets.
 *
 * <p>The priority is above the default because another mod may overwrite one of the reads: Mixin
 * admits an injector into a method another mixin replaced only when the injector's priority is
 * higher. The redirects then apply wherever the replacing body still makes the two height calls,
 * and nowhere else (that mod's read runs as it wrote it); each redirect still needs at least one
 * call site among the three methods.
 */
@Mixin(value = ProtoChunk.class, priority = 1100)
abstract class ProtoChunkMixin extends ChunkAccess implements ChunkHeights {
    @Unique private int terrium$minY;
    @Unique private int terrium$maxY;
    @Unique private int terrium$minSectionY;

    ProtoChunkMixin(final ChunkPos chunkPos, final UpgradeData upgradeData, final LevelHeightAccessor levelHeightAccessor,
            final PalettedContainerFactory containerFactory, final long inhabitedTime, final LevelChunkSection[] sections,
            final BlendingData blendingData) {
        super(chunkPos, upgradeData, levelHeightAccessor, containerFactory, inhabitedTime, sections, blendingData);
    }

    @Inject(
        method = "<init>(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/world/level/chunk/UpgradeData;[Lnet/minecraft/world/level/chunk/LevelChunkSection;Lnet/minecraft/world/ticks/ProtoChunkTicks;Lnet/minecraft/world/ticks/ProtoChunkTicks;Lnet/minecraft/world/level/LevelHeightAccessor;Lnet/minecraft/world/level/chunk/PalettedContainerFactory;Lnet/minecraft/world/level/levelgen/blending/BlendingData;)V",
        at = @At("TAIL")
    )
    private void terrium$initHeights(final CallbackInfo ci) {
        int minY = this.levelHeightAccessor.getMinY();
        this.terrium$minY = minY;
        this.terrium$maxY = this.levelHeightAccessor.getMaxY();
        this.terrium$minSectionY = this.levelHeightAccessor.getMinSectionY();
    }

    @Override
    public int terrium$minY() {
        return this.terrium$minY;
    }

    @Override
    public int terrium$maxY() {
        return this.terrium$maxY;
    }

    @Override
    public int terrium$minSectionY() {
        return this.terrium$minSectionY;
    }

    @Redirect(
        method = {"getBlockState", "getFluidState", "setBlockState"},
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/ProtoChunk;isOutsideBuildHeight(I)Z")
    )
    private boolean terrium$setOutside(final ProtoChunk self, final int y) {
        return y < this.terrium$minY || y > this.terrium$maxY;
    }

    @Redirect(
        method = {"getBlockState", "getFluidState", "setBlockState"},
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/ProtoChunk;getSectionIndex(I)I")
    )
    private int terrium$setSectionIndex(final ProtoChunk self, final int y) {
        return SectionPos.blockToSectionCoord(y) - this.terrium$minSectionY;
    }
}
