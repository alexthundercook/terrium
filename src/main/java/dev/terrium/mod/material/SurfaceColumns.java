package dev.terrium.mod.material;

import dev.terrium.mod.chunk.TerrainBuffer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.BlockColumn;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import org.jspecify.annotations.Nullable;

/**
 * Per-chunk state of the buffered {@code buildSurface} column pass
 * ({@code MaterialSystemMixin.terrium$buildSurfaceBuffered}), so the per-column body can live in
 * its own small methods. Confined to the thread running that pass.
 */
public final class SurfaceColumns {
    public final TerrainBuffer buffer;
    public final Heightmap[] heightmaps;
    public final int[] slots;
    public final BiomeManager biomeManager;
    public final ChunkAccess protoChunk;
    public final MaterialRuleContext context;
    public final RuleEvaluator rule;
    public final int minY;
    public final int maxY;
    public final int minBlockX;
    public final int minBlockZ;
    public final BlockPos.MutableBlockPos columnPos;
    public final BlockPos.MutableBlockPos blockPos;
    /** Local x, z of the current column, read by {@link #column}. */
    public final int[] local;
    public final int @Nullable [] firstAvailable;
    public BlockColumn column;
    /** Post-processing marks of the pass, replayed in vanilla's column order. */
    public final MarkLog marks;
    /** The root rule when it is this mod's sequence evaluator (interior runs), else null. */
    public final RuleMasks.@Nullable SeqRule top;
    /**
     * The context's horizon when the root rule is one of this mod's evaluators (which maintain
     * it, and clamp it for any rule they do not know), else null: then every block is evaluated.
     */
    public final @Nullable Horizon horizon;

    public SurfaceColumns(
        final TerrainBuffer buffer,
        final Heightmap[] heightmaps,
        final int[] slots,
        final BiomeManager biomeManager,
        final ChunkAccess protoChunk,
        final MaterialRuleContext context,
        final RuleEvaluator rule,
        final int minY,
        final int maxY,
        final int minBlockX,
        final int minBlockZ,
        final BlockPos.MutableBlockPos columnPos,
        final BlockPos.MutableBlockPos blockPos,
        final int[] local,
        final int @Nullable [] firstAvailable,
        final MarkLog marks
    ) {
        this.buffer = buffer;
        this.heightmaps = heightmaps;
        this.slots = slots;
        this.biomeManager = biomeManager;
        this.protoChunk = protoChunk;
        this.context = context;
        this.rule = rule;
        this.minY = minY;
        this.maxY = maxY;
        this.minBlockX = minBlockX;
        this.minBlockZ = minBlockZ;
        this.columnPos = columnPos;
        this.blockPos = blockPos;
        this.local = local;
        this.firstAvailable = firstAvailable;
        this.marks = marks;
        this.top = rule instanceof RuleMasks.SeqRule seq ? seq : null;
        this.horizon = RuleMasks.keepsHorizon(rule) && (Object)context instanceof Horizon.Holder holder ? holder.terrium$horizon() : null;
    }
}
