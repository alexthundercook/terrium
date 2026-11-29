package dev.terrium.mod.climate;

import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;

/**
 * Per-thread reuse of the six climate buffers of the chunk biome resolver built inside
 * {@code ChunkGenerator.doCreateBiomes}.
 *
 * <p>That resolver is used only by the same call ({@code fillBiomesFromNoise}) and dropped when
 * it returns, so its buffers are free again at the scope's end. Inside a scope the first six
 * buffer requests (the first resolver's, made back to back in {@code createResolverForChunk})
 * get this thread's six buffers; every later request (a nested resolver, structure column
 * checks) and any request outside a scope gets a fresh buffer as vanilla does. Buffers are
 * resized to exactly the requested size and every element a resolver reads is written by the
 * climate {@code sampleVolume} first (it fills the whole volume), so stale contents are never
 * observed.
 */
public final class ResolverBuffers {
    private static final ThreadLocal<ResolverBuffers> LOCAL = ThreadLocal.withInitial(ResolverBuffers::new);

    private final Buffer[] buffers = new Buffer[6];
    private boolean scope;
    private int taken;

    private ResolverBuffers() {
    }

    public static void begin() {
        ResolverBuffers local = LOCAL.get();
        local.scope = true;
        local.taken = 0;
    }

    public static void end() {
        ResolverBuffers local = LOCAL.get();
        local.scope = false;
        local.taken = 0;
    }

    /** The next of this thread's buffers with {@code size()} == size, or null (allocate as vanilla). */
    public static DensityBuffer take(final int size) {
        ResolverBuffers local = LOCAL.get();
        Buffer[] buffers = local.buffers;
        if (!local.scope || local.taken == buffers.length) {
            return null;
        }

        int i = local.taken++;
        Buffer buffer = buffers[i];
        if (buffer == null || buffer.capacity() < size) {
            buffers[i] = buffer = new Buffer(size);
        }
        buffer.resize(size);
        return buffer;
    }

    private static final class Buffer extends DensityBuffer {
        Buffer(final int capacity) {
            super(capacity);
        }

        void resize(final int size) {
            this.size = size;
        }
    }
}
