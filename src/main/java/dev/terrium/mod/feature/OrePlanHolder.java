package dev.terrium.mod.feature;

import org.jspecify.annotations.Nullable;

/** Implemented by {@code ProtoChunk} (mixin): the chunk's published {@link OreChunkPlan}. */
public interface OrePlanHolder {
    /** The published plan, removed from the chunk: its one reader is the chunk's FEATURES step. */
    @Nullable OreChunkPlan terrium$takeOrePlan();

    void terrium$setOrePlan(OreChunkPlan plan);
}
