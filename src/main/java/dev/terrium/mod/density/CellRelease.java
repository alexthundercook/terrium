package dev.terrium.mod.density;

/** Duck interface on {@code SamplerContext}: closes and clears every cache cell's buffer. */
public interface CellRelease {
    void terrium$releaseCells();
}
