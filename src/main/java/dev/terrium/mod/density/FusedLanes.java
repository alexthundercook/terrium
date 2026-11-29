package dev.terrium.mod.density;

import java.util.Arrays;
import net.minecraft.util.Mth;

/**
 * Drives a region's lane kernel ({@link FusedKernels.Lanes}) over blocks of output columns.
 *
 * <p>Only for cell-aligned Y geometry: every cell run is full ({@code runY0 = 0},
 * {@code runY1 = cellSizeY - 1}) and the cells tile the column. Then output column {@code c}
 * of a block, cell {@code cy}, element {@code j} sits at {@code blockBase + l * cellSizeY + j}
 * with lane {@code l = c * cellCountY + cy}, because columns are Y-contiguous and consecutive
 * columns of the volume are adjacent. Each lane is one serial interpolation chain per
 * interpolator, started exactly as {@code evalCells} starts it ({@code s = (top - bottom) *
 * cellSizeYInv}, {@code q = bottom + s * 0.0F}) and advanced by {@code q += s} per element, so
 * every value is the scalar kernel's.
 *
 * <p>The lane kernel writes {@code [j][lane]} scratch, which is transposed back into the
 * output (adding the root's folded buffer leaf in the scalar kernel's operand order). A block
 * with a poisoned lane is recomputed column by column with the scalar {@code evalCells}.
 *
 * <p>One instance per thread, shared by every region's lane plan; it is used between
 * {@link #open} and {@link #close} of one {@code sampleVolume} call, which samples nothing in
 * between, so it is never re-entered. {@link #open} binds the region's plan and {@link #close}
 * drops it, so the thread's instance reaches no plan (nor its hidden kernel class) between calls.
 * The scratch arrays only grow: they are bounded by the largest interpolator, temporary and
 * buffer-leaf counts and cell geometry of any plan the thread has run, and each call writes every
 * element it reads (chains, gathered leaf slices, lane outputs and checks per block; staged levels
 * and row columns per row) before reading it, so what an earlier plan left there is never read.
 * Loops run to the bound plan's counts, not to the arrays' lengths.
 */
public final class FusedLanes {
    /** Columns per block: lanes = BLOCK_COLUMNS * cellCountY. */
    private static final int BLOCK_COLUMNS = Integer.getInteger("terrium.fusedTail.laneColumns", 32);
    private static final ThreadLocal<FusedLanes> SCRATCH = ThreadLocal.withInitial(FusedLanes::new);

    // the region of the open call
    private FusedKernels.LanePlan plan;
    private FusedKernels.Lanes lanes;
    private int interps;

    // call geometry
    private FusedKernels.Kernel kernel;
    private int cellCountY;
    private int levels;
    private int cellSizeY;
    private int sizeY;
    private float cellSizeYInv;
    private int[] runOutY;
    private int[] runY0;
    private int[] runY1;
    private int[] upper;
    private boolean shiftedUpper;
    private float[][] leaves;
    private float[] out;

    // scratch
    private int capLanes = -1;
    private int capCellSizeY = -1;
    private int capLevels = -1;
    private int capInterps = -1;
    private int capTemps = -1;
    private int capBuffers = -1;
    private float[][] q;
    private float[][] s;
    private float[][] tmp;
    /** [j][buffer leaf] -> lane values of that leaf at element j (null for leaves not read). */
    private float[][][] leafSlices;
    private float[][] outT;
    private float[] chk;
    /** Per interpolator, lane order: cell bottom and top levels of the pending columns. */
    private float[][] bottom;
    private float[][] top;
    /** Per interpolator and pending column: the level above the last cell, when there is one. */
    private float[][] extra;
    private float[][] columnLevels;
    /** The column being added by {@link #column(int, int)}. */
    private float[][] staged;
    /** Per interpolator: the current row's Z-lerped levels, one array per cell column. */
    private float[][][] rowColumns;
    private float[][] rowAlphaX;
    private int[][] rowBaseX;
    private int[][] rowNextX;

    private int columns;
    private int blockBase;

    private FusedLanes() {
    }

    /**
     * Returns the lane driver for this call, or null when the kernel has no lane form or the
     * geometry is not cell-aligned (then the caller runs {@code evalCells} per column).
     */
    public static FusedLanes open(
        final FusedKernels.Kernel kernel, final boolean fullRuns, final int cellCountY, final int levels, final int cellSizeY, final int[] runOutY,
        final int[] runY0, final int[] runY1, final int[] upper, final float cellSizeYInv, final int sizeY, final float[][] leaves, final float[] out
    ) {
        if (!(kernel instanceof FusedKernels.Generated generated) || generated.lanePlan == null || !fullRuns || cellSizeY < 1 || cellCountY < 1
            || cellCountY * cellSizeY != sizeY || levels != cellCountY && levels != cellCountY + 1) {
            return null;
        }

        for (int cy = 0; cy < cellCountY; cy++) {
            if (runOutY[cy] != cy * cellSizeY || upper[cy] < 0 || upper[cy] >= levels) {
                return null;
            }
        }

        FusedKernels.LanePlan plan = generated.lanePlan;
        if (leaves.length != plan.buffers) {
            return null;
        }

        FusedLanes lanes = SCRATCH.get();
        lanes.configure(plan, kernel, cellCountY, levels, cellSizeY, runOutY, runY0, runY1, upper, cellSizeYInv, sizeY, leaves, out);
        return lanes;
    }

    private void configure(
        final FusedKernels.LanePlan plan, final FusedKernels.Kernel kernel, final int cellCountY, final int levels, final int cellSizeY, final int[] runOutY, final int[] runY0,
        final int[] runY1, final int[] upper, final float cellSizeYInv, final int sizeY, final float[][] leaves, final float[] out
    ) {
        this.plan = plan;
        this.lanes = plan.lanes;
        this.interps = plan.interps;
        this.kernel = kernel;
        this.cellCountY = cellCountY;
        this.levels = levels;
        this.cellSizeY = cellSizeY;
        this.sizeY = sizeY;
        this.cellSizeYInv = cellSizeYInv;
        this.runOutY = runOutY;
        this.runY0 = runY0;
        this.runY1 = runY1;
        this.upper = upper;
        this.leaves = leaves;
        this.out = out;
        this.columns = 0;
        boolean shifted = levels >= cellCountY + 1;
        for (int cy = 0; cy < cellCountY && shifted; cy++) {
            shifted = upper[cy] == cy + 1;
        }

        this.shiftedUpper = shifted;
        int n = BLOCK_COLUMNS * cellCountY;
        if (n > this.capLanes || cellSizeY > this.capCellSizeY || levels > this.capLevels || plan.interps > this.capInterps
            || plan.temps > this.capTemps || plan.buffers > this.capBuffers) {
            this.allocate(
                Math.max(n, this.capLanes), Math.max(cellSizeY, this.capCellSizeY), Math.max(levels, this.capLevels),
                Math.max(plan.interps, this.capInterps), Math.max(plan.temps, this.capTemps), Math.max(plan.buffers, this.capBuffers)
            );
        }

        // slices of the leaves this plan gathers (other plans' slices are kept but not read)
        for (int b : plan.gather) {
            if (this.leafSlices[0][b] == null) {
                for (int j = 0; j < this.capCellSizeY; j++) {
                    this.leafSlices[j][b] = new float[this.capLanes];
                }
            }
        }
    }

    private void allocate(final int n, final int cellSizeY, final int levels, final int interps, final int temps, final int buffers) {
        this.q = new float[interps][n];
        this.s = new float[interps][n];
        this.tmp = new float[temps][n];
        this.leafSlices = new float[cellSizeY][buffers][];
        this.outT = new float[cellSizeY][n];
        this.chk = new float[n];
        this.bottom = new float[interps][n];
        this.top = new float[interps][n];
        this.extra = new float[interps][BLOCK_COLUMNS];
        this.columnLevels = new float[interps][levels];
        this.staged = new float[interps][levels];
        this.rowColumns = new float[interps][][];
        this.rowAlphaX = new float[interps][];
        this.rowBaseX = new int[interps][];
        this.rowNextX = new int[interps][];
        this.capLanes = n;
        this.capCellSizeY = cellSizeY;
        this.capLevels = levels;
        this.capInterps = interps;
        this.capTemps = temps;
        this.capBuffers = buffers;
    }

    /**
     * Sets interpolator {@code k}'s Z-lerped row ({@code FusedTail.fillRow}'s layout:
     * {@code row[cx * levels + i]}) and its X lerp tables, for {@link #column(int, int)}.
     */
    public void row(final int k, final float[] row, final float[] alphaX, final int[] baseX, final int[] nextX) {
        final int levels = this.levels;
        final int columns = row.length / levels;
        float[][] split = this.rowColumns[k];
        // grow-only: the sky cap changes the level count from call to call
        if (split == null || split.length < columns || split[0].length < levels) {
            split = new float[columns][levels];
            this.rowColumns[k] = split;
        }

        for (int cx = 0; cx < columns; cx++) {
            System.arraycopy(row, cx * levels, split[cx], 0, levels);
        }

        this.rowAlphaX[k] = alphaX;
        this.rowBaseX[k] = baseX;
        this.rowNextX[k] = nextX;
    }

    /**
     * Adds output column {@code x} of the current row (at {@code base}): every interpolator's
     * levels are {@code FusedTail.fillLevelsFromRow}'s X lerps of the rows set by {@link #row},
     * computed with the same {@code Mth.lerp} in a same-index loop.
     */
    public void column(final int x, final int base) {
        final float[][] levels = this.staged;
        for (int k = 0; k < this.interps; k++) {
            final float[][] split = this.rowColumns[k];
            lerpLevels(levels[k], split[this.rowBaseX[k][x]], split[this.rowNextX[k][x]], this.rowAlphaX[k][x], this.levels);
        }

        this.column(levels, base);
    }

    private static void lerpLevels(final float[] level, final float[] row0, final float[] row1, final float alphaX, final int n) {
        for (int i = 0; i < n; i++) {
            level[i] = Mth.lerp(alphaX, row0[i], row1[i]);
        }
    }

    /** Adds the next output column (at {@code base}) with its interpolators' cell levels. */
    public void column(final float[][] interpLevels, final int base) {
        if (this.columns > 0 && base != this.blockBase + this.columns * this.sizeY) {
            this.runBlock();
        }

        if (this.columns == 0) {
            this.blockBase = base;
        }

        final int cells = this.cellCountY;
        final int c = this.columns;
        final int at = c * cells;
        final boolean above = this.levels > cells;
        for (int k = 0; k < this.interps; k++) {
            final float[] level = interpLevels[k];
            System.arraycopy(level, 0, this.bottom[k], at, cells);
            if (this.shiftedUpper) {
                System.arraycopy(level, 1, this.top[k], at, cells);
            } else {
                final float[] top = this.top[k];
                final int[] upper = this.upper;
                for (int cy = 0; cy < cells; cy++) {
                    top[at + cy] = level[upper[cy]];
                }
            }

            if (above) {
                this.extra[k][c] = level[cells];
            }
        }

        if (++this.columns == BLOCK_COLUMNS) {
            this.runBlock();
        }
    }

    /** Evaluates the pending columns and releases the call's region and arrays. */
    public void close() {
        if (this.columns > 0) {
            this.runBlock();
        }

        this.plan = null;
        this.lanes = null;
        this.kernel = null;
        this.leaves = null;
        this.out = null;
        this.runOutY = null;
        this.runY0 = null;
        this.runY1 = null;
        this.upper = null;
        Arrays.fill(this.rowAlphaX, null);
        Arrays.fill(this.rowBaseX, null);
        Arrays.fill(this.rowNextX, null);
    }

    private void runBlock() {
        final int columns = this.columns;
        final int cells = this.cellCountY;
        final int cs = this.cellSizeY;
        final int n = columns * cells;
        final int base = this.blockBase;
        final float inv = this.cellSizeYInv;
        this.columns = 0;

        // chain starts: vanilla's s = (levels[up] - levels[cy]) * cellSizeYInv; q = bottom + s * y0 (y0 = 0)
        for (int k = 0; k < this.interps; k++) {
            startChains(this.bottom[k], this.top[k], this.q[k], this.s[k], inv, n);
        }

        // buffer leaves read inside the kernel, in lane order
        for (int b : this.plan.gather) {
            final float[] leaf = this.leaves[b];
            for (int j = 0; j < cs; j++) {
                final float[] slice = this.leafSlices[j][b];
                for (int l = 0; l < n; l++) {
                    slice[l] = leaf[base + l * cs + j];
                }
            }
        }

        final float[] chk = this.chk;
        Arrays.fill(chk, 0, n, 0.0F);
        for (int j = 0; j < cs; j++) {
            this.lanes.evalLanes(this.q, this.s, this.leafSlices[j], this.tmp, this.outT[j], chk, n);
        }

        if (poisoned(chk, n)) {
            this.fallback(base, columns);
            return;
        }

        final float[] out = this.out;
        final int fold = this.plan.foldLeaf;
        if (fold < 0) {
            transpose(this.outT, out, base, n, cs);
        } else if (this.plan.foldLeafFirst) {
            transposeAddFirst(this.outT, this.leaves[fold], out, base, n, cs);
        } else if (cs == 8) {
            transposeAdd8(this.outT, this.leaves[fold], out, base, n);
        } else {
            transposeAdd(this.outT, this.leaves[fold], out, base, n, cs);
        }
    }

    private static void startChains(final float[] bottom, final float[] top, final float[] q, final float[] s, final float inv, final int n) {
        for (int l = 0; l < n; l++) {
            final float b = bottom[l];
            final float step = (top[l] - b) * inv;
            s[l] = step;
            q[l] = b + step * 0.0F;
        }
    }

    private static boolean poisoned(final float[] chk, final int n) {
        for (int l = 0; l < n; l++) {
            if (chk[l] != chk[l]) {
                return true;
            }
        }

        return false;
    }

    private void fallback(final int base, final int columns) {
        final int cells = this.cellCountY;
        final boolean above = this.levels > cells;
        for (int c = 0; c < columns; c++) {
            // the column's levels: cell bottoms, then the level above the last cell
            for (int k = 0; k < this.interps; k++) {
                System.arraycopy(this.bottom[k], c * cells, this.columnLevels[k], 0, cells);
                if (above) {
                    this.columnLevels[k][cells] = this.extra[k][c];
                }
            }

            this.kernel.evalCells(
                this.columnLevels, this.leaves, base + c * this.sizeY, this.out, this.runOutY, this.runY0, this.runY1, this.upper, this.cellCountY, this.cellSizeYInv
            );
        }
    }

    private static void transpose(final float[][] outT, final float[] out, final int base, final int n, final int cs) {
        for (int l = 0; l < n; l++) {
            final int o = base + l * cs;
            for (int j = 0; j < cs; j++) {
                out[o + j] = outT[j][l];
            }
        }
    }

    private static void transposeAdd(final float[][] outT, final float[] leaf, final float[] out, final int base, final int n, final int cs) {
        for (int l = 0; l < n; l++) {
            final int o = base + l * cs;
            for (int j = 0; j < cs; j++) {
                out[o + j] = outT[j][l] + leaf[o + j];
            }
        }
    }

    private static void transposeAddFirst(final float[][] outT, final float[] leaf, final float[] out, final int base, final int n, final int cs) {
        for (int l = 0; l < n; l++) {
            final int o = base + l * cs;
            for (int j = 0; j < cs; j++) {
                out[o + j] = leaf[o + j] + outT[j][l];
            }
        }
    }

    private static void transposeAdd8(final float[][] outT, final float[] leaf, final float[] out, final int base, final int n) {
        final float[] u0 = outT[0];
        final float[] u1 = outT[1];
        final float[] u2 = outT[2];
        final float[] u3 = outT[3];
        final float[] u4 = outT[4];
        final float[] u5 = outT[5];
        final float[] u6 = outT[6];
        final float[] u7 = outT[7];
        for (int l = 0; l < n; l++) {
            final int o = base + l * 8;
            out[o] = u0[l] + leaf[o];
            out[o + 1] = u1[l] + leaf[o + 1];
            out[o + 2] = u2[l] + leaf[o + 2];
            out[o + 3] = u3[l] + leaf[o + 3];
            out[o + 4] = u4[l] + leaf[o + 4];
            out[o + 5] = u5[l] + leaf[o + 5];
            out[o + 6] = u6[l] + leaf[o + 6];
            out[o + 7] = u7[l] + leaf[o + 7];
        }
    }
}
