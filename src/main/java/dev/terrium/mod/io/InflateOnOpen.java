package dev.terrium.mod.io;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Input wrapper of the {@code deflate} region codec when the native library is loaded: inflates
 * the whole zlib stream of a chunk at open with libdeflate ({@link NativeDeflate}) and returns a
 * stream over the inflated bytes.
 *
 * <p>Replaces vanilla's {@code new FastBufferedInputStream(new InflaterInputStream(in))} for the
 * in-memory stream {@code RegionFile} reads a chunk from. A zlib stream has one decoding, so the
 * bytes read are the ones vanilla's inflater returns. When libdeflate does not decode the stream
 * (corrupt data, a bad checksum, output past the size limit) the same compressed bytes go to
 * vanilla's wrapper, which fails, or reads, exactly as it always does.
 *
 * <p>Thread-confined and unsynchronized, like the {@code FastBufferedInputStream} it replaces. The
 * compressed and inflated buffers are thread-local and reused, held by the returned stream until it
 * is closed; a chunk opened while another of the same thread is open gets its own.
 */
public final class InflateOnOpen extends InputStream {
    private static final int INITIAL_IN = 16 * 1024;
    private static final int INITIAL_OUT = 256 * 1024;
    /** Thread-local buffers grown past this are dropped at close. */
    private static final int MAX_KEPT = 4 * 1024 * 1024;
    /** Past this inflated size the stream goes to vanilla's inflater, which needs no bound. */
    private static final int MAX_OUT = 64 * 1024 * 1024;

    private static final class Scratch {
        byte[] in = new byte[INITIAL_IN];
        byte[] out = new byte[INITIAL_OUT];
        boolean inUse;
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private final Scratch scratch;
    private final boolean shared;
    private byte[] buf;
    private int pos;
    private final int count;

    private InflateOnOpen(final Scratch scratch, final boolean shared, final byte[] buf, final int count) {
        this.scratch = scratch;
        this.shared = shared;
        this.buf = buf;
        this.count = count;
    }

    /**
     * The inflating stream over {@code in}'s remaining bytes, which it reads to the end; only when
     * {@link NativeDeflate#available()}. Null when libdeflate does not decode them: then {@code in}
     * is unread, reset to where it stood.
     */
    public static @Nullable InputStream open(final ByteArrayInputStream in) {
        Scratch s = SCRATCH.get();
        final boolean shared = !s.inUse;
        if (!shared) {
            s = new Scratch();
        }
        final int len = in.available();
        byte[] src = s.in;
        if (src.length < len) {
            src = new byte[len];
            s.in = src;
        }
        in.mark(0);
        final int read = in.readNBytes(src, 0, len);
        byte[] dst = s.out;
        int size;
        while ((size = NativeDeflate.decompress(src, read, dst, dst.length)) == -1 && dst.length < MAX_OUT) {
            dst = new byte[Math.min(dst.length << 1, MAX_OUT)];
            s.out = dst;
        }
        if (size < 0) {
            trim(s);
            in.reset();
            return null;
        }
        s.inUse = shared;
        return new InflateOnOpen(s, shared, dst, size);
    }

    private static void trim(final Scratch s) {
        if (s.in.length > MAX_KEPT) {
            s.in = new byte[INITIAL_IN];
        }
        if (s.out.length > MAX_KEPT) {
            s.out = new byte[INITIAL_OUT];
        }
    }

    @Override
    public int read() {
        return this.pos < this.count ? this.buf[this.pos++] & 0xFF : -1;
    }

    @Override
    public int read(final byte[] b, final int off, final int len) {
        Objects.checkFromIndexSize(off, len, b.length);
        final int left = this.count - this.pos;
        if (left <= 0) {
            return len == 0 ? 0 : -1;
        }
        final int n = Math.min(len, left);
        System.arraycopy(this.buf, this.pos, b, off, n);
        this.pos += n;
        return n;
    }

    @Override
    public long skip(final long n) {
        final long k = Math.max(0L, Math.min(n, (long)(this.count - this.pos)));
        this.pos += (int)k;
        return k;
    }

    @Override
    public int available() {
        return this.count - this.pos;
    }

    @Override
    public void close() {
        if (this.buf == null) {
            return;
        }
        this.buf = null;
        this.pos = this.count;
        if (this.shared) {
            trim(this.scratch);
            this.scratch.inUse = false;
        }
    }
}
