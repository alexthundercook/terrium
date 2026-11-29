package dev.terrium.mod.density;

/**
 * Duck interface mixed into {@code SamplerContext}: the {@link EdgeCache.Side} of the corner
 * sample currently running on this context, or null. A context belongs to one thread.
 */
public interface EdgeContext {
    EdgeCache.Side terrium$edgeSide();

    void terrium$setEdgeSide(EdgeCache.Side side);
}
