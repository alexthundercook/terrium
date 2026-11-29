package dev.terrium.mod.mixin.material;

import dev.terrium.mod.material.PrefillPool;
import net.minecraft.world.level.levelgen.material.MaterialSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The {@link PrefillPool} scope around vanilla's {@code MaterialSystem.buildSurface} body: one
 * call, whose rule evaluator dies on return. Pool buffers are scratch only, so the scope changes
 * no result. {@link MaterialSystemMixin}'s replacement opens its own scope.
 */
@Mixin(value = MaterialSystem.class, priority = 1100)
abstract class MaterialSystemPrefillScopeMixin {
    @Inject(method = "buildSurface", at = @At("HEAD"))
    private void terrium$prefillScopeBegin(final CallbackInfo ci) {
        PrefillPool.begin();
    }

    @Inject(method = "buildSurface", at = @At("RETURN"))
    private void terrium$prefillScopeEnd(final CallbackInfo ci) {
        PrefillPool.end();
    }
}
