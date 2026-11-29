package dev.terrium.mod.mixin.chunk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.serialization.Codec;
import dev.terrium.mod.chunk.SaveEncode;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * {@code sectionTag.store("block_states", blockStatesCodec, states)} in {@code SerializableChunkData.write}
 * through {@link SaveEncode#blockStates}: the same compound, built without the DFU record and list
 * codecs and with each palette state encoded once per thread. Only for the factory's own block-state
 * codec; anything else, or a decline, runs the original call.
 */
@Mixin(SerializableChunkData.class)
abstract class SerializableChunkDataBlockStatesMixin {
    @SuppressWarnings("unchecked") // reason: the cast to PalettedContainer<BlockState> runs only when the codec is the factory's block-states codec, which encodes exactly that type
    @WrapOperation(
        method = "write",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/nbt/CompoundTag;store(Ljava/lang/String;Lcom/mojang/serialization/Codec;Ljava/lang/Object;)V",
            ordinal = 0
        )
    )
    private void terrium$storeBlockStates(
        final CompoundTag tag, final String name, final Codec<Object> codec, final Object value, final Operation<Void> original
    ) {
        PalettedContainerFactory factory = ((SerializableChunkData)(Object)this).containerFactory();
        if ("block_states".equals(name)
            && value instanceof PalettedContainer<?> container
            && codec == (Object)factory.blockStatesContainerCodec()) {
            CompoundTag encoded = SaveEncode.blockStates((PalettedContainer<BlockState>)container, factory.blockStatesStrategy());
            if (encoded != null) {
                tag.put(name, encoded);
                return;
            }
        }

        original.call(tag, name, codec, value);
    }
}
