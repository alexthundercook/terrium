package dev.terrium.mod.chunk;

import dev.terrium.mod.TerriumMod;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

/**
 * Exact replacement for {@code section.setBlockState(x, y, z, state, false)}
 * when the caller ignores the returned previous state.
 *
 * <p>The first write of a state into the section's current
 * {@code PalettedContainer.Data} is the real {@link LevelChunkSection#setBlockState}:
 * palette insertion order, resizes (and the {@code copyFrom} reshuffle they do) and
 * every mixin on that method run unchanged. Its palette id is then remembered.
 * Later writes of a remembered state go straight into the {@link SimpleBitStorage}'s
 * long[] with exactly the bit layout {@code SimpleBitStorage.getAndSet} uses, and the
 * four section counters change by {@code contrib(new) - contrib(old)}.
 *
 * <p>{@code contrib(state)} is what {@code setBlockState} adds to the counters when it
 * writes {@code state} over AIR, and (by the method's symmetry) what it subtracts when
 * {@code state} is the previous block. It is measured once per state with the real
 * {@code setBlockState} on a private scratch section, so it honours whatever is
 * injected into that method (Fabric's isAir redirect). A state whose measurement is
 * not a clean 0/1 per counter always takes the real path.
 *
 * <p>Palette ids of existing entries never change while the {@code Data} object is
 * the same (Linear/HashMap palettes only append; a resize installs a new Data), and
 * the Data identity is checked on every write, so writes made by anyone else in
 * between (resizes included) are picked up. Instances are confined to one thread.
 *
 * <p>The direct writes skip any code another mod runs inside {@code setBlockState}. When
 * {@link #DIRECT} is false (see {@link #foreignHandlers}) every write is the real method,
 * so such code runs once per write, in the caller's order, as under vanilla.
 */
public final class SectionWriter {
    /** The instance fields vanilla's {@link LevelChunkSection} declares. */
    static final Set<String> VANILLA_FIELDS = Set.of(
        "nonEmptyBlockCount", "fluidCount", "tickingBlockCount", "tickingFluidCount", "states", "biomes");
    /** Handler parameter types of injectors that run code at a point of the target (not value modifiers). */
    static final Set<String> CALLBACK_TYPES = Set.of(
        "org.spongepowered.asm.mixin.injection.callback.CallbackInfo",
        "org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable",
        "com.llamalad7.mixinextras.injector.wrapoperation.Operation");
    /**
     * True when writes may bypass {@code setBlockState}: no other mod keeps per-section state
     * or runs a callback on {@link LevelChunkSection}. Fixed for the JVM: mixins are applied
     * when the class loads.
     */
    static final boolean DIRECT = !foreignHandlers();
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    /** Bits of a contribution: nonEmpty, ticking, fluid, tickingFluid. */
    private static final int C_NON_EMPTY = 1;
    private static final int C_TICKING = 2;
    private static final int C_FLUID = 4;
    private static final int C_TICKING_FLUID = 8;
    /** Contribution of a state that must always use the real write. */
    private static final int C_UNSAFE = 16;
    /**
     * Contribution per state, never pruned: block states are made once, at {@code Blocks}
     * bootstrap, so the map holds at most one entry per state of the JVM. Every input of a
     * contribution is fixed for the state's life and read no tag: {@code isAir} and
     * {@code isRandomlyTicking} are set when the state is built ({@code isRandomlyTicking} is also
     * refreshed by Fabric's oxidizable registration, which runs at mod initialisation), the fluid
     * state when {@code Blocks} initialises its caches, and a fluid's {@code isRandomlyTicking} is
     * its type's. So no registry or data pack reload changes a cached value.
     */
    private static final ConcurrentHashMap<BlockState, Integer> CONTRIB = new ConcurrentHashMap<>();
    private static final ThreadLocal<LevelChunkSection> SCRATCH = new ThreadLocal<>();
    private static final boolean[] CELL_MUL_EXACT = new boolean[65];

    static {
        for (int d = 1; d <= 64; d++) {
            CELL_MUL_EXACT[d] = cellMulExact(d, (1 << 20) / d + 1);
        }
    }

    private final LevelChunkSection section;
    private final PalettedContainer<BlockState> states;
    private final Strategy<BlockState> strategy;

    private PalettedContainer.Data<BlockState> data;
    private Palette<BlockState> palette;
    private long[] raw;
    private int bits;
    private long mask;
    private int valuesPerLong;
    /** index / valuesPerLong == (index * cellMul) >>> 20 for every index < 4096 (checked). */
    private int cellMul;
    private boolean fast;
    /** Strategy.getIndex(x, y, z) == y << 8 | z << 4 | x (checked on construction). */
    private final boolean packedIndex;
    /** Per palette id: 0 unknown, else a caller-defined tag (see {@link #tag}). */
    private final byte[] idTag = new byte[256];

    private BlockState lastState;
    private int lastId;
    private BlockState[] keys = new BlockState[8];
    private int[] keyIds = new int[8];
    private int keyCount;
    /** Per palette id: 0 unknown, else 0x20 | contrib. */
    private final byte[] idContrib = new byte[256];

    public SectionWriter(final LevelChunkSection section) {
        this.section = section;
        this.states = section.getStates();
        this.strategy = this.states.strategy;
        this.packedIndex = this.strategy.entryCount() == 4096
            && this.strategy.getIndex(1, 0, 0) == 1
            && this.strategy.getIndex(0, 0, 1) == 16
            && this.strategy.getIndex(0, 1, 0) == 256
            && this.strategy.getIndex(15, 15, 15) == 4095;
        this.bind(this.states.data);
    }

    public boolean writes(final LevelChunkSection target) {
        return this.section == target;
    }

    private void bind(final PalettedContainer.Data<BlockState> newData) {
        this.data = newData;
        this.palette = newData.palette();
        this.lastState = null;
        this.keyCount = 0;
        Arrays.fill(this.idContrib, (byte)0);
        Arrays.fill(this.idTag, (byte)0);
        BitStorage storage = newData.storage();
        if (storage instanceof SimpleBitStorage simple && simple.getBits() > 0 && simple.getBits() <= 8) {
            this.raw = simple.getRaw();
            this.bits = simple.getBits();
            this.mask = (1L << this.bits) - 1L;
            this.valuesPerLong = (char)(64 / this.bits);
            this.cellMul = (1 << 20) / this.valuesPerLong + 1;
            this.fast = this.packedIndex && CELL_MUL_EXACT[this.valuesPerLong];
        } else {
            this.raw = null;
            this.fast = false;
        }
    }

    public void set(final int x, final int y, final int z, final BlockState state) {
        PalettedContainer.Data<BlockState> current = this.states.data;
        if (current != this.data) {
            this.bind(current);
        }

        if (DIRECT && this.fast) {
            int id;
            if (state == this.lastState) {
                id = this.lastId;
            } else {
                id = this.find(state);
            }

            if (id >= 0) {
                int index = y << 8 | z << 4 | x;
                int cell = (index * this.cellMul) >>> 20;
                int shift = (index - cell * this.valuesPerLong) * this.bits;
                long cellValue = this.raw[cell];
                int oldId = (int)(cellValue >> shift & this.mask);
                if (oldId == id) {
                    return;
                }

                int newContrib = this.contribOfId(id);
                int oldContrib = this.contribOfId(oldId);
                if (((newContrib | oldContrib) & C_UNSAFE) == 0) {
                    this.raw[cell] = cellValue & ~(this.mask << shift) | ((long)id & this.mask) << shift;
                    if (newContrib != oldContrib) {
                        LevelChunkSection s = this.section;
                        s.nonEmptyBlockCount = (short)(s.nonEmptyBlockCount + (newContrib & C_NON_EMPTY) - (oldContrib & C_NON_EMPTY));
                        s.tickingBlockCount = (short)(s.tickingBlockCount + ((newContrib & C_TICKING) >> 1) - ((oldContrib & C_TICKING) >> 1));
                        s.fluidCount = (short)(s.fluidCount + ((newContrib & C_FLUID) >> 2) - ((oldContrib & C_FLUID) >> 2));
                        s.tickingFluidCount = (short)(s.tickingFluidCount + ((newContrib & C_TICKING_FLUID) >> 3) - ((oldContrib & C_TICKING_FLUID) >> 3));
                    }

                    return;
                }
            }
        }

        this.section.setBlockState(x, y, z, state, false);
        current = this.states.data;
        if (current != this.data) {
            this.bind(current);
        }

        if (DIRECT && this.fast) {
            int id = this.readId(x, y, z);
            if (this.palette.valueFor(id) == state) {
                this.remember(state, id);
            }
        }
    }

    /**
     * True when {@link #idAt} can be used: the section's storage is a
     * {@link SimpleBitStorage} with a small palette. Rebinds first if the Data changed.
     */
    public boolean readable() {
        PalettedContainer.Data<BlockState> current = this.states.data;
        if (current != this.data) {
            this.bind(current);
        }

        return this.fast;
    }

    /**
     * Palette id at a section-local position; only valid right after
     * {@link #readable()} returned true and with no write in between.
     * {@code valueFor(idAt(x, y, z))} is what {@code section.getBlockState} returns.
     */
    public int idAt(final int x, final int y, final int z) {
        return this.readId(x, y, z);
    }

    public BlockState valueFor(final int id) {
        return this.palette.valueFor(id);
    }

    /** Caller-defined per-id tag (1..127), 0 when not yet set; cleared on every Data change. */
    public int tag(final int id) {
        return this.idTag[id];
    }

    public void setTag(final int id, final int tag) {
        this.idTag[id] = (byte)tag;
    }

    private int readId(final int x, final int y, final int z) {
        int index = y << 8 | z << 4 | x;
        int cell = (index * this.cellMul) >>> 20;
        int shift = (index - cell * this.valuesPerLong) * this.bits;
        return (int)(this.raw[cell] >> shift & this.mask);
    }

    private static boolean cellMulExact(final int divisor, final int mul) {
        for (int n = 0; n < 4096; n++) {
            if ((n * mul) >>> 20 != n / divisor) {
                return false;
            }
        }

        return true;
    }

    private int find(final BlockState state) {
        BlockState[] k = this.keys;
        for (int i = 0, n = this.keyCount; i < n; i++) {
            if (k[i] == state) {
                int id = this.keyIds[i];
                this.lastState = state;
                this.lastId = id;
                return id;
            }
        }

        return -1;
    }

    private void remember(final BlockState state, final int id) {
        for (int i = 0; i < this.keyCount; i++) {
            if (this.keys[i] == state) {
                this.keyIds[i] = id;
                this.lastState = state;
                this.lastId = id;
                return;
            }
        }

        if (this.keyCount == this.keys.length) {
            this.keys = Arrays.copyOf(this.keys, this.keyCount * 2);
            this.keyIds = Arrays.copyOf(this.keyIds, this.keyCount * 2);
        }

        this.keys[this.keyCount] = state;
        this.keyIds[this.keyCount] = id;
        this.keyCount++;
        this.lastState = state;
        this.lastId = id;
    }

    private int contribOfId(final int id) {
        byte b = this.idContrib[id];
        if (b == 0) {
            b = (byte)(0x20 | contribOf(this.palette.valueFor(id), this.strategy));
            this.idContrib[id] = b;
        }

        return b & 0x1F;
    }

    /**
     * What {@code setBlockState(x, y, z, state, false)} adds to the section counters
     * when it writes {@code state} over AIR: bit 0 nonEmpty, 1 ticking, 2 fluid,
     * 3 tickingFluid, measured with the real method; bit 4 ({@link #CONTRIB_UNSAFE})
     * when that is not a clean 0/1 per counter.
     */
    public static int contribution(final BlockState state, final Strategy<BlockState> strategy) {
        return contribOf(state, strategy);
    }

    public static final int CONTRIB_UNSAFE = C_UNSAFE;

    private static int contribOf(final BlockState state, final Strategy<BlockState> strategy) {
        Integer cached = CONTRIB.get(state);
        if (cached != null) {
            return cached;
        }

        int result = measure(state, strategy);
        CONTRIB.put(state, result);
        return result;
    }

    /** Runs the real {@code setBlockState} on an all-AIR scratch section. */
    private static int measure(final BlockState state, final Strategy<BlockState> strategy) {
        LevelChunkSection scratch = SCRATCH.get();
        if (scratch == null || scratch.getStates().strategy != strategy || !isZero(scratch)) {
            scratch = new LevelChunkSection(new PalettedContainer<>(AIR, strategy), null);
            SCRATCH.set(scratch);
        }

        if (!isZero(scratch) || scratch.getBlockState(0, 0, 0) != AIR) {
            return C_UNSAFE;
        }

        scratch.setBlockState(0, 0, 0, state, false);
        int nonEmpty = scratch.nonEmptyBlockCount;
        int ticking = scratch.tickingBlockCount;
        int fluid = scratch.fluidCount;
        int tickingFluid = scratch.tickingFluidCount;
        scratch.setBlockState(0, 0, 0, AIR, false);
        boolean clean = isZero(scratch) && scratch.getBlockState(0, 0, 0) == AIR;
        if (!clean) {
            SCRATCH.remove();
        }

        if (!clean || !isBit(nonEmpty) || !isBit(ticking) || !isBit(fluid) || !isBit(tickingFluid)) {
            return C_UNSAFE;
        }

        return nonEmpty * C_NON_EMPTY + ticking * C_TICKING + fluid * C_FLUID + tickingFluid * C_TICKING_FLUID;
    }

    /**
     * Whether the loaded {@link LevelChunkSection} carries another mod's per-write code that
     * the direct writes would skip: an instance field vanilla does not declare (state kept
     * per section, which only that mod's hooks can keep current), or a merged method taking a
     * {@code CallbackInfo} or MixinExtras {@code Operation} (an {@code @Inject},
     * {@code @WrapOperation} or {@code @WrapMethod} handler, code run at a point of a method).
     *
     * <p>Value modifiers that add no field, such as Fabric API's {@code @Redirect} of
     * {@code BlockState.isAir} inside {@code setBlockState} (a {@code (BlockState)boolean}
     * method), change only what vanilla's body computes; there that is the four counters,
     * whose per-state change {@link #contribution} measures with the real method, so they do
     * not make the direct writes inexact.
     */
    private static boolean foreignHandlers() {
        for (Field field : LevelChunkSection.class.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) && !VANILLA_FIELDS.contains(field.getName())) {
                TerriumMod.LOG.info("LevelChunkSection has foreign field {}: block writes go through setBlockState", field.getName());
                return true;
            }
        }

        for (Method method : LevelChunkSection.class.getDeclaredMethods()) {
            for (Class<?> type : method.getParameterTypes()) {
                if (CALLBACK_TYPES.contains(type.getName())) {
                    TerriumMod.LOG.info("LevelChunkSection has foreign handler {}: block writes go through setBlockState", method.getName());
                    return true;
                }
            }
        }

        return false;
    }

    private static boolean isZero(final LevelChunkSection s) {
        return s.nonEmptyBlockCount == 0 && s.tickingBlockCount == 0 && s.fluidCount == 0 && s.tickingFluidCount == 0;
    }

    private static boolean isBit(final int v) {
        return v == 0 || v == 1;
    }

    // ---- order-free ore veins ----

    /** A state-only verdict (no position, no random draw). */
    public interface StateVerdict {
        boolean test(BlockState state);
    }

    /** Identity of the current palette/storage pair; ids are stable while it is unchanged. */
    public Object dataToken() {
        PalettedContainer.Data<BlockState> current = this.states.data;
        if (current != this.data) {
            this.bind(current);
        }
        return current;
    }

    /**
     * Order-free apply on one (y, z) row: for every set bit {@code x} of {@code xBits} (0..15),
     * if {@code test} accepts the state at (x, y, z) then the position is set to {@code target}
     * (as {@code setBlockState(x, y, z, target, false)}) and counted. Returns the count.
     *
     * <p>Exact when the caller's semantics do not depend on order: each position is read once,
     * before any write to it, and written at most once. {@code verdicts} caches {@code test} per
     * palette id of the current {@code Data} (0 unknown, 1 false, 2 true): the caller must clear
     * it when {@link #dataToken()} changed since it was filled; this method clears it itself
     * when one of its own writes changes the Data. Storage words are loaded once per run of
     * positions in the same word and stored once if changed; counters move by
     * {@code contrib(new) - contrib(old)} as {@link #set}. A target not yet in the palette, an
     * unsafe contribution, or a section that is not {@link #readable()} takes the real write.
     */
    public int applyRow(final int y, final int z, int xBits, final BlockState target, final byte[] verdicts, final StateVerdict test) {
        int passes = 0;
        final int rowIndex = y << 8 | z << 4;
        outer:
        while (xBits != 0) {
            if (!DIRECT || !this.readable()) {
                // generic path: real reads and writes
                do {
                    int x = Integer.numberOfTrailingZeros(xBits);
                    xBits &= xBits - 1;
                    if (test.test(this.section.getBlockState(x, y, z))) {
                        passes++;
                        this.set(x, y, z, target);
                    }
                } while (xBits != 0);
                return passes;
            }
            final PalettedContainer.Data<BlockState> data = this.data;
            final long[] raw = this.raw;
            final int bits = this.bits;
            final long mask = this.mask;
            final int vpl = this.valuesPerLong;
            final int cellMul = this.cellMul;
            int targetId = target == this.lastState ? this.lastId : this.find(target);
            int targetContrib = targetId >= 0 ? this.contribOfId(targetId) : C_UNSAFE;
            int dNonEmpty = 0;
            int dTicking = 0;
            int dFluid = 0;
            int dTickingFluid = 0;
            try {
                while (xBits != 0) {
                    int x0 = Integer.numberOfTrailingZeros(xBits);
                    int cell = ((rowIndex | x0) * cellMul) >>> 20;
                    int base = cell * vpl;
                    int endX = base + vpl - rowIndex;
                    int inCell = endX >= 16 ? xBits : xBits & ((1 << endX) - 1);
                    xBits ^= inCell;
                    long word = raw[cell];
                    final long orig = word;
                    do {
                        int b = Integer.numberOfTrailingZeros(inCell);
                        inCell &= inCell - 1;
                        int shift = (rowIndex + b - base) * bits;
                        int oldId = (int) (word >>> shift & mask);
                        int v = verdicts[oldId];
                        if (v == 0) {
                            v = test.test(this.palette.valueFor(oldId)) ? 2 : 1;
                            verdicts[oldId] = (byte) v;
                        }
                        if (v == 1) {
                            continue;
                        }
                        passes++;
                        if (oldId == targetId) {
                            continue;
                        }
                        int oldContrib = this.contribOfId(oldId);
                        if (((targetContrib | oldContrib) & C_UNSAFE) == 0) {
                            word = word & ~(mask << shift) | ((long) targetId & mask) << shift;
                            if (targetContrib != oldContrib) {
                                dNonEmpty += (targetContrib & C_NON_EMPTY) - (oldContrib & C_NON_EMPTY);
                                dTicking += ((targetContrib & C_TICKING) >> 1) - ((oldContrib & C_TICKING) >> 1);
                                dFluid += ((targetContrib & C_FLUID) >> 2) - ((oldContrib & C_FLUID) >> 2);
                                dTickingFluid += ((targetContrib & C_TICKING_FLUID) >> 3) - ((oldContrib & C_TICKING_FLUID) >> 3);
                            }
                            continue;
                        }
                        // real write: publish what is pending first, then let set() do it
                        if (word != orig) {
                            raw[cell] = word;
                        }
                        this.flushCounters(dNonEmpty, dTicking, dFluid, dTickingFluid);
                        dNonEmpty = 0;
                        dTicking = 0;
                        dFluid = 0;
                        dTickingFluid = 0;
                        this.set(b, y, z, target);
                        if (this.states.data != data) {
                            Arrays.fill(verdicts, (byte) 0);
                        }
                        // re-read everything (ids, storage, target id) for the remaining bits
                        xBits |= inCell;
                        continue outer;
                    } while (inCell != 0);
                    if (word != orig) {
                        raw[cell] = word;
                    }
                }
            } finally {
                this.flushCounters(dNonEmpty, dTicking, dFluid, dTickingFluid);
            }
        }
        return passes;
    }

    private void flushCounters(final int dNonEmpty, final int dTicking, final int dFluid, final int dTickingFluid) {
        if ((dNonEmpty | dTicking | dFluid | dTickingFluid) != 0) {
            LevelChunkSection s = this.section;
            s.nonEmptyBlockCount = (short) (s.nonEmptyBlockCount + dNonEmpty);
            s.tickingBlockCount = (short) (s.tickingBlockCount + dTicking);
            s.fluidCount = (short) (s.fluidCount + dFluid);
            s.tickingFluidCount = (short) (s.tickingFluidCount + dTickingFluid);
        }
    }
}
