package dev.terrium.mod.mixin.light;

import dev.terrium.mod.light.LightStorageFast;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Split pieces of {@code getStoredLevel}/{@code setStoredLevel} for the light fast path.
 *
 * <p>{@code setStoredLevel} ends with {@code SectionPos.aroundAndAtBlockPos(node,
 * sectionsAffectedByLightUpdates::add)}. For a node not on a section face that adds only
 * its own section; re-adding a present key to a hash set is a no-op, so the last section
 * added that way is remembered and the add skipped. The set only shrinks in
 * {@code swapSectionMap} ({@code clear}), where the memo is dropped.
 */
@Mixin(LayerLightSectionStorage.class)
abstract class LayerLightSectionStorageMixin<M extends DataLayerStorageMap<M>> implements LightStorageFast {
    @Shadow @Final protected M updatingSectionData;
    @Shadow @Final protected LongSet changedSections;
    @Shadow @Final protected LongSet sectionsAffectedByLightUpdates;

    @Shadow
    protected abstract @Nullable DataLayer getDataLayer(long sectionNode, boolean updating);

    @Shadow
    protected abstract boolean storingLightForSection(long sectionNode);

    @Shadow
    protected abstract int getStoredLevel(long blockNode);

    @Shadow
    protected abstract void setStoredLevel(long blockNode, int level);

    @Unique private long terrium$lastAffected = Long.MAX_VALUE;

    @Inject(method = "swapSectionMap", at = @At("HEAD"))
    private void terrium$dropAffectedMemo(final CallbackInfo ci) {
        this.terrium$lastAffected = Long.MAX_VALUE;
    }

    @Override
    public @Nullable DataLayer terrium$updatingLayer(final long sectionNode) {
        return this.getDataLayer(sectionNode, true);
    }

    @Override
    public DataLayer terrium$layerToWrite(final long sectionNode) {
        if (this.changedSections.add(sectionNode)) {
            return this.updatingSectionData.copyDataLayer(sectionNode);
        }

        return this.getDataLayer(sectionNode, true);
    }

    @Override
    public void terrium$markAffected(final int x, final int y, final int z) {
        int lx = x & 15;
        int ly = y & 15;
        int lz = z & 15;
        if (lx >= 1 && lx <= 14 && ly >= 1 && ly <= 14 && lz >= 1 && lz <= 14) {
            long section = SectionPos.asLong(x >> 4, y >> 4, z >> 4);
            if (section != this.terrium$lastAffected) {
                this.sectionsAffectedByLightUpdates.add(section);
                this.terrium$lastAffected = section;
            }

            return;
        }

        SectionPos.aroundAndAtBlockPos(x, y, z, this.sectionsAffectedByLightUpdates::add);
    }

    @Override
    public boolean terrium$storing(final long sectionNode) {
        return this.storingLightForSection(sectionNode);
    }

    @Override
    public int terrium$getStoredLevel(final long blockNode) {
        return this.getStoredLevel(blockNode);
    }

    @Override
    public void terrium$setStoredLevel(final long blockNode, final int level) {
        this.setStoredLevel(blockNode, level);
    }
}
