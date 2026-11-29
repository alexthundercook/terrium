package dev.terrium.mod.chunk;

import java.util.function.Predicate;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jspecify.annotations.Nullable;

/**
 * Per-{@code BlockState} memo of the tag-reading {@code Heightmap.Types} predicates
 * ({@code OCEAN_FLOOR(_WG)}'s {@code MATERIAL_MOTION_BLOCKING}, {@code MOTION_BLOCKING},
 * {@code MOTION_BLOCKING_NO_LEAVES}), for {@code Heightmap.update}.
 *
 * <p>Those predicates read the block's bound tag set ({@code state.is(tag)} is
 * {@code builtInRegistryHolder().boundTags().contains(tag)}) and the state's fluid state, which is
 * fixed per state. The memo is one immutable object published through one field of the state,
 * keyed on the identity of the holder's tag set: {@code Holder.Reference.bindTags} installs a new
 * set on every tag (re)load, so a memo of an older set is recomputed. A racing recompute stores an
 * equal object. While no tag set is bound the predicate runs as before.
 */
public final class HeightmapFlags {
    /** Implemented by {@code BlockBehaviour.BlockStateBase} (mixin). */
    public interface Holder {
        @Nullable HeightmapFlags terrium$heightmapFlags();

        void terrium$setHeightmapFlags(HeightmapFlags flags);
    }

    public static final int OCEAN_FLOOR = 0;
    public static final int MOTION_BLOCKING = 1;
    public static final int MOTION_BLOCKING_NO_LEAVES = 2;

    private final Object tags;
    private final int bits;

    private HeightmapFlags(final Object tags, final int bits) {
        this.tags = tags;
        this.bits = bits;
    }

    /** The memo bit of a heightmap's predicate, or -1 when it is not one of the memoised ones. */
    public static int bitFor(final Predicate<BlockState> predicate) {
        if (predicate == Heightmap.Types.OCEAN_FLOOR.isOpaque()) {
            return OCEAN_FLOOR;
        }

        if (predicate == Heightmap.Types.MOTION_BLOCKING.isOpaque()) {
            return MOTION_BLOCKING;
        }

        if (predicate == Heightmap.Types.MOTION_BLOCKING_NO_LEAVES.isOpaque()) {
            return MOTION_BLOCKING_NO_LEAVES;
        }

        return -1;
    }

    /** {@code predicate.test(state)}, where {@code predicate} is the one of {@code bit}. */
    public static boolean test(final Predicate<BlockState> predicate, final int bit, final BlockState state) {
        Object tags = state.getBlock().builtInRegistryHolder().tags;
        HeightmapFlags flags = ((Holder)state).terrium$heightmapFlags();
        if (flags == null || flags.tags != tags) {
            if (tags == null) {
                return predicate.test(state);
            }

            flags = compute(state, tags);
            ((Holder)state).terrium$setHeightmapFlags(flags);
        }

        return (flags.bits >> bit & 1) != 0;
    }

    private static HeightmapFlags compute(final BlockState state, final Object tags) {
        int bits = 0;
        if (Heightmap.Types.OCEAN_FLOOR.isOpaque().test(state)) {
            bits |= 1 << OCEAN_FLOOR;
        }

        if (Heightmap.Types.MOTION_BLOCKING.isOpaque().test(state)) {
            bits |= 1 << MOTION_BLOCKING;
        }

        if (Heightmap.Types.MOTION_BLOCKING_NO_LEAVES.isOpaque().test(state)) {
            bits |= 1 << MOTION_BLOCKING_NO_LEAVES;
        }

        return new HeightmapFlags(tags, bits);
    }
}
