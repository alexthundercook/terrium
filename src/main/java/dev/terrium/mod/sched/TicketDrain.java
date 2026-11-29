package dev.terrium.mod.sched;

import com.google.common.collect.MapMaker;
import java.util.concurrent.ConcurrentMap;

/**
 * The instance tag and the drain budget for the player-ticket throttler's
 * priority executor (the {@code dispatcher} of the {@code ThrottlingChunkTaskDispatcher}
 * that {@code DistanceManager} builds). Holds no executor and hands nothing
 * off: it only records which instances are tagged.
 */
public final class TicketDrain {
    /** Most messages one run of a tagged executor takes before it hands back to the pool. */
    public static final int MAX_TASKS = 128;

    /**
     * Tagged instances, weakly and by identity (Guava's weak keys compare by identity): a closed
     * level's throttler is collected with it, and a lookup is one hash probe.
     */
    private static final ConcurrentMap<Object, Boolean> EXECUTORS = new MapMaker().weakKeys().makeMap();

    /**
     * Moves after every tag (written after the map entry). An executor that found no tag at
     * version v needs no new lookup while the version is still v.
     */
    private static volatile int tagVersion;

    private TicketDrain() {
    }

    public static synchronized void tag(final Object executor) {
        if (EXECUTORS.putIfAbsent(executor, Boolean.TRUE) == null) {
            tagVersion++;
        }
    }

    public static boolean isTagged(final Object executor) {
        return EXECUTORS.containsKey(executor);
    }

    /** See {@link #tagVersion}. */
    public static int tagVersion() {
        return tagVersion;
    }
}
