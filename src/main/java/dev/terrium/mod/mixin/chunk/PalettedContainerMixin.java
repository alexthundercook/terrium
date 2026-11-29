package dev.terrium.mod.mixin.chunk;

import dev.terrium.mod.chunk.FastPack;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PaletteResize;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * One-entry memo of the palette id of the last value written, for
 * {@code PalettedContainer.getAndSet(int, T)} and {@code set(int, T)}.
 *
 * <p>Worldgen writes long runs of the same state into a section (stone, deepslate,
 * water), and each write scans the palette in {@code idFor}. Within one {@code Data}
 * the palette only ever appends (a full palette resizes into a new {@code Data}), so
 * once {@code idFor(v)} has returned {@code id} for a {@code Data}, it returns the same
 * {@code id} for {@code v} with no side effect for as long as that {@code Data} is
 * current. The memo is keyed on the {@code Data} identity and the value identity, is
 * filled with what {@code idFor} actually returned (taking the post-resize {@code Data}
 * when the call resized), and is dropped on {@code onResize} and {@code read}, the two
 * places that can refill a {@code Data}'s palette in place. Writes are single-owner
 * per container (vanilla's ThreadingDetector contract), like the memo's fields.
 *
 * <p>The overwrites are public, as visible as any mod may widen the targets to (Mixin refuses
 * an overwrite less visible than its target). The priority is below the default, so another
 * mod's overwrite of {@code set} or {@code getAndSet} at the default priority replaces ours
 * whichever order the configs load in: their body runs, as without this mod. The memo stays
 * exact beside such a body, since it only caches {@code idFor} answers within one {@code Data}
 * and any palette change goes through {@code onResize} or {@code read}.
 */
@Mixin(value = PalettedContainer.class, priority = 900)
abstract class PalettedContainerMixin<T> implements PaletteResize<T> {
    @Shadow private volatile PalettedContainer.Data<T> data;

    @Unique private Object terrium$memoData;
    @Unique private Object terrium$memoValue;
    @Unique private int terrium$memoId;

    @Unique
    private int terrium$idFor(final T value) {
        PalettedContainer.Data<T> current = this.data;
        if (this.terrium$memoData == current && this.terrium$memoValue == value && current != null) {
            return this.terrium$memoId;
        }

        int id = current.palette().idFor(value, this);
        this.terrium$memoData = this.data;
        this.terrium$memoValue = value;
        this.terrium$memoId = id;
        return id;
    }

    /**
     * @author terrium
     * @reason memoised palette id; same id, same storage writes
     */
    @Overwrite
    public T getAndSet(final int index, final T value) {
        int id = this.terrium$idFor(value);
        int oldId = this.data.storage().getAndSet(index, id);
        return this.data.palette().valueFor(oldId);
    }

    /**
     * @author terrium
     * @reason memoised palette id; same id, same storage write
     */
    @Overwrite
    public void set(final int index, final T value) {
        int id = this.terrium$idFor(value);
        this.data.storage().set(index, id);
    }

    @Inject(method = "onResize", at = @At("HEAD"))
    private void terrium$dropMemoOnResize(final int bits, final T lastAddedValue, final CallbackInfoReturnable<Integer> cir) {
        this.terrium$memoData = null;
        this.terrium$memoValue = null;
    }

    @Inject(method = "read", at = @At("HEAD"))
    private void terrium$dropMemoOnRead(final FriendlyByteBuf buffer, final CallbackInfo ci) {
        this.terrium$memoData = null;
        this.terrium$memoValue = null;
    }

    /** {@code onResize}'s copy in bulk ({@link FastPack#copyFrom}); vanilla's {@code copyFrom} wherever that declines. */
    @Redirect(
        method = "onResize",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/PalettedContainer$Data;copyFrom(Lnet/minecraft/world/level/chunk/Palette;Lnet/minecraft/util/BitStorage;)V"
        )
    )
    private void terrium$bulkCopyFrom(final PalettedContainer.Data<T> newData, final Palette<T> oldPalette, final BitStorage oldStorage) {
        if (!FastPack.copyFrom(newData, oldPalette, oldStorage)) {
            newData.copyFrom(oldPalette, oldStorage);
        }
    }
}
