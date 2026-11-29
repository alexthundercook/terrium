package dev.terrium.mod.region;

/**
 * Implemented by {@code ProtoChunk} (mixin): its build height, read once from its
 * {@code LevelHeightAccessor} at construction (the accessor is a final field and a level's
 * height never changes), so reads skip the {@code Level.dimensionType} chain.
 */
public interface ChunkHeights {
    int terrium$minY();

    /** Inclusive, {@code getMaxY()}. */
    int terrium$maxY();

    int terrium$minSectionY();
}
