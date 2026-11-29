package dev.terrium.mod.io;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.zip.Adler32;

/**
 * Pure-Java port of libdeflate 1.25's level-6 compression path (lazy parser + hash-chains
 * matchfinder, search depth 35, nice length 65) with the zlib wrapper. Reusable, no allocation
 * per call. Not thread-safe: one instance per thread.
 */
public final class LdDeflater {
    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);

    // ---- parameters (libdeflate level 6) ----
    private static final int MAX_SEARCH_DEPTH = 35;
    private static final int NICE_MATCH_LENGTH = 65;
    private static final int MAX_PASSTHROUGH_SIZE = 55 - 6 * 4;
    private static final int MIN_BLOCK_LENGTH = 5000;
    private static final int SOFT_MAX_BLOCK_LENGTH = 300000;
    private static final int SEQ_STORE_LENGTH = 50000;
    private static final int MAX_LITLEN_CODEWORD_LEN = 14;
    private static final int MAX_OFFSET_CODEWORD_LEN = 15;
    private static final int MAX_PRE_CODEWORD_LEN = 7;

    private static final int NUM_LITLEN_SYMS = 288;
    private static final int NUM_OFFSET_SYMS = 32;
    private static final int NUM_PRECODE_SYMS = 19;
    private static final int END_OF_BLOCK = 256;
    private static final int FIRST_LEN_SYM = 257;
    private static final int MIN_MATCH_LEN = 3;
    private static final int MAX_MATCH_LEN = 258;

    private static final int WINDOW_SIZE = 32768;
    private static final int HASH3_ORDER = 15;
    private static final int HASH4_ORDER = 16;
    private static final int HASH_MULT = 0x1E35A7BD;

    private static final int SEQ_LENGTH_SHIFT = 23;
    private static final int SEQ_LITRUNLEN_MASK = (1 << SEQ_LENGTH_SHIFT) - 1;

    private static final int NUM_LITERAL_OBSERVATION_TYPES = 8;
    private static final int NUM_OBSERVATION_TYPES = 10;
    private static final int NUM_OBSERVATIONS_PER_BLOCK_CHECK = 512;

    private static final int NUM_SYMBOL_BITS = 10;
    private static final int SYMBOL_MASK = (1 << NUM_SYMBOL_BITS) - 1;
    private static final int FREQ_MASK = ~SYMBOL_MASK;

    private static final int[] LENGTH_SLOT_BASE = {
        3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31,
        35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258 };
    private static final byte[] EXTRA_LENGTH_BITS = {
        0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2,
        3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0 };
    private static final int[] OFFSET_SLOT_BASE = {
        1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193,
        257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577 };
    private static final byte[] EXTRA_OFFSET_BITS = {
        0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6,
        7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13 };
    private static final byte[] LENGTH_SLOT = new byte[MAX_MATCH_LEN + 1];
    private static final byte[] OFFSET_SLOT = new byte[256];
    private static final byte[] PRECODE_LENS_PERMUTATION = {
        16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15 };
    private static final byte[] EXTRA_PRECODE_BITS = {
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2, 3, 7 };
    private static final byte[] MIN_LENS = {
        9, 9, 9, 9, 9, 9, 8, 8, 7, 7, 6, 6, 6, 6, 6, 6,
        5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5,
        5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 5, 4, 4, 4,
        4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4,
        4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4, 4 };

    static {
        for (int slot = 0; slot < LENGTH_SLOT_BASE.length; slot++) {
            int end = slot + 1 < LENGTH_SLOT_BASE.length ? LENGTH_SLOT_BASE[slot + 1] : MAX_MATCH_LEN + 1;
            for (int l = LENGTH_SLOT_BASE[slot]; l < end; l++) LENGTH_SLOT[l] = (byte) slot;
        }
        LENGTH_SLOT[MAX_MATCH_LEN] = 28;
        for (int slot = 0; slot < 16; slot++) {
            for (int o = OFFSET_SLOT_BASE[slot]; o < OFFSET_SLOT_BASE[slot + 1]; o++) OFFSET_SLOT[o - 1] = (byte) slot;
        }
    }

    // ---- matchfinder ----
    /**
     * hash3_tab | hash4_tab | next_tab in one array, like libdeflate's struct hc_matchfinder: one
     * base pointer and one length for C2 to keep in registers instead of three of each.
     */
    private static final int MF_HASH4 = 1 << HASH3_ORDER;
    private static final int MF_NEXT = MF_HASH4 + (1 << HASH4_ORDER);
    private final short[] mf = new short[MF_NEXT + WINDOW_SIZE];

    // ---- symbol statistics and codes ----
    /** litlen freqs | offset freqs | new observations | observations | counters, in one array. */
    private static final int F_OFFSET = NUM_LITLEN_SYMS;
    private static final int OBS_NEW = F_OFFSET + NUM_OFFSET_SYMS;
    private static final int OBS = OBS_NEW + NUM_OBSERVATION_TYPES;
    private static final int NUM_NEW = OBS + NUM_OBSERVATION_TYPES;
    private static final int NUM_OBS = NUM_NEW + 1;
    private final int[] stats = new int[NUM_OBS + 1];
    /** litlen lens at [0,288), offset lens at [288,320): one array, as libdeflate's struct deflate_lens. */
    private final byte[] lens = new byte[NUM_LITLEN_SYMS + NUM_OFFSET_SYMS];
    private final int[] cwLitlen = new int[NUM_LITLEN_SYMS];
    private final int[] cwOffset = new int[NUM_OFFSET_SYMS];
    private final byte[] staticLens = new byte[NUM_LITLEN_SYMS + NUM_OFFSET_SYMS];
    private final int[] staticCwLitlen = new int[NUM_LITLEN_SYMS];
    private final int[] staticCwOffset = new int[NUM_OFFSET_SYMS];

    private final int[] preFreqs = new int[NUM_PRECODE_SYMS];
    private final int[] preCodewords = new int[NUM_PRECODE_SYMS];
    private final byte[] preLens = new byte[NUM_PRECODE_SYMS];
    private final int[] preItems = new int[NUM_LITLEN_SYMS + NUM_OFFSET_SYMS];
    private int numLitlenSyms, numOffsetSyms, numExplicitLens, numPreItems;

    /** Per match length: codeword | extra bits, and total bit count. */
    private final int[] lengthCodewords = new int[MAX_MATCH_LEN + 1];
    private final byte[] lengthLens = new byte[MAX_MATCH_LEN + 1];

    // ---- sequence store ----
    /** Per sequence: litrunlen | length << 23 | offset << 32 | offset_slot << 48. */
    private final long[] seqs = new long[SEQ_STORE_LENGTH + 1];

    // ---- block split statistics ----

    // ---- output bitstream ----
    private byte[] out;
    private long bitbuf;
    private int bitcount;
    private int outNext, outEnd;
    private boolean overflow;

    // ---- scratch ----
    private final int[] counters = new int[NUM_LITLEN_SYMS];
    private final int[] lenCounts = new int[16];
    private final int[] nextCodewords = new int[16];
    private final boolean[] used = new boolean[256];
    private final Adler32 adler = new Adler32();

    public LdDeflater() {
        initStaticCodes();
    }

    /** Worst-case zlib output size for an input of n bytes. */
    public static int compressBound(int n) {
        int maxBlocks = Math.max((n + MIN_BLOCK_LENGTH - 1) / MIN_BLOCK_LENGTH, 1);
        return 6 + 5 * maxBlocks + n;
    }

    /** zlib-wrapped compression. Returns the compressed size, or 0 if the output did not fit. */
    public int compress(byte[] in, int inOff, int inLen, byte[] out, int outOff, int outAvail) {
        if (outAvail <= 6) return 0;
        out[outOff] = 0x78;
        out[outOff + 1] = (byte) 0x9C;
        int n = deflate(in, inOff, inLen, out, outOff + 2, outAvail - 6);
        if (n == 0) return 0;
        int p = outOff + 2 + n;
        adler.reset();
        adler.update(in, inOff, inLen);
        int a = (int) adler.getValue();
        out[p] = (byte) (a >>> 24);
        out[p + 1] = (byte) (a >>> 16);
        out[p + 2] = (byte) (a >>> 8);
        out[p + 3] = (byte) a;
        return n + 6;
    }

    /** Raw DEFLATE compression. Returns the compressed size, or 0 if the output did not fit. */
    public int deflate(byte[] in, int inOff, int inLen, byte[] out, int outOff, int outAvail) {
        if (inLen <= MAX_PASSTHROUGH_SIZE) return compressNone(in, inOff, inLen, out, outOff, outAvail);
        this.out = out;
        bitbuf = 0;
        bitcount = 0;
        outNext = outOff;
        outEnd = outOff + outAvail;
        overflow = false;
        compressLazy(in, inOff, inLen);
        this.out = null;
        if (overflow) return 0;
        if (bitcount != 0) out[outNext++] = (byte) bitbuf;
        return outNext - outOff;
    }

    private static int compressNone(byte[] in, int inOff, int inLen, byte[] out, int outOff, int outAvail) {
        int inNext = inOff, inEnd = inOff + inLen, outNext = outOff, outEnd = outOff + outAvail;
        if (inLen == 0) {
            if (outAvail < 5) return 0;
            out[outNext] = 1;
            out[outNext + 1] = 0;
            out[outNext + 2] = 0;
            out[outNext + 3] = (byte) 0xFF;
            out[outNext + 4] = (byte) 0xFF;
            return 5;
        }
        do {
            int bfinal = 0, len = 65535;
            if (inEnd - inNext <= 65535) {
                bfinal = 1;
                len = inEnd - inNext;
            }
            if (outEnd - outNext < 5 + len) return 0;
            out[outNext++] = (byte) bfinal;
            out[outNext++] = (byte) len;
            out[outNext++] = (byte) (len >>> 8);
            out[outNext++] = (byte) ~len;
            out[outNext++] = (byte) (~len >>> 8);
            System.arraycopy(in, inNext, out, outNext, len);
            outNext += len;
            inNext += len;
        } while (inNext != inEnd);
        return outNext - outOff;
    }

    // ------------------------------------------------------------------------------------------
    // Hash-chains matchfinder (hc_matchfinder.h)
    // ------------------------------------------------------------------------------------------

    private static void rebase(short[] a) {
        for (int i = 0; i < a.length; i++) {
            int v = a[i];
            a[i] = (short) (0x8000 | (v & ~(v >> 15)));
        }
    }

    private void slideWindow() {
        rebase(mf);
    }

    private static int lzExtend(byte[] in, int strPos, int matchPos, int len, int maxLen) {
        while (len + 8 <= maxLen) {
            long v = (long) LONG.get(in, matchPos + len) ^ (long) LONG.get(in, strPos + len);
            if (v != 0) return len + (Long.numberOfTrailingZeros(v) >>> 3);
            len += 8;
        }
        while (len < maxLen && in[matchPos + len] == in[strPos + len]) len++;
        return len;
    }

    /**
     * The hash-chain walk of hc_matchfinder_longest_match(): follows the chain from node until a
     * candidate matches both the 4 bytes at tailOff and the first 4 bytes, the chain leaves the
     * window, or the depth budget is spent. Returns (depthRemaining << 32) | node, or -1.
     * Kept out of line on purpose: inside the parser loop C2 runs out of registers and spills the
     * chain pointer.
     */
    private static long walk(byte[] in, short[] mf, int node, int base, int tailOff, int tail, int seq4,
                             int cutoff, int depthRemaining) {
        final int tailBase = base + tailOff;
        for (;;) {
            if ((int) INT.get(in, tailBase + node) == tail && (int) INT.get(in, base + node) == seq4)
                return ((long) depthRemaining << 32) | (node & 0xFFFFFFFFL);
            node = mf[MF_NEXT + (node & (WINDOW_SIZE - 1))];
            if (node <= cutoff || --depthRemaining == 0) return -1L;
        }
    }

    /**
     * The loop of hc_matchfinder_skip_bytes() for count positions that do not cross a window slide.
     * Returns (hash3 << 16) | hash4 for the position after the run.
     */
    private static int insertRun(byte[] in, short[] mf, int p, int curPos, int count, int hash3, int hash4) {
        // Unrolled by 4. Besides saving loop overhead this keeps the method above C2's FreqInlineSize
        // (325 bytecodes), so it is compiled on its own and gets registers for its whole loop state;
        // inlined into the parser it loses about 10% of total compression speed to spills.
        int nextSeq;
        while (count >= 4) {
            mf[hash3] = (short) curPos;
            mf[MF_NEXT + curPos] = mf[MF_HASH4 + hash4];
            mf[MF_HASH4 + hash4] = (short) curPos;
            nextSeq = (int) INT.get(in, p + 1);
            hash3 = ((nextSeq & 0xFFFFFF) * HASH_MULT) >>> (32 - HASH3_ORDER);
            hash4 = (nextSeq * HASH_MULT) >>> (32 - HASH4_ORDER);
            curPos++;
            mf[hash3] = (short) curPos;
            mf[MF_NEXT + curPos] = mf[MF_HASH4 + hash4];
            mf[MF_HASH4 + hash4] = (short) curPos;
            nextSeq = (int) INT.get(in, p + 2);
            hash3 = ((nextSeq & 0xFFFFFF) * HASH_MULT) >>> (32 - HASH3_ORDER);
            hash4 = (nextSeq * HASH_MULT) >>> (32 - HASH4_ORDER);
            curPos++;
            mf[hash3] = (short) curPos;
            mf[MF_NEXT + curPos] = mf[MF_HASH4 + hash4];
            mf[MF_HASH4 + hash4] = (short) curPos;
            nextSeq = (int) INT.get(in, p + 3);
            hash3 = ((nextSeq & 0xFFFFFF) * HASH_MULT) >>> (32 - HASH3_ORDER);
            hash4 = (nextSeq * HASH_MULT) >>> (32 - HASH4_ORDER);
            curPos++;
            mf[hash3] = (short) curPos;
            mf[MF_NEXT + curPos] = mf[MF_HASH4 + hash4];
            mf[MF_HASH4 + hash4] = (short) curPos;
            nextSeq = (int) INT.get(in, p + 4);
            hash3 = ((nextSeq & 0xFFFFFF) * HASH_MULT) >>> (32 - HASH3_ORDER);
            hash4 = (nextSeq * HASH_MULT) >>> (32 - HASH4_ORDER);
            curPos++;
            p += 4;
            count -= 4;
        }
        while (count != 0) {
            mf[hash3] = (short) curPos;
            mf[MF_NEXT + curPos] = mf[MF_HASH4 + hash4];
            mf[MF_HASH4 + hash4] = (short) curPos;
            nextSeq = (int) INT.get(in, p + 1);
            hash3 = ((nextSeq & 0xFFFFFF) * HASH_MULT) >>> (32 - HASH3_ORDER);
            hash4 = (nextSeq * HASH_MULT) >>> (32 - HASH4_ORDER);
            curPos++;
            p++;
            count--;
        }
        return (hash3 << 16) | hash4;
    }

    private static int chooseMinMatchLen(int numUsedLiterals, int maxSearchDepth) {
        if (numUsedLiterals >= MIN_LENS.length) return 3;
        int minLen = MIN_LENS[numUsedLiterals];
        if (maxSearchDepth < 16) {
            if (maxSearchDepth < 5) minLen = Math.min(minLen, 4);
            else if (maxSearchDepth < 10) minLen = Math.min(minLen, 5);
            else minLen = Math.min(minLen, 7);
        }
        return minLen;
    }

    private int calculateMinMatchLen(byte[] data, int off, int dataLen) {
        if (dataLen < 512) return MIN_MATCH_LEN;
        dataLen = Math.min(dataLen, 4096);
        final boolean[] used = this.used;
        Arrays.fill(used, false);
        for (int i = 0; i < dataLen; i++) used[data[off + i] & 0xFF] = true;
        int n = 0;
        for (int i = 0; i < 256; i++) if (used[i]) n++;
        return chooseMinMatchLen(n, MAX_SEARCH_DEPTH);
    }

    private int recalculateMinMatchLen() {
        final int[] f = stats;
        int literalFreq = 0;
        for (int i = 0; i < 256; i++) literalFreq += f[i];
        int cutoff = literalFreq >>> 10;
        int n = 0;
        for (int i = 0; i < 256; i++) if (f[i] > cutoff) n++;
        return chooseMinMatchLen(n, MAX_SEARCH_DEPTH);
    }

    private boolean doEndBlockCheck(int blockLength) {
        final int[] st = stats;
        final int numNewObservations = st[NUM_NEW], numObservations = st[NUM_OBS];
        if (numObservations > 0) {
            long totalDelta = 0;
            for (int i = 0; i < NUM_OBSERVATION_TYPES; i++) {
                long expected = ((long) st[OBS + i] * numNewObservations) & 0xFFFFFFFFL;
                long actual = ((long) st[OBS_NEW + i] * numObservations) & 0xFFFFFFFFL;
                long delta = actual > expected ? actual - expected : expected - actual;
                totalDelta = (totalDelta + delta) & 0xFFFFFFFFL;
            }
            long numItems = numObservations + numNewObservations;
            long cutoff = ((((long) numNewObservations * 200) & 0xFFFFFFFFL) / 512 * numObservations) & 0xFFFFFFFFL;
            if (blockLength < 10000 && numItems < 8192)
                cutoff = (cutoff + cutoff * (8192 - numItems) / 8192) & 0xFFFFFFFFL;
            long lhs = (totalDelta + (long) (blockLength / 4096) * numObservations) & 0xFFFFFFFFL;
            if (lhs >= cutoff) return true;
        }
        for (int i = 0; i < NUM_OBSERVATION_TYPES; i++) {
            st[OBS + i] += st[OBS_NEW + i];
            st[OBS_NEW + i] = 0;
        }
        st[NUM_OBS] = numObservations + numNewObservations;
        st[NUM_NEW] = 0;
        return false;
    }

    /**
     * deflate_compress_lazy_generic(lazy2 = false) with hc_matchfinder_longest_match() and
     * hc_matchfinder_skip_bytes() inlined once each: the two longest_match call sites of the C code
     * (first match, lookahead match) are one loop body here, selected by curLen == 0. The hash-bucket
     * heads for the next position are loaded as soon as its hashes are known (node3/node4), which
     * stands in for libdeflate's prefetchw.
     */
    private void compressLazy(byte[] in, int inOff, int inLen) {
        final short[] mf = this.mf;
        final int[] stats = this.stats;
        final long[] seqs = this.seqs;
        int inNext = inOff;
        final int inEnd = inOff + inLen;
        int base = inNext;
        int maxLen = MAX_MATCH_LEN;
        int niceLen = Math.min(NICE_MATCH_LENGTH, maxLen);
        Arrays.fill(mf, 0, MF_NEXT, (short) -WINDOW_SIZE);
        int hash3 = 0, hash4 = 0;
        int node3 = -WINDOW_SIZE, node4 = -WINDOW_SIZE;   // == hash3Tab[hash3], hash4Tab[hash4]

        do {
            final int inBlockBegin = inNext;
            final int inMaxBlockEnd = (inEnd - inNext < SOFT_MAX_BLOCK_LENGTH + MIN_BLOCK_LENGTH)
                    ? inEnd : inNext + SOFT_MAX_BLOCK_LENGTH;
            int nextRecalcMinLen = inNext + Math.min(inEnd - inNext, 10000);
            int seq = 0;
            int litStart = inNext;
            Arrays.fill(stats, 0);
            int minLen = calculateMinMatchLen(in, inNext, inMaxBlockEnd - inNext);
            boolean more;
            do {
                if (inNext >= nextRecalcMinLen) {
                    minLen = recalculateMinMatchLen();
                    nextRecalcMinLen += Math.min(inEnd - nextRecalcMinLen, inNext - inBlockBegin);
                }
                int curLen = 0, curOffset = 0;
                int skip;
                for (;;) {
                    final int remaining = inEnd - inNext;
                    if (remaining < MAX_MATCH_LEN) {
                        maxLen = remaining;
                        niceLen = Math.min(niceLen, maxLen);
                    }
                    int bestLen, depthRemaining;
                    if (curLen == 0) {
                        bestLen = minLen - 1;
                        depthRemaining = MAX_SEARCH_DEPTH;
                    } else {
                        bestLen = curLen - 1;
                        depthRemaining = MAX_SEARCH_DEPTH >> 1;
                    }

                    // ---------------- hc_matchfinder_longest_match(in_next = inNext) ----------------
                    int bestMatch = inNext;
                    int curPos = inNext - base;
                    if (curPos == WINDOW_SIZE) {
                        slideWindow();
                        base += WINDOW_SIZE;
                        curPos = 0;
                        node3 = mf[hash3];
                        node4 = mf[MF_HASH4 + hash4];
                    }
                    final int cutoff = curPos - WINDOW_SIZE;
                    search:
                    {
                        if (maxLen < 5) break search;
                        final int curNode3 = node3;
                        int curNode4 = node4;
                        mf[hash3] = (short) curPos;
                        mf[MF_HASH4 + hash4] = (short) curPos;
                        mf[MF_NEXT + curPos] = (short) curNode4;

                        final int seq4 = (int) INT.get(in, inNext);
                        final int nextSeq = (int) INT.get(in, inNext + 1);
                        hash3 = ((nextSeq & 0xFFFFFF) * HASH_MULT) >>> (32 - HASH3_ORDER);
                        hash4 = (nextSeq * HASH_MULT) >>> (32 - HASH4_ORDER);
                        node3 = mf[hash3];
                        node4 = mf[MF_HASH4 + hash4];

                        int matchPos;
                        if (bestLen < 4) {
                            if (curNode3 <= cutoff) break search;
                            if (bestLen < 3) {
                                matchPos = base + curNode3;
                                if ((((int) INT.get(in, matchPos) ^ seq4) & 0xFFFFFF) == 0) {
                                    bestLen = 3;
                                    bestMatch = matchPos;
                                }
                            }
                            if (curNode4 <= cutoff) break search;
                            {
                                final long r = walk(in, mf, curNode4, base, 0, seq4, seq4, cutoff, depthRemaining);
                                if (r < 0) break search;
                                curNode4 = (int) r;
                                depthRemaining = (int) (r >>> 32);
                                matchPos = base + curNode4;
                            }
                            bestMatch = matchPos;
                            bestLen = lzExtend(in, inNext, bestMatch, 4, maxLen);
                            if (bestLen >= niceLen) break search;
                            curNode4 = mf[MF_NEXT + (curNode4 & (WINDOW_SIZE - 1))];
                            if (curNode4 <= cutoff || --depthRemaining == 0) break search;
                        } else {
                            if (curNode4 <= cutoff || bestLen >= niceLen) break search;
                        }
                        for (;;) {
                            {
                                final long r = walk(in, mf, curNode4, base, bestLen - 3,
                                        (int) INT.get(in, inNext + bestLen - 3), seq4, cutoff, depthRemaining);
                                if (r < 0) break search;
                                curNode4 = (int) r;
                                depthRemaining = (int) (r >>> 32);
                                matchPos = base + curNode4;
                            }
                            int len = lzExtend(in, inNext, matchPos, 4, maxLen);
                            if (len > bestLen) {
                                bestLen = len;
                                bestMatch = matchPos;
                                if (bestLen >= niceLen) break search;
                            }
                            curNode4 = mf[MF_NEXT + (curNode4 & (WINDOW_SIZE - 1))];
                            if (curNode4 <= cutoff || --depthRemaining == 0) break search;
                        }
                    }
                    final int foundOffset = inNext - bestMatch;
                    // ---------------- end of longest_match ----------------

                    if (curLen == 0) {
                        if (bestLen < minLen || (bestLen == MIN_MATCH_LEN && foundOffset > 8192)) {
                            // no match: literal
                            final int lit = in[inNext++] & 0xFF;
                            stats[lit]++;
                            stats[OBS_NEW + (((lit >> 5) & 0x6) | (lit & 1))]++;
                            stats[NUM_NEW]++;
                            skip = 0;
                            break;
                        }
                        inNext++;
                        curLen = bestLen;
                        curOffset = foundOffset;
                    } else {
                        inNext++;
                        if (bestLen >= curLen
                                && 4 * (bestLen - curLen)
                                   + (Integer.numberOfLeadingZeros(foundOffset) - Integer.numberOfLeadingZeros(curOffset)) > 2) {
                            // better match at the next position: literal, then that match becomes current
                            final int lit = in[inNext - 2] & 0xFF;
                            stats[lit]++;
                            stats[OBS_NEW + (((lit >> 5) & 0x6) | (lit & 1))]++;
                            stats[NUM_NEW]++;
                            curLen = bestLen;
                            curOffset = foundOffset;
                        } else {
                            skip = curLen - 2;
                            break;
                        }
                    }
                    // have_cur_match
                    if (curLen >= niceLen) {
                        skip = curLen - 1;
                        break;
                    }
                }

                if (skip != 0) {
                    // deflate_choose_match(curLen, curOffset)
                    final int lengthSlot = LENGTH_SLOT[curLen];
                    final int n = (256 - curOffset) >>> 29;
                    final int offsetSlot = OFFSET_SLOT[(curOffset - 1) >>> n] + (n << 1);
                    stats[FIRST_LEN_SYM + lengthSlot]++;
                    stats[F_OFFSET + offsetSlot]++;
                    stats[OBS_NEW + NUM_LITERAL_OBSERVATION_TYPES + (curLen >= 9 ? 1 : 0)]++;
                    stats[NUM_NEW]++;
                    final int matchStart = inNext + skip - curLen;
                    seqs[seq++] = (((matchStart - litStart) | (curLen << SEQ_LENGTH_SHIFT)) & 0xFFFFFFFFL)
                            | ((long) curOffset << 32) | ((long) offsetSlot << 48);
                    litStart = matchStart + curLen;

                    // hc_matchfinder_skip_bytes(in_next = inNext, count = skip)
                    if (skip + 5 <= inEnd - inNext) {
                        int p = inNext;
                        int remaining = skip;
                        do {
                            int curPos = p - base;
                            if (curPos == WINDOW_SIZE) {
                                slideWindow();
                                base += WINDOW_SIZE;
                                curPos = 0;
                            }
                            final int run = Math.min(remaining, WINDOW_SIZE - curPos);
                            final int h = insertRun(in, mf, p, curPos, run, hash3, hash4);
                            hash3 = h >>> 16;
                            hash4 = h & 0xFFFF;
                            p += run;
                            remaining -= run;
                        } while (remaining != 0);
                        node4 = mf[MF_HASH4 + hash4];
                        node3 = mf[hash3];
                    }
                    inNext += skip;
                }

                more = inNext < inMaxBlockEnd && seq < SEQ_STORE_LENGTH;
                if (more && stats[NUM_NEW] >= NUM_OBSERVATIONS_PER_BLOCK_CHECK
                        && inNext - inBlockBegin >= MIN_BLOCK_LENGTH
                        && inEnd - inNext >= MIN_BLOCK_LENGTH) {
                    more = !doEndBlockCheck(inNext - inBlockBegin);
                }
            } while (more);

            seqs[seq] = inNext - litStart;
            stats[END_OF_BLOCK]++;
            makeHuffmanCodes(stats, lens, cwLitlen, cwOffset);
            flushBlock(in, inBlockBegin, inNext - inBlockBegin, inNext == inEnd);
        } while (inNext != inEnd && !overflow);
    }

    // ------------------------------------------------------------------------------------------
    // Huffman code construction (deflate_make_huffman_code)
    // ------------------------------------------------------------------------------------------

    private static void heapifySubtree(int[] a, int base, int length, int subtreeIdx) {
        // 1-based indices: element i lives at a[base + i - 1]
        int v = a[base + subtreeIdx - 1];
        int parentIdx = subtreeIdx;
        int childIdx;
        while ((childIdx = parentIdx * 2) <= length) {
            if (childIdx < length && a[base + childIdx] > a[base + childIdx - 1]) childIdx++;
            if (v >= a[base + childIdx - 1]) break;
            a[base + parentIdx - 1] = a[base + childIdx - 1];
            parentIdx = childIdx;
        }
        a[base + parentIdx - 1] = v;
    }

    private static void heapSort(int[] a, int base, int length) {
        for (int i = length / 2; i >= 1; i--) heapifySubtree(a, base, length, i);
        while (length >= 2) {
            int tmp = a[base + length - 1];
            a[base + length - 1] = a[base];
            a[base] = tmp;
            length--;
            heapifySubtree(a, base, length, 1);
        }
    }

    private int sortSymbols(int numSyms, int[] freqs, int freqsOff, byte[] lens, int lensOff, int[] symout) {
        final int[] counters = this.counters;
        final int numCounters = numSyms;
        Arrays.fill(counters, 0, numCounters, 0);
        for (int sym = 0; sym < numSyms; sym++) counters[Math.min(freqs[freqsOff + sym], numCounters - 1)]++;
        int numUsedSyms = 0;
        for (int i = 1; i < numCounters; i++) {
            int count = counters[i];
            counters[i] = numUsedSyms;
            numUsedSyms += count;
        }
        for (int sym = 0; sym < numSyms; sym++) {
            int freq = freqs[freqsOff + sym];
            if (freq != 0) symout[counters[Math.min(freq, numCounters - 1)]++] = sym | (freq << NUM_SYMBOL_BITS);
            else lens[lensOff + sym] = 0;
        }
        heapSort(symout, counters[numCounters - 2], counters[numCounters - 1] - counters[numCounters - 2]);
        return numUsedSyms;
    }

    private static void buildTree(int[] a, int symCount) {
        final int lastIdx = symCount - 1;
        int i = 0, b = 0, e = 0;
        do {
            int newFreq;
            if (i + 1 <= lastIdx && (b == e || (a[i + 1] & FREQ_MASK) <= (a[b] & FREQ_MASK))) {
                newFreq = (a[i] & FREQ_MASK) + (a[i + 1] & FREQ_MASK);
                i += 2;
            } else if (b + 2 <= e && (i > lastIdx || (a[b + 1] & FREQ_MASK) < (a[i] & FREQ_MASK))) {
                newFreq = (a[b] & FREQ_MASK) + (a[b + 1] & FREQ_MASK);
                a[b] = (e << NUM_SYMBOL_BITS) | (a[b] & SYMBOL_MASK);
                a[b + 1] = (e << NUM_SYMBOL_BITS) | (a[b + 1] & SYMBOL_MASK);
                b += 2;
            } else {
                newFreq = (a[i] & FREQ_MASK) + (a[b] & FREQ_MASK);
                a[b] = (e << NUM_SYMBOL_BITS) | (a[b] & SYMBOL_MASK);
                i++;
                b++;
            }
            a[e] = newFreq | (a[e] & SYMBOL_MASK);
        } while (++e < lastIdx);
    }

    private static void computeLengthCounts(int[] a, int rootIdx, int[] lenCounts, int maxCodewordLen) {
        for (int len = 0; len <= maxCodewordLen; len++) lenCounts[len] = 0;
        lenCounts[1] = 2;
        a[rootIdx] &= SYMBOL_MASK;
        for (int node = rootIdx - 1; node >= 0; node--) {
            int parent = a[node] >>> NUM_SYMBOL_BITS;
            int parentDepth = a[parent] >>> NUM_SYMBOL_BITS;
            int depth = parentDepth + 1;
            a[node] = (a[node] & SYMBOL_MASK) | (depth << NUM_SYMBOL_BITS);
            if (depth >= maxCodewordLen) {
                depth = maxCodewordLen;
                do {
                    depth--;
                } while (lenCounts[depth] == 0);
            }
            lenCounts[depth]--;
            lenCounts[depth + 1] += 2;
        }
    }

    private void genCodewords(int[] a, byte[] lens, int lensOff, int[] lenCounts, int maxCodewordLen, int numSyms) {
        final int[] nextCodewords = this.nextCodewords;
        for (int i = 0, len = maxCodewordLen; len >= 1; len--) {
            int count = lenCounts[len];
            while (count-- != 0) lens[lensOff + (a[i++] & SYMBOL_MASK)] = (byte) len;
        }
        nextCodewords[0] = 0;
        nextCodewords[1] = 0;
        for (int len = 2; len <= maxCodewordLen; len++)
            nextCodewords[len] = (nextCodewords[len - 1] + lenCounts[len - 1]) << 1;
        for (int sym = 0; sym < numSyms; sym++) {
            int len = lens[lensOff + sym];
            a[sym] = Integer.reverse(nextCodewords[len]++) >>> ((32 - len) & 31);
        }
    }

    private void makeHuffmanCode(int numSyms, int maxCodewordLen, int[] freqs, int freqsOff, byte[] lens, int lensOff,
                                 int[] codewords) {
        final int[] a = codewords;
        int numUsedSyms = sortSymbols(numSyms, freqs, freqsOff, lens, lensOff, a);
        if (numUsedSyms < 2) {
            int sym = numUsedSyms != 0 ? (a[0] & SYMBOL_MASK) : 0;
            int nonzeroIdx = sym != 0 ? sym : 1;
            codewords[0] = 0;
            lens[lensOff] = 1;
            codewords[nonzeroIdx] = 1;
            lens[lensOff + nonzeroIdx] = 1;
            return;
        }
        buildTree(a, numUsedSyms);
        computeLengthCounts(a, numUsedSyms - 2, lenCounts, maxCodewordLen);
        genCodewords(a, lens, lensOff, lenCounts, maxCodewordLen, numSyms);
    }

    private void makeHuffmanCodes(int[] freqs, byte[] lens, int[] cwLitlen, int[] cwOffset) {
        makeHuffmanCode(NUM_LITLEN_SYMS, MAX_LITLEN_CODEWORD_LEN, freqs, 0, lens, 0, cwLitlen);
        makeHuffmanCode(NUM_OFFSET_SYMS, MAX_OFFSET_CODEWORD_LEN, freqs, F_OFFSET, lens, NUM_LITLEN_SYMS, cwOffset);
    }

    private void initStaticCodes() {
        int i;
        for (i = 0; i < 144; i++) stats[i] = 1 << (9 - 8);
        for (; i < 256; i++) stats[i] = 1 << (9 - 9);
        for (; i < 280; i++) stats[i] = 1 << (9 - 7);
        for (; i < 288; i++) stats[i] = 1 << (9 - 8);
        for (i = 0; i < 32; i++) stats[F_OFFSET + i] = 1 << (5 - 5);
        makeHuffmanCodes(stats, staticLens, staticCwLitlen, staticCwOffset);
    }

    // ------------------------------------------------------------------------------------------
    // Block output (deflate_flush_block)
    // ------------------------------------------------------------------------------------------

    private int computePrecodeItems(byte[] lens, int numLens) {
        final int[] precodeFreqs = preFreqs, items = preItems;
        Arrays.fill(precodeFreqs, 0);
        int n = 0;
        int runStart = 0;
        do {
            int len = lens[runStart];
            int runEnd = runStart;
            do {
                runEnd++;
            } while (runEnd != numLens && len == lens[runEnd]);
            if (len == 0) {
                while (runEnd - runStart >= 11) {
                    int extraBits = Math.min(runEnd - runStart - 11, 0x7F);
                    precodeFreqs[18]++;
                    items[n++] = 18 | (extraBits << 5);
                    runStart += 11 + extraBits;
                }
                if (runEnd - runStart >= 3) {
                    int extraBits = Math.min(runEnd - runStart - 3, 0x7);
                    precodeFreqs[17]++;
                    items[n++] = 17 | (extraBits << 5);
                    runStart += 3 + extraBits;
                }
            } else {
                if (runEnd - runStart >= 4) {
                    precodeFreqs[len]++;
                    items[n++] = len;
                    runStart++;
                    do {
                        int extraBits = Math.min(runEnd - runStart - 3, 0x3);
                        precodeFreqs[16]++;
                        items[n++] = 16 | (extraBits << 5);
                        runStart += 3 + extraBits;
                    } while (runEnd - runStart >= 3);
                }
            }
            while (runStart != runEnd) {
                precodeFreqs[len]++;
                items[n++] = len;
                runStart++;
            }
        } while (runStart != numLens);
        return n;
    }

    private void precomputeHuffmanHeader() {
        final byte[] lens = this.lens;
        int nl, no;
        for (nl = NUM_LITLEN_SYMS; nl > 257; nl--) if (lens[nl - 1] != 0) break;
        for (no = NUM_OFFSET_SYMS; no > 1; no--) if (lens[NUM_LITLEN_SYMS + no - 1] != 0) break;
        numLitlenSyms = nl;
        numOffsetSyms = no;
        if (nl != NUM_LITLEN_SYMS) System.arraycopy(lens, NUM_LITLEN_SYMS, lens, nl, no);
        numPreItems = computePrecodeItems(lens, nl + no);
        makeHuffmanCode(NUM_PRECODE_SYMS, MAX_PRE_CODEWORD_LEN, preFreqs, 0, preLens, 0, preCodewords);
        int ne;
        for (ne = NUM_PRECODE_SYMS; ne > 4; ne--) if (preLens[PRECODE_LENS_PERMUTATION[ne - 1]] != 0) break;
        numExplicitLens = ne;
        if (nl != NUM_LITLEN_SYMS) System.arraycopy(lens, nl, lens, NUM_LITLEN_SYMS, no);
    }

    private void computeFullLenCodewords(int[] cwLitlen, byte[] lens) {
        final int[] lcw = lengthCodewords;
        final byte[] ll = lengthLens;
        for (int len = MIN_MATCH_LEN; len <= MAX_MATCH_LEN; len++) {
            int slot = LENGTH_SLOT[len];
            int litlenSym = FIRST_LEN_SYM + slot;
            int extraBits = len - LENGTH_SLOT_BASE[slot];
            lcw[len] = cwLitlen[litlenSym] | (extraBits << lens[litlenSym]);
            ll[len] = (byte) (lens[litlenSym] + EXTRA_LENGTH_BITS[slot]);
        }
    }

    private void flushBlock(byte[] in, int blockBegin, int blockLength, boolean isFinalBlock) {
        int inNext = blockBegin;
        final int inEnd = blockBegin + blockLength;
        final byte[] out = this.out;
        long bitbuf = this.bitbuf;
        int bitcount = this.bitcount;
        int outNext = this.outNext;
        final int outFastEnd = outEnd - Math.min(7, outEnd - outNext);
        final int[] freqLitlen = this.stats;
        final byte[] dynLens = this.lens;
        int dynamicCost = 3, staticCost = 3, uncompressedCost = 3;

        precomputeHuffmanHeader();

        dynamicCost += 5 + 5 + 4 + 3 * numExplicitLens;
        for (int sym = 0; sym < NUM_PRECODE_SYMS; sym++)
            dynamicCost += preFreqs[sym] * (EXTRA_PRECODE_BITS[sym] + preLens[sym]);
        int sym;
        for (sym = 0; sym < 144; sym++) {
            dynamicCost += freqLitlen[sym] * dynLens[sym];
            staticCost += freqLitlen[sym] * 8;
        }
        for (; sym < 256; sym++) {
            dynamicCost += freqLitlen[sym] * dynLens[sym];
            staticCost += freqLitlen[sym] * 9;
        }
        dynamicCost += dynLens[END_OF_BLOCK];
        staticCost += 7;
        for (sym = FIRST_LEN_SYM; sym < FIRST_LEN_SYM + EXTRA_LENGTH_BITS.length; sym++) {
            int extra = EXTRA_LENGTH_BITS[sym - FIRST_LEN_SYM];
            dynamicCost += freqLitlen[sym] * (extra + dynLens[sym]);
            staticCost += freqLitlen[sym] * (extra + staticLens[sym]);
        }
        for (sym = 0; sym < EXTRA_OFFSET_BITS.length; sym++) {
            int extra = EXTRA_OFFSET_BITS[sym];
            dynamicCost += freqLitlen[F_OFFSET + sym] * (extra + dynLens[NUM_LITLEN_SYMS + sym]);
            staticCost += freqLitlen[F_OFFSET + sym] * (extra + 5);
        }
        uncompressedCost += (-(bitcount + 3) & 7) + 32 + 40 * ((blockLength + 65534) / 65535 - 1) + 8 * blockLength;

        final int bestCost = Math.min(dynamicCost, Math.min(staticCost, uncompressedCost));
        if ((bitcount + bestCost + 7) / 8 > outEnd - outNext) {
            overflow = true;
            return;
        }

        if (bestCost == uncompressedCost) {
            do {
                int bfinal = 0, len = 65535;
                if (inEnd - inNext <= 65535) {
                    bfinal = isFinalBlock ? 1 : 0;
                    len = inEnd - inNext;
                }
                out[outNext++] = (byte) ((bfinal << bitcount) | bitbuf);
                if (bitcount > 5) out[outNext++] = 0;
                bitbuf = 0;
                bitcount = 0;
                out[outNext++] = (byte) len;
                out[outNext++] = (byte) (len >>> 8);
                out[outNext++] = (byte) ~len;
                out[outNext++] = (byte) (~len >>> 8);
                System.arraycopy(in, inNext, out, outNext, len);
                outNext += len;
                inNext += len;
            } while (inNext != inEnd);
            this.bitbuf = bitbuf;
            this.bitcount = bitcount;
            this.outNext = outNext;
            return;
        }

        final int[] cwLit, cwOff;
        final byte[] cl;
        if (bestCost == staticCost) {
            cwLit = staticCwLitlen;
            cwOff = staticCwOffset;
            cl = staticLens;
            bitbuf |= (long) (isFinalBlock ? 1 : 0) << bitcount;
            bitcount += 1;
            bitbuf |= 1L << bitcount;
            bitcount += 2;
            while (bitcount >= 8) {
                out[outNext++] = (byte) bitbuf;
                bitcount -= 8;
                bitbuf >>>= 8;
            }
        } else {
            cwLit = this.cwLitlen;
            cwOff = this.cwOffset;
            cl = dynLens;
            final int numExplicitLens = this.numExplicitLens;
            final int numPrecodeItems = this.numPreItems;
            final int[] preCodewords = this.preCodewords, preItems = this.preItems;
            final byte[] preLens = this.preLens;
            bitbuf |= (long) (isFinalBlock ? 1 : 0) << bitcount;
            bitcount += 1;
            bitbuf |= 2L << bitcount;
            bitcount += 2;
            bitbuf |= (long) (numLitlenSyms - 257) << bitcount;
            bitcount += 5;
            bitbuf |= (long) (numOffsetSyms - 1) << bitcount;
            bitcount += 5;
            bitbuf |= (long) (numExplicitLens - 4) << bitcount;
            bitcount += 4;
            bitbuf |= (long) preLens[PRECODE_LENS_PERMUTATION[0]] << bitcount;
            bitcount += 3;
            // FLUSH_BITS
            if (outNext < outFastEnd) {
                LONG.set(out, outNext, bitbuf);
                bitbuf >>>= bitcount & ~7;
                outNext += bitcount >>> 3;
                bitcount &= 7;
            } else {
                while (bitcount >= 8) {
                    out[outNext++] = (byte) bitbuf;
                    bitcount -= 8;
                    bitbuf >>>= 8;
                }
            }
            int i = 1;
            do {
                bitbuf |= (long) preLens[PRECODE_LENS_PERMUTATION[i]] << bitcount;
                bitcount += 3;
            } while (++i < numExplicitLens);
            if (outNext < outFastEnd) {
                LONG.set(out, outNext, bitbuf);
                bitbuf >>>= bitcount & ~7;
                outNext += bitcount >>> 3;
                bitcount &= 7;
            } else {
                while (bitcount >= 8) {
                    out[outNext++] = (byte) bitbuf;
                    bitcount -= 8;
                    bitbuf >>>= 8;
                }
            }
            i = 0;
            do {
                int item = preItems[i];
                int ps = item & 0x1F;
                bitbuf |= (long) preCodewords[ps] << bitcount;
                bitcount += preLens[ps];
                bitbuf |= (long) (item >>> 5) << bitcount;
                bitcount += EXTRA_PRECODE_BITS[ps];
                if (outNext < outFastEnd) {
                    LONG.set(out, outNext, bitbuf);
                    bitbuf >>>= bitcount & ~7;
                    outNext += bitcount >>> 3;
                    bitcount &= 7;
                } else {
                    while (bitcount >= 8) {
                        out[outNext++] = (byte) bitbuf;
                        bitcount -= 8;
                        bitbuf >>>= 8;
                    }
                }
            } while (++i < numPrecodeItems);
        }

        computeFullLenCodewords(cwLit, cl);

        final int[] lengthCodewords = this.lengthCodewords;
        final byte[] lengthLens = this.lengthLens;
        final long[] seqs = this.seqs;
        for (int s = 0; ; s++) {
            final long sq = seqs[s];
            final int ll = (int) sq;
            int litrunlen = ll & SEQ_LITRUNLEN_MASK;
            int length = ll >>> SEQ_LENGTH_SHIFT;
            for (; litrunlen >= 4; litrunlen -= 4) {
                int lit = in[inNext] & 0xFF;
                bitbuf |= (long) cwLit[lit] << bitcount;
                bitcount += cl[lit];
                lit = in[inNext + 1] & 0xFF;
                bitbuf |= (long) cwLit[lit] << bitcount;
                bitcount += cl[lit];
                lit = in[inNext + 2] & 0xFF;
                bitbuf |= (long) cwLit[lit] << bitcount;
                bitcount += cl[lit];
                lit = in[inNext + 3] & 0xFF;
                bitbuf |= (long) cwLit[lit] << bitcount;
                bitcount += cl[lit];
                inNext += 4;
                if (outNext < outFastEnd) {
                    LONG.set(out, outNext, bitbuf);
                    bitbuf >>>= bitcount & ~7;
                    outNext += bitcount >>> 3;
                    bitcount &= 7;
                } else {
                    while (bitcount >= 8) {
                        out[outNext++] = (byte) bitbuf;
                        bitcount -= 8;
                        bitbuf >>>= 8;
                    }
                }
            }
            if (litrunlen != 0) {
                do {
                    int lit = in[inNext++] & 0xFF;
                    bitbuf |= (long) cwLit[lit] << bitcount;
                    bitcount += cl[lit];
                } while (--litrunlen != 0);
                if (outNext < outFastEnd) {
                    LONG.set(out, outNext, bitbuf);
                    bitbuf >>>= bitcount & ~7;
                    outNext += bitcount >>> 3;
                    bitcount &= 7;
                } else {
                    while (bitcount >= 8) {
                        out[outNext++] = (byte) bitbuf;
                        bitcount -= 8;
                        bitbuf >>>= 8;
                    }
                }
            }
            if (length == 0) break;

            // WRITE_MATCH: length codeword + extra, offset codeword, extra offset bits (<= 47 bits)
            bitbuf |= (long) lengthCodewords[length] << bitcount;
            bitcount += lengthLens[length];
            final int offsetSlot = (int) (sq >>> 48);
            bitbuf |= (long) cwOff[offsetSlot] << bitcount;
            bitcount += cl[NUM_LITLEN_SYMS + offsetSlot];
            bitbuf |= (long) (((int) (sq >>> 32) & 0xFFFF) - OFFSET_SLOT_BASE[offsetSlot]) << bitcount;
            bitcount += EXTRA_OFFSET_BITS[offsetSlot];
            if (outNext < outFastEnd) {
                LONG.set(out, outNext, bitbuf);
                bitbuf >>>= bitcount & ~7;
                outNext += bitcount >>> 3;
                bitcount &= 7;
            } else {
                while (bitcount >= 8) {
                    out[outNext++] = (byte) bitbuf;
                    bitcount -= 8;
                    bitbuf >>>= 8;
                }
            }
            inNext += length;
        }

        bitbuf |= (long) cwLit[END_OF_BLOCK] << bitcount;
        bitcount += cl[END_OF_BLOCK];
        if (outNext < outFastEnd) {
            LONG.set(out, outNext, bitbuf);
            bitbuf >>>= bitcount & ~7;
            outNext += bitcount >>> 3;
            bitcount &= 7;
        } else {
            while (bitcount >= 8) {
                out[outNext++] = (byte) bitbuf;
                bitcount -= 8;
                bitbuf >>>= 8;
            }
        }
        this.bitbuf = bitbuf;
        this.bitcount = bitcount;
        this.outNext = outNext;
    }
}
