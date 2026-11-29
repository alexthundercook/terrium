package dev.terrium.mod.chunk;

import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.stream.LongStream;
import net.minecraft.core.Holder;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.Strategy;
import org.jspecify.annotations.Nullable;

/**
 * The {@code block_states} and {@code biomes} containers that {@code SerializableChunkData.parse}
 * decodes through the factory's container codecs, built without the DFU record and list codecs.
 *
 * <p>Vanilla's codec reads {@code palette} as a list, decoding each entry with the element codec, and
 * {@code data} leniently as a long stream (a {@code LongArrayTag} is streamed as is; absent means
 * empty), then calls {@code PalettedContainer.unpack(strategy, new PackedData(entries, data))}. Here
 * the same {@code unpack} builds the container from the same entries and words, so the palette type,
 * the entry order and any repacking are vanilla's. Each entry is decoded once per thread and codec:
 * the codec itself decodes a one-entry palette holding that tag (the element codec runs on each list
 * entry independently, so the value is the one it decodes in any list), and the value is kept only when
 * that decode succeeds without error or partial result; the entry is a pure function of its tag. A
 * cached key is a copy of the tag, so later changes to the chunk's tag cannot reach the cache.
 *
 * <p>Returns null to run vanilla's codec unchanged: a {@code palette} that is not a non-empty list, a
 * {@code data} that is not a {@code LongArrayTag}, an entry whose decode fails or is partial, or an
 * {@code unpack} error. Vanilla then logs or throws exactly as before.
 */
public final class SaveDecode {
    /** Per thread: per block-states codec, the decoded state of each palette entry tag seen. */
    private static final ThreadLocal<WeakHashMap<Codec<?>, HashMap<Tag, BlockState>>> STATES =
        ThreadLocal.withInitial(WeakHashMap::new);
    /** Per thread: per biome codec, the decoded holder of each palette entry tag seen. */
    private static final ThreadLocal<WeakHashMap<Codec<?>, HashMap<Tag, Holder<Biome>>>> BIOMES =
        ThreadLocal.withInitial(WeakHashMap::new);

    private SaveDecode() {
    }

    /** The {@code block_states} container of {@code tag} as the factory's codec decodes it, or null to run that codec. */
    public static @Nullable PalettedContainer<BlockState> blockStates(final CompoundTag tag, final PalettedContainerFactory factory) {
        Codec<PalettedContainer<BlockState>> codec = factory.blockStatesContainerCodec();
        return decode(tag, codec, factory.blockStatesStrategy(), STATES.get().computeIfAbsent(codec, c -> new HashMap<>()));
    }

    /** The {@code biomes} container of {@code tag} as the factory's codec decodes it, or null to run that codec. */
    public static @Nullable PalettedContainer<Holder<Biome>> biomes(final CompoundTag tag, final PalettedContainerFactory factory) {
        Codec<PalettedContainerRO<Holder<Biome>>> codec = factory.biomeContainerCodec();
        return decode(tag, codec, factory.biomeStrategy(), BIOMES.get().computeIfAbsent(codec, c -> new HashMap<>()));
    }

    private static <T> @Nullable PalettedContainer<T> decode(
        final CompoundTag tag, final Codec<? extends PalettedContainerRO<T>> codec, final Strategy<T> strategy, final HashMap<Tag, T> cache
    ) {
        if (!(tag.get("palette") instanceof ListTag palette) || palette.isEmpty()) {
            return null;
        }

        Tag dataTag = tag.get("data");
        Optional<LongStream> storage;
        if (dataTag == null) {
            storage = Optional.empty();
        } else if (dataTag instanceof LongArrayTag words) {
            storage = Optional.of(Arrays.stream(words.getAsLongArray()));
        } else {
            return null;
        }

        int size = palette.size();
        ArrayList<T> entries = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            Tag entry = palette.get(i);
            T value = cache.get(entry);
            if (value == null) {
                value = decodeEntry(entry, codec);
                if (value == null) {
                    return null;
                }

                cache.put(entry.copy(), value);
            }

            entries.add(value);
        }

        DataResult<PalettedContainer<T>> result = PalettedContainer.unpack(strategy, new PalettedContainerRO.PackedData<>(entries, storage));
        return result.isSuccess() ? result.getOrThrow() : null;
    }

    /** The value {@code codec}'s element codec decodes from {@code entry}, or null on any error or partial result. */
    private static <T> @Nullable T decodeEntry(final Tag entry, final Codec<? extends PalettedContainerRO<T>> codec) {
        ListTag one = new ListTag();
        one.add(entry.copy());
        CompoundTag probe = new CompoundTag();
        probe.put("palette", one);
        DataResult<? extends PalettedContainerRO<T>> result = codec.parse(NbtOps.INSTANCE, probe);
        if (!result.isSuccess()) {
            return null;
        }

        return result.getOrThrow().get(0, 0, 0);
    }
}
