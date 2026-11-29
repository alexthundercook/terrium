package dev.terrium.mod.light;

import net.minecraft.world.level.chunk.DataLayer;
import org.jspecify.annotations.Nullable;

/**
 * Implemented by {@code LayerLightSectionStorage} (mixin): the pieces of
 * {@code getStoredLevel}/{@code setStoredLevel}/{@code storingLightForSection}, split so
 * a propagation step can resolve a section's layer once and index it directly.
 */
public interface LightStorageFast {
    /** {@code getDataLayer(sectionNode, true)}: what {@code getStoredLevel} reads. */
    @Nullable DataLayer terrium$updatingLayer(long sectionNode);

    /** The layer {@code setStoredLevel} writes into (copy-on-first-write, as vanilla). */
    DataLayer terrium$layerToWrite(long sectionNode);

    /** {@code setStoredLevel}'s {@code SectionPos.aroundAndAtBlockPos(...)} bookkeeping. */
    void terrium$markAffected(int x, int y, int z);

    boolean terrium$storing(long sectionNode);

    int terrium$getStoredLevel(long blockNode);

    void terrium$setStoredLevel(long blockNode, int level);
}
