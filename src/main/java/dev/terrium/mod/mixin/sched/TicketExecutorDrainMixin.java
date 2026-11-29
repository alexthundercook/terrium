package dev.terrium.mod.mixin.sched;

import dev.terrium.mod.sched.TicketDrain;
import net.minecraft.util.thread.AbstractConsecutiveExecutor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Counted drain of the player-ticket throttler's priority executor (tagged by
 * instance, see {@link TicketDrain}) in {@code AbstractConsecutiveExecutor.run}.
 * Every other consecutive executor is left to its own handlers and to vanilla.
 *
 * <p>Vanilla {@code run} executes one message and then re-registers whenever
 * the queue is not empty, which is one pool push and one worker wake per
 * message. Here a tagged executor runs messages until its queue is empty or
 * {@link TicketDrain#MAX_TASKS} have run. Each message comes from
 * {@code queue.pop()} through vanilla {@code pollTask}, with its per-message
 * running check. Then the drain does vanilla's {@code setSleeping} and
 * {@code registerForExecution} in {@code finally}.
 *
 * <p>Parity: the executor stays one serial queue with a single runner, and
 * the status CAS and vanilla's {@code finally} are unchanged. Messages leave
 * the queue in the same order (priority, then arrival), on a pool worker as
 * before. Only the number of pool hand-offs between two messages changes, and
 * vanilla's own timing already varies that. The messages produce no world
 * content: they re-sort the throttler's queue and post ticket adds and
 * removes to the main thread. The budget is a count, never a time. This
 * executor's messages register no worldgen or light executor, so no drain
 * session is opened. The race on {@code queueLevels} between these messages
 * and the server thread is vanilla's and is unchanged.
 */
@Mixin(AbstractConsecutiveExecutor.class)
abstract class TicketExecutorDrainMixin {
    /** True once this instance is found tagged (the tag precedes its first message). */
    @Unique
    private boolean terrium$ticketTagged;

    /** {@code TicketDrain.tagVersion()} when this instance was last found untagged. */
    @Unique
    private int terrium$ticketUntaggedAt;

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

    /** One field read for a tagged executor; the untagged lookup is out of line. */
    @Unique
    private boolean terrium$isTicket() {
        return this.terrium$ticketTagged || this.terrium$lookUpTicket();
    }

    /** An untagged executor looks itself up again only after a new tag. */
    @Unique
    private boolean terrium$lookUpTicket() {
        int version = TicketDrain.tagVersion();
        if (version == this.terrium$ticketUntaggedAt) {
            return false;
        }
        boolean tagged = TicketDrain.isTagged(this);
        this.terrium$ticketTagged = tagged;
        this.terrium$ticketUntaggedAt = version;
        return tagged;
    }

    @Inject(method = "run", at = @At("HEAD"), cancellable = true)
    private void terrium$ticketDrainRun(final CallbackInfo ci) {
        if (!this.terrium$isTicket()) {
            return;
        }
        ci.cancel();
        int left = TicketDrain.MAX_TASKS;
        try {
            while (this.pollTask() && --left > 0) {
            }
        } finally {
            this.setSleeping();
            this.registerForExecution();
        }
    }
}
