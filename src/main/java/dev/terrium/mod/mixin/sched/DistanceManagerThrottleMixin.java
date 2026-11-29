package dev.terrium.mod.mixin.sched;

import net.minecraft.server.level.DistanceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * Raises the player-ticket throttle's limit, the third argument of the
 * {@code ThrottlingChunkTaskDispatcher} that {@code DistanceManager.<init>} builds.
 *
 * <p>Vanilla passes 4: at most four chunks entering a player's view hold a {@code PLAYER_LOADING}
 * ticket while they load, and {@code DistanceManager.runAllUpdates} frees a slot only when that
 * chunk's entity-ticking future completes. A player crossing into new land uncovers a whole row of
 * chunks at once, and with four slots most of the row waits for earlier chunks to finish while
 * workers sit idle: the wait is in the throttle, not in generation. Eight slots let twice as many
 * chunks of a row load at once and remove most of that wait; more slots remove little more while
 * more chunks become full within the same tick, which lengthens the server thread's busiest ticks.
 *
 * <p>Parity: the throttle decides only when a player ticket is added, never what a chunk becomes.
 * It governs {@code PLAYER_LOADING} tickets alone; every other ticket type (forced chunks, portals,
 * pregenerators' tickets) already loads any number of neighbouring chunks concurrently in vanilla,
 * so the orders in which neighbours reach each step here are orders vanilla reaches too. A larger
 * limit set elsewhere is kept ({@code Math.max}).
 */
@Mixin(DistanceManager.class)
abstract class DistanceManagerThrottleMixin {
    @Unique
    private static final int TERRIUM$PLAYER_TICKET_LIMIT = 8;

    @ModifyArg(
        method = "<init>",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ThrottlingChunkTaskDispatcher;<init>"),
        index = 2
    )
    private int terrium$playerTicketLimit(final int limit) {
        return Math.max(limit, TERRIUM$PLAYER_TICKET_LIMIT);
    }
}
