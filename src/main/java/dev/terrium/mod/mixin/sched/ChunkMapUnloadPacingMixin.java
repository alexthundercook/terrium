package dev.terrium.mod.mixin.sched;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.function.BooleanSupplier;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * {@code ChunkMap.processUnloads}, as called by {@code ChunkMap.tick} on a running server: the
 * unloads it runs because {@code haveTime} is true stop after a fixed time budget. Vanilla drains
 * {@code unloadQueue} for as long as {@code haveTime} holds, which on a tick that starts with time
 * to spare is until the next tick is due, so one burst of dropped chunks fills a whole tick.
 *
 * <p>Parity: the queue's tasks run in the same order, a prefix of them per tick, exactly as when
 * {@code haveTime} turns false sooner, which in vanilla depends on wall-clock time alone. The
 * unconditional drain of everything past 2000 queued tasks is kept, the rest runs on later ticks.
 * A queued chunk has left the updating map: it does not tick, and if it is requested again before
 * its task runs, vanilla takes it back from {@code pendingUnloads} and the task skips it, as it
 * does on any tick without time to spare. {@code saveAllChunks} (flush and shutdown) and the
 * shutdown loop in {@code MinecraftServer.stopServer}, where the server no longer runs, are not
 * budgeted.
 *
 * <p>The budget is applied where {@code tick} calls {@code processUnloads}: the supplier it passes
 * is {@code haveTime} and the deadline, read in that order, so the unload loop, the only reader of
 * {@code haveTime} in {@code processUnloads}, stops when {@code haveTime} turns false or the
 * deadline passes. Vanilla's {@code processUnloads} drains {@code unloadQueue} and then, as its
 * last statement, hands the same supplier to {@code saveChunksEagerly}. This mixin's inject at
 * {@code saveChunksEagerly} HEAD restores {@code Long.MAX_VALUE} to the deadline, so the wrapped
 * supplier passed down reduces to {@code haveTime} there, as in vanilla. A {@code processUnloads}
 * that does not read the supplier is simply not paced.
 */
@Mixin(ChunkMap.class)
abstract class ChunkMapUnloadPacingMixin {
    /** The longest a tick's {@code processUnloads} keeps running unloads for {@code haveTime}. */
    @Unique
    private static final long UNLOAD_BUDGET_NANOS = 5_000_000L;

    @Shadow
    @Final
    private ServerLevel level;

    /** When the current tick's budgeted unloads stop; {@code Long.MAX_VALUE} outside its unload loop. */
    @Unique
    private long terrium$unloadDeadline = Long.MAX_VALUE;

    @WrapOperation(
        method = "tick(Ljava/util/function/BooleanSupplier;)V",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ChunkMap;processUnloads(Ljava/util/function/BooleanSupplier;)V")
    )
    private void terrium$budgetUnloads(final ChunkMap self, final BooleanSupplier haveTime, final Operation<Void> original) {
        if (!this.level.getServer().isRunning()) {
            original.call(self, haveTime);
            return;
        }
        this.terrium$unloadDeadline = Util.getNanos() + UNLOAD_BUDGET_NANOS;
        final BooleanSupplier budgetedHaveTime = () -> haveTime.getAsBoolean() && Util.getNanos() < this.terrium$unloadDeadline;
        try {
            original.call(self, budgetedHaveTime);
        } finally {
            this.terrium$unloadDeadline = Long.MAX_VALUE;
        }
    }

    /** Eager saves read {@code haveTime} alone, as in vanilla: the budget ends where they start. */
    @Inject(method = "saveChunksEagerly", at = @At("HEAD"))
    private void terrium$unbudgetEagerSaves(final BooleanSupplier haveTime, final CallbackInfo ci) {
        this.terrium$unloadDeadline = Long.MAX_VALUE;
    }
}
