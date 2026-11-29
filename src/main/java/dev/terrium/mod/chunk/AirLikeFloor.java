package dev.terrium.mod.chunk;

import dev.terrium.mod.feature.TagEpoch;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jspecify.annotations.Nullable;

/**
 * Whether some {@code isAir()} state other than {@code Blocks.AIR} passes {@code OCEAN_FLOOR(_WG)}'s
 * predicate ({@code MATERIAL_MOTION_BLOCKING}: the tag {@code blocks_motion_in_heightmap}). Vanilla's
 * tag holds none, a data pack can add {@code cave_air} or {@code void_air}, and a mod can register
 * another air-like block.
 *
 * <p>When none does, which heightmap entries {@code OCEAN_FLOOR(_WG)} keeps cannot depend on whether
 * an air-like block is read as itself or as AIR: {@code ProtoChunk.getBlockState} reads AIR for every
 * block of a section whose non-empty count is 0, and that count ignores {@code isAir()} states, so
 * the same block reads differently as other blocks of its section change. Shortcuts that copy or
 * reorder those entries rest on this answer.
 *
 * <p>The answer reads only bound block tags, so it is computed once over
 * {@code Block.BLOCK_STATE_REGISTRY} and again whenever {@link TagEpoch} has moved since.
 */
public final class AirLikeFloor {
    private record Memo(int epoch, boolean answer) {}

    private static volatile @Nullable Memo memo;

    private AirLikeFloor() {}

    /** True when an air-like state other than AIR passes {@code OCEAN_FLOOR(_WG)}'s predicate. */
    public static boolean accepted() {
        int epoch = TagEpoch.current();
        Memo m = memo;
        if (m != null && m.epoch == epoch) {
            return m.answer;
        }

        // A rebind racing the computation moves the epoch past the one stored here, so the
        // next call computes again.
        boolean answer = compute();
        memo = new Memo(epoch, answer);
        return answer;
    }

    private static boolean compute() {
        for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
            if (state.isAir() && !state.is(Blocks.AIR) && Heightmap.Types.OCEAN_FLOOR_WG.isOpaque().test(state)) {
                return true;
            }
        }

        return false;
    }
}
