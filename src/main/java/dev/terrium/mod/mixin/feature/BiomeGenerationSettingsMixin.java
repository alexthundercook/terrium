package dev.terrium.mod.mixin.feature;

import dev.terrium.mod.feature.FeatureSetMemo;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.Set;
import java.util.function.Supplier;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * {@code BiomeGenerationSettings.hasFeature}: identity fast path.
 *
 * <p>Vanilla answers {@code featureSet.get().contains(feature)}, a {@code HashSet} that hashes
 * the {@code PlacedFeature} record (its holder and its whole placement list) per call. An
 * identity set of the elements of that very set answers true for the instances it holds: such a
 * hit implies vanilla's {@code equals} hit (records are reflexive). Every miss falls through to
 * vanilla's {@code contains}, so an equal-but-distinct record gets vanilla's answer. Vanilla's
 * answer is remembered per instance (see {@code terrium$recordAnswer}).
 *
 * <p>Both memos are keyed on the identity of the {@code featureSet} supplier they were read
 * from. Fabric API's Biome Modification API replaces {@code features} and {@code featureSet}
 * (access-widened to mutable) after construction, at the end of the {@code MinecraftServer}
 * constructor; a memo of a replaced supplier is rebuilt from the new one, so a feature removed
 * from a biome is no longer answered true.
 */
@Mixin(BiomeGenerationSettings.class)
abstract class BiomeGenerationSettingsMixin {
    @Shadow private Supplier<Set<PlacedFeature>> featureSet;

    /** The elements of {@code featureSet.get()}, by identity, keyed on that supplier. */
    @Unique private volatile @Nullable FeatureSetMemo terrium$identity;
    /** Instances vanilla's {@code featureSet} answered false for, with the supplier they were answered by. */
    @Unique private volatile @Nullable FeatureSetMemo terrium$misses;

    @Inject(method = "hasFeature", at = @At("HEAD"), cancellable = true)
    private void terrium$hasFeatureIdentity(final PlacedFeature feature, final CallbackInfoReturnable<Boolean> cir) {
        // Kept small so C2 inlines it and the CallbackInfoReturnable is scalar-replaced; the
        // rebuild is out of line.
        Supplier<Set<PlacedFeature>> source = this.featureSet;
        FeatureSetMemo identity = this.terrium$identity;
        if (identity == null || identity.source() != source) {
            identity = this.terrium$rebuildIdentity(source);
        }

        if (identity.features().contains(feature)) {
            cir.setReturnValue(true);
            return;
        }

        FeatureSetMemo misses = this.terrium$misses;
        if (misses != null && misses.source() == source && misses.features().contains(feature)) {
            cir.setReturnValue(false);
        }
    }

    /** The identity set of {@code source.get()}'s elements. A racing double build is harmless: both read the same memoized set. */
    @Unique
    private FeatureSetMemo terrium$rebuildIdentity(final Supplier<Set<PlacedFeature>> source) {
        FeatureSetMemo identity = new FeatureSetMemo(source, new ReferenceOpenHashSet<>(source.get()));
        this.terrium$identity = identity;
        return identity;
    }

    /**
     * Records vanilla's answer for this instance (copy-on-write, published through the volatile
     * fields; a lost race only drops a memo entry): a false answer in the miss memo, a true one
     * (an equal-but-distinct record of an element: the set dedups by {@code equals}) in the
     * identity set. The answer is {@code featureSet.get().contains(feature)}: a pure function of
     * the set (fixed once the memoized supplier is first read; a replaced supplier invalidates
     * both memos) and of the record's value, which is immutable, so the same instance gets the
     * same answer again.
     */
    @Inject(method = "hasFeature", at = @At("RETURN"))
    private void terrium$recordAnswer(final PlacedFeature feature, final CallbackInfoReturnable<Boolean> cir) {
        Supplier<Set<PlacedFeature>> source = this.featureSet;
        if (cir.getReturnValueZ()) {
            FeatureSetMemo identity = this.terrium$identity;
            if (identity != null && identity.source() == source) {
                ReferenceOpenHashSet<PlacedFeature> next = new ReferenceOpenHashSet<>(identity.features());
                next.add(feature);
                this.terrium$identity = new FeatureSetMemo(source, next);
            }
        } else {
            FeatureSetMemo misses = this.terrium$misses;
            ReferenceOpenHashSet<PlacedFeature> next = misses != null && misses.source() == source
                ? new ReferenceOpenHashSet<>(misses.features())
                : new ReferenceOpenHashSet<>();
            next.add(feature);
            this.terrium$misses = new FeatureSetMemo(source, next);
        }
    }
}
