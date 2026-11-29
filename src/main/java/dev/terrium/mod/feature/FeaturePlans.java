package dev.terrium.mod.feature;

import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

/**
 * One thread's plans per placed feature, by identity, emptied when {@link TagEpoch} moved since
 * they were made. Every registry load freezes its registries, and {@code MappedRegistry.freeze}
 * rebinds the tags of every holder ({@code refreshTagsInHolders}), so a new generation of placed
 * features moves the epoch: the first lookup after it drops the old generation's features (and
 * whatever their plans reach) from this thread. A plan is a pure function of its feature, so a
 * dropped plan is rebuilt to the same value.
 */
final class FeaturePlans<P> {
    private final Reference2ObjectOpenHashMap<PlacedFeature, P> plans = new Reference2ObjectOpenHashMap<>();
    private int epoch = TagEpoch.current();

    /** This thread's plans of the current epoch. */
    Reference2ObjectOpenHashMap<PlacedFeature, P> current() {
        int now = TagEpoch.current();
        if (now != this.epoch) {
            this.reset(now);
        }
        return this.plans;
    }

    private void reset(final int now) {
        this.plans.clear();
        this.epoch = now;
    }
}
