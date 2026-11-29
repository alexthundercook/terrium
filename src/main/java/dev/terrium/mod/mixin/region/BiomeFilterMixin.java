package dev.terrium.mod.mixin.region;

import dev.terrium.mod.region.BiomePresence;
import dev.terrium.mod.region.BiomeVerdicts;
import dev.terrium.mod.region.RegionChunks;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.levelgen.placement.BiomeFilter;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * {@code BiomeFilter.shouldPlace} over a {@code WorldGenRegion}: true without the
 * {@code getBiome} call when every biome the region's 3x3 can return has the feature
 * ({@link BiomeVerdicts}); false without it when no corner cell of the origin's quart cell holds
 * a biome with the feature ({@link BiomePresence}: {@code getBiome} returns one of those 8 corner
 * holders whatever the fiddle picks). A missing {@code topFeature} falls through to vanilla's body, which
 * throws the same exception; every other case runs vanilla's body.
 */
@Mixin(BiomeFilter.class)
abstract class BiomeFilterMixin {
    @Inject(method = "shouldPlace", at = @At("HEAD"), cancellable = true)
    private void terrium$regionVerdict(final PlacementContext context, final RandomSource random, final BlockPos origin, final CallbackInfoReturnable<Boolean> cir) {
        // Kept tiny so C2 inlines it and the CallbackInfoReturnable is scalar-replaced.
        int verdict = terrium$proven(context, origin);
        if (verdict != 0) {
            cir.setReturnValue(verdict > 0);
        }
    }

    /** 1: proven true; -1: proven false (no corner cell has the feature, {@link BiomePresence}); 0: run vanilla. */
    @Unique
    private static int terrium$proven(final PlacementContext context, final BlockPos origin) {
        Optional<PlacedFeature> top = context.topFeature();
        if (top.isEmpty()) {
            return 0;
        }

        WorldGenLevel level = context.getLevel();
        if (level.getClass() != WorldGenRegion.class) {
            return 0;
        }

        RegionChunks region = (RegionChunks) level;
        PlacedFeature feature = top.get();
        if (BiomeVerdicts.allHave(region, context.generator(), feature, origin)) {
            return 1;
        }

        int py = (origin.getY() - 2) >> 2;
        if (BiomePresence.noneHave(region, context.generator(), feature, (origin.getX() - 2) >> 2, (origin.getZ() - 2) >> 2, py, py + 1)) {
            return -1;
        }
        return 0;
    }
}
