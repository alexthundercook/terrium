package dev.terrium.mod.mixin.feature;

import dev.terrium.mod.feature.OreChunkPlan;
import dev.terrium.mod.feature.OrePlanHolder;
import net.minecraft.world.level.chunk.ProtoChunk;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Storage for {@link OreChunkPlan}: a volatile reference to an immutable object, written once at the
 * end of TERRAIN and taken (cleared) by the chunk's FEATURES step, so the plan does not outlive it.
 */
@Mixin(ProtoChunk.class)
abstract class ProtoChunkOrePlanMixin implements OrePlanHolder {
    @Unique private volatile @Nullable OreChunkPlan terrium$orePlan;

    @Override
    public @Nullable OreChunkPlan terrium$takeOrePlan() {
        OreChunkPlan plan = this.terrium$orePlan;
        this.terrium$orePlan = null;
        return plan;
    }

    @Override
    public void terrium$setOrePlan(final OreChunkPlan plan) {
        this.terrium$orePlan = plan;
    }
}
