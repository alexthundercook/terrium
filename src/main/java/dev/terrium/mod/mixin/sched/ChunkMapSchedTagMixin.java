package dev.terrium.mod.mixin.sched;

import dev.terrium.mod.sched.WorldgenDrain;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTaskDispatcher;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Tags ChunkMap's worldgen and light dispatchers by instance (never by name). A dispatcher field
 * that is null when the constructor returns holds no dispatcher of ChunkMap's to tag: whatever
 * replaced it schedules chunk work itself, and every executor left untagged runs vanilla code.
 */
@Mixin(ChunkMap.class)
abstract class ChunkMapSchedTagMixin {
    @Shadow
    @Final
    private ChunkTaskDispatcher worldgenTaskDispatcher;

    @Shadow
    @Final
    private ChunkTaskDispatcher lightTaskDispatcher;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void terrium$tagDispatchers(final CallbackInfo ci) {
        WorldgenDrain.tagDispatcher(this.worldgenTaskDispatcher, WorldgenDrain.WORLDGEN);
        WorldgenDrain.tagDispatcher(this.lightTaskDispatcher, WorldgenDrain.LIGHT);
    }
}
