package dev.terrium.mod.light;

import java.util.function.BiConsumer;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.blockscan.BlockScanUtils;
import net.minecraft.util.Continuation;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.block.state.BlockState;

/**
 * The per-section scan of {@code ChunkAccess.findBlocks} for {@code findBlockLightSources}.
 *
 * <p>Vanilla ({@code BlockScanUtils.findBlocksInSection} over the whole section) visits
 * indices in y, z, x order, which is the storage index order {@code y << 8 | z << 4 | x},
 * reads each state as {@code palette.valueFor(storage.get(index))} and tests the predicate.
 * Here the predicate is evaluated once per palette id and the raw storage words are
 * walked in the same index order; matches are reported with the same position (a fresh
 * {@code MutableBlockPos} per section, as vanilla) and the same state, in the same order.
 * Palettes larger than 256 ids (the global palette) and unknown storage types use the
 * vanilla scan.
 */
public final class LightSourceScan {
    private LightSourceScan() {
    }

    public static void scanSection(
        final LevelChunkSection section, final BlockPos origin, final Predicate<BlockState> predicate, final BiConsumer<BlockPos, BlockState> consumer
    ) {
        PalettedContainer.Data<BlockState> data = section.getStates().data;
        Palette<BlockState> palette = data.palette();
        BitStorage storage = data.storage();
        int paletteSize = palette.getSize();
        if (paletteSize > 256 || !(storage instanceof SimpleBitStorage || storage instanceof ZeroBitStorage) || storage.getSize() != 4096) {
            vanillaScan(section, origin, predicate, consumer);
            return;
        }

        BlockState[] matching = new BlockState[paletteSize];
        boolean any = false;
        for (int id = 0; id < paletteSize; id++) {
            BlockState state = palette.valueFor(id);
            if (predicate.test(state)) {
                matching[id] = state;
                any = true;
            }
        }

        if (!any) {
            return;
        }

        BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
        if (storage instanceof ZeroBitStorage) {
            BlockState state = matching[0];
            for (int index = 0; index < 4096; index++) {
                mutablePos.setWithOffset(origin, index & 15, index >> 8, index >> 4 & 15);
                consumer.accept(mutablePos, state);
            }

            return;
        }

        long[] raw = storage.getRaw();
        int bits = storage.getBits();
        long mask = (1L << bits) - 1L;
        int valuesPerLong = 64 / bits;
        int index = 0;
        for (int cell = 0; cell < raw.length && index < 4096; cell++) {
            long word = raw[cell];
            for (int j = 0; j < valuesPerLong && index < 4096; j++, index++) {
                int id = (int)(word & mask);
                word >>>= bits;
                if (id < paletteSize) {
                    BlockState state = matching[id];
                    if (state != null) {
                        mutablePos.setWithOffset(origin, index & 15, index >> 8, index >> 4 & 15);
                        consumer.accept(mutablePos, state);
                    }
                } else {
                    // Not reachable for a consistent container; read it as vanilla would.
                    BlockState state = palette.valueFor(id);
                    if (predicate.test(state)) {
                        mutablePos.setWithOffset(origin, index & 15, index >> 8, index >> 4 & 15);
                        consumer.accept(mutablePos, state);
                    }
                }
            }
        }
    }

    private static void vanillaScan(
        final LevelChunkSection section, final BlockPos origin, final Predicate<BlockState> predicate, final BiConsumer<BlockPos, BlockState> consumer
    ) {
        BlockScanUtils.findBlocksInSection(section, origin, 0, 0, 0, 15, 15, 15, predicate, (pos, state) -> {
            consumer.accept(pos, state);
            return Continuation.CONTINUE;
        });
    }
}
