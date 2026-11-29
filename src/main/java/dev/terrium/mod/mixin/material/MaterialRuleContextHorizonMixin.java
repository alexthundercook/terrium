package dev.terrium.mod.mixin.material;

import dev.terrium.mod.material.Horizon;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** One {@link Horizon} per rule context, shared by this mod's evaluators and the buffered walk. */
@Mixin(MaterialRuleContext.class)
abstract class MaterialRuleContextHorizonMixin implements Horizon.Holder {
    @Unique private Horizon terrium$horizonHolder;

    @Override
    public Horizon terrium$horizon() {
        Horizon horizon = this.terrium$horizonHolder;
        if (horizon == null) {
            this.terrium$horizonHolder = horizon = new Horizon();
        }
        return horizon;
    }
}
