package dev.terrium.mod.mixin.chunk;

import dev.terrium.mod.chunk.PaletteCounts;
import dev.terrium.mod.compat.LoadConflicts;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * {@code PalettedContainer.count} through {@link PaletteCounts#count}: the consumer receives the same
 * values with the same counts, tallied from the storage words instead of a hash map of id counts, in
 * id order (the method's one caller, {@code LevelChunkSection.recalcBlockCounts}, only sums them, and
 * its own consumer still decides what each state adds). When {@code PaletteCounts} declines, vanilla's
 * body runs unchanged. Hooked here rather than on {@code LevelChunkSection}, whose callback handlers
 * turn off the direct block writes of {@code SectionWriter}.
 *
 * <p>When another mod's mixin hooks {@code count} itself ({@link LoadConflicts#hooks}: a foreign
 * handler taking the {@code CountConsumer}, which this class uses only as {@code count}'s argument,
 * or a foreign overwrite of it), vanilla's body always runs, so their handlers inside it run as they
 * do without this mod. Their members on other methods of the class leave this one as it is.
 */
@Mixin(PalettedContainer.class)
abstract class PalettedContainerCountMixin<T> {
    @Unique private static final boolean terrium$countHooked = LoadConflicts.hooks(PalettedContainer.class, "count", PalettedContainer.CountConsumer.class);

    @Shadow private volatile PalettedContainer.Data<T> data;

    @Inject(method = "count", at = @At("HEAD"), cancellable = true)
    private void terrium$countFromWords(final PalettedContainer.CountConsumer<T> output, final CallbackInfo ci) {
        if (!terrium$countHooked && PaletteCounts.count(this.data, output)) {
            ci.cancel();
        }
    }
}
