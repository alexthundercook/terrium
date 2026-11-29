package dev.terrium.mod.mixin.feature;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.datafixers.util.Pair;
import dev.terrium.mod.feature.GeodeBatch;
import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.GeodeFeature;
import net.minecraft.world.level.levelgen.synth.Noise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * {@code GeodeFeature.place}'s main loop through {@link GeodeBatch}: the
 * {@code betweenClosed} call runs the batch (same reads, writes, random draws and crystal
 * candidates, in the same order) and hands the {@code for} loop an empty iterable. The prelude
 * (every random draw before the loop, the early {@code return false}) and the crystal pass are
 * vanilla's.
 *
 * <p>Locals are captured by type, not slot. Mixin numbers {@code @Local(ordinal)} among the locals
 * live at the call whose erased descriptor matches, in slot order. At {@code betweenClosed} the
 * live {@code List}s are {@code points}, {@code crackPoints}, {@code potentialCrystalPlacements}
 * (ordinals 0, 1, 2) and the live {@code double}s are {@code crackSizeAdjustment}, {@code innerAir},
 * {@code innermostBlockLayer}, {@code innerCrust}, {@code outerCrust}, {@code crackSize}
 * (0 to 5); {@code noise}, {@code shouldGenerateCrack} and {@code canReplace} are the only live
 * locals of their types. javac gives locals live together slots in declaration order, so these
 * ordinals move only if a local of the same type is declared before them; a local of another type
 * shifts slots, not ordinals, and an ambiguous or missing match fails the mixin at apply.
 */
@Mixin(GeodeFeature.class)
abstract class GeodeFeatureMixin {
    @WrapOperation(
        method = "place",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/core/BlockPos;betweenClosed(Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/BlockPos;)Ljava/lang/Iterable;"
        )
    )
    private Iterable<BlockPos> terrium$batch(
        final BlockPos a,
        final BlockPos b,
        final Operation<Iterable<BlockPos>> original,
        @Local(argsOnly = true) final WorldGenLevel level,
        @Local(argsOnly = true) final RandomSource random,
        @Local(ordinal = 0) final List<Pair<BlockPos, Integer>> points,
        @Local final Noise noise,
        @Local(ordinal = 1) final List<BlockPos> crackPoints,
        @Local(ordinal = 1) final double innerAir,
        @Local(ordinal = 2) final double innermostBlockLayer,
        @Local(ordinal = 3) final double innerCrust,
        @Local(ordinal = 4) final double outerCrust,
        @Local(ordinal = 5) final double crackSize,
        @Local final boolean shouldGenerateCrack,
        @Local(ordinal = 2) final List<BlockPos> potentialCrystalPlacements,
        @Local final Predicate<BlockState> canReplace
    ) {
        GeodeBatch.run(
            (GeodeFeature)(Object)this, level, random, a, b, points, noise, crackPoints, innerAir, innermostBlockLayer, innerCrust, outerCrust,
            crackSize, shouldGenerateCrack, canReplace, potentialCrystalPlacements
        );
        return Collections.emptyList();
    }
}
