package dev.terrium.mod.mixin.chunk;

import dev.terrium.mod.chunk.AirLikeFloor;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/**
 * {@code Heightmap.primeHeightmaps} for a {@link ProtoChunk} with each heightmap's
 * predicate run once per palette entry of each section instead of once per block.
 *
 * <p>Vanilla sets, per column and heightmap, {@code y + 1} for the highest {@code y}
 * (from the top of the highest filled section down) whose state is not
 * {@code Blocks.AIR} and passes the predicate, and leaves the entry alone when
 * there is none. {@code ProtoChunk.getBlockState} returns AIR for every block of a
 * section with only air, so such sections never match and are skipped. The scan
 * here visits the same sections top-down and, per column, stops once every
 * heightmap has its answer; the heights it sets are the same.
 */
@Mixin(Heightmap.class)
abstract class HeightmapPrimeMixin {
    /**
     * @author terrium
     * @reason per-palette-entry predicates for ProtoChunks; same heights
     */
    @Overwrite
    public static void primeHeightmaps(final ChunkAccess chunk, final Set<Heightmap.Types> types) {
        if (!types.isEmpty()) {
            if (chunk.getClass() == ProtoChunk.class && terrium$derive(chunk, types)) {
                return;
            }

            int size = types.size();
            List<Heightmap> allHeightmaps = new ObjectArrayList<>(size);

            for (Heightmap.Types type : types) {
                allHeightmaps.add(chunk.getOrCreateHeightmapUnprimed(type));
            }

            if (size <= 30 && chunk.getClass() == ProtoChunk.class && terrium$primeFast(chunk, allHeightmaps)) {
                return;
            }

            List<Heightmap> remainingHeightmaps = new ObjectArrayList<>(size);
            int highestSectionPosition = chunk.getHighestSectionPosition() + 16;
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    remainingHeightmaps.clear();
                    remainingHeightmaps.addAll(allHeightmaps);

                    for (int y = highestSectionPosition - 1; y >= chunk.getMinY(); y--) {
                        pos.set(x, y, z);
                        BlockState state = chunk.getBlockState(pos);
                        if (!state.is(Blocks.AIR)) {
                            for (int i = 0; i < remainingHeightmaps.size(); i++) {
                                Heightmap heightmap = remainingHeightmaps.get(i);
                                if (heightmap.isOpaque.test(state)) {
                                    heightmap.setHeight(x, z, y + 1);
                                    remainingHeightmaps.remove(i);
                                    i--;
                                }
                            }

                            if (remainingHeightmaps.isEmpty()) {
                                break;
                            }
                        }
                    }
                }
            }
        }
    }

    /** False (nothing written) when the chunk's layout is not the expected one. */
    private static boolean terrium$primeFast(final ChunkAccess chunk, final List<Heightmap> heightmaps) {
        LevelChunkSection[] sections = chunk.getSections();
        int count = heightmaps.size();
        if (sections.length * 16 != chunk.getHeight() || chunk.getMinY() != chunk.getMinSectionY() << 4) {
            return false;
        }

        for (LevelChunkSection section : sections) {
            Strategy<BlockState> strategy = section.getStates().strategy;
            if (strategy.entryCount() != 4096
                || strategy.getIndex(1, 0, 0) != 1
                || strategy.getIndex(0, 0, 1) != 16
                || strategy.getIndex(0, 1, 0) != 256) {
                return false;
            }
        }

        @SuppressWarnings("unchecked") // reason: generic array creation; every element is a Heightmap's Predicate<BlockState>
        Predicate<BlockState>[] predicates = new Predicate[count];
        for (int i = 0; i < count; i++) {
            predicates[i] = heightmaps.get(i).isOpaque;
        }

        final int all = (1 << count) - 1;
        final int[] remaining = new int[256];
        java.util.Arrays.fill(remaining, all);
        int open = 256;
        int[] masks = new int[16];
        int minY = chunk.getMinY();

        for (int s = chunk.getHighestFilledSectionIndex(); s >= 0 && open > 0; s--) {
            LevelChunkSection section = sections[s];
            if (section.hasOnlyAir()) {
                continue;
            }

            PalettedContainer.Data<BlockState> data = section.getStates().data;
            Palette<BlockState> palette = data.palette();
            BitStorage storage = data.storage();
            int paletteSize = palette.getSize();
            boolean small = paletteSize <= 4096;
            int any = 0;
            if (small) {
                if (masks.length < paletteSize) {
                    masks = new int[paletteSize];
                }

                for (int e = 0; e < paletteSize; e++) {
                    int m = terrium$mask(palette.valueFor(e), predicates);
                    masks[e] = m;
                    any |= m;
                }

                if (any == 0) {
                    continue;
                }
            }

            int sectionBase = minY + (s << 4);
            boolean single = storage.getBits() == 0;
            for (int column = 0; column < 256; column++) {
                int rem = remaining[column];
                if (rem == 0) {
                    continue;
                }

                for (int ly = 15; ly >= 0; ly--) {
                    int index = ly << 8 | column;
                    int m;
                    if (small) {
                        m = masks[single ? 0 : storage.get(index)];
                    } else {
                        m = terrium$mask(palette.valueFor(storage.get(index)), predicates);
                    }

                    int hit = m & rem;
                    if (hit != 0) {
                        int x = column & 15;
                        int z = column >>> 4;
                        for (int i = 0; i < count; i++) {
                            if ((hit >> i & 1) != 0) {
                                heightmaps.get(i).setHeight(x, z, sectionBase + ly + 1);
                            }
                        }

                        rem &= ~hit;
                        if (rem == 0) {
                            open--;
                            break;
                        }
                    }
                }

                remaining[column] = rem;
            }
        }

        return true;
    }

    private static int terrium$mask(final BlockState state, final Predicate<BlockState>[] predicates) {
        if (state.is(Blocks.AIR)) {
            return 0;
        }

        int m = 0;
        for (int i = 0; i < predicates.length; i++) {
            if (predicates[i].test(state)) {
                m |= 1 << i;
            }
        }

        return m;
    }

    /**
     * The four final heightmaps at the end of TERRAIN, derived from the two {@code _WG} maps the
     * TERRAIN writers keep with {@code Heightmap.update} (from all-zero maps, {@code update} keeps
     * "highest y whose state passes, plus 1", which is what the scan computes).
     *
     * <p>{@code WORLD_SURFACE} and {@code OCEAN_FLOOR} share their predicate object with
     * {@code WORLD_SURFACE_WG} and {@code OCEAN_FLOOR_WG}: a raw copy. The scan reads AIR for every
     * block of a section with only air-like states, {@code update} read whatever stood there when it
     * ran; the two agree only when no air-like state passes the predicate. {@code WORLD_SURFACE}'s
     * ({@code NOT_AIR}) rejects every one; {@code OCEAN_FLOOR} is copied only when
     * {@link AirLikeFloor#accepted} is false. {@code MOTION_BLOCKING} and
     * {@code MOTION_BLOCKING_NO_LEAVES}: every state at or above {@code WORLD_SURFACE_WG}'s height
     * {@code h} is {@code isAir()}; when no air-like state there passes their predicates (checked
     * on the palettes), the scan finds its answer at or below {@code h - 1}, so it starts there.
     *
     * <p>Only for a fresh request (no requested map exists yet: the scan leaves a column without a
     * match untouched, so only an all-zero map equals a copy), a plain generation chunk with
     * persisted status BIOMES (TERRAIN's step), and predicates that reject {@code Blocks.AIR} (the
     * scan skips AIR before its predicate, {@code update} does not). False, with nothing created or
     * written, otherwise.
     */
    private static boolean terrium$derive(final ChunkAccess chunk, final Set<Heightmap.Types> types) {
        if (types.size() > 4
            || chunk.getPersistedStatus() != ChunkStatus.BIOMES
            || chunk.getBelowZeroRetrogen() != null
            || chunk.getBlendingData() != null
            || chunk.isUpgrading()
            || chunk.getHeightAccessorForGeneration() != chunk) {
            return false;
        }

        Heightmap surfaceWg = chunk.heightmaps.get(Heightmap.Types.WORLD_SURFACE_WG);
        Heightmap oceanWg = chunk.heightmaps.get(Heightmap.Types.OCEAN_FLOOR_WG);
        if (surfaceWg == null || oceanWg == null || surfaceWg.chunk != chunk || oceanWg.chunk != chunk
            || surfaceWg.isOpaque != Heightmap.Types.WORLD_SURFACE_WG.isOpaque()
            || oceanWg.isOpaque != Heightmap.Types.OCEAN_FLOOR_WG.isOpaque()) {
            return false;
        }

        BlockState air = Blocks.AIR.defaultBlockState();
        int motionCount = 0;
        for (Heightmap.Types type : types) {
            if (chunk.heightmaps.get(type) != null || type.isOpaque().test(air)) {
                return false;
            }

            switch (type) {
                case WORLD_SURFACE -> {
                    if (type.isOpaque() != surfaceWg.isOpaque) {
                        return false;
                    }
                }
                case OCEAN_FLOOR -> {
                    if (type.isOpaque() != oceanWg.isOpaque || AirLikeFloor.accepted()) {
                        return false;
                    }
                }
                case MOTION_BLOCKING, MOTION_BLOCKING_NO_LEAVES -> motionCount++;
                default -> {
                    return false;
                }
            }
        }

        LevelChunkSection[] sections = chunk.getSections();
        int[] top = null;
        @SuppressWarnings("unchecked") // reason: generic array creation; every element is a Heightmap.Types' Predicate<BlockState>
        Predicate<BlockState>[] predicates = new Predicate[motionCount];
        if (motionCount != 0) {
            if (sections.length * 16 != chunk.getHeight() || chunk.getMinY() != chunk.getMinSectionY() << 4) {
                return false;
            }

            for (LevelChunkSection section : sections) {
                Strategy<BlockState> strategy = section.getStates().strategy;
                if (strategy.entryCount() != 4096
                    || strategy.getIndex(1, 0, 0) != 1
                    || strategy.getIndex(0, 0, 1) != 16
                    || strategy.getIndex(0, 1, 0) != 256) {
                    return false;
                }
            }

            int i = 0;
            for (Heightmap.Types type : types) {
                if (type == Heightmap.Types.MOTION_BLOCKING || type == Heightmap.Types.MOTION_BLOCKING_NO_LEAVES) {
                    predicates[i++] = type.isOpaque();
                }
            }

            // WORLD_SURFACE_WG's first available heights: stored value + minY (getFirstAvailable)
            BitStorage surfaceData = surfaceWg.data;
            if (surfaceData.getSize() != 256) {
                return false;
            }

            int minY = chunk.getMinY();
            top = new int[256];
            surfaceData.unpack(top);
            int lowestTop = Integer.MAX_VALUE;
            for (int column = 0; column < 256; column++) {
                int h = top[column] + minY;
                top[column] = h;
                lowestTop = Math.min(lowestTop, h);
            }

            // air guard: no air-like state at or above some column's h may pass a motion predicate
            int lowestSection = Math.max(0, (lowestTop - 1 - minY) >> 4);
            for (int s = chunk.getHighestFilledSectionIndex(); s >= lowestSection; s--) {
                LevelChunkSection section = sections[s];
                if (section.hasOnlyAir()) {
                    continue;
                }

                Palette<BlockState> palette = section.getStates().data.palette();
                int paletteSize = palette.getSize();
                if (paletteSize > 4096) {
                    return false;
                }

                for (int e = 0; e < paletteSize; e++) {
                    BlockState state = palette.valueFor(e);
                    if (state.isAir() && terrium$mask(state, predicates) != 0) {
                        return false;
                    }
                }
            }
        }

        List<Heightmap> motion = new ObjectArrayList<>(motionCount);
        for (Heightmap.Types type : types) {
            Heightmap heightmap = chunk.getOrCreateHeightmapUnprimed(type);
            switch (type) {
                case WORLD_SURFACE -> heightmap.setRawData(chunk, type, surfaceWg.getRawData());
                case OCEAN_FLOOR -> heightmap.setRawData(chunk, type, oceanWg.getRawData());
                default -> motion.add(heightmap);
            }
        }

        if (motionCount != 0) {
            terrium$scanBelow(chunk, sections, motion, predicates, top);
        }

        return true;
    }

    /**
     * Per column and heightmap, {@code y + 1} for the highest {@code y < top[column]} whose state is
     * not AIR and passes {@code predicates[i]} ({@code heightmaps.get(i)}'s), the entry left at 0 (the
     * fresh map's value) when there is none: what the scan sets. Each column reads down from
     * {@code top - 1}; a palette entry's mask is computed the first time an id is met. The heights
     * are packed into the maps' storage layout and installed with {@code setRawData}.
     */
    private static void terrium$scanBelow(
        final ChunkAccess chunk, final LevelChunkSection[] sections, final List<Heightmap> heightmaps, final Predicate<BlockState>[] predicates,
        final int[] top
    ) {
        int count = heightmaps.size();
        int all = (1 << count) - 1;
        int minY = chunk.getMinY();
        int[] values = new int[count << 8];
        int[][] masks = new int[sections.length][];
        for (int column = 0; column < 256; column++) {
            int y = top[column] - 1;
            int rem = all;
            while (rem != 0 && y >= minY) {
                int s = (y - minY) >> 4;
                LevelChunkSection section = sections[s];
                int sectionBase = minY + (s << 4);
                if (!section.hasOnlyAir()) {
                    PalettedContainer.Data<BlockState> data = section.getStates().data;
                    Palette<BlockState> palette = data.palette();
                    BitStorage storage = data.storage();
                    int[] sectionMasks = masks[s];
                    if (sectionMasks == null) {
                        int paletteSize = palette.getSize();
                        if (paletteSize <= 4096) {
                            sectionMasks = new int[paletteSize];
                            java.util.Arrays.fill(sectionMasks, -1);
                            masks[s] = sectionMasks;
                        }
                    }

                    boolean single = storage.getBits() == 0;
                    for (int ly = y - sectionBase; ly >= 0; ly--) {
                        int id = single ? 0 : storage.get(ly << 8 | column);
                        int m;
                        if (sectionMasks != null) {
                            m = sectionMasks[id];
                            if (m < 0) {
                                m = sectionMasks[id] = terrium$mask(palette.valueFor(id), predicates);
                            }
                        } else {
                            m = terrium$mask(palette.valueFor(id), predicates);
                        }

                        int hit = m & rem;
                        if (hit != 0) {
                            int value = sectionBase + ly + 1 - minY;
                            for (int i = 0; i < count; i++) {
                                if ((hit >> i & 1) != 0) {
                                    values[i << 8 | column] = value;
                                }
                            }

                            rem &= ~hit;
                            if (rem == 0) {
                                break;
                            }
                        }
                    }
                }

                y = sectionBase - 1;
            }
        }

        for (int i = 0; i < count; i++) {
            Heightmap heightmap = heightmaps.get(i);
            BitStorage storage = heightmap.data;
            int[] column = java.util.Arrays.copyOfRange(values, i << 8, (i + 1) << 8);
            long[] raw = dev.terrium.mod.chunk.FastPack.packWords(column, storage.getBits(), 256);
            if (raw.length == storage.getRaw().length) {
                heightmap.setRawData(chunk, terrium$typeOf(heightmap), raw);
            } else {
                for (int c = 0; c < 256; c++) {
                    if (column[c] != 0) {
                        heightmap.setHeight(c & 15, c >>> 4, column[c] + minY);
                    }
                }
            }
        }
    }

    /** The type a final motion map was created for (only used for setRawData's warning path, which equal lengths never reach). */
    private static Heightmap.Types terrium$typeOf(final Heightmap heightmap) {
        return heightmap.isOpaque == Heightmap.Types.MOTION_BLOCKING_NO_LEAVES.isOpaque()
            ? Heightmap.Types.MOTION_BLOCKING_NO_LEAVES
            : Heightmap.Types.MOTION_BLOCKING;
    }
}
