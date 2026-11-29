package dev.terrium.mod.material;

import dev.terrium.mod.chunk.SectionWriter;
import java.util.EnumSet;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import org.jspecify.annotations.Nullable;

/**
 * The direct column walk of one {@code MaterialSystem.buildSurface} call, for a chunk whose blocks
 * are in its sections: vanilla's walk down each column, with
 * <ul>
 *   <li>each column's air / fluid / stone classification read once from the section palettes
 *       into a small array, instead of a {@code ProtoChunk.getBlockState} per block for the main
 *       pass plus a second one for the ceiling-stone lookahead;</li>
 *   <li>rule results written with an unchecked section write plus the same heightmap updates
 *       and post-processing marks that {@code ProtoChunk.setBlockState} would do, without taking
 *       the section's {@code ThreadingDetector} lock per block.</li>
 * </ul>
 * Only for a chunk {@link #writeHeightmaps} accepts, decided once per call before the walk's first
 * write (a write can only add a heightmap, never remove one).
 */
public final class DirectColumns {
    private static final byte KIND_AIR = 0;
    private static final byte KIND_FLUID = 1;
    private static final byte KIND_STONE = 2;

    /** The heightmaps {@code ProtoChunk.setBlockState} updates, in its order. */
    private final Heightmap[] heightmaps;
    /** Per-heightmap first available height of the current column. */
    private final int[] firstAvailable;
    /** Kinds for y in [chunkMinY - 1, chunkMaxY + 1], indexed by y - kindBase. */
    private final byte[] kinds;
    private final int kindBase;
    private final int chunkMinY;
    private final int chunkMaxY;
    private final LevelChunkSection[] sections;
    private final SectionWriter[] writers;

    public DirectColumns(final ChunkAccess chunk, final Heightmap[] heightmaps) {
        this.heightmaps = heightmaps;
        this.firstAvailable = new int[heightmaps.length];
        this.chunkMinY = chunk.getMinY();
        this.chunkMaxY = chunk.getMaxY();
        this.kindBase = this.chunkMinY - 1;
        this.kinds = new byte[this.chunkMaxY - this.chunkMinY + 3];
        this.sections = chunk.getSections();
        this.writers = new SectionWriter[this.sections.length];
    }

    /**
     * The heightmaps {@code ProtoChunk.setBlockState} would update, in its
     * iteration order, or null when the fast write path must not be used.
     */
    public static Heightmap @Nullable [] writeHeightmaps(final ChunkAccess chunk, final LevelHeightAccessor heightAccessor) {
        if (chunk.getClass() != ProtoChunk.class || heightAccessor != chunk) {
            return null;
        }

        ChunkStatus status = chunk.getPersistedStatus();
        if (status.isOrAfter(ChunkStatus.INITIALIZE_LIGHT)) {
            return null;
        }

        EnumSet<Heightmap.Types> types = status.heightmapsAfter();
        Map<Heightmap.Types, Heightmap> heightmaps = chunk.heightmaps;
        Heightmap[] result = new Heightmap[types.size()];
        int i = 0;

        for (Heightmap.Types type : types) {
            Heightmap heightmap = heightmaps.get(type);
            if (heightmap == null) {
                return null;
            }

            result[i++] = heightmap;
        }

        return i == result.length ? result : null;
    }

    /**
     * Vanilla's walk down column (x, z), from {@code height} to {@code endY}: the same
     * {@code updateY} and {@code tryApply} calls, in order. The walk only looks at whether the old
     * block is air, fluid or neither, and a write at {@code y} never changes the blocks below
     * {@code y} that are still to be read, so classifying the column up front is exact.
     */
    public void walk(
        final ChunkAccess protoChunk,
        final MaterialRuleContext context,
        final RuleEvaluator rule,
        final BlockPos.MutableBlockPos columnPos,
        final int x,
        final int z,
        final int blockX,
        final int blockZ,
        final int height,
        final int endY,
        final int minY,
        final int maxY
    ) {
        final byte[] kinds = this.kinds;
        final int kindBase = this.kindBase;
        final Heightmap[] heightmaps = this.heightmaps;
        final int[] firstAvailable = this.firstAvailable;
        this.fillKinds(x, z, height, endY - 1);
        for (int i = 0; i < heightmaps.length; i++) {
            firstAvailable[i] = heightmaps[i].getFirstAvailable(x, z);
        }

        int stoneAboveDepth = 0;
        int waterHeight = Integer.MIN_VALUE;
        int nextCeilingStoneY = Integer.MAX_VALUE;
        for (int y = height; y >= endY; y--) {
            byte kind = kinds[y - kindBase];
            if (kind == KIND_AIR) {
                stoneAboveDepth = 0;
                waterHeight = Integer.MIN_VALUE;
            } else if (kind == KIND_FLUID) {
                if (waterHeight == Integer.MIN_VALUE) {
                    waterHeight = y + 1;
                }
            } else {
                if (nextCeilingStoneY >= y) {
                    nextCeilingStoneY = DimensionType.WAY_BELOW_MIN_Y;

                    for (int lookaheadY = y - 1; lookaheadY >= endY - 1; lookaheadY--) {
                        if (kinds[lookaheadY - kindBase] != KIND_STONE) {
                            nextCeilingStoneY = lookaheadY + 1;
                            break;
                        }
                    }
                }

                stoneAboveDepth++;
                int stoneBelowDepth = y - nextCeilingStoneY + 1;
                context.updateY(stoneAboveDepth, stoneBelowDepth, waterHeight, y);
                if (y >= minY && y <= maxY) {
                    BlockState state = rule.tryApply(blockX, y, blockZ);
                    if (state != null) {
                        this.setBlock(protoChunk, columnPos, x, y, z, state);
                    }
                }
            }
        }
    }

    private SectionWriter writerFor(final int sectionIndex) {
        LevelChunkSection section = this.sections[sectionIndex];
        SectionWriter writer = this.writers[sectionIndex];
        if (writer == null || !writer.writes(section)) {
            writer = new SectionWriter(section);
            this.writers[sectionIndex] = writer;
        }

        return writer;
    }

    /**
     * Classifies the blocks of column (localX, localZ) from {@code top} down
     * to {@code bottom}, both inclusive, exactly as
     * {@code ProtoChunk.getBlockState} would return them: VOID_AIR outside
     * the build height, AIR for an air-only section.
     */
    private void fillKinds(final int localX, final int localZ, final int top, final int bottom) {
        final byte[] kinds = this.kinds;
        final int kindBase = this.kindBase;
        final LevelChunkSection[] sections = this.sections;
        final int chunkMinY = this.chunkMinY;
        int y = top;

        while (y > this.chunkMaxY && y >= bottom) {
            kinds[y - kindBase] = KIND_AIR;
            y--;
        }

        BlockState lastState = null;
        byte lastKind = KIND_AIR;

        while (y >= bottom && y >= chunkMinY) {
            int sectionIndex = (y - chunkMinY) >> 4;
            LevelChunkSection section = sections[sectionIndex];
            int sectionBottom = Math.max(Math.max(y & ~15, chunkMinY), bottom);
            if (section.hasOnlyAir()) {
                for (; y >= sectionBottom; y--) {
                    kinds[y - kindBase] = KIND_AIR;
                }
            } else if (this.writerFor(sectionIndex).readable()) {
                // Same states section.getBlockState would return, read as palette ids;
                // each id's kind is classified once per palette Data (tag = kind + 1).
                SectionWriter writer = this.writers[sectionIndex];
                for (; y >= sectionBottom; y--) {
                    int id = writer.idAt(localX, y & 15, localZ);
                    int tag = writer.tag(id);
                    if (tag == 0) {
                        BlockState state = writer.valueFor(id);
                        tag = 1 + (state.isAir() ? KIND_AIR : (state.getFluidState().isEmpty() ? KIND_STONE : KIND_FLUID));
                        writer.setTag(id, tag);
                    }

                    kinds[y - kindBase] = (byte)(tag - 1);
                }
            } else {
                for (; y >= sectionBottom; y--) {
                    BlockState state = section.getBlockState(localX, y & 15, localZ);
                    if (state != lastState) {
                        lastState = state;
                        lastKind = state.isAir() ? KIND_AIR : (state.getFluidState().isEmpty() ? KIND_STONE : KIND_FLUID);
                    }

                    kinds[y - kindBase] = lastKind;
                }
            }
        }

        for (; y >= bottom; y--) {
            kinds[y - kindBase] = KIND_AIR;
        }
    }

    /**
     * {@code BlockColumn.setBlock} followed by {@code ProtoChunk.setBlockState}, with an unchecked
     * section write through {@link SectionWriter} and without the heightmap updates that provably
     * return at once. {@code y} is inside the build height.
     */
    private void setBlock(
        final ChunkAccess chunk,
        final BlockPos.MutableBlockPos columnPos,
        final int localX,
        final int y,
        final int localZ,
        final BlockState state
    ) {
        int sectionIndex = chunk.getSectionIndex(y);
        LevelChunkSection section = this.sections[sectionIndex];
        boolean wasEmpty = section.hasOnlyAir();
        if (wasEmpty && state.is(Blocks.AIR)) {
            return;
        }

        this.writerFor(sectionIndex).set(localX, y & 15, localZ, state);

        final Heightmap[] heightmaps = this.heightmaps;
        final int[] firstAvailable = this.firstAvailable;
        for (int i = 0; i < heightmaps.length; i++) {
            // Heightmap.update returns at once when localY <= firstAvailable - 2.
            // Only this column's writes change this column's entry, and the cache
            // is re-read after every call that can change it.
            if (y > firstAvailable[i] - 2) {
                Heightmap heightmap = heightmaps[i];
                heightmap.update(localX, y, localZ, state);
                firstAvailable[i] = heightmap.getFirstAvailable(localX, localZ);
            }
        }

        if (!state.getFluidState().isEmpty()) {
            chunk.markPosForPostProcessing(columnPos.setY(y));
        }
    }
}
