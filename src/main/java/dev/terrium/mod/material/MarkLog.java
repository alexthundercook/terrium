package dev.terrium.mod.material;

import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.chunk.ChunkAccess;

/**
 * Post-processing marks of one buffered {@code buildSurface} pass, recorded in emission order
 * and replayed in vanilla's column order (x outer, z inner; each column's marks in their own
 * order). {@code ProtoChunk} keeps marks in insertion order per section, and nothing reads them
 * during {@code buildSurface}, so the replay leaves the same lists as vanilla's x-outer pass.
 * Confined to the pass's thread; usually empty (only fluid-state writes mark).
 */
public final class MarkLog {
    private int[] packed = new int[16];
    private int count;

    /** Records a mark at local (x, z) and block y. */
    public void add(final int localX, final int y, final int localZ) {
        if (this.count == this.packed.length) {
            this.packed = Arrays.copyOf(this.packed, this.count * 2);
        }
        // vanilla column index (x * 16 + z) in the low byte; y above it (any int y fits in 24 bits for world heights)
        this.packed[this.count++] = (y << 8) | (localX << 4) | localZ;
    }

    /** Emits the recorded marks in vanilla's column order, stable within a column. */
    public void replay(final ChunkAccess chunk, final int minBlockX, final int minBlockZ) {
        int n = this.count;
        if (n == 0) {
            return;
        }

        int[] start = new int[257];
        for (int i = 0; i < n; i++) {
            start[(this.packed[i] & 0xFF) + 1]++;
        }
        for (int c = 0; c < 256; c++) {
            start[c + 1] += start[c];
        }
        int[] sorted = new int[n];
        for (int i = 0; i < n; i++) {
            int p = this.packed[i];
            sorted[start[p & 0xFF]++] = p;
        }

        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < n; i++) {
            int p = sorted[i];
            chunk.markPosForPostProcessing(pos.set(minBlockX + (p >> 4 & 15), p >> 8, minBlockZ + (p & 15)));
        }
        this.count = 0;
    }
}
