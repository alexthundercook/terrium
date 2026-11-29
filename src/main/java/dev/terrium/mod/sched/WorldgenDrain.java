package dev.terrium.mod.sched;

import com.google.common.collect.MapMaker;
import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentMap;

/**
 * Instance tags and the per-thread drain session for ChunkMap's chunk-task
 * executors: the worldgen pair (the worldgen consecutive executor and the
 * worldgen dispatcher's priority executor) and the light pair (the light
 * consecutive executor, shared with the light engine, and the light
 * dispatcher's priority executor). Holds no executor and hands nothing off:
 * it only records which instances are tagged and, per worker thread, which
 * tagged executors that thread has claimed (status CAS already won) and will
 * run itself, on the same thread, once its current task returns.
 */
public final class WorldgenDrain {
    public static final int NONE = 0;
    public static final int WORLDGEN = 1;
    public static final int LIGHT = 2;

    /** Most tasks one thread runs across tagged executors before it hands back to the pool. */
    private static final int MAX_TASKS = 128;

    /**
     * Tagged instances, weakly and by identity (Guava's weak keys compare by identity): a closed
     * {@code ChunkMap}'s dispatchers and executors are collected with it, and a lookup is one hash
     * probe however many ChunkMaps were ever built.
     */
    private static final ConcurrentMap<Object, Integer> DISPATCHERS = new MapMaker().weakKeys().makeMap();
    private static final ConcurrentMap<Object, Integer> EXECUTORS = new MapMaker().weakKeys().makeMap();

    /**
     * Moves after every executor tag (written after the map entry). An executor that found no tag
     * at version v needs no new lookup while the version is still v.
     */
    private static volatile int executorTagVersion;

    private static final ThreadLocal<Session> SESSION = ThreadLocal.withInitial(Session::new);

    private WorldgenDrain() {
    }

    /**
     * One of ChunkMap's two dispatchers, tagged where ChunkMap builds it. A null dispatcher is no
     * dispatcher, nothing to tag.
     */
    public static void tagDispatcher(final Object dispatcher, final int kind) {
        if (dispatcher == null) {
            return;
        }
        DISPATCHERS.putIfAbsent(dispatcher, kind);
    }

    public static int dispatcherKind(final Object dispatcher) {
        Integer kind = DISPATCHERS.get(dispatcher);
        return kind != null ? kind : NONE;
    }

    /** One of a tagged dispatcher's own executors. */
    public static synchronized void tagExecutor(final Object executor, final int kind) {
        if (EXECUTORS.putIfAbsent(executor, kind) == null) {
            executorTagVersion++;
        }
    }

    public static int executorKind(final Object executor) {
        Integer kind = EXECUTORS.get(executor);
        return kind != null ? kind : NONE;
    }

    /** See {@link #executorTagVersion}. */
    public static int executorTagVersion() {
        return executorTagVersion;
    }

    public static Session enter() {
        Session s = SESSION.get();
        if (s.depth++ == 0) {
            s.tasksLeft = MAX_TASKS;
            s.exhausted = false;
        }
        return s;
    }

    /**
     * Called (after the status CAS has been won) instead of pushing a tagged
     * executor to the pool. True when this thread is inside a drain session
     * with budget left: the executor is queued here and run by this thread
     * when its current task returns.
     */
    public static boolean tryDefer(final Runnable claimed) {
        Session s = SESSION.get();
        if (s.depth == 0 || s.exhausted) {
            return false;
        }
        s.pending.add(claimed);
        return true;
    }

    public static final class Session {
        int depth;
        int tasksLeft;
        boolean exhausted;
        final ArrayDeque<Runnable> pending = new ArrayDeque<>();

        /** Counts one finished task; false once the session's budget is used up. */
        public boolean tick() {
            if (this.exhausted) {
                return false;
            }
            if (--this.tasksLeft <= 0) {
                this.exhausted = true;
                return false;
            }
            return true;
        }

        /** Runs, on this thread, every tagged executor this thread claimed. */
        public void runPending() {
            Runnable r;
            while ((r = this.pending.poll()) != null) {
                try {
                    r.run();
                } catch (Throwable t) {
                    // the rest were claimed by this thread too: run them before unwinding
                    this.runPending();
                    throw t;
                }
            }
        }

        public void exit() {
            this.depth--;
        }
    }
}
