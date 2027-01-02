package com.chunking.engine.base.core;

import java.util.concurrent.atomic.LongAdder;

public final class StageTimer {
    public enum Stage {
        STRUCTURE_STARTS,
        BIOMES,
        NOISE,
        SURFACE,
        CARVERS,
        FEATURES,
        LIGHT,
        HORIZON_SAMPLE,
        LOD_MESH,
        DISK_IO
    }

    // off until LiveStats enables it (saves nanoTime)
    public static volatile boolean PROFILING_ENABLED = false;

    private final LongAdder[] totalNanos = new LongAdder[Stage.values().length];
    private final LongAdder[] completedOps = new LongAdder[Stage.values().length];
    private final LongAdder activeRealWorldgenTasks = new LongAdder();

    public StageTimer() {
        for (int i = 0; i < totalNanos.length; i++) {
            totalNanos[i] = new LongAdder();
            completedOps[i] = new LongAdder();
        }
    }

    public static boolean isProfilingEnabled() {
        return PROFILING_ENABLED;
    }

    public static void setProfilingEnabled(boolean enabled) {
        PROFILING_ENABLED = enabled;
    }

    public void enterRealWorldgenTask() {
        activeRealWorldgenTasks.increment();
    }

    public void exitRealWorldgenTask() {
        activeRealWorldgenTasks.decrement();
    }

    public long activeRealWorldgenCount() {
        return Math.max(0L, activeRealWorldgenTasks.sum());
    }

    public boolean isWorldgenBackpressured(int workers) {
        return activeRealWorldgenCount() > Math.max(8L, workers * 2L);
    }

    public void record(Stage stage, long elapsedNanos) {
        int idx = stage.ordinal();
        totalNanos[idx].add(Math.max(0L, elapsedNanos));
        completedOps[idx].increment();
        if (PROFILING_ENABLED) {
            LiveStats.get().recordStageCompleted(stage);
        }
    }

    public double averageMillis(Stage stage) {
        int idx = stage.ordinal();
        long ops = completedOps[idx].sum();
        return ops <= 0L ? 0.0D : (totalNanos[idx].sum() / (double) ops) / 1_000_000.0D;
    }

    public long totalOps(Stage stage) {
        return completedOps[stage.ordinal()].sum();
    }

    public void reset() {
        for (int i = 0; i < totalNanos.length; i++) {
            totalNanos[i].reset();
            completedOps[i].reset();
        }
    }
}
