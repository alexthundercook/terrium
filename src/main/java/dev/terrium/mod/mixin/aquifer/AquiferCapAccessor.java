package dev.terrium.mod.mixin.aquifer;

import net.minecraft.world.level.levelgen.Aquifer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Read access to the two {@code NoiseBasedAquifer} fields the sky cap of {@code doFill} needs. */
@Mixin(targets = "net.minecraft.world.level.levelgen.Aquifer$NoiseBasedAquifer")
public interface AquiferCapAccessor {
    @Accessor("skipSamplingAboveY")
    int terrium$skipSamplingAboveY();

    @Accessor("globalFluidPicker")
    Aquifer.FluidPicker terrium$globalFluidPicker();
}
