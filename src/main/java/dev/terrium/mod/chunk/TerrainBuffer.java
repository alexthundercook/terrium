package dev.terrium.mod.chunk;

import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;
import dev.terrium.mod.feature.HeightBound;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.Configuration;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jspecify.annotations.Nullable;

/**
 * Deferred TERRAIN block storage for one chunk, confined to one worldgen thread.
 *
 * <p>{@code doFill} and {@code buildSurface} write small per-chunk local state ids
 * into one dense {@code char[]} (index {@code (y - minY) << 8 | z << 4 | x}, so
 * section {@code s} is the 4096 ids from {@code s << 12}) instead of the chunk's
 * sections. The sections stay untouched (fresh all-AIR) until {@link #materialize}
 * builds each of them once: a palette sized for its distinct states, storage
 * packed in one pass, and the four counters summed from each state's contribution
 * as measured with the real {@code LevelChunkSection.setBlockState}
 * ({@link SectionWriter#contribution}), so the result equals what the per-block
 * writes would have left (palette order and bits per entry are free). When other mods
 * keep per-section state through handlers on {@code setBlockState}, each built section is
 * then recounted once with the real {@code recalcBlockCounts}, where those mods rebuild it
 * ({@link SectionRecount}).
 *
 * <p>While pending, reads must come from here: {@link #stateAt} mirrors
 * {@code ProtoChunk.getBlockState} (AIR for a section whose nonEmpty count is 0)
 * and {@link #updateHeightmap} mirrors {@code Heightmap.update} with its downward
 * scan reading the buffer. Local id 0 is always {@code Blocks.AIR}.
 */
public final class TerrainBuffer {
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final ThreadLocal<TerrainBuffer> CURRENT = ThreadLocal.withInitial(TerrainBuffer::new);

    /** Per-id info bits. */
    public static final int I_CONTRIB = 0x1F;
    public static final int I_NON_EMPTY = 1;
    public static final int I_HAS_FLUID = 1 << 5;
    public static final int I_IS_AIR = 1 << 6;
    /** First predicate bit; predicate slot {@code p} is bit {@code I_PRED << p}. */
    public static final int I_PRED = 1 << 8;
    private static final int MAX_PREDS = 16;

    private @Nullable ChunkAccess chunk;
    private LevelChunkSection[] sections;
    private Strategy<BlockState> strategy;
    public int minY;
    public int maxY;
    public int sectionCount;
    public char[] ids = new char[0];
    public int[] nonEmpty = new int[0];

    private BlockState[] states = new BlockState[64];
    public int[] info = new int[64];
    private int stateCount;
    private final Reference2IntOpenHashMap<BlockState> idMap = new Reference2IntOpenHashMap<>();
    private BlockState lastState;
    private int lastId;

    @SuppressWarnings("unchecked") // reason: generic array creation; only Predicate<BlockState> values are ever stored
    private Predicate<BlockState>[] preds = new Predicate[MAX_PREDS];
    private int predCount;

    // Materialize scratch.
    private int[] counts = new int[64];
    private int[] remap = new int[64];
    private int[] seen = new int[64];
    private int stamp;
    private final int[] distinct = new int[4096];

    private TerrainBuffer() {
        this.idMap.defaultReturnValue(-1);
    }

    /** The pending buffer of {@code chunk} on this thread, or null. */
    public static @Nullable TerrainBuffer pending(final ChunkAccess chunk) {
        TerrainBuffer buffer = CURRENT.get();
        return buffer.chunk == chunk ? buffer : null;
    }

    /**
     * Starts buffering {@code chunk} when it is a plain, fresh ProtoChunk (every
     * section a single-value AIR container with zero counters, no light yet, no
     * below-zero retrogen) and the {@link SectionInstall#MODE} is not
     * {@link SectionInstall#VANILLA}: section writes may bypass {@code setBlockState}
     * ({@link SectionInstall#DIRECT}), or every other mod's per-section state is rebuilt by
     * the recount each built section then gets ({@link SectionInstall#RECOUNT});
     * otherwise each block must reach the real method, in generation order. Null means
     * take the vanilla path. An earlier pending
     * chunk of this thread can only be left over from a TERRAIN task that threw, so
     * it is dropped.
     */
    public static @Nullable TerrainBuffer begin(final ChunkAccess chunk) {
        TerrainBuffer buffer = CURRENT.get();
        buffer.chunk = null;
        buffer.sections = null;

        if (SectionInstall.MODE == SectionInstall.VANILLA
            || chunk.getClass() != ProtoChunk.class
            || chunk.getHeightAccessorForGeneration() != chunk
            || ((ProtoChunk)chunk).getBelowZeroRetrogen() != null
            || chunk.getPersistedStatus().isOrAfter(ChunkStatus.INITIALIZE_LIGHT)) {
            return null;
        }

        LevelChunkSection[] sections = chunk.getSections();
        if (sections.length == 0 || chunk.getMinY() != chunk.getMinSectionY() << 4 || sections.length * 16 != chunk.getHeight()) {
            return null;
        }

        Strategy<BlockState> strategy = sections[0].getStates().strategy;
        if (strategy.entryCount() != 4096
            || strategy.getIndex(1, 0, 0) != 1
            || strategy.getIndex(0, 0, 1) != 16
            || strategy.getIndex(0, 1, 0) != 256) {
            return null;
        }

        for (LevelChunkSection section : sections) {
            if (!isFreshAir(section) || section.getStates().strategy != strategy) {
                return null;
            }
        }

        buffer.start(chunk, sections, strategy);
        return buffer;
    }

    /** Drops this thread's pending chunk without building it (only right after {@link #begin}). */
    public static void abandon() {
        TerrainBuffer buffer = CURRENT.get();
        buffer.chunk = null;
        buffer.sections = null;
    }

    /** Builds the sections of {@code chunk} if this thread still buffers it. */
    public static void materialize(final ChunkAccess chunk) {
        TerrainBuffer buffer = CURRENT.get();
        if (buffer.chunk == chunk) {
            buffer.materialize();
        }
    }

    private static boolean isFreshAir(final LevelChunkSection section) {
        if (section.nonEmptyBlockCount != 0 || section.tickingBlockCount != 0 || section.fluidCount != 0 || section.tickingFluidCount != 0) {
            return false;
        }

        PalettedContainer.Data<BlockState> data = section.getStates().data;
        return data.palette().getSize() == 1 && data.palette().valueFor(0) == AIR && data.storage().getBits() == 0;
    }

    private void start(final ChunkAccess chunk, final LevelChunkSection[] sections, final Strategy<BlockState> strategy) {
        this.chunk = chunk;
        this.sections = sections;
        this.strategy = strategy;
        this.minY = chunk.getMinY();
        this.maxY = chunk.getMaxY();
        this.sectionCount = sections.length;
        int size = sections.length << 12;
        if (this.ids.length < size) {
            this.ids = new char[size];
        } else {
            Arrays.fill(this.ids, 0, size, (char)0);
        }

        if (this.nonEmpty.length < sections.length) {
            this.nonEmpty = new int[sections.length];
        } else {
            Arrays.fill(this.nonEmpty, 0, sections.length, 0);
        }

        Arrays.fill(this.states, 0, this.stateCount, null);
        this.stateCount = 0;
        this.idMap.clear();
        this.lastState = null;
        Arrays.fill(this.preds, null);
        this.predCount = 0;
        this.idOf(AIR);
    }

    /** Local id of {@code state}, registering it on first use. */
    public int idOf(final BlockState state) {
        if (state == this.lastState) {
            return this.lastId;
        }

        int id = this.idMap.getInt(state);
        if (id < 0) {
            id = this.register(state);
        }

        this.lastState = state;
        this.lastId = id;
        return id;
    }

    private int register(final BlockState state) {
        int id = this.stateCount;
        if (id >= 0xFFFF) {
            throw new IllegalStateException("too many block states in one chunk");
        }

        if (id == this.states.length) {
            this.states = Arrays.copyOf(this.states, id * 2);
            this.info = Arrays.copyOf(this.info, id * 2);
        }

        int bits = SectionWriter.contribution(state, this.strategy);
        if (!state.getFluidState().isEmpty()) {
            bits |= I_HAS_FLUID;
        }

        if (state.isAir()) {
            bits |= I_IS_AIR;
        }

        for (int p = 0; p < this.predCount; p++) {
            if (this.preds[p].test(state)) {
                bits |= I_PRED << p;
            }
        }

        this.states[id] = state;
        this.info[id] = bits;
        this.stateCount = id + 1;
        this.idMap.put(state, id);
        return id;
    }

    /** Whether some registered state other than AIR (id 0) is {@code isAir()}: none in the chunk otherwise. */
    public boolean holdsAirLike() {
        for (int id = 1; id < this.stateCount; id++) {
            if ((this.info[id] & I_IS_AIR) != 0) {
                return true;
            }
        }

        return false;
    }

    public BlockState state(final int id) {
        return this.states[id];
    }

    /**
     * Slot of {@code predicate} (registered on first use and evaluated once per
     * local id), or -1 when there are too many distinct predicates.
     */
    public int predicateSlot(final Predicate<BlockState> predicate) {
        for (int p = 0; p < this.predCount; p++) {
            if (this.preds[p] == predicate) {
                return p;
            }
        }

        if (this.predCount == MAX_PREDS) {
            return -1;
        }

        int p = this.predCount++;
        this.preds[p] = predicate;
        int bit = I_PRED << p;
        for (int id = 0; id < this.stateCount; id++) {
            if (predicate.test(this.states[id])) {
                this.info[id] |= bit;
            }
        }

        return p;
    }

    public static int index(final int minY, final int x, final int y, final int z) {
        return (y - minY) << 8 | z << 4 | x;
    }

    /**
     * Writes {@code id} at an in-range position; keeps the per-section nonEmpty count.
     * Returns nothing; callers do the heightmap and post-processing parts.
     */
    public void set(final int x, final int y, final int z, final int id) {
        int index = (y - this.minY) << 8 | z << 4 | x;
        int old = this.ids[index];
        if (old != id) {
            this.ids[index] = (char)id;
            int delta = (this.info[id] & I_NON_EMPTY) - (this.info[old] & I_NON_EMPTY);
            if (delta != 0) {
                this.nonEmpty[index >>> 12] += delta;
            }
        }
    }

    /** Local id {@code ProtoChunk.getBlockState} would return the state of; y in range. */
    public int idAt(final int x, final int y, final int z) {
        int index = (y - this.minY) << 8 | z << 4 | x;
        return this.nonEmpty[index >>> 12] == 0 ? 0 : this.ids[index];
    }

    /** {@code ProtoChunk.getBlockState} on the buffered chunk. */
    public BlockState stateAt(final int x, final int y, final int z) {
        if (y < this.minY || y > this.maxY) {
            return Blocks.VOID_AIR.defaultBlockState();
        }

        return this.states[this.idAt(x, y, z)];
    }

    /** {@code ChunkAccess.getHighestFilledSectionIndex} on the buffered chunk. */
    public int highestFilledSectionIndex() {
        for (int s = this.sectionCount - 1; s >= 0; s--) {
            if (this.nonEmpty[s] != 0) {
                return s;
            }
        }

        return -1;
    }

    /**
     * {@code heightmap.update(x, y, z, state(id))} with the downward scan reading this
     * buffer; {@code slot} is {@code heightmap}'s predicate slot. Returns the same value.
     */
    public boolean updateHeightmap(final Heightmap heightmap, final int slot, final int x, final int y, final int z, final int id) {
        if (heightmap.chunk != this.chunk) {
            return this.updateHeightmapSlow(heightmap, slot, x, y, z, id);
        }

        // Heightmap.getFirstAvailable / setHeight with chunk.getMinY() resolved once
        // per buffer (start() reads it from the same chunk): data holds height - minY.
        final BitStorage data = heightmap.data;
        final int minY = this.minY;
        final int column = x + z * 16;
        int firstAvailable = data.get(column) + minY;
        if (y <= firstAvailable - 2) {
            return false;
        }

        int bit = I_PRED << slot;
        if ((this.info[id] & bit) != 0) {
            if (y >= firstAvailable) {
                ((HeightBound) heightmap).terrium$raise(y + 1);
                data.set(column, y + 1 - minY);
                return true;
            }
        } else if (firstAvailable - 1 == y) {
            for (int yy = y - 1; yy >= minY; yy--) {
                if ((this.info[this.idAt(x, yy, z)] & bit) != 0) {
                    ((HeightBound) heightmap).terrium$raise(yy + 1);
                    data.set(column, yy + 1 - minY);
                    return true;
                }
            }

            data.set(column, 0);
            return true;
        }

        return false;
    }

    private boolean updateHeightmapSlow(final Heightmap heightmap, final int slot, final int x, final int y, final int z, final int id) {
        int firstAvailable = heightmap.getFirstAvailable(x, z);
        if (y <= firstAvailable - 2) {
            return false;
        }

        int bit = I_PRED << slot;
        if ((this.info[id] & bit) != 0) {
            if (y >= firstAvailable) {
                heightmap.setHeight(x, z, y + 1);
                return true;
            }
        } else if (firstAvailable - 1 == y) {
            for (int yy = y - 1; yy >= this.minY; yy--) {
                if ((this.info[this.idAt(x, yy, z)] & bit) != 0) {
                    heightmap.setHeight(x, z, yy + 1);
                    return true;
                }
            }

            heightmap.setHeight(x, z, this.minY);
            return true;
        }

        return false;
    }

    /** Builds every section from the buffer and ends buffering. */
    public void materialize() {
        ChunkAccess owner = this.chunk;
        if (owner == null) {
            return;
        }

        this.chunk = null;
        try {
            if (this.counts.length < this.stateCount) {
                this.counts = new int[this.states.length];
                this.remap = new int[this.states.length];
                this.seen = new int[this.states.length];
                this.stamp = 0;
            }

            for (int s = 0; s < this.sectionCount; s++) {
                this.buildSection(s);
            }
        } finally {
            this.sections = null;
        }
    }

    private void buildSection(final int s) {
        final char[] ids = this.ids;
        final int base = s << 12;
        final int[] counts = this.counts;
        final int[] distinct = this.distinct;
        // Run-length histogram: counts[v] is touched once per run, not once per block.
        final int[] seen = this.seen;
        final int stamp = ++this.stamp;
        final int end = base + 4096;
        int last = ids[base];
        seen[last] = stamp;
        distinct[0] = last;
        int n = 1;
        int runStart = base;
        for (int i = base + 1; i < end; i++) {
            int v = ids[i];
            if (v != last) {
                counts[last] += i - runStart;
                runStart = i;
                last = v;
                if (seen[v] != stamp) {
                    seen[v] = stamp;
                    distinct[n++] = v;
                }
            }
        }

        counts[last] += end - runStart;

        LevelChunkSection section = this.sections[s];
        try {
            if (n == 1 && distinct[0] == 0) {
                return;
            }

            int nonEmptyCount = 0;
            int ticking = 0;
            int fluid = 0;
            int tickingFluid = 0;
            boolean unsafe = false;
            for (int k = 0; k < n; k++) {
                int v = distinct[k];
                int c = counts[v];
                int bits = this.info[v];
                if ((bits & SectionWriter.CONTRIB_UNSAFE) != 0) {
                    unsafe = true;
                }

                nonEmptyCount += (bits & 1) * c;
                ticking += (bits >> 1 & 1) * c;
                fluid += (bits >> 2 & 1) * c;
                tickingFluid += (bits >> 3 & 1) * c;
            }

            PalettedContainer<BlockState> container = section.getStates();
            PalettedContainer.Data<BlockState> data = unsafe ? null : this.buildData(container, n, base);
            if (data == null) {
                this.writeSlow(section, base);
                return;
            }

            container.data = data;
            section.nonEmptyBlockCount = (short)nonEmptyCount;
            section.tickingBlockCount = (short)ticking;
            section.fluidCount = (short)fluid;
            section.tickingFluidCount = (short)tickingFluid;
            if (SectionInstall.MODE == SectionInstall.RECOUNT) {
                // Other mods' handlers on setBlockState did not run: their recount hooks
                // rebuild the same state from the installed contents (SectionRecount).
                section.recalcBlockCounts();
            }
        } finally {
            for (int k = 0; k < n; k++) {
                counts[distinct[k]] = 0;
            }
        }
    }

    private PalettedContainer.@Nullable Data<BlockState> buildData(final PalettedContainer<BlockState> container, final int n, final int base) {
        if (n == 1) {
            return new PalettedContainer<>(this.states[this.distinct[0]], this.strategy).data;
        }

        Configuration configuration = this.strategy.getConfigurationForPaletteSize(n);
        int bits = configuration.bitsInMemory();
        if (bits <= 0 || bits > 16 || configuration.alwaysRepack()) {
            return null;
        }

        List<BlockState> entries = new ArrayList<>(n);
        for (int k = 0; k < n; k++) {
            entries.add(this.states[this.distinct[k]]);
        }

        Palette<BlockState> palette = configuration.createPalette(this.strategy, entries);
        if (palette.getSize() != n) {
            return null;
        }

        for (int k = 0; k < n; k++) {
            if (palette.valueFor(k) != entries.get(k)) {
                return null;
            }

            this.remap[this.distinct[k]] = k;
        }

        final int[] remap = this.remap;
        final char[] ids = this.ids;
        final int valuesPerLong = 64 / bits;
        final long[] raw = new long[(4096 + valuesPerLong - 1) / valuesPerLong];
        int i = base;
        final int end = base + 4096;
        for (int cell = 0; cell < raw.length; cell++) {
            long word = 0L;
            int stop = Math.min(i + valuesPerLong, end);
            for (int shift = 0; i < stop; i++, shift += bits) {
                word |= (long)remap[ids[i]] << shift;
            }

            raw[cell] = word;
        }

        return new PalettedContainer.Data<>(configuration, new SimpleBitStorage(bits, 4096, raw), palette);
    }

    /** The vanilla per-block writes, for a section whose counters cannot be summed. */
    private void writeSlow(final LevelChunkSection section, final int base) {
        for (int i = 0; i < 4096; i++) {
            int v = this.ids[base + i];
            if (v != 0) {
                section.setBlockState(i & 15, i >>> 8, i >>> 4 & 15, this.states[v], false);
            }
        }
    }
}
