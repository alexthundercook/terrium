package dev.terrium.mod.chunk;

import java.util.Arrays;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.chunk.HashMapPalette;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;

/**
 * {@code PalettedContainer.count} tallied straight from the storage words.
 *
 * <p>Vanilla counts how often each palette id occurs (an {@code Int2IntOpenHashMap} filled through
 * {@code storage.getAll}), then hands each id's value and count to the consumer. Here the per-id
 * counts come from an {@code int[]} filled word by word in {@code SimpleBitStorage}'s layout (value k
 * at bit {@code (k % (64 / bits)) * bits} of word {@code k / (64 / bits)}); a word holding one id in
 * every slot adds the slot count at once. Only the storage's first {@code getSize()} values are read:
 * in the last word of a storage whose bits do not divide 64 the slots past the end are zero padding,
 * which vanilla's {@code getAll} never visits. The consumer gets the same (value, count) pairs, one per
 * id that occurs, in id order rather than the hash map's order; the method's one caller,
 * {@code LevelChunkSection.recalcBlockCounts}, only adds the counts up, so the order does not matter.
 *
 * <p>Returns false to run vanilla's body: a one-entry palette (vanilla's own shortcut), a global or
 * unknown palette, a storage other than a {@code SimpleBitStorage} of at most 8 bits, a word count
 * that does not match, or a stored id outside the palette (vanilla then fails as before).
 */
public final class PaletteCounts {
    /** Per bit width, the multiplier that repeats a value into every slot of a word. */
    private static final long[] REPEAT = new long[9];
    /** Scratch per-id counts (never handed out). */
    private static final ThreadLocal<int[]> COUNTS = ThreadLocal.withInitial(() -> new int[256]);

    static {
        for (int bits = 1; bits <= 8; bits++) {
            long repeat = 0L;
            for (int k = 0, n = 64 / bits; k < n; k++) {
                repeat |= 1L << (k * bits);
            }

            REPEAT[bits] = repeat;
        }
    }

    private PaletteCounts() {
    }

    /** Hands {@code output} every value of {@code data} with its count, as {@code count} would, and returns true; or returns false to run vanilla. */
    public static <T> boolean count(final PalettedContainer.Data<T> data, final PalettedContainer.CountConsumer<T> output) {
        Palette<T> palette = data.palette();
        Class<?> paletteClass = palette.getClass();
        if (paletteClass != LinearPalette.class && paletteClass != HashMapPalette.class) {
            return false;
        }

        int paletteSize = palette.getSize();
        BitStorage storage = data.storage();
        if (paletteSize == 1 || storage.getClass() != SimpleBitStorage.class) {
            return false;
        }

        int bits = storage.getBits();
        if (bits < 1 || bits > 8) {
            return false;
        }

        int size = storage.getSize();
        long[] raw = storage.getRaw();
        int valuesPerLong = 64 / bits;
        int full = size / valuesPerLong;
        int rest = size - full * valuesPerLong;
        if (raw.length != full + (rest == 0 ? 0 : 1)) {
            return false;
        }

        int capacity = 1 << bits;
        int[] counts = COUNTS.get();
        Arrays.fill(counts, 0, capacity, 0);
        long mask = capacity - 1L;
        long repeat = REPEAT[bits];
        for (int wi = 0; wi < full; wi++) {
            long word = raw[wi];
            int first = (int)(word & mask);
            if (word == first * repeat) {
                counts[first] += valuesPerLong;
                continue;
            }

            for (int k = 0; k < valuesPerLong; k++) {
                counts[(int)(word & mask)]++;
                word >>>= bits;
            }
        }

        if (rest != 0) {
            long word = raw[full];
            for (int k = 0; k < rest; k++) {
                counts[(int)(word & mask)]++;
                word >>>= bits;
            }
        }

        for (int id = paletteSize; id < capacity; id++) {
            if (counts[id] != 0) {
                return false;
            }
        }

        for (int id = 0; id < paletteSize; id++) {
            int count = counts[id];
            if (count != 0) {
                output.accept(palette.valueFor(id), count);
            }
        }

        return true;
    }
}
