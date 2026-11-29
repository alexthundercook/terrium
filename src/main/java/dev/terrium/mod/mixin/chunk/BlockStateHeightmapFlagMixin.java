package dev.terrium.mod.mixin.chunk;

import dev.terrium.mod.chunk.HeightmapFlags;
import net.minecraft.world.level.block.state.BlockBehaviour;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** The field {@link HeightmapFlags} publishes its immutable memo through (one per state). */
@Mixin(BlockBehaviour.BlockStateBase.class)
abstract class BlockStateHeightmapFlagMixin implements HeightmapFlags.Holder {
    @Unique private @Nullable HeightmapFlags terrium$heightmapFlags;

    @Override
    public @Nullable HeightmapFlags terrium$heightmapFlags() {
        return this.terrium$heightmapFlags;
    }

    @Override
    public void terrium$setHeightmapFlags(final HeightmapFlags flags) {
        this.terrium$heightmapFlags = flags;
    }
}
