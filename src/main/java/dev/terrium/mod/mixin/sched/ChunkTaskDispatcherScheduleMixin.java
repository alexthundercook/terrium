package dev.terrium.mod.mixin.sched;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.server.level.ChunkTaskDispatcher;
import net.minecraft.server.level.ChunkTaskPriorityQueue;
import net.minecraft.util.Unit;
import net.minecraft.util.thread.TaskScheduler;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * {@code scheduleForExecution} without the stream pipeline: the same
 * {@code scheduleWithResult} calls on the dispatcher's executor, in the
 * list's order, the same {@code allOf(...).thenAccept(pollTask)}.
 */
@Mixin(ChunkTaskDispatcher.class)
abstract class ChunkTaskDispatcherScheduleMixin {
    @Shadow
    @Final
    private TaskScheduler<Runnable> executor;

    @Shadow
    protected void pollTask() {
        throw new AssertionError();
    }

    @Inject(method = "scheduleForExecution", at = @At("HEAD"), cancellable = true)
    private void terrium$scheduleForExecution(final ChunkTaskPriorityQueue.TasksForChunk tasksForChunk, final CallbackInfo ci) {
        ci.cancel();
        this.terrium$scheduleAll(tasksForChunk.tasks());
    }

    @Unique
    private void terrium$scheduleAll(final List<Runnable> tasks) {
        CompletableFuture<?>[] futures = new CompletableFuture<?>[tasks.size()];
        int i = 0;
        for (Runnable message : tasks) {
            futures[i++] = this.executor.scheduleWithResult(future -> {
                message.run();
                future.complete(Unit.INSTANCE);
            });
        }
        CompletableFuture.allOf(futures).thenAccept(r -> this.pollTask());
    }
}
