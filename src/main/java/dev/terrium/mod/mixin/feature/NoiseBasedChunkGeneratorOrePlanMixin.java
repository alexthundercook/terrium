package dev.terrium.mod.mixin.feature;

import dev.terrium.mod.feature.OrePlanner;
import java.util.Set;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * At the end of a chunk's TERRAIN body (on the pool thread that ran it, inside its task), builds
 * the chunk's {@link dev.terrium.mod.feature.OreChunkPlan} and publishes it on the chunk. Reads
 * only the chunk's own TERRAIN-final heightmap (a prediction, validated at FEATURES), the 3x3's
 * BIOMES-final biome containers, and immutable registries; writes nothing any step reads but the
 * plan field.
 */
@Mixin(NoiseBasedChunkGenerator.class)
abstract class NoiseBasedChunkGeneratorOrePlanMixin {
    @Inject(method = "lambda$buildTerrain$0", at = @At("RETURN"))
    private void terrium$buildOrePlan(
        final ChunkAccess chunk,
        final StructureManager structureManager,
        final Blender blender,
        final RandomState randomState,
        final NoiseSettings noiseSettings,
        final BiomeManager biomeManager,
        final Set<?> possibleBiomes,
        final WorldGenRegion region,
        final CallbackInfoReturnable<ChunkAccess> cir
    ) {
        OrePlanner.build((NoiseBasedChunkGenerator) (Object) this, chunk, region);
    }
}
