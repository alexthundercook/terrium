package dev.terrium.mod.mixin.region;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.terrium.mod.region.BiomeMirror;
import dev.terrium.mod.region.ChunkHeights;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Records a plain {@code ProtoChunk}'s biome mirror ({@link BiomeMirror}) during
 * {@code fillBiomesFromNoise}, with no extra reads: each section's fill gets a resolver that
 * delegates every call unchanged (same calls, same order, same arguments) and stores the holder
 * it returns at the cell's index. {@code PalettedContainer} stores the holder it is given
 * (identity palettes; a global palette maps a registry {@code Holder.Reference} back to the same
 * instance), so {@code get} returns that holder; a fill that sees any other kind of holder
 * publishes no mirror. The mirror is nulled at HEAD (a re-fill never leaves the old one visible)
 * and published through the volatile field at TAIL, after every section was written.
 */
@Mixin(ChunkAccess.class)
abstract class ChunkAccessBiomeMirrorMixin {
    @Shadow @Final protected LevelChunkSection[] sections;

    @Unique private Holder<Biome> @Nullable [] terrium$recording;
    @Unique private boolean terrium$recordingValid;

    @Inject(method = "fillBiomesFromNoise", at = @At("HEAD"))
    @SuppressWarnings("unchecked") // reason: generic array creation; only Holder<Biome> values from the resolver are ever stored
    private void terrium$startMirror(final BiomeResolver resolver, final CallbackInfo ci) {
        if ((Object)this.getClass() == ProtoChunk.class) {
            ((BiomeMirror)this).terrium$setBiomeMirror(null);
            this.terrium$recording = new Holder[this.sections.length << 6];
            this.terrium$recordingValid = true;
        } else {
            this.terrium$recording = null;
        }
    }

    @WrapOperation(
        method = "fillBiomesFromNoise",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/LevelChunkSection;fillBiomesFromNoise(Lnet/minecraft/world/level/biome/BiomeResolver;III)V"
        )
    )
    private void terrium$recordSection(final LevelChunkSection section, final BiomeResolver resolver, final int quartMinX, final int quartMinY,
            final int quartMinZ, final Operation<Void> original) {
        Holder<Biome>[] recording = this.terrium$recording;
        int sectionIndex = (quartMinY >> 2) - (recording != null ? ((ChunkHeights)this).terrium$minSectionY() : 0);
        if (recording == null || sectionIndex < 0 || sectionIndex >= this.sections.length) {
            original.call(section, resolver, quartMinX, quartMinY, quartMinZ);
            return;
        }

        int base = sectionIndex << 6;
        BiomeResolver recorder = (qx, qy, qz) -> {
            Holder<Biome> holder = resolver.getNoiseBiome(qx, qy, qz);
            if (!(holder instanceof Holder.Reference)) {
                this.terrium$recordingValid = false;
            }
            recording[base | (qy & 3) << 4 | (qz & 3) << 2 | (qx & 3)] = holder;
            return holder;
        };
        original.call(section, recorder, quartMinX, quartMinY, quartMinZ);
    }

    @Inject(method = "fillBiomesFromNoise", at = @At("TAIL"))
    private void terrium$publishMirror(final BiomeResolver resolver, final CallbackInfo ci) {
        Holder<Biome>[] recording = this.terrium$recording;
        if (recording != null) {
            this.terrium$recording = null;
            if (this.terrium$recordingValid) {
                ((BiomeMirror)this).terrium$setBiomeMirror(recording);
            }
        }
    }
}
