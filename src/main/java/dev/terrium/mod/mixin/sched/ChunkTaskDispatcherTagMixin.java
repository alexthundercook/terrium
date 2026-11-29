package dev.terrium.mod.mixin.sched;

import dev.terrium.mod.sched.WorldgenDrain;
import net.minecraft.server.level.ChunkTaskDispatcher;
import net.minecraft.util.thread.PriorityConsecutiveExecutor;
import net.minecraft.util.thread.TaskScheduler;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * When one of ChunkMap's dispatchers (worldgen or light, tagged by instance
 * in {@code ChunkMapSchedTagMixin}) is first used, tags its two executors,
 * its consecutive executor and its own priority executor, with the
 * dispatcher's kind for {@code ConsecutiveExecutorDrainMixin}. Every entry
 * point that schedules the dispatcher's executor is covered, so both are
 * tagged before the dispatcher's own work runs. (The light consecutive
 * executor is also scheduled directly by the light engine; until the first
 * light dispatcher use it simply runs vanilla code.)
 */
@Mixin(ChunkTaskDispatcher.class)
abstract class ChunkTaskDispatcherTagMixin {
    @Shadow
    @Final
    private TaskScheduler<Runnable> executor;

    @Shadow
    @Final
    private PriorityConsecutiveExecutor dispatcher;

    @Unique
    private boolean terrium$tagged;

    @Unique
    private void terrium$tagExecutors() {
        if (!this.terrium$tagged) {
            int kind = WorldgenDrain.dispatcherKind(this);
            if (kind != WorldgenDrain.NONE) {
                WorldgenDrain.tagExecutor(this.executor, kind);
                WorldgenDrain.tagExecutor(this.dispatcher, kind);
                this.terrium$tagged = true;
            }
        }
    }

    @Inject(method = "onLevelChange", at = @At("HEAD"))
    private void terrium$tagOnLevelChange(final CallbackInfo ci) {
        this.terrium$tagExecutors();
    }

    @Inject(method = "release", at = @At("HEAD"))
    private void terrium$tagOnRelease(final CallbackInfo ci) {
        this.terrium$tagExecutors();
    }

    @Inject(method = "submit", at = @At("HEAD"))
    private void terrium$tagOnSubmit(final CallbackInfo ci) {
        this.terrium$tagExecutors();
    }

    @Inject(method = "pollTask", at = @At("HEAD"))
    private void terrium$tagOnPoll(final CallbackInfo ci) {
        this.terrium$tagExecutors();
    }
}
