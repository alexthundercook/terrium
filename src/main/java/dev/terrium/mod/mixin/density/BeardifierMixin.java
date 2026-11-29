package dev.terrium.mod.mixin.density;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.terrium.mod.density.BeardBoxAccess;
import dev.terrium.mod.density.BeardHooks;
import dev.terrium.mod.density.BeardLanes;
import dev.terrium.mod.density.BeardPacked;
import java.util.List;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.pools.JigsawJunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Bit-exact loop of {@code Beardifier.sampleVolume}; the rest of its body is vanilla's.
 *
 * <p>Vanilla evaluates every rigid piece and jigsaw junction at every point of the volume part
 * inside the affected box. Most of those terms are exactly {@code +0.0F}: a piece or junction
 * only contributes within a small horizontal and vertical distance. Here, per (x, z) column,
 * each candidate is evaluated only on the Y range where it can be nonzero (a conservative
 * superset), with vanilla's own contribution functions, and added into the output buffer.
 *
 * <p>Why the result is identical: per point, the remaining terms are added in vanilla's order
 * (pieces in list order, then junctions), starting from the {@code +0.0F} that {@code fill}
 * wrote. A skipped term is exactly {@code +0.0F}, and the running sum is never {@code -0.0F}
 * (it starts at {@code +0.0F}; adding nonzero finite floats never yields {@code -0.0F} under
 * round-to-nearest), so dropping it changes no partial sum. Points outside vanilla's loop
 * bounds are left at the filled {@code 0.0F}, as in vanilla.
 */
@Mixin(Beardifier.class)
public abstract class BeardifierMixin implements BeardBoxAccess {

    @Shadow
    @Final
    private List<Beardifier.Rigid> pieces;

    @Shadow
    @Final
    private List<JigsawJunction> junctions;

    @Shadow
    @Final
    private BoundingBox affectedBox;

    @Unique
    private BeardPacked terrium$packed;

    @Override
    public BoundingBox terrium$affectedBox() {
        return this.affectedBox;
    }

    @Shadow
    @Final
    private static float[] BEARD_KERNEL;

    /**
     * Vanilla's {@code volume.intersects(affectedBox)}, after {@code fill(0.0F)}: where it holds,
     * the lanes write the box's terms and the answer is false, so vanilla's loop is skipped and the
     * method goes on to its return. Vanilla's body around this call runs unchanged, so other mods'
     * injectors at its HEAD and RETURN run as without this mod. Where another mod hooks the
     * loop's calls ({@link BeardHooks#LANES} false), the answer is vanilla's and so is the loop.
     */
    @WrapOperation(
        method = "sampleVolume",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/levelgen/densityfunction/DensityVolume;intersects(Lnet/minecraft/world/level/levelgen/structure/BoundingBox;)Z")
    )
    private boolean terrium$lanes(
        final DensityVolume volume,
        final BoundingBox box,
        final Operation<Boolean> original,
        @Local(argsOnly = true) final DensityBuffer outputBuffer
    ) {
        boolean intersects = original.call(volume, box);
        if (!intersects || !BeardHooks.LANES) {
            return intersects;
        }

        BeardPacked p = this.terrium$packed;
        if (p == null) {
            p = new BeardPacked(this.pieces, this.junctions);
            this.terrium$packed = p;
        }

        BeardLanes.sample(p, BEARD_KERNEL, box, outputBuffer.values, volume);
        return false;
    }
}
