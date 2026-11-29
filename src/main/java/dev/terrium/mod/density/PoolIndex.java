package dev.terrium.mod.density;

import java.util.Arrays;
import java.util.function.Predicate;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.jspecify.annotations.Nullable;

/**
 * The free list of a {@code DensityBufferPool}, kept as one LIFO stack per capacity with the
 * capacities sorted ascending. Vanilla's list is the stacks interleaved in release order:
 * {@code release} appends and {@code remove}/{@code removeIf} keep the order, so within one
 * capacity "the highest index" is the top of that capacity's stack. Owned by one pool, which one
 * thread holds at a time (RandomState hands pools over under its lock).
 */
public final class PoolIndex {
    private static final ScopedDensityBuffer[] NO_BUFFERS = new ScopedDensityBuffer[0];

    private int[] capacities = new int[4];
    private ScopedDensityBuffer[][] stacks = new ScopedDensityBuffer[4][];
    private int[] counts = new int[4];
    private int kinds;
    private int total;

    /**
     * {@code tryTakeBest(min, max)}: vanilla returns the highest-index buffer of capacity
     * {@code min} if any, else the highest-index buffer of the smallest capacity in
     * {@code (min, max]}; that is the top of the first non-empty stack with capacity in
     * {@code [min, max]}.
     */
    public @Nullable ScopedDensityBuffer take(final int minCapacity, final int maxCapacity) {
        final int[] capacities = this.capacities;
        final int[] counts = this.counts;
        for (int k = 0, n = this.kinds; k < n; k++) {
            int capacity = capacities[k];
            if (capacity > maxCapacity) {
                return null;
            }

            if (capacity >= minCapacity && counts[k] != 0) {
                int top = --counts[k];
                ScopedDensityBuffer[] stack = this.stacks[k];
                ScopedDensityBuffer buffer = stack[top];
                stack[top] = null;
                this.total--;
                return buffer;
            }
        }

        return null;
    }

    /** {@code release}: {@code buffers.add(buffer)}. */
    public void add(final ScopedDensityBuffer buffer) {
        final int capacity = buffer.capacity();
        int k = 0;
        final int n = this.kinds;
        while (k < n && this.capacities[k] < capacity) {
            k++;
        }

        if (k == n || this.capacities[k] != capacity) {
            this.insertKind(k, capacity);
        }

        ScopedDensityBuffer[] stack = this.stacks[k];
        int count = this.counts[k];
        if (count == stack.length) {
            stack = Arrays.copyOf(stack, Math.max(4, count * 2));
            this.stacks[k] = stack;
        }

        stack[count] = buffer;
        this.counts[k] = count + 1;
        this.total++;
    }

    private void insertKind(final int k, final int capacity) {
        final int n = this.kinds;
        if (n == this.capacities.length) {
            this.capacities = Arrays.copyOf(this.capacities, n * 2);
            this.stacks = Arrays.copyOf(this.stacks, n * 2);
            this.counts = Arrays.copyOf(this.counts, n * 2);
        }

        System.arraycopy(this.capacities, k, this.capacities, k + 1, n - k);
        System.arraycopy(this.stacks, k, this.stacks, k + 1, n - k);
        System.arraycopy(this.counts, k, this.counts, k + 1, n - k);
        this.capacities[k] = capacity;
        this.stacks[k] = NO_BUFFERS;
        this.counts[k] = 0;
        this.kinds = n + 1;
    }

    /**
     * {@code buffers.removeIf(filter)}: the filter (vanilla's, which ages each buffer) runs once
     * per buffer; the survivors keep their order within each capacity.
     */
    public boolean removeIf(final Predicate<? super ScopedDensityBuffer> filter) {
        boolean removed = false;
        for (int k = 0; k < this.kinds; k++) {
            ScopedDensityBuffer[] stack = this.stacks[k];
            int count = this.counts[k];
            int kept = 0;
            for (int i = 0; i < count; i++) {
                ScopedDensityBuffer buffer = stack[i];
                if (filter.test(buffer)) {
                    removed = true;
                } else {
                    stack[kept++] = buffer;
                }
            }

            Arrays.fill(stack, kept, count, null);
            this.counts[k] = kept;
            this.total -= count - kept;
        }

        return removed;
    }

    public int size() {
        return this.total;
    }

    public boolean isEmpty() {
        return this.total == 0;
    }

    public void clear() {
        for (int k = 0; k < this.kinds; k++) {
            Arrays.fill(this.stacks[k], 0, this.counts[k], null);
            this.counts[k] = 0;
        }

        this.total = 0;
    }
}
