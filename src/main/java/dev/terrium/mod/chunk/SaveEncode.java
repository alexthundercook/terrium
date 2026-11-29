package dev.terrium.mod.chunk;

import com.mojang.serialization.DataResult;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.ticks.SavedTick;
import org.jspecify.annotations.Nullable;

/**
 * The {@code block_states} compound that {@code PalettedContainer.codecRW(BlockState.CODEC, ...)}
 * encodes on the save path, built directly: {@code palette} is the list of the packed entries, each
 * encoded through {@code BlockState.CODEC} (vanilla's own encoder, run once per state and thread and
 * handed out as a copy; a state's encoding is a pure function of the state), and {@code data} is the
 * {@code LongArrayTag} of the packed words, absent when the disk bits are 0. That is what the record
 * codec writes ({@code orElsePartial} only acts on an encode error, and any error here declines).
 * (A default state encodes as its block's name, any other state as a compound; either way the cached
 * tag is handed out through {@code copy()}.) Returns null to run vanilla's {@code store} unchanged: a
 * pack this path does not model, or an entry whose encoding fails.
 *
 * <p>The {@code biomes} compound of {@code codecRO(registry.holderByNameCodec(), ...)} is built the
 * same way: each palette entry encodes as the string of its holder's key ({@code holderByNameCodec}
 * writes {@code Identifier.CODEC} of {@code key().identifier()} for a {@code Holder.Reference} and fails
 * for any other holder, so a holder that is not a bound reference declines).
 *
 * <p>{@code block_ticks} and {@code fluid_ticks}: {@code SavedTick.codec(registry.byNameCodec()).listOf()}
 * writes a list with one compound per tick, in list order: {@code i} the type's registry name
 * ({@code byNameCodec} encodes {@code wrapAsHolder(value)}'s key and fails when that is not a
 * reference, so an unregistered type declines), {@code x}, {@code y}, {@code z} the position,
 * {@code t} the delay and {@code p} {@code TickPriority.getValue()}, each an int.
 */
public final class SaveEncode {
    private static final ThreadLocal<Reference2ObjectOpenHashMap<BlockState, Tag>> STATE_TAGS =
        ThreadLocal.withInitial(() -> new Reference2ObjectOpenHashMap<>(512));

    /**
     * Per thread: the encoded name of each biome holder and tick type seen (registry entries, whose
     * keys never change). A {@code StringTag} is immutable ({@code copy()} returns itself), so one
     * instance may sit in many lists.
     */
    private static final ThreadLocal<Reference2ObjectOpenHashMap<Object, StringTag>> NAME_TAGS =
        ThreadLocal.withInitial(() -> new Reference2ObjectOpenHashMap<>(256));

    private SaveEncode() {
    }

    /** The {@code block_states} compound of {@code container} packed with {@code strategy} (the codec's), or null to run vanilla. */
    public static @Nullable CompoundTag blockStates(final PalettedContainer<BlockState> container, final Strategy<BlockState> strategy) {
        FastPack.Packed<BlockState> packed;
        container.acquire();
        try {
            packed = FastPack.packRaw(container.data, strategy);
        } finally {
            container.release();
        }

        if (packed == null) {
            return null;
        }

        List<BlockState> entries = packed.entries();
        Reference2ObjectOpenHashMap<BlockState, Tag> cache = STATE_TAGS.get();
        ListTag palette = new ListTag();
        for (int i = 0, n = entries.size(); i < n; i++) {
            BlockState state = entries.get(i);
            Tag tag = cache.get(state);
            if (tag == null) {
                DataResult<Tag> result = BlockState.CODEC.encodeStart(NbtOps.INSTANCE, state);
                if (result.isError()) {
                    return null;
                }

                tag = result.getOrThrow();
                cache.put(state, tag);
            }

            palette.add(tag.copy());
        }

        CompoundTag out = new CompoundTag();
        out.put("palette", palette);
        long[] words = packed.words();
        if (words != null) {
            out.put("data", new LongArrayTag(words));
        }

        return out;
    }

    /**
     * The {@code biomes} compound of {@code container} packed with its own strategy (the caller checks
     * that it is the codec's), or null to run vanilla.
     */
    public static <T> @Nullable CompoundTag biomes(final PalettedContainer<T> container) {
        FastPack.Packed<T> packed;
        container.acquire();
        try {
            packed = FastPack.packRaw(container.data, container.strategy);
        } finally {
            container.release();
        }

        if (packed == null) {
            return null;
        }

        List<T> entries = packed.entries();
        Reference2ObjectOpenHashMap<Object, StringTag> cache = NAME_TAGS.get();
        ListTag palette = new ListTag();
        for (int i = 0, n = entries.size(); i < n; i++) {
            T holder = entries.get(i);
            StringTag name = cache.get(holder);
            if (name == null) {
                if (!(holder instanceof Holder.Reference<?> reference)) {
                    return null;
                }

                name = nameTag(reference);
                if (name == null) {
                    return null;
                }

                cache.put(holder, name);
            }

            palette.add(name);
        }

        CompoundTag out = new CompoundTag();
        out.put("palette", palette);
        long[] words = packed.words();
        if (words != null) {
            out.put("data", new LongArrayTag(words));
        }

        return out;
    }

    /**
     * The tick list {@code SavedTick.codec(registry.byNameCodec()).listOf()} encodes from {@code ticks},
     * whose types are {@code type} values, or null to run vanilla.
     */
    public static <T> @Nullable ListTag ticks(final List<?> ticks, final Registry<T> registry, final Class<T> type) {
        Reference2ObjectOpenHashMap<Object, StringTag> cache = NAME_TAGS.get();
        ListTag out = new ListTag();
        for (int i = 0, n = ticks.size(); i < n; i++) {
            if (!(ticks.get(i) instanceof SavedTick<?> tick) || !type.isInstance(tick.type())) {
                return null;
            }

            Object value = tick.type();
            StringTag name = cache.get(value);
            if (name == null) {
                if (!(registry.wrapAsHolder(type.cast(value)) instanceof Holder.Reference<T> reference)) {
                    return null;
                }

                name = nameTag(reference);
                if (name == null) {
                    return null;
                }

                cache.put(value, name);
            }

            BlockPos pos = tick.pos();
            CompoundTag entry = new CompoundTag();
            entry.put("i", name);
            entry.putInt("x", pos.getX());
            entry.putInt("y", pos.getY());
            entry.putInt("z", pos.getZ());
            entry.putInt("t", tick.delay());
            entry.putInt("p", tick.priority().getValue());
            out.add(entry);
        }

        return out;
    }

    /** {@code Identifier.CODEC}'s encoding of {@code reference}'s key, or null for an unbound reference. */
    private static @Nullable StringTag nameTag(final Holder.Reference<?> reference) {
        return reference.unwrapKey().map(key -> StringTag.valueOf(key.identifier().toString())).orElse(null);
    }
}
