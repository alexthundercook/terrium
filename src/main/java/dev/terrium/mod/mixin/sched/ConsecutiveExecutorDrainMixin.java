package dev.terrium.mod.mixin.sched;

import dev.terrium.mod.sched.WorldgenDrain;
import java.util.concurrent.Executor;
import net.minecraft.util.thread.AbstractConsecutiveExecutor;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Bounded drain and deferred registration for ChunkMap's worldgen and light
 * executors only (tagged by instance, see {@link WorldgenDrain}). Every other
 * consecutive executor (IO, the ticket throttler, ...) this mixin leaves alone,
 * and another mixin may still drain it: {@code TicketExecutorDrainMixin}
 * drains the ticket throttler's.
 *
 * <p>Vanilla {@code run} executes one task and re-registers (an FJ push and a
 * worker unpark) whenever the queue is not empty. Here a tagged executor runs
 * tasks until its queue is empty or the thread's drain budget is used up,
 * each from {@code queue.pop()} via vanilla {@code pollTask} (with its
 * per-task running check), then does vanilla's {@code setSleeping} and
 * {@code registerForExecution} in {@code finally}.
 *
 * <p>While a worker drains, registering another tagged executor (a
 * dispatcher's poll after a chunk's tasks finish, the tasks a dispatcher's
 * poll schedules, a worldgen step submitting light work, a light completion
 * resubmitting worldgen) still wins the status CAS as vanilla does, but
 * instead of pushing it to the pool this worker runs it itself as soon as its
 * current task returns. The single-runner status protocol is unchanged.
 */
@Mixin(AbstractConsecutiveExecutor.class)
abstract class ConsecutiveExecutorDrainMixin {
    @Shadow
    @Final
    private Executor executor;

    /** Cached tag kind: 0 until this instance is found tagged (tags arrive lazily). */
    @Unique
    private int terrium$kind;

    /** {@code WorldgenDrain.executorTagVersion()} when this instance was last found untagged. */
    @Unique
    private int terrium$untaggedAt;

    @Shadow
    private boolean pollTask() {
        throw new AssertionError();
    }

    @Shadow
    private void setSleeping() {
        throw new AssertionError();
    }

    @Shadow
    private void registerForExecution() {
        throw new AssertionError();
    }

    /** The tag kind; tiny (under C2's 35-byte inline limit), the untagged lookup is out of line. */
    @Unique
    private int terrium$kind() {
        int k = this.terrium$kind;
        return k != WorldgenDrain.NONE ? k : this.terrium$lookUpKind();
    }

    /**
     * An executor this mixin leaves alone (IO, the ticket throttler, ...) looks itself up again
     * only after a new executor tag; another mixin may still drain it, {@code TicketExecutorDrainMixin}
     * the throttler.
     */
    @Unique
    private int terrium$lookUpKind() {
        int version = WorldgenDrain.executorTagVersion();
        if (version == this.terrium$untaggedAt) {
            return WorldgenDrain.NONE;
        }
        int k = WorldgenDrain.executorKind(this);
        this.terrium$kind = k;
        this.terrium$untaggedAt = version;
        return k;
    }

    @Inject(method = "run", at = @At("HEAD"), cancellable = true)
    private void terrium$drainRun(final CallbackInfo ci) {
        if (this.terrium$kind() == WorldgenDrain.NONE) {
            return;
        }
        ci.cancel();
        this.terrium$drain();
    }

    @Unique
    private void terrium$drain() {
        WorldgenDrain.Session session = WorldgenDrain.enter();
        try {
            try {
                while (this.pollTask()) {
                    session.runPending();
                    if (!session.tick()) {
                        break;
                    }
                }
            } finally {
                session.runPending();
            }
        } finally {
            session.exit();
            this.setSleeping();
            this.registerForExecution();
        }
    }

    @Redirect(
        method = "registerForExecution",
        at = @At(value = "INVOKE", target = "Ljava/util/concurrent/Executor;execute(Ljava/lang/Runnable;)V")
    )
    private void terrium$registerOrDefer(final Executor pool, final Runnable self) {
        if (this.terrium$kind() != WorldgenDrain.NONE && WorldgenDrain.tryDefer(self)) {
            return;
        }
        this.executor.execute(self);
    }
}
