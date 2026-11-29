package dev.terrium.mod.material;

import java.util.ArrayList;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;

/**
 * Per-thread reuse of the ore-vein prefill buffers inside one {@code buildSurface} call.
 *
 * <p>A buffer handed out inside a scope belongs to that scope's evaluator, which dies when
 * {@code buildSurface} returns: {@link #end} then frees every buffer the scope took. Outside a
 * scope (e.g. {@code topMaterial}) {@link #take} allocates as vanilla does. Contents are stale:
 * callers must write every element they read (the density prefill writes the whole volume; the
 * richness rows that are read are exactly the ones prefilled).
 *
 * <p>Scopes do not nest: {@code MaterialSystem.buildSurface} is only called from
 * {@code NoiseBasedChunkGenerator.buildSurface} (TERRAIN) and nothing it calls reaches that again.
 * So a scope still open at {@link #begin} is one whose {@code buildSurface} threw (or was
 * cancelled) before {@link #end}; its evaluator is gone, and {@link #begin} reclaims its buffers.
 */
public final class PrefillPool {
    private static final ThreadLocal<PrefillPool> POOL = ThreadLocal.withInitial(PrefillPool::new);

    private final ArrayList<Buffer> buffers = new ArrayList<>();
    private int inUse;
    private boolean open;

    private PrefillPool() {
    }

    public static void begin() {
        PrefillPool pool = POOL.get();
        pool.inUse = 0;
        pool.open = true;
    }

    public static void end() {
        PrefillPool pool = POOL.get();
        pool.inUse = 0;
        pool.open = false;
    }

    /** A buffer of {@code size()} == size (capacity at least size), contents unspecified. */
    public static DensityBuffer take(final int size) {
        PrefillPool pool = POOL.get();
        if (!pool.open) {
            return DensityBuffer.createUnpooled(size);
        }

        int i = pool.inUse++;
        if (i < pool.buffers.size()) {
            Buffer buffer = pool.buffers.get(i);
            if (buffer.capacity() >= size) {
                buffer.resize(size);
                return buffer;
            }

            Buffer grown = new Buffer(size);
            pool.buffers.set(i, grown);
            return grown;
        }

        Buffer created = new Buffer(size);
        pool.buffers.add(created);
        return created;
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
