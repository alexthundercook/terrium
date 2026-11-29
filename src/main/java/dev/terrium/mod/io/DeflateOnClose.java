package dev.terrium.mod.io;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * Output wrapper of the {@code deflate} region codec: buffers the uncompressed bytes and, at
 * {@link #close()}, compresses them once with libdeflate at level 6 (zlib wrapper) and writes the
 * stream to {@code out} in one call, then closes {@code out}. The native library
 * ({@link NativeDeflate}) compresses when it is loaded; this thread's {@link LdDeflater}, its port
 * writing the same bytes, compresses otherwise and whenever the native call fails.
 *
 * <p>Replaces vanilla's {@code new BufferedOutputStream(new DeflaterOutputStream(out))}. The
 * compressed bytes differ from zlib's; the stream is a standard zlib stream that
 * {@code InflaterInputStream} decodes to exactly the bytes written. Semantics kept from vanilla:
 * {@code flush()} only flushes {@code out}; {@code close()} is idempotent, after a failed
 * write still compresses and writes whatever was written before it, and closes {@code out} even
 * when compressing or writing fails.
 *
 * <p>Thread-confined, like the streams it replaces. The buffers and deflater are thread-local and
 * reused; a stream opened while another of the same thread is still open gets its own.
 */
public final class DeflateOnClose extends OutputStream {
    private static final int INITIAL_RAW = 128 * 1024;
    /** Thread-local raw buffers grown past this are dropped at close. */
    private static final int MAX_KEPT = 1024 * 1024;

    /** Per-thread scratch: deflater, raw input buffer and compressed output buffer. */
    public static final class Scratch {
        final LdDeflater deflater = new LdDeflater();
        byte[] raw = new byte[INITIAL_RAW];
        byte[] out = new byte[LdDeflater.compressBound(INITIAL_RAW)];
        boolean inUse;
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private final OutputStream out;
    private final Scratch scratch;
    private final boolean shared;
    private byte[] buf;
    private int count;
    private boolean closed;

    public DeflateOnClose(final OutputStream out) {
        this.out = out;
        Scratch s = SCRATCH.get();
        if (s.inUse) {
            s = new Scratch();
            this.shared = false;
        } else {
            s.inUse = true;
            this.shared = true;
        }
        this.scratch = s;
        this.buf = s.raw;
    }

    private void grow(final int need) {
        byte[] b = this.buf;
        int n = Math.max(need, b.length << 1);
        if (n < 0) {
            n = Integer.MAX_VALUE - 8;
            if (n < need) {
                throw new OutOfMemoryError("DeflateOnClose buffer");
            }
        }
        this.buf = Arrays.copyOf(b, n);
        this.scratch.raw = this.buf;
    }

    @Override
    public void write(final int b) throws IOException {
        int c = this.count;
        if (c == this.buf.length) {
            this.grow(c + 1);
        }
        this.buf[c] = (byte)b;
        this.count = c + 1;
    }

    @Override
    public void write(final byte[] b, final int off, final int len) throws IOException {
        java.util.Objects.checkFromIndexSize(off, len, b.length);
        int c = this.count;
        int end = c + len;
        if (end > this.buf.length || end < 0) {
            if (end < 0) {
                throw new OutOfMemoryError("DeflateOnClose buffer");
            }
            this.grow(end);
        }
        if (len <= 16) {
            byte[] d = this.buf;
            for (int i = 0; i < len; i++) {
                d[c + i] = b[off + i];
            }
        } else {
            System.arraycopy(b, off, this.buf, c, len);
        }
        this.count = end;
    }

    @Override
    public void flush() throws IOException {
        this.out.flush();
    }

    @Override
    public void close() throws IOException {
        if (this.closed) {
            return;
        }
        this.closed = true;
        final Scratch s = this.scratch;
        // As DeflaterOutputStream.close: out is closed even when compressing or writing fails, and
        // a failure of that close is suppressed into the first one.
        Throwable failure = null;
        try {
            final int n = this.count;
            final int bound = LdDeflater.compressBound(n);
            byte[] o = s.out;
            if (o.length < bound) {
                o = new byte[bound];
                s.out = o;
            }
            int size = NativeDeflate.available() ? NativeDeflate.compress(this.buf, n, o, bound) : 0;
            if (size <= 0) {
                size = s.deflater.compress(this.buf, 0, n, o, 0, bound);
            }
            if (size <= 0) {
                throw new IOException("deflate failed for " + n + " bytes");
            }
            if (this.out instanceof ByteArrayOutputStream) {
                // ByteArrayOutputStream (RegionFile.ChunkBuffer) copies synchronously.
                this.out.write(o, 0, size);
            } else {
                this.out.write(Arrays.copyOf(o, size));
            }
        } catch (final Throwable t) {
            failure = t;
            throw t;
        } finally {
            this.buf = null;
            if (s.raw.length > MAX_KEPT) {
                s.raw = new byte[INITIAL_RAW];
            }
            if (s.out.length > LdDeflater.compressBound(MAX_KEPT)) {
                s.out = new byte[LdDeflater.compressBound(INITIAL_RAW)];
            }
            if (this.shared) {
                s.inUse = false;
            }
            this.closeOut(failure);
        }
    }

    private void closeOut(final Throwable failure) throws IOException {
        if (failure == null) {
            this.out.close();
            return;
        }
        try {
            this.out.close();
        } catch (final IOException e) {
            if (e != failure) {
                failure.addSuppressed(e);
            }
        }
    }
}
