package dev.terrium.mod.io;

/**
 * The switch of the {@code deflate} region codec as a whole, both directions: {@link DeflateOnClose}
 * on writing and, when the native library is loaded, {@link InflateOnOpen} on reading.
 */
public final class DeflateCodec {
    /** Off with {@code -Dterrium.vanillaDeflate=true}: the region codec then runs vanilla. */
    public static final boolean ENABLED = !Boolean.getBoolean("terrium.vanillaDeflate");

    private DeflateCodec() {
    }
}
