package dev.terrium.mod.mixin.chunk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.serialization.Codec;
import dev.terrium.mod.chunk.SaveDecode;
import dev.terrium.mod.chunk.SaveEncode;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.SavedTick;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * {@code SerializableChunkData}'s section and tick codecs, run directly.
 *
 * <p>{@code parse}: the {@code Optional.map} calls that decode a section's {@code block_states} and
 * {@code biomes} compounds through the factory's container codecs return the container
 * {@link SaveDecode} builds from the same compound, which is the container the codec's success
 * yields ({@code promotePartial} and {@code getOrThrow} pass a success through unchanged). Only when
 * the codec local the call's lambda captures is the factory's own; when it is not, the compound is
 * absent, or {@code SaveDecode} declines, the original call runs.
 *
 * <p>{@code write}: {@code sectionTag.store("biomes", biomeCodec, biomes)} stores the compound
 * {@link SaveEncode#biomes} builds, and in {@code saveTicks} the two
 * {@code store(name, BLOCK_TICKS_CODEC or FLUID_TICKS_CODEC, ticks)} calls store the list
 * {@link SaveEncode#ticks} builds: the tags the codecs encode, without the DFU record and list codecs.
 * Each applies only when the codec is the factory's own or vanilla's tick codec; anything else, or a
 * decline, runs the original call.
 */
@Mixin(SerializableChunkData.class)
abstract class SerializableChunkDataCodecsMixin {
    @Shadow
    @Final
    private static Codec<List<SavedTick<Block>>> BLOCK_TICKS_CODEC;

    @Shadow
    @Final
    private static Codec<List<SavedTick<Fluid>>> FLUID_TICKS_CODEC;

    @WrapOperation(
        method = "parse",
        at = @At(value = "INVOKE", target = "Ljava/util/Optional;map(Ljava/util/function/Function;)Ljava/util/Optional;", ordinal = 1)
    )
    private static Optional<Object> terrium$decodeBlockStates(
        final Optional<CompoundTag> tag,
        final Function<CompoundTag, Object> decode,
        final Operation<Optional<Object>> original,
        @Local(argsOnly = true) final PalettedContainerFactory factory,
        @Local(ordinal = 1) final Codec<?> blockStatesCodec
    ) {
        if (tag.isPresent() && blockStatesCodec == factory.blockStatesContainerCodec()) {
            PalettedContainer<?> container = SaveDecode.blockStates(tag.get(), factory);
            if (container != null) {
                return Optional.of(container);
            }
        }

        return original.call(tag, decode);
    }

    @WrapOperation(
        method = "parse",
        at = @At(value = "INVOKE", target = "Ljava/util/Optional;map(Ljava/util/function/Function;)Ljava/util/Optional;", ordinal = 2)
    )
    private static Optional<Object> terrium$decodeBiomes(
        final Optional<CompoundTag> tag,
        final Function<CompoundTag, Object> decode,
        final Operation<Optional<Object>> original,
        @Local(argsOnly = true) final PalettedContainerFactory factory,
        @Local(ordinal = 0) final Codec<?> biomesCodec
    ) {
        if (tag.isPresent() && biomesCodec == factory.biomeContainerCodec()) {
            PalettedContainer<?> container = SaveDecode.biomes(tag.get(), factory);
            if (container != null) {
                return Optional.of(container);
            }
        }

        return original.call(tag, decode);
    }

    @WrapOperation(
        method = "write",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/nbt/CompoundTag;store(Ljava/lang/String;Lcom/mojang/serialization/Codec;Ljava/lang/Object;)V",
            ordinal = 1
        )
    )
    private void terrium$storeBiomes(
        final CompoundTag tag, final String name, final Codec<Object> codec, final Object value, final Operation<Void> original
    ) {
        PalettedContainerFactory factory = ((SerializableChunkData)(Object)this).containerFactory();
        if ("biomes".equals(name)
            && value instanceof PalettedContainer<?> container
            && codec == (Object)factory.biomeContainerCodec()
            && container.strategy == factory.biomeStrategy()) {
            CompoundTag encoded = SaveEncode.biomes(container);
            if (encoded != null) {
                tag.put(name, encoded);
                return;
            }
        }

        original.call(tag, name, codec, value);
    }

    @WrapOperation(
        method = "saveTicks",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/nbt/CompoundTag;store(Ljava/lang/String;Lcom/mojang/serialization/Codec;Ljava/lang/Object;)V"
        )
    )
    private static void terrium$storeTicks(
        final CompoundTag tag, final String name, final Codec<Object> codec, final Object value, final Operation<Void> original
    ) {
        ListTag encoded = null;
        if (value instanceof List<?> ticks) {
            if (codec == (Object)BLOCK_TICKS_CODEC) {
                encoded = SaveEncode.ticks(ticks, BuiltInRegistries.BLOCK, Block.class);
            } else if (codec == (Object)FLUID_TICKS_CODEC) {
                encoded = SaveEncode.ticks(ticks, BuiltInRegistries.FLUID, Fluid.class);
            }
        }

        if (encoded != null) {
            tag.put(name, encoded);
            return;
        }

        original.call(tag, name, codec, value);
    }
}
