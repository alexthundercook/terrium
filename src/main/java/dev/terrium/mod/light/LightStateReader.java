package dev.terrium.mod.light;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Implemented by {@code LightEngine} (mixin). {@link #terrium$getState} returns exactly what
 * {@code LightEngine.getState(pos.set(x, y, z))} returns, with the same {@code getChunk}
 * call (and so the same chunk-cache side effects), but for a plain {@code ProtoChunk}
 * it resolves the section once per (chunk, section Y) instead of re-deriving the build
 * height through the dimension type on every read.
 */
public interface LightStateReader {
    BlockState terrium$getState(int x, int y, int z, BlockPos.MutableBlockPos scratch);
}
