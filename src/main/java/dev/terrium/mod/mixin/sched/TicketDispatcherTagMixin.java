package dev.terrium.mod.mixin.sched;

import dev.terrium.mod.sched.TicketDrain;
import net.minecraft.server.level.ChunkTaskDispatcher;
import net.minecraft.server.level.ThrottlingChunkTaskDispatcher;
import net.minecraft.util.thread.PriorityConsecutiveExecutor;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * When a {@code ThrottlingChunkTaskDispatcher} (the player-ticket throttler
 * {@code DistanceManager} builds) finishes {@code ChunkTaskDispatcher}'s
 * constructor, tags its priority executor by instance in {@link TicketDrain}
 * for {@code TicketExecutorDrainMixin}. The tag is recorded before the
 * executor can receive its first message. Nothing vanilla computes changes
 * here: the dispatcher is built exactly as vanilla builds it.
 */
@Mixin(ChunkTaskDispatcher.class)
abstract class TicketDispatcherTagMixin {
    @Shadow
    @Final
    private PriorityConsecutiveExecutor dispatcher;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void terrium$tagThrottler(final CallbackInfo ci) {
        if ((Object) this instanceof ThrottlingChunkTaskDispatcher) {
            TicketDrain.tag(this.dispatcher);
        }
    }
}
