package dev.terrium.mod.mixin.feature;

import dev.terrium.mod.feature.AirTargetedOres;
import dev.terrium.mod.feature.OreFeatureAccess;
import dev.terrium.mod.feature.OrePlan;
import dev.terrium.mod.feature.OreVein;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.AbstractOreFeature;
import net.minecraft.world.level.levelgen.feature.BlockReplacement;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * OreFeature with reusable per-thread vein buffers, a cheaper heightmap probe, cached
 * verdicts of state-only rule tests and direct section/neighbour access. Same draws, reads
 * and writes in the same order as vanilla; see {@link OreVein} and {@link OrePlan}. Each instance
 * registers with {@link AirTargetedOres}.
 */
@Mixin(OreFeature.class)
abstract class OreFeatureMixin extends AbstractOreFeature implements OreFeatureAccess {
    @Unique private volatile OrePlan terrium$plan;

    OreFeatureMixin(final List<BlockReplacement> targetStates, final int size, final float discardChanceOnAirExposure) {
        super(targetStates, size, discardChanceOnAirExposure);
    }

    @Inject(method = "<init>(Ljava/util/List;IF)V", at = @At("RETURN"))
    private void terrium$register(final List<BlockReplacement> targetStates, final int size, final float discardChanceOnAirExposure, final CallbackInfo ci) {
        AirTargetedOres.register(this);
    }

    @Override
    public OrePlan terrium$orePlan() {
        OrePlan plan = this.terrium$plan;
        if (plan == null) {
            plan = OrePlan.of(this.targetStates);
            this.terrium$plan = plan;
        }
        return plan;
    }

    /**
     * @author terrium
     * @reason same draws and same probe result; chunk looked up once per chunk in the probe
     */
    @Overwrite
    public boolean place(final WorldGenLevel level, final ChunkGenerator chunkGenerator, final RandomSource random, final BlockPos origin) {
        OreVein vein = OreVein.get();
        // vanilla's three draws and box (shared with the pool-built plan, OrePlanner)
        vein.placeDraws(this.size, random, origin);
        if (vein.probe(level, vein.gxStart, vein.gyStart, vein.gzStart, vein.gSizeXZ)) {
            // Vanilla's place() calls doPlace() here. That method is deliberately NOT
            // overwritten (it is left as vanilla, unreachable from this place()): another
            // mod may inject into its body -- C2ME redirects its `new BitSet` with a
            // required injector, which an @Overwrite of doPlace makes fail at class load
            // and so stops the server. Vanilla has no subclass of
            // OreFeature that overrides doPlace, so calling the vein directly is the
            // same dispatch target the old doPlace overwrite had.
            return vein.doPlace(
                this.terrium$orePlan(), this.size, this.discardChanceOnAirExposure, level, random,
                vein.gx0, vein.gx1, vein.gz0, vein.gz1, vein.gy0, vein.gy1, vein.gxStart, vein.gyStart, vein.gzStart, vein.gSizeXZ, vein.gSizeY
            );
        }
        return false;
    }
}
