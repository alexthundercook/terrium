package dev.terrium.mod.feature;

/**
 * An upper bound of a {@code Heightmap}'s stored heights ({@code getFirstAvailable} values),
 * implemented on {@code Heightmap} by {@code HeightmapBoundMixin}.
 *
 * <p>The bound is unknown until first asked, then computed from the storage and raised by
 * every later write that can raise a stored height ({@code setHeight},
 * {@code TerrainBuffer.updateHeightmap}); {@code setRawData} forgets it. A bound that is
 * too high only loses a skip; it is never lower than a stored height.
 */
public interface HeightBound {
    /** Sentinel for "not computed". */
    int UNKNOWN = Integer.MIN_VALUE;

    /** An int that is {@code >= getFirstAvailable(x, z)} for every column. */
    int terrium$upperBound();

    /** Called before a write that stores {@code height} (as {@code getFirstAvailable} would return it). */
    void terrium$raise(int height);
}
