package dev.terrium.mod.mixin.chunk;

import dev.terrium.mod.chunk.FastPack;
import java.io.DataOutput;
import java.io.DataOutputStream;
import java.io.IOException;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.util.DelegateDataOutput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * {@code LongArrayTag.write} to an exact {@code DataOutputStream} as one bulk write per chunk of
 * longs ({@link FastPack#writeLongs}): {@code DataOutput.writeLong} is specified as 8 bytes, high
 * byte first, so the byte stream and {@code written} count are identical. {@code NbtIo.write}
 * (region files, {@code writeCompressed}) hands every tag a {@code NbtIo.StringFallbackDataOutput}
 * around the stream, so the exact-class test alone never matched there; that class only overrides
 * {@code writeUTF} and its {@code writeInt}/{@code writeLong} delegate to the parent, so for that
 * exact class the parent stream is written directly. Any other {@code DataOutput} runs vanilla's
 * loop.
 */
@Mixin(LongArrayTag.class)
abstract class LongArrayTagWriteMixin {
    @Shadow private long[] data;

    @Inject(method = "write", at = @At("HEAD"), cancellable = true)
    private void terrium$bulkWrite(final DataOutput output, final CallbackInfo ci) throws IOException {
        DataOutput target = output;
        if (target.getClass() == NbtIo.StringFallbackDataOutput.class) {
            target = ((DelegateDataOutput)target).parent;
        }
        if (target.getClass() == DataOutputStream.class) {
            FastPack.writeLongs((DataOutputStream)target, this.data);
            ci.cancel();
        }
    }
}
