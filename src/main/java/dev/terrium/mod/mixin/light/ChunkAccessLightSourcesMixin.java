package dev.terrium.mod.mixin.light;

import dev.terrium.mod.light.LightSourceScan;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * {@code findBlockLightSources} = {@code findBlocks(emission != 0, consumer)}. For the
 * chunk types that do not override {@code findBlocks} (ProtoChunk, LevelChunk) this is
 * vanilla's {@code findBlocks} loop with the section scan done by
 * {@link LightSourceScan}; anything else (ImposterProtoChunk) calls {@code findBlocks}.
 */
@Mixin(ChunkAccess.class)
abstract class ChunkAccessLightSourcesMixin {
    /**
     * Replaces the vanilla body (kept in place for other mods' injectors): palette-id scan of light-emitting sections; same positions, states, order
     */
    @Inject(method = "findBlockLightSources", at = @At("HEAD"), cancellable = true)
    private void terrium$findBlockLightSources(final BiConsumer<BlockPos, BlockState> consumer, final CallbackInfo ci) {
        ci.cancel();
        ChunkAccess self = (ChunkAccess)(Object)this;
        Predicate<BlockState> predicate = state -> state.getLightEmission() != 0;
        Class<?> type = self.getClass();
        if (type != ProtoChunk.class && type != LevelChunk.class) {
            self.findBlocks(predicate, consumer);
            return;
        }

        for (int sectionY = self.getMinSectionY(); sectionY <= self.getMaxSectionY(); sectionY++) {
            LevelChunkSection section = self.getSection(self.getSectionIndexFromSectionY(sectionY));
            if (section.maybeHas(predicate)) {
                BlockPos origin = SectionPos.of(self.getPos(), sectionY).origin();
                LightSourceScan.scanSection(section, origin, predicate, consumer);
            }
        }
    }
}
