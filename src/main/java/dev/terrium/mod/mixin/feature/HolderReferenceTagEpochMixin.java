package dev.terrium.mod.mixin.feature;

import dev.terrium.mod.feature.TagEpoch;
import net.minecraft.core.Holder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Every change of a holder's tags moves {@link TagEpoch} (see {@code VerdictTable.prepare}). */
@Mixin(Holder.Reference.class)
abstract class HolderReferenceTagEpochMixin {
    @Inject(method = "bindTags", at = @At("RETURN"))
    private void terrium$tagsRebound(final CallbackInfo ci) {
        TagEpoch.bump();
    }
}
