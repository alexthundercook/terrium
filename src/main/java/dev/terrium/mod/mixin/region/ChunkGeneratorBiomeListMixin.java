package dev.terrium.mod.mixin.region;

import dev.terrium.mod.region.ChunkBiomeLists;
import java.util.Set;
import net.minecraft.core.Holder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * {@code applyBiomeDecoration}'s {@code possibleBiomes}: per chunk, the biomes its sections'
 * {@code getAll} yield (sections bottom-up, first occurrence), memoized on the chunk.
 *
 * <p>Only plain {@code ProtoChunk}s carry a memo: their biome containers are written by the
 * BIOMES step only, and decoration reads neighbours that are past it. Each chunk of
 * {@code rangeClosed(center, 1)} then adds the same biomes in the same order as vanilla's
 * section scan (and the set's order is only used to fill an index set that is sorted anyway).
 * A racing double build is harmless: both builds read the same final containers.
 */
@Mixin(ChunkGenerator.class)
abstract class ChunkGeneratorBiomeListMixin {
    @Inject(method = "lambda$applyBiomeDecoration$1", at = @At("HEAD"), cancellable = true)
    private static void terrium$memoizedBiomes(final WorldGenLevel level, final Set<Holder<Biome>> possibleBiomes, final ChunkPos chunkPos, final CallbackInfo ci) {
        ChunkAccess chunk = level.getChunk(chunkPos.x(), chunkPos.z());
        if (chunk.getClass() != ProtoChunk.class) {
            for (LevelChunkSection section : chunk.getSections()) {
                section.getBiomes().getAll(possibleBiomes::add);
            }

            ci.cancel();
            return;
        }

        Holder<Biome>[] list = ChunkBiomeLists.of(chunk);
        for (Holder<Biome> biome : list) {
            possibleBiomes.add(biome);
        }

        ci.cancel();
    }
}
