package dev.terrium.mod.mixin.chunk;

import dev.terrium.mod.chunk.TerrainBuffer;
import java.util.Set;
import net.minecraft.core.Holder;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Builds the sections that {@code doFill} and {@code buildSurface} wrote into the
 * thread's {@link TerrainBuffer}. Runs on the TERRAIN task's own thread, the one that
 * filled the buffer. {@code materialize} does nothing once the chunk is built, so the
 * three hooks cost one thread-local read each after the first:
 * <ul>
 *   <li>at the exit of {@code buildSurface}, the normal point: handlers of other mods at
 *       its RETURN, and everything after it, see the real sections;</li>
 *   <li>at the head of {@code generateCarvers} (the first vanilla pass that reads the
 *       sections), for a {@code buildSurface} another mod cancelled;</li>
 *   <li>at the exit of the {@code buildTerrain} task, so the chunk is never left all air
 *       when another mod cancels or wraps away {@code generateCarvers} before this
 *       handler.</li>
 * </ul>
 * Low priority: these handlers are applied first, so they run before other mods' handlers
 * at the same points.
 */
@Mixin(value = NoiseBasedChunkGenerator.class, priority = 100)
abstract class TerrainMaterializeMixin {
    @Inject(method = "buildSurface", at = @At("RETURN"))
    private void terrium$materializeAfterSurface(
        final ChunkAccess protoChunk,
        final NoiseChunk noiseChunk,
        final RandomState randomState,
        final BiomeManager biomeManager,
        final Set<Holder<Biome>> possibleBiomes,
        final MaterialRule materialRule,
        final CallbackInfo ci
    ) {
        TerrainBuffer.materialize(protoChunk);
    }

    @Inject(method = "generateCarvers", at = @At("HEAD"))
    private void terrium$materializeTerrain(
        final ChunkAccess chunk,
        final Blender blender,
        final NoiseChunk noiseChunk,
        final RandomState randomState,
        final BiomeManager biomeManager,
        final @Nullable WorldGenRegion carverBiomeRegion,
        final MaterialRule materialRule,
        final CallbackInfo ci
    ) {
        TerrainBuffer.materialize(chunk);
    }

    @Inject(method = "lambda$buildTerrain$0", at = @At("RETURN"))
    private void terrium$materializeAtTaskExit(
        final ChunkAccess chunk,
        final StructureManager structureManager,
        final Blender blender,
        final RandomState randomState,
        final NoiseSettings noiseSettings,
        final BiomeManager biomeManager,
        final Set<Holder<Biome>> possibleBiomes,
        final @Nullable WorldGenRegion carverBiomeRegion,
        final CallbackInfoReturnable<ChunkAccess> cir
    ) {
        TerrainBuffer.materialize(chunk);
    }
}
