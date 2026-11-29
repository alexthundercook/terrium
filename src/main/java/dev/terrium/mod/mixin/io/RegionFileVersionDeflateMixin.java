package dev.terrium.mod.mixin.io;

import dev.terrium.mod.io.DeflateCodec;
import dev.terrium.mod.io.DeflateOnClose;
import dev.terrium.mod.io.InflateOnOpen;
import dev.terrium.mod.io.NativeDeflate;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * The {@code deflate} region codec ({@code RegionFileVersion.VERSION_DEFLATE} only). Its output
 * wrapper compresses with libdeflate at level 6 at close ({@link DeflateOnClose}, natively or with
 * the pure-Java port, the same bytes either way) instead of
 * {@code BufferedOutputStream(DeflaterOutputStream)}; the result is a standard zlib stream that
 * vanilla's reader decodes to the same bytes. When the native library is loaded, its input
 * wrapper inflates an in-memory chunk stream with libdeflate at open ({@link InflateOnOpen}), which
 * yields the bytes vanilla's {@code InflaterInputStream} would and hands any stream libdeflate
 * does not decode to vanilla's wrapper. Every other codec, and this one with
 * {@code -Dterrium.vanillaDeflate=true}, runs vanilla.
 */
@Mixin(RegionFileVersion.class)
abstract class RegionFileVersionDeflateMixin {

    @Inject(method = "wrap(Ljava/io/OutputStream;)Ljava/io/OutputStream;", at = @At("HEAD"), cancellable = true)
    private void terrium$deflateOnClose(final OutputStream is, final CallbackInfoReturnable<OutputStream> cir) {
        if (DeflateCodec.ENABLED && (Object)this == RegionFileVersion.VERSION_DEFLATE) {
            cir.setReturnValue(new DeflateOnClose(is));
        }
    }

    @Inject(method = "wrap(Ljava/io/InputStream;)Ljava/io/InputStream;", at = @At("HEAD"), cancellable = true)
    private void terrium$inflateOnOpen(final InputStream is, final CallbackInfoReturnable<InputStream> cir) {
        if (DeflateCodec.ENABLED && (Object)this == RegionFileVersion.VERSION_DEFLATE
                && is instanceof ByteArrayInputStream in && NativeDeflate.available()) {
            InputStream inflated = InflateOnOpen.open(in);
            if (inflated != null) {
                cir.setReturnValue(inflated);
            }
        }
    }
}
