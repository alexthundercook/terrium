package dev.terrium.mod.mixin.region;

import dev.terrium.mod.region.CornerBiomes;
import dev.terrium.mod.region.RegionChunks;
import net.minecraft.core.Holder;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeResolver;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * {@code BiomeManager.getBiome(x, y, z)} over a WorldGenRegion: when the 8 corners of the quart
 * cell hold the identical noise biome, return it without the fiddle search (the search only
 * chooses among those corners). See {@link CornerBiomes}. Before reading corners, when every
 * corner chunk holds exactly one biome and it is the same holder, that holder is the answer. Otherwise, and for every other noise
 * biome source, vanilla's code unchanged.
 */
@Mixin(BiomeManager.class)
abstract class BiomeManagerMixin {
    @Shadow @Final private BiomeResolver noiseBiomeSource;

    /**
     * All-8-corners-equal shortcut over a region; same holder. Otherwise vanilla's body runs.
     */
    @Inject(method = "getBiome(III)Lnet/minecraft/core/Holder;", at = @At("HEAD"), cancellable = true)
    private void terrium$uniformCorners(final int x, final int y, final int z, final CallbackInfoReturnable<Holder<Biome>> cir) {
        // Exact class: a subclass of WorldGenRegion (another mod's) may override getNoiseBiome.
        BiomeResolver source = this.noiseBiomeSource;
        if (source != null && source.getClass() == WorldGenRegion.class) {
            RegionChunks region = (RegionChunks) source;
            int px = (x - 2) >> 2;
            int pz = (z - 2) >> 2;
            Holder<Biome> uniform = CornerBiomes.singleBiomeChunks(region, px, pz);
            if (uniform == null) {
                uniform = CornerBiomes.uniform(region, px, (y - 2) >> 2, pz);
            }
            if (uniform != null) {
                cir.setReturnValue(uniform);
            }
        }
    }
}
