package dev.terrium.mod.feature;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/**
 * Whether some {@code OreFeature} of this process has a target that can accept an {@code isAir()}
 * state. Vanilla's ore writes go through {@code BulkSectionAccess} straight into the sections and
 * update no heightmap, so such an ore can leave a non-air block above {@code WORLD_SURFACE}; none
 * of vanilla's ores can.
 *
 * <p>Every {@code OreFeature} registers itself when constructed, which is when its registry is
 * decoded, before any chunk is generated or loaded. The answer is computed from all of them and
 * again when one more registers or {@link TagEpoch} moves (target tests read block tags).
 */
public final class AirTargetedOres {
    private record Memo(int epoch, int version, boolean answer) {}

    /** Guarded by itself. */
    private static final Set<OreFeatureAccess> ORES = Collections.newSetFromMap(new WeakHashMap<>());
    private static volatile int version;
    private static volatile @Nullable Memo memo;

    private AirTargetedOres() {}

    public static void register(final OreFeatureAccess ore) {
        synchronized (ORES) {
            ORES.add(ore);
            version++;
        }
    }

    /** True when some registered ore has a target that can accept an {@code isAir()} state. */
    public static boolean any() {
        int epoch = TagEpoch.current();
        Memo m = memo;
        if (m != null && m.epoch == epoch && m.version == version) {
            return m.answer;
        }

        synchronized (ORES) {
            m = memo;
            if (m != null && m.epoch == epoch && m.version == version) {
                return m.answer;
            }

            // A rebind racing the computation moves the epoch past the one stored here, so the
            // next call computes again.
            List<BlockState> airLike = new ArrayList<>();
            for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
                if (state.isAir()) {
                    airLike.add(state);
                }
            }

            boolean answer = false;
            for (OreFeatureAccess ore : ORES) {
                if (ore.terrium$orePlan().acceptsAny(airLike)) {
                    answer = true;
                    break;
                }
            }

            memo = new Memo(epoch, version, answer);
            return answer;
        }
    }
}
