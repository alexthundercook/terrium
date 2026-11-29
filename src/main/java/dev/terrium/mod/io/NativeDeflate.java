package dev.terrium.mod.io;

import dev.terrium.mod.TerriumMod;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * The libdeflate 1.25 build the mod's jar carries under {@code terrium/natives/libdeflate/}, bound
 * through the foreign-function API. {@link LdDeflater} is a port of the same library's level-6
 * compressor, so both write the same zlib stream byte for byte; the native one is the faster.
 *
 * <p>The library is decided once, at first use: off with {@code -Dterrium.native=off}; otherwise
 * this platform's build is read from the jar, checked against its SHA-256 in
 * {@code terrium/natives/SHA256SUMS}, written to a private temporary file and loaded. A self-test
 * then compresses one fixed buffer natively and with {@link LdDeflater} and requires the same bytes,
 * and inflates it back. Any failure on that path (no build for this platform, a jar without
 * natives, a checksum mismatch, native access denied, a missing symbol) leaves the library off and
 * every caller on the Java path. One line reports the outcome.
 *
 * <p>A libdeflate compressor or decompressor is not thread-safe: each call takes one from a shared
 * pool of idle ones (allocating one when the pool is empty) and returns it after the call. The pool
 * holds at most as many as there were concurrent calls; they are never freed. Region IO runs on a
 * cached thread pool whose threads come and go, so a pool, not a thread-local, bounds them.
 */
public final class NativeDeflate {
    /** The libdeflate release the jar's builds are made from. */
    private static final String VERSION = "1.25";
    private static final int LEVEL = 6;
    private static final String NATIVES = "/terrium/natives/";

    /**
     * Idle native compressors and decompressors. A call takes one and puts it back, so there are
     * never more than the most calls that ran at once; they are kept for the process's life.
     */
    private static final ConcurrentLinkedQueue<MemorySegment> COMPRESSORS = new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<Decompressor> DECOMPRESSORS = new ConcurrentLinkedQueue<>();

    /** {@code enum libdeflate_result} values. */
    static final int SUCCESS = 0;
    static final int INSUFFICIENT_SPACE = 3;

    /** A native decompressor and the cell its output size is returned in. */
    private static final class Decompressor {
        final MemorySegment handle;
        final long[] actual = new long[1];

        Decompressor(final MemorySegment handle) {
            this.handle = handle;
        }
    }

    private NativeDeflate() {
    }

    /** True when the native library is loaded and passed its self-test. */
    public static boolean available() {
        return Lib.LIB != null;
    }

    /**
     * Compresses {@code in[0, inLen)} to a zlib stream in {@code out[0, outAvail)} with a
     * native compressor. Returns the size, or 0 when it does not fit or no compressor could be
     * allocated; the caller then compresses with {@link LdDeflater}. Only when {@link #available()}.
     */
    public static int compress(final byte[] in, final int inLen, final byte[] out, final int outAvail) {
        Objects.checkFromIndexSize(0, inLen, in.length);
        Objects.checkFromIndexSize(0, outAvail, out.length);
        MemorySegment c = COMPRESSORS.poll();
        if (c == null && (c = Lib.LIB.allocCompressor()) == null) {
            return 0;
        }
        try {
            final long n = (long)Lib.LIB.compress.invokeExact(c, MemorySegment.ofArray(in), (long)inLen,
                MemorySegment.ofArray(out), (long)outAvail);
            return (int)n;
        } catch (final Throwable e) {
            return 0;
        } finally {
            COMPRESSORS.offer(c);
        }
    }

    /**
     * Inflates the zlib stream {@code in[0, inLen)} into {@code out[0, outAvail)} with a native
     * decompressor. Returns the size, {@code -1} when the output did not fit, or {@code -2} on any
     * other result (bad data, no decompressor). Only when {@link #available()}.
     */
    static int decompress(final byte[] in, final int inLen, final byte[] out, final int outAvail) {
        Objects.checkFromIndexSize(0, inLen, in.length);
        Objects.checkFromIndexSize(0, outAvail, out.length);
        Decompressor d = DECOMPRESSORS.poll();
        if (d == null) {
            final MemorySegment h = Lib.LIB.allocDecompressor();
            if (h == null) {
                return -2;
            }
            d = new Decompressor(h);
        }
        try {
            final int r = (int)Lib.LIB.decompress.invokeExact(d.handle, MemorySegment.ofArray(in), (long)inLen,
                MemorySegment.ofArray(out), (long)outAvail, MemorySegment.ofArray(d.actual));
            if (r == SUCCESS) {
                final long n = d.actual[0];
                return n >= 0 && n <= outAvail ? (int)n : -2;
            }
            return r == INSUFFICIENT_SPACE ? -1 : -2;
        } catch (final Throwable e) {
            return -2;
        } finally {
            DECOMPRESSORS.offer(d);
        }
    }

    /** The bound library, or {@code null}: decided by this class's initialiser, once. */
    private static final class Lib {
        static final Lib LIB = load();

        final MethodHandle allocCompressor;
        final MethodHandle compress;
        final MethodHandle compressBound;
        final MethodHandle allocDecompressor;
        final MethodHandle decompress;
        final MethodHandle freeCompressor;
        final MethodHandle freeDecompressor;

        private Lib(final SymbolLookup lookup) {
            final Linker linker = Linker.nativeLinker();
            final ValueLayout.OfLong size = ValueLayout.JAVA_LONG;
            final Linker.Option heap = Linker.Option.critical(true);
            this.allocCompressor = linker.downcallHandle(find(lookup, "libdeflate_alloc_compressor"),
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
            this.compress = linker.downcallHandle(find(lookup, "libdeflate_zlib_compress"),
                FunctionDescriptor.of(size, ValueLayout.ADDRESS, ValueLayout.ADDRESS, size, ValueLayout.ADDRESS, size), heap);
            this.compressBound = linker.downcallHandle(find(lookup, "libdeflate_zlib_compress_bound"),
                FunctionDescriptor.of(size, ValueLayout.ADDRESS, size));
            this.allocDecompressor = linker.downcallHandle(find(lookup, "libdeflate_alloc_decompressor"),
                FunctionDescriptor.of(ValueLayout.ADDRESS));
            this.decompress = linker.downcallHandle(find(lookup, "libdeflate_zlib_decompress"),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, size,
                    ValueLayout.ADDRESS, size, ValueLayout.ADDRESS), heap);
            this.freeCompressor = linker.downcallHandle(find(lookup, "libdeflate_free_compressor"),
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
            this.freeDecompressor = linker.downcallHandle(find(lookup, "libdeflate_free_decompressor"),
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        }

        private static MemorySegment find(final SymbolLookup lookup, final String name) {
            return lookup.find(name).orElseThrow(() -> new IllegalStateException("no symbol " + name));
        }

        MemorySegment allocCompressor() {
            try {
                final MemorySegment c = (MemorySegment)this.allocCompressor.invokeExact(LEVEL);
                return c.equals(MemorySegment.NULL) ? null : c;
            } catch (final Throwable e) {
                return null;
            }
        }

        MemorySegment allocDecompressor() {
            try {
                final MemorySegment d = (MemorySegment)this.allocDecompressor.invokeExact();
                return d.equals(MemorySegment.NULL) ? null : d;
            } catch (final Throwable e) {
                return null;
            }
        }

        private static Lib load() {
            if ("off".equals(System.getProperty("terrium.native"))) {
                report("off (terrium.native=off)");
                return null;
            }
            final String osName = System.getProperty("os.name", "");
            final String osArch = System.getProperty("os.arch", "");
            final String[] target = target(osName.toLowerCase(Locale.ROOT), osArch.toLowerCase(Locale.ROOT));
            if (target == null) {
                report("off (no build for " + osName + " " + osArch + ")");
                return null;
            }
            final String triple = target[0];
            try {
                final String name = "libdeflate/" + triple + "/" + target[1];
                final byte[] library = resource(name);
                final byte[] sums = resource("SHA256SUMS");
                if (library == null || sums == null) {
                    report("off (the jar carries no " + name + ")");
                    return null;
                }
                if (!checksumMatches(library, sums, name)) {
                    report("off (checksum of " + name + ")");
                    return null;
                }
                final Path file = Files.createTempFile("terrium-libdeflate-", target[2]);
                file.toFile().deleteOnExit();
                Files.write(file, library);
                final Lib lib = new Lib(SymbolLookup.libraryLookup(file, Arena.global()));
                try {
                    // The mapping outlives the file where the platform allows it.
                    Files.deleteIfExists(file);
                } catch (final IOException e) {
                    // Windows keeps a loaded library's file: it goes at exit.
                }
                if (!lib.selfTest()) {
                    report("off (self-test)");
                    return null;
                }
                report("loaded libdeflate " + VERSION + " " + triple);
                return lib;
            } catch (final Throwable e) {
                report("off (" + e.getClass().getSimpleName() + ": " + e.getMessage() + ")");
                return null;
            }
        }

        /** {triple, library file, temporary file suffix}, or {@code null} for a platform without a build. */
        private static String[] target(final String os, final String arch) {
            final String cpu = switch (arch) {
                case "amd64", "x86_64" -> "x86_64";
                case "aarch64", "arm64" -> "aarch64";
                default -> null;
            };
            if (cpu == null) {
                return null;
            }
            if (os.startsWith("linux")) {
                return new String[] {cpu + "-linux-gnu.2.17", "libdeflate.so", ".so"};
            }
            if (os.startsWith("windows")) {
                return new String[] {cpu + "-windows-gnu", "libdeflate.dll", ".dll"};
            }
            if (os.startsWith("mac")) {
                return new String[] {cpu + "-macos.11.0", "libdeflate.dylib", ".dylib"};
            }
            return null;
        }

        private static byte[] resource(final String name) throws IOException {
            try (InputStream in = NativeDeflate.class.getResourceAsStream(NATIVES + name)) {
                return in == null ? null : in.readAllBytes();
            }
        }

        /** True when SHA256SUMS has a line {@code <sha256>  <name>} with the library's digest. */
        private static boolean checksumMatches(final byte[] library, final byte[] sums, final String name)
                throws Exception {
            final String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(library));
            for (final String line : new String(sums, StandardCharsets.UTF_8).split("\n")) {
                final String l = line.strip();
                final int sep = l.indexOf("  ");
                if (sep > 0 && l.substring(sep + 2).equals(name)) {
                    return l.substring(0, sep).equalsIgnoreCase(digest);
                }
            }
            return false;
        }

        /**
         * Compresses a fixed buffer natively and with {@link LdDeflater}, requires the same bytes
         * and the same bound, and inflates the native stream back to the input.
         */
        private boolean selfTest() throws Throwable {
            final byte[] in = new byte[100_000];
            int x = 0x2545F491;
            for (int i = 0; i < in.length; i++) {
                x ^= x << 13;
                x ^= x >>> 17;
                x ^= x << 5;
                // Mostly runs of a few symbols, as a chunk's NBT: literals, short and long matches.
                in[i] = (x & 7) == 0 ? (byte)(x >>> 8) : (byte)((i >> 7) & 0x0F);
            }
            final MemorySegment c = this.allocCompressor();
            final MemorySegment d = this.allocDecompressor();
            try {
                return c != null && d != null && this.selfTest(in, c, d);
            } finally {
                if (c != null) {
                    this.freeCompressor.invokeExact(c);
                }
                if (d != null) {
                    this.freeDecompressor.invokeExact(d);
                }
            }
        }

        private boolean selfTest(final byte[] in, final MemorySegment c, final MemorySegment d) throws Throwable {
            final int bound = LdDeflater.compressBound(in.length);
            if ((long)this.compressBound.invokeExact(c, (long)in.length) > bound) {
                return false;
            }
            final byte[] port = new byte[bound];
            final int portSize = new LdDeflater().compress(in, 0, in.length, port, 0, bound);
            final byte[] nat = new byte[bound];
            final long natSize = (long)this.compress.invokeExact(c, MemorySegment.ofArray(in), (long)in.length,
                MemorySegment.ofArray(nat), (long)bound);
            if (portSize <= 0 || natSize != portSize || !Arrays.equals(port, 0, portSize, nat, 0, portSize)) {
                return false;
            }
            final byte[] back = new byte[in.length];
            final long[] actual = new long[1];
            final int r = (int)this.decompress.invokeExact(d, MemorySegment.ofArray(nat), natSize,
                MemorySegment.ofArray(back), (long)back.length, MemorySegment.ofArray(actual));
            return r == SUCCESS && actual[0] == in.length && Arrays.equals(in, back);
        }

        private static void report(final String outcome) {
            TerriumMod.LOG.info("Terrium native deflate: {}", outcome.replace('\n', ' ').replace('\r', ' '));
        }
    }
}
