package dev.terrium.mod.mixin.region;

import dev.terrium.mod.region.PoiFlag;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * {@code PoiTypes.hasPoi(state)} memoized on the state. {@code PoiTypes.TYPE_BY_STATE} is only
 * written by {@code PoiTypes.register} (vanilla bootstrap and Fabric's {@code PoiHelper}), which
 * registers into the POI registry first and so cannot run once registries are frozen, before
 * the server starts. The lazily written byte is a benign race: every writer stores the same value.
 */
@Mixin(BlockBehaviour.BlockStateBase.class)
abstract class BlockStatePoiFlagMixin implements PoiFlag {
    /** 0 = not computed, 1 = no POI type, 2 = has a POI type. */
    @Unique private byte terrium$poi;

    @Override
    public boolean terrium$hasPoi() {
        byte poi = this.terrium$poi;
        if (poi == 0) {
            poi = PoiTypes.hasPoi((BlockState) (Object) this) ? (byte) 2 : (byte) 1;
            this.terrium$poi = poi;
        }

        return poi == 2;
    }
}
