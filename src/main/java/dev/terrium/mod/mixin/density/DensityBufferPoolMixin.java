package dev.terrium.mod.mixin.density;

import dev.terrium.mod.density.PoolIndex;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * {@code DensityBufferPool}: the free list as {@link PoolIndex} (per-capacity LIFO stacks)
 * instead of a list scanned from the top on every {@code acquire}. Same buffer chosen, same
 * ages: every use of {@code buffers} is redirected, so vanilla's list stays empty.
 */
@Mixin(DensityBufferPool.class)
abstract class DensityBufferPoolMixin {
    @Unique private final PoolIndex terrium$index = new PoolIndex();

    @Redirect(
        method = "acquire",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/levelgen/densityfunction/DensityBufferPool;tryTakeBest(II)Lnet/minecraft/world/level/levelgen/densityfunction/ScopedDensityBuffer;")
    )
    private @Nullable ScopedDensityBuffer terrium$take(final DensityBufferPool pool, final int minCapacity, final int maxCapacity) {
        return this.terrium$index.take(minCapacity, maxCapacity);
    }

    @Redirect(method = "release", at = @At(value = "INVOKE", target = "Ljava/util/List;add(Ljava/lang/Object;)Z"))
    private boolean terrium$release(final List<?> buffers, final Object buffer) {
        this.terrium$index.add((ScopedDensityBuffer) buffer);
        return true;
    }

    @Redirect(method = "garbageCollect", at = @At(value = "INVOKE", target = "Ljava/util/List;removeIf(Ljava/util/function/Predicate;)Z"))
    @SuppressWarnings("unchecked") // reason: the redirected removeIf's predicate is vanilla's own filter over the same ScopedDensityBuffer elements the index holds
    private boolean terrium$garbageCollect(final List<?> buffers, final Predicate<?> filter) {
        return this.terrium$index.removeIf((Predicate<? super ScopedDensityBuffer>) filter);
    }

    @Redirect(method = "clear", at = @At(value = "INVOKE", target = "Ljava/util/List;clear()V"))
    private void terrium$clear(final List<?> buffers) {
        this.terrium$index.clear();
    }

    @Redirect(method = "size", at = @At(value = "INVOKE", target = "Ljava/util/List;size()I"))
    private int terrium$size(final List<?> buffers) {
        return this.terrium$index.size();
    }

    @Redirect(method = "isEmpty", at = @At(value = "INVOKE", target = "Ljava/util/List;isEmpty()Z"))
    private boolean terrium$isEmpty(final List<?> buffers) {
        return this.terrium$index.isEmpty();
    }
}
