package dev.terrium.mod.chunk;

import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.HashMapPalette;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PaletteResize;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.SingleValuePalette;
import net.minecraft.world.level.chunk.Strategy;
import org.jspecify.annotations.Nullable;

/**
 * Bulk forms of the save path's {@code PalettedContainer.pack} and {@code LongArrayTag.write}.
 *
 * <p>{@code pack}: vanilla unpacks the storage, re-encodes every element through
 * {@code newPalette.idFor(oldPalette.valueFor(id))} into a fresh {@code HashMapPalette} (an identity
 * bimap that hands out ids in first-call order; the last-id shortcut never changes which value is
 * seen first), and packs the result with {@code SimpleBitStorage(bits, entryCount, int[])}. Here the
 * re-encoding goes through an {@code int[]} old id -> new id map, with new ids assigned to values in
 * first-appearance order (identity-deduplicated, so a palette listing one value under two ids maps
 * both to one new id, as vanilla's bimap does), and the words are packed directly in
 * {@code SimpleBitStorage}'s layout (value k at bit {@code (k % (64 / bits)) * bits} of word
 * {@code k / (64 / bits)}). Same entries in the same order, same bits, same words.
 *
 * <p>Vanilla's {@code pack} reads the old palette only through {@code valueFor(id)}, whatever its
 * class, and never reuses it. So beside vanilla's {@code SingleValuePalette}, {@code LinearPalette} and
 * {@code HashMapPalette}, any other palette is taken when it is not a {@code GlobalPalette} (whose ids
 * are registry ids) and sits over a {@code SimpleBitStorage} of at most 8 bits: such a palette's ids
 * are dense in {@code [0, getSize())} and {@code valueFor} is a plain read, so the map built from it
 * is the one vanilla's re-encoding builds. Anything this path does not model (a global palette, any
 * other palette over another storage, an id outside the palette, more distinct values than vanilla's
 * {@code HashMapPalette(bits)} accepts, a size mismatch) returns null and the caller runs vanilla's
 * body, which then behaves (or throws) exactly as before. Pure: no state.
 */
public final class FastPack {
    private static final VarHandle BE_LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);
    private static final int CHUNK_LONGS = 1024;
    private static final ThreadLocal<byte[]> WRITE_BUFFER = ThreadLocal.withInitial(() -> new byte[CHUNK_LONGS * 8]);

    private FastPack() {
    }

    /** Scratch output words of the word path (never handed out). */
    private static final ThreadLocal<long[]> PACK_WORDS = ThreadLocal.withInitial(() -> new long[4096]);
    /** Scratch ids of the fallback paths (never handed out). */
    private static final ThreadLocal<int[]> PACK_IDS = ThreadLocal.withInitial(() -> new int[4096]);
    /** Scratch old id -> new id map (never handed out). */
    private static final ThreadLocal<int[]> PACK_MAP = ThreadLocal.withInitial(() -> new int[256]);

    /**
     * Vanilla's {@code pack} result for {@code data}, or null to run vanilla. Call between acquire() and release().
     *
     * <p>Single-value palette over a zero-bit storage: vanilla unpacks zeros and calls {@code idFor}
     * once, so the result is the one value, no data, {@code bitsOnDisc} of a one-entry palette.
     * Otherwise, for a {@code SimpleBitStorage}, the ids are remapped word by word straight from the
     * storage words (index k at bit {@code (k % vpl) * bits} of word {@code k / vpl}; a word equal to
     * the previous full word decodes to ids already mapped, so its output word is reused) into
     * scratch words at the runtime bit width. When the disk width equals it, those are the disk
     * words; otherwise the new ids are read back out of the scratch words and repacked at the disk
     * width. New ids follow first appearance by index either way, as in vanilla.
     */
    public static <T> PalettedContainerRO.@Nullable PackedData<T> pack(final PalettedContainer.Data<T> data, final Strategy<T> strategy) {
        Packed<T> packed = packRaw(data, strategy);
        if (packed == null) {
            return null;
        }

        long[] words = packed.words();
        Optional<java.util.stream.LongStream> values = words == null ? Optional.empty() : Optional.of(Arrays.stream(words));
        return new PalettedContainerRO.PackedData<>(packed.entries(), values, packed.bitsOnDisc());
    }

    /**
     * Vanilla's {@code pack} result as plain parts: the palette entries (a fresh list), the disk
     * words (a fresh array the caller owns, null when {@code bitsOnDisc} is 0) and the disk bits.
     */
    record Packed<T>(List<T> entries, long @Nullable [] words, int bitsOnDisc) {
    }

    /** {@link #pack} as plain parts, or null to run vanilla. Call between acquire() and release(). */
    static <T> @Nullable Packed<T> packRaw(final PalettedContainer.Data<T> data, final Strategy<T> strategy) {
        BitStorage storage = data.storage();
        Palette<T> palette = data.palette();
        Class<?> paletteClass = palette.getClass();
        if (paletteClass != SingleValuePalette.class && paletteClass != LinearPalette.class && paletteClass != HashMapPalette.class
            && (palette instanceof GlobalPalette || storage.getClass() != SimpleBitStorage.class || storage.getBits() > 8)) {
            return null;
        }

        int entryCount = strategy.entryCount();
        int size = storage.getSize();
        if (size != entryCount) {
            return null;
        }

        if (paletteClass == SingleValuePalette.class && storage.getClass() == ZeroBitStorage.class) {
            int bitsOnDisc = strategy.getConfigurationForPaletteSize(1).bitsInStorage();
            if (bitsOnDisc != 0) {
                return null;
            }

            ArrayList<T> entries = new ArrayList<>(1);
            entries.add(palette.valueFor(0));
            return new Packed<>(entries, null, 0);
        }

        if (storage.getClass() != SimpleBitStorage.class || size > 4096) {
            return packUnpacked(storage, palette, strategy, size);
        }

        int bits = storage.getBits();
        int oldSize = palette.getSize();
        if (oldSize > 256) {
            return packUnpacked(storage, palette, strategy, size);
        }

        long[] raw = storage.getRaw();
        int valuesPerLong = (char)(64 / bits);
        int wordCount = (size + valuesPerLong - 1) / valuesPerLong;
        if (raw.length != wordCount) {
            return null;
        }

        int capacity = 1 << bits;
        long mask = (1L << bits) - 1L;
        int[] map = PACK_MAP.get();
        Arrays.fill(map, 0, oldSize, -1);
        long[] out = PACK_WORDS.get();
        ArrayList<T> entries = new ArrayList<>();
        int last = wordCount - 1;
        long prevIn = 0L;
        long prevOut = 0L;
        boolean havePrev = false;
        for (int wi = 0; wi < wordCount; wi++) {
            long word = raw[wi];
            if (havePrev && word == prevIn && wi != last) {
                out[wi] = prevOut;
                continue;
            }

            int count = wi == last ? size - last * valuesPerLong : valuesPerLong;
            long x = word;
            long o = 0L;
            int shift = 0;
            for (int k = 0; k < count; k++) {
                int id = (int)(x & mask);
                x >>>= bits;
                if (id >= oldSize) {
                    return null;
                }

                int newId = map[id];
                if (newId < 0) {
                    T value = palette.valueFor(id);
                    for (int e = 0, n = entries.size(); e < n; e++) {
                        if (entries.get(e) == value) {
                            newId = e;
                            break;
                        }
                    }

                    if (newId < 0) {
                        newId = entries.size();
                        if (newId >= capacity) {
                            return null;
                        }

                        entries.add(value);
                    }

                    map[id] = newId;
                }

                o |= (long)newId << shift;
                shift += bits;
            }

            out[wi] = o;
            prevIn = word;
            prevOut = o;
            havePrev = true;
        }

        int bitsOnDisc = strategy.getConfigurationForPaletteSize(entries.size()).bitsInStorage();
        long[] values;
        if (bitsOnDisc == 0) {
            values = null;
        } else if (bitsOnDisc == bits) {
            values = Arrays.copyOf(out, wordCount);
        } else {
            int[] ids = PACK_IDS.get();
            int index = 0;
            for (int wi = 0; wi < wordCount; wi++) {
                long x = out[wi];
                int count = wi == last ? size - last * valuesPerLong : valuesPerLong;
                for (int k = 0; k < count; k++) {
                    ids[index++] = (int)(x & mask);
                    x >>>= bits;
                }
            }

            values = packWords(ids, bitsOnDisc, size);
        }

        return new Packed<>(entries, values, bitsOnDisc);
    }

    /** Unpack, remap and repack through an id buffer (scratch when the size allows), for storages and palettes the word path does not model. */
    private static <T> @Nullable Packed<T> packUnpacked(
        final BitStorage storage, final Palette<T> palette, final Strategy<T> strategy, final int size
    ) {
        int entryCount = size;
        int oldSize = palette.getSize();
        int capacity = 1 << storage.getBits();
        int[] buffer = size <= 4096 ? PACK_IDS.get() : new int[size];
        storage.unpack(buffer);
        int[] map = new int[oldSize];
        Arrays.fill(map, -1);
        ArrayList<T> entries = new ArrayList<>();
        for (int index = 0; index < size; index++) {
            int id = buffer[index];
            if (id < 0 || id >= oldSize) {
                return null;
            }

            int newId = map[id];
            if (newId < 0) {
                T value = palette.valueFor(id);
                newId = -1;
                for (int e = 0, n = entries.size(); e < n; e++) {
                    if (entries.get(e) == value) {
                        newId = e;
                        break;
                    }
                }

                if (newId < 0) {
                    newId = entries.size();
                    if (newId >= capacity) {
                        return null;
                    }

                    entries.add(value);
                }

                map[id] = newId;
            }

            buffer[index] = newId;
        }

        int bitsOnDisc = strategy.getConfigurationForPaletteSize(entries.size()).bitsInStorage();
        long[] values = bitsOnDisc != 0 ? packWords(buffer, bitsOnDisc, entryCount) : null;
        return new Packed<>(entries, values, bitsOnDisc);
    }

    private static final ThreadLocal<int[]> RESIZE_BUFFER = ThreadLocal.withInitial(() -> new int[4096]);

    /**
     * {@code newData.copyFrom(oldPalette, oldStorage)} on the resize path ({@code onResize}), in
     * bulk: unpack the old ids, call {@code newData.palette().idFor} once per distinct old id in
     * first-appearance index order, remap through an {@code int[]}, and pack the new ids straight into
     * the new storage's words. Vanilla calls {@code idFor} whenever the old id changes from the
     * previous index; for a value the new palette already holds {@code idFor} returns its id with no
     * side effect, so one call per distinct old id in the same first-appearance order hands out the
     * same ids in the same order and leaves the same palette and the same words.
     *
     * <p>Returns false, before touching the new palette or storage, for everything this path does
     * not model; the caller then runs vanilla's {@code copyFrom}: the reuse case
     * ({@code newData.storage() == oldStorage}), a one-entry old palette (vanilla's {@code fill}
     * branch), storages that are not {@code SimpleBitStorage}, a size mismatch, an old id outside the
     * old palette.
     */
    public static <T> boolean copyFrom(final PalettedContainer.Data<T> newData, final Palette<T> oldPalette, final BitStorage oldStorage) {
        BitStorage newStorage = newData.storage();
        int oldSize = oldPalette.getSize();
        if (newStorage == oldStorage
            || oldSize <= 1
            || newStorage.getClass() != SimpleBitStorage.class
            || oldStorage.getClass() != SimpleBitStorage.class) {
            return false;
        }

        int size = oldStorage.getSize();
        if (newStorage.getSize() != size || size > 4096) {
            return false;
        }

        int[] buffer = RESIZE_BUFFER.get();
        oldStorage.unpack(buffer);
        for (int index = 0; index < size; index++) {
            int id = buffer[index];
            if (id < 0 || id >= oldSize) {
                return false;
            }
        }

        Palette<T> newPalette = newData.palette();
        PaletteResize<T> noResize = PaletteResize.noResizeExpected();
        int[] map = new int[oldSize];
        Arrays.fill(map, -1);
        for (int index = 0; index < size; index++) {
            int id = buffer[index];
            int newId = map[id];
            if (newId < 0) {
                newId = newPalette.idFor(oldPalette.valueFor(id), noResize);
                map[id] = newId;
            }

            buffer[index] = newId;
        }

        packInto(buffer, newStorage.getBits(), size, newStorage.getRaw());
        return true;
    }

    /** Writes {@code new SimpleBitStorage(bits, size, values).getRaw()} into {@code words} (every word of it). */
    public static void packInto(final int[] values, final int bits, final int size, final long[] words) {
        int valuesPerLong = (char)(64 / bits);
        long mask = (1L << bits) - 1L;
        int w = 0;
        int i = 0;
        for (; i <= size - valuesPerLong; i += valuesPerLong) {
            long packed = 0L;
            for (int k = valuesPerLong - 1; k >= 0; k--) {
                packed = packed << bits | values[i + k] & mask;
            }

            words[w++] = packed;
        }

        int remainder = size - i;
        if (remainder > 0) {
            long packed = 0L;
            for (int k = remainder - 1; k >= 0; k--) {
                packed = packed << bits | values[i + k] & mask;
            }

            words[w] = packed;
        }
    }

    /** {@code new SimpleBitStorage(bits, size, values).getRaw()}. */
    public static long[] packWords(final int[] values, final int bits, final int size) {
        int valuesPerLong = (char)(64 / bits);
        long mask = (1L << bits) - 1L;
        long[] words = new long[(size + valuesPerLong - 1) / valuesPerLong];
        int w = 0;
        int i = 0;
        for (; i <= size - valuesPerLong; i += valuesPerLong) {
            long packed = 0L;
            for (int k = valuesPerLong - 1; k >= 0; k--) {
                packed = packed << bits | values[i + k] & mask;
            }

            words[w++] = packed;
        }

        int remainder = size - i;
        if (remainder > 0) {
            long packed = 0L;
            for (int k = remainder - 1; k >= 0; k--) {
                packed = packed << bits | values[i + k] & mask;
            }

            words[w] = packed;
        }

        return words;
    }

    /**
     * {@code LongArrayTag.write} to an exact {@code DataOutputStream}: {@code writeInt(length)}, then
     * the longs big-endian (what {@code writeLong} writes, high byte first) through
     * {@code write(byte[], int, int)} in chunks. Same bytes, same {@code written} count.
     */
    public static void writeLongs(final DataOutputStream output, final long[] data) throws IOException {
        output.writeInt(data.length);
        byte[] buffer = WRITE_BUFFER.get();
        int i = 0;
        while (i < data.length) {
            int n = Math.min(CHUNK_LONGS, data.length - i);
            for (int k = 0; k < n; k++) {
                BE_LONG.set(buffer, k << 3, data[i + k]);
            }

            output.write(buffer, 0, n << 3);
            i += n;
        }
    }
}
