package com.chunking.engine.scheduler;

import java.util.concurrent.atomic.AtomicInteger;

// Re-entrant per-thread guard for PersistentEntitySectionManager.updateChunkStatus so
// EntitySection.getEntities() snapshots its backing list only during chunk status transitions,
// preventing ConcurrentModificationException when modded entities mutate sections during
// stopTracking/stopTicking/startTracking/startTicking callbacks.
public final class EntitySectionGuard {
    private static final AtomicInteger ACTIVE_COUNT = new AtomicInteger();
    private static final ThreadLocal<int[]> DEPTH = ThreadLocal.withInitial(() -> new int[1]);

    private EntitySectionGuard() {}

    public static void enter() {
        int[] d = DEPTH.get();
        if (d[0]++ == 0) {
            ACTIVE_COUNT.incrementAndGet();
        }
    }

    public static void exit() {
        int[] d = DEPTH.get();
        if (d[0] > 0 && --d[0] == 0) {
            ACTIVE_COUNT.decrementAndGet();
        }
    }

    // Fast path: single atomic read (~1 ns) outside updateChunkStatus, zero ThreadLocal lookup.
    public static boolean isActive() {
        return ACTIVE_COUNT.get() > 0 && DEPTH.get()[0] > 0;
    }
}
