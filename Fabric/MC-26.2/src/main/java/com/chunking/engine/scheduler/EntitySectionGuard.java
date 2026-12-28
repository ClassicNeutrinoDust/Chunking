package com.chunking.engine.scheduler;

import java.util.concurrent.atomic.AtomicInteger;

// guard so getEntities snapshots only on status change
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

    // skip ThreadLocal when unused
    public static boolean isActive() {
        return ACTIVE_COUNT.get() > 0 && DEPTH.get()[0] > 0;
    }
}
