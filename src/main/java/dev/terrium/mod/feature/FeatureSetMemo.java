package dev.terrium.mod.feature;

import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.Set;
import java.util.function.Supplier;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

/**
 * A memo of {@code BiomeGenerationSettings.hasFeature} answers: a set of placed features by
 * identity, valid only while the settings' {@code featureSet} is still {@code source}. Never
 * mutated once published; an update publishes a new memo.
 */
public record FeatureSetMemo(Supplier<Set<PlacedFeature>> source, ReferenceOpenHashSet<PlacedFeature> features) {
}
