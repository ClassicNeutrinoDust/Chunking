package com.chunking.engine.scheduler;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.ChunkEngine;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.lang.management.ThreadMXBean;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

// tunes in-flight caps from frame, MSPT, and GC
public final class FrameGuard {
    public enum Level { CALM, MILD, SEVERE }

    private static final FrameGuard INSTANCE = new FrameGuard();

    public static FrameGuard get() { return INSTANCE; }

    private final CopyOnWriteArrayList<WeakReference<Runnable>> wakeupListeners = new CopyOnWriteArrayList<>();

    public void registerWakeupListener(Runnable listener) {
        if (listener != null) {
            this.wakeupListeners.add(new WeakReference<>(listener));
        }
    }

    public void unregisterWakeupListener(Runnable listener) {
        if (listener == null) {
            return;
        }
        this.wakeupListeners.removeIf(ref -> {
            Runnable r = ref.get();
            return r == null || r == listener;
        });
    }

    static final long INTERVAL_MS = 100L;
    static final float MIN_SEND_RATE = 6.0F;
    static final float LIVE_MIN_SEND_RATE = 24.0F;
    static final float MAX_LOCAL_SEND_RATE = 64.0F;
    static final float MAX_REMOTE_SEND_RATE = 48.0F;

    static final double TICK_MILD_MS = 35.0D;
    static final double TICK_SEVERE_MS = 44.0D;
    static final double TICK_CALM_EXIT_MS = 29.0D;
    static final double TICK_SEVERE_EXIT_MS = 37.0D;
    static final double SPIKE_MILD = 0.04D;
    static final double SPIKE_SEVERE = 0.12D;
    static final double GC_MILD = 0.06D;
    static final double GC_SEVERE = 0.20D;
    static final double ALLOC_MILD_MB_S =
            computeAllocMildThresholdMbPerSec(Runtime.getRuntime().maxMemory() / (1024L * 1024L));
    static final double ALLOC_SEVERE_MB_S = ALLOC_MILD_MB_S * 1.8D;

    private static final long FRAME_STALE_NS = 1_500_000_000L;
    private static final double WINDOW_MS = 10_000.0D;
    static final double HEAP_HEADROOM_MILD = 0.28D;
    static final double HEAP_HEADROOM_SEVERE = 0.18D;
    // ZGC/Shenandoah sit near 80% old-gen normally
    static final double CONCURRENT_GC_HEAP_HEADROOM_MILD = 0.16D;
    static final double CONCURRENT_GC_HEAP_HEADROOM_SEVERE = 0.10D;
    static final double CONCURRENT_GC_ALLOC_MULTIPLIER = 2.25D;
    static final boolean CONCURRENT_LOW_PAUSE_GC = detectConcurrentLowPauseGc();
    private static final int INITIAL_CALM_STREAK_TARGET = 35;
    private static final long INITIAL_LOAD_MIN_NS = 3_000_000_000L;
    private static final long INITIAL_LOAD_MAX_NS = 9_000_000_000L;
    private static final com.sun.management.ThreadMXBean THREAD_ALLOC_BEAN = resolveThreadAllocBean();
    private static final MemoryPoolMXBean OLD_GEN_POOL = resolveOldGenPool();

    private static boolean detectConcurrentLowPauseGc() {
        try {
            for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
                String name = bean.getName().toLowerCase(Locale.ROOT);
                if (name.contains("zgc") || name.contains("shenandoah")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static double effectiveHeapHeadroomMild() {
        return CONCURRENT_LOW_PAUSE_GC ? CONCURRENT_GC_HEAP_HEADROOM_MILD : HEAP_HEADROOM_MILD;
    }

    public static double effectiveHeapHeadroomSevere() {
        return CONCURRENT_LOW_PAUSE_GC ? CONCURRENT_GC_HEAP_HEADROOM_SEVERE : HEAP_HEADROOM_SEVERE;
    }

    public static double effectiveAllocMildMbPerSec() {
        return CONCURRENT_LOW_PAUSE_GC ? ALLOC_MILD_MB_S * CONCURRENT_GC_ALLOC_MULTIPLIER : ALLOC_MILD_MB_S;
    }

    public static double effectiveAllocSevereMbPerSec() {
        return CONCURRENT_LOW_PAUSE_GC ? ALLOC_SEVERE_MB_S * CONCURRENT_GC_ALLOC_MULTIPLIER : ALLOC_SEVERE_MB_S;
    }

    private static MemoryPoolMXBean resolveOldGenPool() {
        try {
            for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
                if (pool.getType() != MemoryType.HEAP) {
                    continue;
                }
                String name = pool.getName().toLowerCase(Locale.ROOT);
                if (name.contains("old") || name.contains("tenured") || name.contains("shenandoah")) {
                    return pool;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static long currentThreadAllocatedBytes() {
        if (THREAD_ALLOC_BEAN == null) {
            return -1L;
        }
        try {
            return THREAD_ALLOC_BEAN.getCurrentThreadAllocatedBytes();
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static com.sun.management.ThreadMXBean resolveThreadAllocBean() {
        try {
            ThreadMXBean bean = ManagementFactory.getThreadMXBean();
            if (bean instanceof com.sun.management.ThreadMXBean sunBean
                    && sunBean.isThreadAllocatedMemorySupported()) {
                if (!sunBean.isThreadAllocatedMemoryEnabled()) {
                    try {
                        sunBean.setThreadAllocatedMemoryEnabled(true);
                    } catch (Throwable ignored) {
                    }
                }
                if (sunBean.isThreadAllocatedMemoryEnabled()) {
                    return sunBean;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static double computeAllocMildThresholdMbPerSec(long maxHeapMb) {
        long heapMb = Math.max(1024L, maxHeapMb);
        return Math.max(256.0D, Math.min(1024.0D, heapMb * 0.09D));
    }

    private volatile long lastFrameNs;
    private volatile long lastAnyFrameNs;
    private volatile long renderedFrameCount;
    private volatile double lastFrameDtMs = 16.7D;
    private volatile int initialWorldLoadFrames;
    private volatile boolean initialLoadPending;
    private volatile long initialLoadStartNs;
    private volatile long initialLoadFirstFrameNs;
    private volatile long unfocusedInitialSinceNs;
    private volatile long initialWorldLoadMinUntilNs;
    private volatile long initialWorldLoadUntilNs;
    private volatile int initialCalmStreak;
    private volatile int hitchCooldownFrames;
    private volatile long hitchCooldownUntilNs;
    private volatile double frameEwmaMs = 16.7D;
    private volatile double baselineMs = 16.7D;
    private volatile double spikeRate;
    private volatile int frameResetGen;
    private int observedFrameResetGen;
    private double windowAccumMs;
    private double windowMinMs = Double.POSITIVE_INFINITY;
    private double prevWindowMinMs = Double.POSITIVE_INFINITY;
    private int warmupFrames;

    private volatile double serverTickMs;
    private volatile double serverTickEwmaMs;
    private volatile double serverTickPeakMs;
    private volatile int serverHitchTicks;
    private int lastBrakedServerTick = -1;
    private volatile int clientWorldSections = 24;
    private volatile boolean clientRenderPipelineBusy;
    private volatile float clientRenderLoad;
    private volatile int clientPacketQueueSize;
    private volatile int clientLightQueueSize;

    private volatile float sendRate = MAX_LOCAL_SEND_RATE;
    private volatile Level effective = Level.CALM;
    private volatile int targetWorkers;
    private final AtomicInteger clientElasticCap = new AtomicInteger();
    private volatile double heapFreeHeadroom = 1.0D;
    private final LongAdder workerAllocBytesAdder = new LongAdder();
    private long lastClientAllocWallNs;

    // guarded by controlLock unless volatile
    private int maxWorkers;
    private float minSendRateFloor = MIN_SEND_RATE;
    private volatile int calmIntervals;
    private int mildIntervals;
    private long lastGcPauseMs;
    private volatile long lastGcWallNs;
    private volatile long lastGcSpikeHoldUntilNs;
    private volatile double lastGcFraction;
    private volatile double allocRateMbPerSec;
    private volatile double allocEwmaMbPerSec;
    private long[] lastAllocThreadIds;
    private long lastAllocTotalBytes = -1L;
    private long lastAllocWallNs;
    private volatile boolean integratedGpu;
    private volatile boolean running;
    private volatile boolean testCapOverride;
    private ScheduledExecutorService executor;
    private Consumer<String> log;
    private long lastLogNs;
    private volatile GarbageCollectorMXBean[] gcBeans = new GarbageCollectorMXBean[0];
    private final Object controlLock = new Object();

    private FrameGuard() {}


    public void onFrame() {
        onFrame(System.nanoTime());
    }

    // reuse timestamp to skip nanoTime()
    public void onFrame(long nowNs) {
        long prev = this.lastFrameNs;
        this.lastFrameNs = nowNs;
        this.lastAnyFrameNs = nowNs;
        this.renderedFrameCount++;
        if (this.initialLoadPending && this.initialLoadFirstFrameNs == 0L) {
            this.initialLoadFirstFrameNs = nowNs;
            this.unfocusedInitialSinceNs = 0L;
            this.initialWorldLoadMinUntilNs = nowNs + INITIAL_LOAD_MIN_NS;
            this.initialWorldLoadUntilNs = nowNs + INITIAL_LOAD_MAX_NS;
            this.initialCalmStreak = 0;
        }
        if (prev == 0L) {
            return;
        }
        double dtMs = (nowNs - prev) / 1_000_000.0D;
        if (dtMs <= 0.0D) {
            return;
        }
        recordFrameMs(dtMs, nowNs);
    }

    // test hook
    void recordFrameMs(double dtMs) {
        recordFrameMs(dtMs, System.nanoTime());
    }

    private void recordFrameMs(double dtMs, long nowNs) {
        int gen = this.frameResetGen;
        if (gen != this.observedFrameResetGen) {
            this.observedFrameResetGen = gen;
            this.windowAccumMs = 0.0D;
            this.windowMinMs = Double.POSITIVE_INFINITY;
            this.prevWindowMinMs = Double.POSITIVE_INFINITY;
            this.warmupFrames = 0;
        }
        this.lastFrameDtMs = dtMs;
        double clamped = Math.min(dtMs, 250.0D);
        double ewma = this.frameEwmaMs + 0.15D * (clamped - this.frameEwmaMs);
        this.frameEwmaMs = ewma;
        if (this.initialWorldLoadFrames > 0) {
            this.initialWorldLoadFrames--;
        }
        if (this.initialLoadPending && this.initialLoadFirstFrameNs == 0L) {
            this.initialLoadFirstFrameNs = nowNs;
            this.unfocusedInitialSinceNs = 0L;
            this.initialWorldLoadMinUntilNs = nowNs + INITIAL_LOAD_MIN_NS;
            this.initialWorldLoadUntilNs = nowNs + INITIAL_LOAD_MAX_NS;
            this.initialCalmStreak = 0;
        }

        double baseFloor = ModConfig.CLIENT_FPS_OPTIMIZATIONS ? 1.0D : 4.0D;
        if (this.warmupFrames < 30) {
            this.warmupFrames++;
            this.baselineMs = Math.max(baseFloor, ewma);
        } else {
            this.windowMinMs = Math.min(this.windowMinMs, ewma);
            this.windowAccumMs += clamped;
            if (this.windowAccumMs >= WINDOW_MS) {
                this.prevWindowMinMs = this.windowMinMs;
                this.windowMinMs = Double.POSITIVE_INFINITY;
                this.windowAccumMs = 0.0D;
            }
            double minWindow = Math.min(this.windowMinMs, this.prevWindowMinMs);
            this.baselineMs = Double.isFinite(minWindow) ? Math.max(baseFloor, minWindow) : Math.max(baseFloor, ewma);
        }

        double hitchThreshold = ModConfig.CLIENT_FPS_OPTIMIZATIONS
                ? Math.max(22.0D, Math.max(this.baselineMs * 1.85D + 4.0D, this.frameEwmaMs * 1.55D))
                : Math.max(20.0D, this.baselineMs * 1.65D + 3.0D);
        if (this.warmupFrames >= 2 && dtMs > hitchThreshold) {
            this.hitchCooldownFrames = 4;
            this.hitchCooldownUntilNs = nowNs + 100_000_000L;
            this.initialCalmStreak = 0;
            if (dtMs > 35.0D && ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
                int w = Math.max(1, this.maxWorkers);
                int maxCap = w + Math.max(3, w / 2);
                int floor = Math.max(1, w / 3);
                while (true) {
                    int raw = this.clientElasticCap.get();
                    int curElastic = raw > 0 ? raw : maxCap;
                    int next = Math.max(floor, curElastic - Math.max(1, curElastic / 3));
                    if (this.clientElasticCap.compareAndSet(raw, next)) {
                        break;
                    }
                }
                this.calmIntervals = 0;
            }
        } else {
            if (this.hitchCooldownFrames > 0) {
                this.hitchCooldownFrames--;
            }
            if (this.initialWorldLoadUntilNs != 0L) {
                double calmCeiling = Math.max(12.0D, Math.min(20.0D, this.baselineMs * 1.45D));
                if (!isInFrameHitch() && dtMs <= calmCeiling && this.clientPacketQueueSize <= 64 && this.clientLightQueueSize <= 512) {
                    if (this.initialCalmStreak < INITIAL_CALM_STREAK_TARGET) {
                        this.initialCalmStreak++;
                    }
                } else if (this.initialCalmStreak > 0) {
                    this.initialCalmStreak--;
                }
                if (this.initialLoadPending
                        && this.initialLoadFirstFrameNs != 0L
                        && nowNs >= this.initialWorldLoadMinUntilNs
                        && (this.initialCalmStreak >= INITIAL_CALM_STREAK_TARGET || nowNs >= this.initialWorldLoadUntilNs)) {
                    this.initialLoadPending = false;
                }
            }
        }

        double spikeThreshold = Math.max(2.0D * this.baselineMs, this.baselineMs + 16.0D);
        double hit = dtMs > spikeThreshold ? 1.0D : 0.0D;
        this.spikeRate += 0.03D * (hit - this.spikeRate);
    }

    // reacts right away to any >35ms spike
    public void onServerTick(double effectiveTickMs) {
        onServerTick(-1, effectiveTickMs);
    }

    public void onServerTick(int tickCount, double effectiveTickMs) {
        double clamped = Math.max(0.0D, Math.min(effectiveTickMs, 250.0D));
        synchronized (this.controlLock) {
            if (clamped > this.serverTickPeakMs) {
                this.serverTickPeakMs = clamped;
            }
            if (tickCount >= 0 && tickCount == this.lastBrakedServerTick) {
                return;
            }
            this.serverTickMs = clamped;
            double prevEwma = this.serverTickEwmaMs;
            double alpha = clamped > prevEwma ? 0.35D : 0.12D;
            this.serverTickEwmaMs = prevEwma + alpha * (clamped - prevEwma);
            if (clamped > TICK_SEVERE_MS) {
                if (tickCount >= 0) {
                    this.lastBrakedServerTick = tickCount;
                }
                int hold = clamped > 55.0D ? 16 : 10;
                this.serverHitchTicks = Math.max(this.serverHitchTicks, hold);
                this.calmIntervals = 0;
                this.mildIntervals = 0;
                this.effective = Level.SEVERE;
                float cur = this.sendRate;
                float braked = Math.max(MIN_SEND_RATE, cur * 0.72F);
                if (braked < cur) {
                    this.sendRate = braked;
                }
            } else if (clamped > TICK_MILD_MS) {
                if (tickCount >= 0) {
                    this.lastBrakedServerTick = tickCount;
                }
                this.serverHitchTicks = Math.max(this.serverHitchTicks, 5);
                this.calmIntervals = 0;
                if (this.effective == Level.CALM) {
                    this.effective = Level.MILD;
                }
            } else if (clamped <= TICK_CALM_EXIT_MS && this.serverHitchTicks > 0) {
                this.serverHitchTicks--;
            }
        }
    }

    // catch chunk-tick spikes before tick ends
    public void onServerTickSpikeCheck(double tickMs) {
        onServerTickSpikeCheck(-1, tickMs);
    }

    public void onServerTickSpikeCheck(int tickCount, double tickMs) {
        if (tickMs > TICK_SEVERE_MS) {
            onServerTick(tickCount, tickMs);
        } else if (tickMs > TICK_MILD_MS) {
            synchronized (this.controlLock) {
                if (tickMs > this.serverTickPeakMs) {
                    this.serverTickPeakMs = tickMs;
                }
                if (tickCount >= 0 && tickCount == this.lastBrakedServerTick) {
                    return;
                }
                this.serverHitchTicks = Math.max(this.serverHitchTicks, 4);
                if (this.effective == Level.CALM) {
                    this.effective = Level.MILD;
                }
            }
        }
    }

    public boolean isServerTickPressured() {
        return this.serverHitchTicks > 0
                || this.serverTickMs > 38.0D
                || this.serverTickEwmaMs > 36.0D;
    }

    public void setClientRenderPipelineBusy(boolean busy) {
        if (this.clientRenderPipelineBusy != busy) {
            this.clientRenderPipelineBusy = busy;
        }
    }

    public boolean isClientRenderPipelineBusy() {
        return hasActiveClientFrames() && this.clientRenderPipelineBusy;
    }

    public void setClientRenderLoad(float load) {
        this.clientRenderLoad = Math.max(0.0F, Math.min(1.0F, load));
    }

    public float clientRenderLoad() {
        return hasActiveClientFrames() ? this.clientRenderLoad : 0.0F;
    }

    public void setClientPacketQueueSize(int size) {
        int v = Math.max(0, size);
        if (this.clientPacketQueueSize != v) {
            this.clientPacketQueueSize = v;
        }
    }

    public int clientPacketQueueSize() {
        return hasActiveClientFrames() ? this.clientPacketQueueSize : 0;
    }

    public void setClientLightQueueSize(int size) {
        int v = Math.max(0, size);
        if (this.clientLightQueueSize != v) {
            this.clientLightQueueSize = v;
        }
    }

    public int clientLightQueueSize() {
        return hasActiveClientFrames() ? this.clientLightQueueSize : 0;
    }

    public double serverTickMs() { return this.serverTickMs; }
    public double serverTickEwmaMs() { return this.serverTickEwmaMs; }

    public void recordClientWorldSections(int sections) {
        int clamped = Math.max(8, Math.min(128, sections));
        if (this.clientWorldSections != clamped) {
            this.clientWorldSections = clamped;
        }
    }

    private double clientSectionScale() {
        return Math.min(1.0D, 24.0D / Math.max(24, this.clientWorldSections));
    }

    public boolean isRunning() { return running; }

    public float sendRate(boolean localMemory) {
        float r = this.sendRate;
        return localMemory ? r : Math.min(r, MAX_REMOTE_SEND_RATE);
    }

    public Level level() { return effective; }

    public long packetBudgetNs() {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            if (isInitialWorldLoadWindow()) {
                return 700_000L;
            }
            long prop = Math.max(250_000L, Math.min(1_400_000L, (long) (Math.max(1.25D, this.baselineMs) * 180_000.0D)));
            return switch (effective) {
                case CALM -> (isInFrameHitch() || isServerTickPressured()) ? Math.min(prop, 600_000L) : prop;
                case MILD -> Math.min(prop, 600_000L);
                case SEVERE -> Math.min(prop, 450_000L);
            };
        }
        if (isInitialWorldLoadWindow()) {
            return 450_000L;
        }
        return switch (effective) {
            case CALM -> (isInFrameHitch() || isServerTickPressured()) ? 600_000L : 1_350_000L;
            case MILD -> 600_000L;
            case SEVERE -> 450_000L;
        };
    }

    public int minChunkPacketsPerFrame() {
        return 1;
    }

    public int maxChunkPacketsPerFrame() {
        if (isInitialWorldLoadWindow()) {
            return 4;
        }
        int base = switch (effective) {
            case CALM -> isInFrameHitch() ? 3 : 8;
            case MILD -> 3;
            case SEVERE -> 2;
        };
        int floor = (effective == Level.CALM && !isInFrameHitch()) ? 2 : 1;
        int scaled = Math.max(floor, (int) Math.round(base * clientSectionScale()));
        if (isServerTickPressured()) {
            return Math.min(scaled, 3);
        }
        return scaled;
    }

    public int targetWorkers() { return targetWorkers; }

    // smooths initial burst on world load
    public void notifyWorldLoadStart() {
        this.initialLoadPending = true;
        this.initialLoadStartNs = System.nanoTime();
        this.initialLoadFirstFrameNs = 0L;
        this.unfocusedInitialSinceNs = 0L;
        this.initialWorldLoadFrames = 0;
        this.initialWorldLoadMinUntilNs = 0L;
        this.initialWorldLoadUntilNs = 0L;
        this.initialCalmStreak = 0;
        this.clientElasticCap.set(Math.max(2, (Math.max(2, this.maxWorkers) + 1) / 2));
    }

    // advance initial-load shield even when unfocused so Alt-Tab never locks throttling forever
    public void onUnfocusedFrame(long nowNs) {
        this.lastAnyFrameNs = nowNs;
        if (!this.initialLoadPending || this.initialLoadFirstFrameNs != 0L) {
            return;
        }
        long since = this.unfocusedInitialSinceNs;
        if (since == 0L) {
            this.unfocusedInitialSinceNs = nowNs;
            return;
        }
        if ((nowNs - since) >= 4_000_000_000L) {
            this.initialLoadPending = false;
        }
    }

    private boolean hasAnyRecentClientFrames(long nowNs) {
        long last = this.lastAnyFrameNs;
        return last != 0L && (nowNs - last) < FRAME_STALE_NS;
    }

    private boolean isInitialLoadTimedOut(long nowNs) {
        long start = this.initialLoadStartNs;
        if (start != 0L && (nowNs - start) > 12_000_000_000L) {
            this.initialLoadPending = false;
            return true;
        }
        return false;
    }

    public long renderedFrameCount() {
        return this.renderedFrameCount;
    }

    public boolean hasActiveClientFrames() {
        long last = this.lastFrameNs;
        return last != 0L && (System.nanoTime() - last) < FRAME_STALE_NS && this.renderedFrameCount > 0L;
    }

    public boolean isClientJoiningOrActive() {
        long now = System.nanoTime();
        return hasActiveClientFrames()
                || hasAnyRecentClientFrames(now)
                || (ModConfig.isClientEnvironment()
                && this.initialLoadPending
                && !isInitialLoadTimedOut(now)
                && TickBudget.hasOnlinePlayers());
    }

    public boolean isInitialWorldLoadWindow() {
        long now = System.nanoTime();
        if (this.initialLoadPending && isInitialLoadTimedOut(now)) {
            return false;
        }
        if (ModConfig.isClientEnvironment()
                && this.initialLoadPending
                && this.initialLoadFirstFrameNs == 0L
                && TickBudget.hasOnlinePlayers()) {
            return true;
        }
        if (!hasActiveClientFrames()) {
            return false;
        }
        long minUntil = this.initialWorldLoadMinUntilNs;
        if (minUntil != 0L && now < minUntil) {
            return true;
        }
        long maxUntil = this.initialWorldLoadUntilNs;
        if (maxUntil != 0L && now < maxUntil && this.initialCalmStreak < INITIAL_CALM_STREAK_TARGET) {
            return true;
        }
        if (this.initialLoadPending && this.initialLoadFirstFrameNs != 0L) {
            this.initialLoadPending = false;
        }
        return false;
    }

    public boolean isColdStartShieldWindow() {
        long now = System.nanoTime();
        if (this.initialLoadPending && isInitialLoadTimedOut(now)) {
            return false;
        }
        if (ModConfig.isClientEnvironment() && this.initialLoadPending && this.initialLoadFirstFrameNs == 0L) {
            return true;
        }
        long first = this.initialLoadFirstFrameNs;
        return first != 0L && hasActiveClientFrames() && (now - first) < 1_000_000_000L;
    }

    public boolean isInFrameHitch() {
        if (!hasActiveClientFrames()) {
            return false;
        }
        if (this.hitchCooldownFrames > 0) {
            return true;
        }
        long until = this.hitchCooldownUntilNs;
        return until != 0L && System.nanoTime() < until;
    }

    public boolean isFramePressured() {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            double pressureThreshold = Math.max(25.0D, this.baselineMs * 2.0D + 4.0D);
            double ewmaThreshold = Math.max(22.0D, this.baselineMs * 1.6D + 3.0D);
            return hasActiveClientFrames()
                    && (this.effective != Level.CALM
                    || isInFrameHitch()
                    || this.lastFrameDtMs > pressureThreshold
                    || this.frameEwmaMs > ewmaThreshold);
        }
        return hasActiveClientFrames()
                && (this.effective != Level.CALM
                || isInFrameHitch()
                || this.lastFrameDtMs > Math.max(25.0D, this.baselineMs * 1.75D)
                || this.frameEwmaMs > Math.max(24.0D, this.baselineMs * 1.35D));
    }

    // shared task cap, uncapped when headless
    public int inFlightCap(int configuredWorkers) {
        if (this.testCapOverride) {
            return Math.max(3, this.targetWorkers + 2);
        }
        int w = Math.max(1, configuredWorkers);
        if (isClientJoiningOrActive()) {
            if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
                if (this.integratedGpu) {
                    int igpuCap = Math.max(2, Math.min(4, (w + 1) / 2));
                    if (this.effective == Level.SEVERE
                            || this.lastGcFraction > 0.10D
                            || isAllocationSevere()
                            || this.clientRenderLoad >= 0.70F) {
                        return Math.max(1, Math.min(2, igpuCap));
                    }
                    if (this.effective == Level.MILD
                            || isInitialWorldLoadWindow()
                            || isInFrameHitch()
                            || isServerTickPressured()
                            || this.clientRenderPipelineBusy) {
                        return Math.max(2, igpuCap - 1);
                    }
                    return igpuCap;
                }
                int maxCap = w + Math.max(3, w / 2);
                int elastic = this.clientElasticCap.get();
                if (elastic <= 0) {
                    elastic = maxCap;
                }
                if (isInitialWorldLoadWindow()) {
                    if (!hasActiveClientFrames()) {
                        return Math.max(2, (w + 1) / 2);
                    }
                    long firstFrame = this.initialLoadFirstFrameNs;
                    if (firstFrame != 0L) {
                        long elapsedNs = System.nanoTime() - firstFrame;
                        if (elapsedNs < 1_500_000_000L) {
                            return Math.max(2, Math.min(elastic, Math.max(3, (w + 1) / 2)));
                        }
                        if (elapsedNs < 3_000_000_000L) {
                            return Math.max(2, Math.min(elastic, Math.max(3, (w + 1) / 2)));
                        }
                    }
                    int initMax = this.calmIntervals >= 3 ? Math.max(3, (w * 2) / 3) : Math.max(2, (w + 1) / 2);
                    return Math.max(2, Math.min(elastic, initMax));
                }
                if (isHeapHeadroomSevere()) {
                    return Math.max(1, Math.min(elastic, Math.max(1, w / 3)));
                }
                if (this.effective == Level.SEVERE
                        || this.lastGcFraction > 0.12D
                        || isAllocationSevere()
                        || this.clientRenderLoad >= 0.85F) {
                    int severeCap = w >= 2 ? Math.max(2, (w + 1) / 2) : 1;
                    return Math.max(1, Math.min(elastic, severeCap));
                }
                if (this.effective == Level.MILD
                        || isInFrameHitch()
                        || isServerTickPressured()
                        || isHeapHeadroomPressured()
                        || isAllocationPressured()
                        || this.clientRenderPipelineBusy
                        || this.clientRenderLoad >= 0.55F) {
                    int mildCap = Math.max(2, (w * 2) / 3);
                    return Math.max(1, Math.min(elastic, mildCap));
                }
                return Math.max(2, Math.min(maxCap, elastic));
            }
            if (this.effective == Level.SEVERE || this.lastGcFraction > 0.10D || isAllocationSevere()) {
                return Math.max(2, (w * 2) / 3);
            }
            if (this.effective == Level.MILD
                    || isInitialWorldLoadWindow()
                    || isInFrameHitch()
                    || isServerTickPressured()
                    || isAllocationPressured()) {
                return Math.max(2, w + 1);
            }
            // slight extra tasks keep workers busy
            return w + Math.max(2, w / 2);
        }
        if (TickBudget.hasOnlinePlayers()) {
            if (this.effective == Level.SEVERE || this.lastGcFraction > 0.10D || isAllocationSevere()) {
                return Math.max(2, (w * 3) / 4);
            }
            if (this.effective == Level.MILD || isServerTickPressured() || isAllocationPressured()) {
                return Math.max(2, w + Math.max(1, w / 4));
            }
        }
        if (w == 1) {
            return 2;
        }
        if (w <= 4) {
            return w + 4;
        }
        if (w <= 8) {
            return w + 8;
        }
        if (w <= 16) {
            return w * 2;
        }
        return w * 3;
    }

    public boolean isIntegratedGpu() {
        return this.integratedGpu;
    }

    public void setIntegratedGpu(boolean igpu) {
        this.integratedGpu = igpu;
    }

    public static boolean classifyIntegratedGpu(
            String vendor,
            String renderer,
            boolean typeIsIntegrated,
            boolean typeIsDiscrete
    ) {
        String override = System.getProperty("chunking.force_igpu");
        if ("true".equalsIgnoreCase(override)) {
            return true;
        }
        if ("false".equalsIgnoreCase(override)) {
            return false;
        }
        if (typeIsDiscrete) {
            return false;
        }
        if (typeIsIntegrated) {
            return true;
        }
        String v = vendor != null ? vendor.toLowerCase(java.util.Locale.ROOT) : "";
        String r = renderer != null ? renderer.toLowerCase(java.util.Locale.ROOT) : "";
        if (v.contains("nvidia") || r.contains("nvidia") || r.contains("geforce")
                || r.contains("rtx") || r.contains("gtx") || r.contains("quadro")) {
            return false;
        }
        if (r.contains("microsoft basic") || r.contains("llvmpipe") || r.contains("swiftshader")) {
            return true;
        }
        if (v.contains("intel") || r.contains("intel")) {
            String norm = r.replace("(tm)", "").replace("(r)", "").replace("  ", " ");
            boolean discreteArc = norm.contains("arc a") || norm.contains("arc b") || norm.contains("arc pro");
            return !discreteArc;
        }
        if (v.contains("amd") || v.contains("ati") || r.contains("radeon")) {
            if (r.contains(" rx ") || r.contains("radeon pro") || r.contains("firepro")) {
                return false;
            }
            return r.contains("radeon(tm) graphics")
                    || r.contains("vega")
                    || r.contains("680m")
                    || r.contains("780m")
                    || r.contains("880m")
                    || r.contains("890m")
                    || r.contains("apu");
        }
        return false;
    }

    public double frameBaselineMs() { return baselineMs; }
    public double frameMs() { return frameEwmaMs; }
    public double spikeRate() { return spikeRate; }
    public double gcFraction() { return lastGcFraction; }
    public double allocRateMbPerSec() { return allocRateMbPerSec; }
    public double allocEwmaMbPerSec() { return allocEwmaMbPerSec; }

    public boolean isAllocationPressured() {
        return (hasActiveClientFrames() || TickBudget.hasOnlinePlayers())
                && this.allocEwmaMbPerSec > effectiveAllocMildMbPerSec();
    }

    public boolean isAllocationSevere() {
        if (!(hasActiveClientFrames() || TickBudget.hasOnlinePlayers())
                || this.allocEwmaMbPerSec <= effectiveAllocSevereMbPerSec()) {
            return false;
        }
        if (CONCURRENT_LOW_PAUSE_GC && hasActiveClientFrames()) {
            return this.heapFreeHeadroom < 0.08D
                    || this.lastGcFraction > 0.06D
                    || isFramePressured()
                    || isServerTickPressured();
        }
        return true;
    }

    public static boolean isConcurrentLowPauseGc() {
        return CONCURRENT_LOW_PAUSE_GC;
    }

    public double heapFreeHeadroom() {
        return this.heapFreeHeadroom;
    }

    public void recordHeapFreeHeadroom(double freeFraction) {
        this.heapFreeHeadroom = Math.max(0.0D, Math.min(1.0D, freeFraction));
    }

    public boolean isHeapHeadroomPressured() {
        if (!hasActiveClientFrames()) {
            return false;
        }
        if (CONCURRENT_LOW_PAUSE_GC) {
            return this.heapFreeHeadroom < 0.10D;
        }
        return this.heapFreeHeadroom < 0.08D
                || (this.heapFreeHeadroom < effectiveHeapHeadroomMild() && this.lastGcFraction > 0.03D);
    }

    public boolean isHeapHeadroomSevere() {
        if (!hasActiveClientFrames()) {
            return false;
        }
        if (CONCURRENT_LOW_PAUSE_GC) {
            return this.heapFreeHeadroom < 0.06D;
        }
        return this.heapFreeHeadroom < 0.05D
                || (this.heapFreeHeadroom < effectiveHeapHeadroomSevere() && this.lastGcFraction > 0.08D);
    }

    public void addWorkerAllocatedBytes(long bytes) {
        if (bytes > 0L) {
            this.workerAllocBytesAdder.add(bytes);
        }
    }

    // ignored when headless
    public void recordAllocationRateMbPerSec(double mbPerSec) {
        if (!hasActiveClientFrames() && !TickBudget.hasOnlinePlayers()) {
            return;
        }
        double clamped = Math.max(0.0D, Math.min(mbPerSec, 16_384.0D));
        this.allocRateMbPerSec = clamped;
        double prev = this.allocEwmaMbPerSec;
        double alpha = clamped > prev ? 0.35D : 0.15D;
        this.allocEwmaMbPerSec = prev + alpha * (clamped - prev);
    }

    public void start(int maxWorkers, Consumer<String> logSink) {
        synchronized (this.controlLock) {
            if (running) {
                this.maxWorkers = Math.max(1, maxWorkers);
                this.targetWorkers = this.maxWorkers;
                return;
            }
            init(maxWorkers, logSink);
            this.minSendRateFloor = LIVE_MIN_SEND_RATE;
            this.testCapOverride = false;
            this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
                boolean isClient = ModConfig.isClientEnvironment();
                Thread t = new Thread(() -> {
                    if (isClient) {
                        com.chunking.engine.base.core.ThreadHints.enableClientBackgroundEcoQos();
                    }
                    r.run();
                }, "Chunking-Governor");
                t.setDaemon(true);
                t.setPriority(WorkerPool.workerThreadPriority(isClient));
                return t;
            });
            this.running = true;
            this.executor.scheduleWithFixedDelay(this::safeStep, INTERVAL_MS, INTERVAL_MS, TimeUnit.MILLISECONDS);
        }
    }

    public void updateMaxWorkers(int newMaxWorkers) {
        synchronized (this.controlLock) {
            this.maxWorkers = Math.max(1, newMaxWorkers);
            this.targetWorkers = this.maxWorkers;
        }
    }

    void init(int maxWorkers, Consumer<String> logSink) {
        synchronized (this.controlLock) {
            this.maxWorkers = Math.max(1, maxWorkers);
            this.minSendRateFloor = logSink != null ? LIVE_MIN_SEND_RATE : MIN_SEND_RATE;
            this.targetWorkers = this.maxWorkers;
            this.testCapOverride = false;
            this.log = logSink;
            resetSessionLocked();
            List<GarbageCollectorMXBean> beans = new ArrayList<>();
            try {
                for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
                    String n = bean.getName();
                    if (!n.contains("Concurrent") && !n.contains("Cycles")) {
                        beans.add(bean);
                    }
                }
            } catch (Throwable ignored) {
                beans.clear();
            }
            this.gcBeans = beans.toArray(new GarbageCollectorMXBean[0]);
            this.lastGcPauseMs = totalGcPauseMs();
            this.lastGcWallNs = System.nanoTime();
        }
    }

    public void resetSession() {
        synchronized (this.controlLock) {
            resetSessionLocked();
        }
    }

    private void resetSessionLocked() {
        this.calmIntervals = 0;
        this.mildIntervals = 0;
        this.frameEwmaMs = 16.7D;
        this.baselineMs = 16.7D;
        this.spikeRate = 0.0D;
        this.lastFrameNs = 0L;
        this.lastAnyFrameNs = 0L;
        this.renderedFrameCount = 0L;
        this.lastFrameDtMs = 16.7D;
        this.windowAccumMs = 0.0D;
        this.windowMinMs = Double.POSITIVE_INFINITY;
        this.prevWindowMinMs = Double.POSITIVE_INFINITY;
        this.warmupFrames = 0;
        this.frameResetGen++;
        this.hitchCooldownFrames = 0;
        this.hitchCooldownUntilNs = 0L;
        this.initialWorldLoadFrames = 0;
        this.initialLoadPending = false;
        this.initialLoadFirstFrameNs = 0L;
        this.unfocusedInitialSinceNs = 0L;
        this.initialWorldLoadMinUntilNs = 0L;
        this.initialWorldLoadUntilNs = 0L;
        this.initialCalmStreak = 0;
        this.clientElasticCap.set(0);
        this.heapFreeHeadroom = 1.0D;
        this.workerAllocBytesAdder.reset();
        this.lastClientAllocWallNs = 0L;
        this.serverTickMs = 0.0D;
        this.serverTickEwmaMs = 0.0D;
        this.serverTickPeakMs = 0.0D;
        this.serverHitchTicks = 0;
        this.lastBrakedServerTick = -1;
        this.clientWorldSections = 24;
        this.clientRenderPipelineBusy = false;
        this.allocRateMbPerSec = 0.0D;
        this.allocEwmaMbPerSec = 0.0D;
        this.lastGcPauseMs = 0L;
        this.lastGcWallNs = 0L;
        this.lastGcSpikeHoldUntilNs = 0L;
        this.lastGcFraction = 0.0D;
        this.lastAllocThreadIds = null;
        this.lastAllocTotalBytes = -1L;
        this.lastAllocWallNs = 0L;
        this.effective = Level.CALM;
        this.clientRenderLoad = 0.0F;
        this.clientPacketQueueSize = 0;
        this.clientLightQueueSize = 0;
        this.clientRenderPipelineBusy = false;
        this.sendRate = MAX_LOCAL_SEND_RATE;
        this.targetWorkers = Math.max(1, this.maxWorkers);
    }

    void forceForTest(boolean runningFlag, int target) {
        this.running = runningFlag;
        this.testCapOverride = runningFlag;
        this.targetWorkers = target;
    }

    void testFrame(double ms) {
        this.lastFrameNs = System.nanoTime();
        this.renderedFrameCount++;
        recordFrameMs(ms);
    }

    public void stop() {
        ScheduledExecutorService exec;
        synchronized (this.controlLock) {
            this.running = false;
            this.testCapOverride = false;
            exec = this.executor;
            this.executor = null;
            resetSessionLocked();
            this.lastFrameNs = 0L;
        this.lastAnyFrameNs = 0L;
            this.renderedFrameCount = 0L;
        }
        if (exec != null) {
            exec.shutdownNow();
        }
    }

    private void safeStep() {
        try {
            step();
        } catch (Throwable ignored) {
        }
    }

    void step() {
        Level level = measure();
        applyControl(level);
    }

    private Level measure() {
        Level level = Level.CALM;

        double curTick;
        double peakTick;
        synchronized (this.controlLock) {
            curTick = this.serverTickMs;
            peakTick = Math.max(curTick, this.serverTickPeakMs);
            this.serverTickPeakMs = curTick;

            // decay when ticks are calm
            if (curTick <= TICK_CALM_EXIT_MS) {
                this.serverTickEwmaMs += 0.25D * (curTick - this.serverTickEwmaMs);
                if (this.serverHitchTicks > 0) {
                    this.serverHitchTicks = Math.max(0, this.serverHitchTicks - 2);
                }
            }
        }
        double ewmaTick = this.serverTickEwmaMs;
        Level curEffective = this.effective;

        if (peakTick > TICK_SEVERE_MS || ewmaTick > TICK_SEVERE_MS - 2.0D) {
            level = Level.SEVERE;
        } else if (peakTick > TICK_MILD_MS
                || ewmaTick > TICK_MILD_MS - 1.0D
                || this.serverHitchTicks > 0
                || (curEffective == Level.SEVERE && (peakTick > TICK_SEVERE_EXIT_MS || ewmaTick > TICK_CALM_EXIT_MS))
                || (curEffective == Level.MILD && (peakTick > TICK_CALM_EXIT_MS || ewmaTick > TICK_CALM_EXIT_MS))) {
            level = max(level, Level.MILD);
        }

        long last = this.lastFrameNs;
        boolean framesValid = last != 0L && (System.nanoTime() - last) < FRAME_STALE_NS;
        if (framesValid) {
            double ewma = this.frameEwmaMs;
            double base = this.baselineMs;
            double spikes = this.spikeRate;
            double sevEwma = ModConfig.CLIENT_FPS_OPTIMIZATIONS
                    ? Math.max(33.3D, base * 2.4D + 8.0D)
                    : base * 2.0D + 4.0D;
            double mildEwma = ModConfig.CLIENT_FPS_OPTIMIZATIONS
                    ? Math.max(18.0D, base * 1.6D + 4.0D)
                    : base * 1.4D + 2.0D;
            if (ewma > sevEwma || spikes > SPIKE_SEVERE) {
                level = Level.SEVERE;
            } else if (ewma > mildEwma || spikes > SPIKE_MILD) {
                level = max(level, Level.MILD);
            }
        }

        long nowNs = System.nanoTime();
        boolean liveGameplay = framesValid || TickBudget.hasOnlinePlayers();
        boolean idleCalm = this.effective == Level.CALM
                && TaskQueue.inFlightCount() == 0
                && ChunkEngine.get().featureLock().activeDispatchedCount() == 0
                && !isServerTickPressured();
        if (ModConfig.isClientEnvironment() || liveGameplay) {
            if (!idleCalm || this.lastGcWallNs == 0L || (nowNs - this.lastGcWallNs) >= 1_000_000_000L) {
                double gcFrac = sampleGcFraction(nowNs);
                if (gcFrac > GC_SEVERE) {
                    level = Level.SEVERE;
                } else if (gcFrac > GC_MILD) {
                    level = max(level, Level.MILD);
                }
            } else {
                double cachedGcFrac = this.lastGcFraction;
                if (cachedGcFrac > GC_SEVERE) {
                    level = Level.SEVERE;
                } else if (cachedGcFrac > GC_MILD) {
                    level = max(level, Level.MILD);
                }
            }
        } else {
            synchronized (this.controlLock) {
                this.lastGcWallNs = 0L;
                this.lastGcFraction = 0.0D;
            }
        }

        if (!liveGameplay) {
            // off when headless to skip ThreadMXBean
            this.allocRateMbPerSec = 0.0D;
            this.allocEwmaMbPerSec = 0.0D;
            this.lastAllocThreadIds = null;
            this.lastAllocTotalBytes = -1L;
            this.lastAllocWallNs = 0L;
        } else if (framesValid || ModConfig.isClientEnvironment()) {
            // old-gen headroom and lock-free TLAB deltas
            this.lastAllocThreadIds = null;
            this.lastAllocTotalBytes = -1L;
            this.lastAllocWallNs = 0L;
            if (!idleCalm || this.lastClientAllocWallNs == 0L || (nowNs - this.lastClientAllocWallNs) >= 1_000_000_000L) {
                sampleClientHeapHeadroom();
                sampleClientWorkerAllocAdder(nowNs);
            }
            // ignore high old-gen unless GC pauses rise
            boolean heapSevere = CONCURRENT_LOW_PAUSE_GC
                    ? (this.heapFreeHeadroom < 0.06D)
                    : (this.heapFreeHeadroom < 0.05D
                    || (this.heapFreeHeadroom < effectiveHeapHeadroomSevere() && this.lastGcFraction > 0.08D));
            boolean heapMild = CONCURRENT_LOW_PAUSE_GC
                    ? (this.heapFreeHeadroom < 0.10D)
                    : (this.heapFreeHeadroom < 0.08D
                    || (this.heapFreeHeadroom < effectiveHeapHeadroomMild() && this.lastGcFraction > 0.03D));
            if (heapSevere || isAllocationSevere()) {
                level = Level.SEVERE;
            } else if (heapMild || isAllocationPressured()) {
                level = max(level, Level.MILD);
            }
        } else {
            sampleWorkerAllocationRate(nowNs);
            double allocEwma = this.allocEwmaMbPerSec;
            if (allocEwma > effectiveAllocSevereMbPerSec()) {
                level = Level.SEVERE;
            } else if (allocEwma > effectiveAllocMildMbPerSec()) {
                level = max(level, Level.MILD);
            }
        }
        return level;
    }

    private double sampleGcFraction(long nowNs) {
        long prevWall = this.lastGcWallNs;
        if (prevWall != 0L
                && TaskQueue.inFlightCount() == 0
                && ChunkEngine.get().featureLock().activeDispatchedCount() == 0
                && !isServerTickPressured()
                && this.effective == Level.CALM
                && (nowNs - prevWall) < 500_000_000L) {
            return this.lastGcFraction;
        }
        long pauseMs = totalGcPauseMs();
        synchronized (this.controlLock) {
            long prevWallNs = this.lastGcWallNs;
            double frac = 0.0D;
            if (prevWallNs != 0L) {
                double wallMs = (nowNs - prevWallNs) / 1_000_000.0D;
                long deltaPauseMs = Math.max(0L, pauseMs - this.lastGcPauseMs);
                if (wallMs > 0.0D) {
                    frac = deltaPauseMs / wallMs;
                }
                if (deltaPauseMs > 25L) {
                    this.lastGcSpikeHoldUntilNs = nowNs + 400_000_000L;
                }
            }
            double prevFrac = this.lastGcFraction;
            double alpha = frac > prevFrac ? 0.65D : 0.25D;
            double smoothed = prevFrac + alpha * (frac - prevFrac);
            if (nowNs < this.lastGcSpikeHoldUntilNs) {
                smoothed = Math.max(smoothed, GC_MILD + 0.01D);
            }
            this.lastGcFraction = smoothed;
            this.lastGcPauseMs = pauseMs;
            this.lastGcWallNs = nowNs;
            return smoothed;
        }
    }

    private void sampleClientHeapHeadroom() {
        long maxMem = Runtime.getRuntime().maxMemory();
        if (maxMem <= 0L || maxMem == Long.MAX_VALUE) {
            return;
        }
        long usedBytes = -1L;
        if (CONCURRENT_LOW_PAUSE_GC) {
            // JDK 25 Generational ZGC: read total Young + Old live heap, not Old Gen alone
            try {
                MemoryUsage usage = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
                if (usage != null && usage.getUsed() >= 0L) {
                    usedBytes = usage.getUsed();
                }
            } catch (Throwable ignored) {
            }
        } else if (OLD_GEN_POOL != null) {
            try {
                MemoryUsage usage = OLD_GEN_POOL.getUsage();
                if (usage != null && usage.getUsed() >= 0L) {
                    usedBytes = usage.getUsed();
                }
            } catch (Throwable ignored) {
            }
        }
        if (usedBytes < 0L) {
            Runtime rt = Runtime.getRuntime();
            usedBytes = Math.max(0L, rt.totalMemory() - rt.freeMemory());
        }
        double freeFrac = (double) Math.max(0L, maxMem - usedBytes) / (double) maxMem;
        this.heapFreeHeadroom = Math.max(0.0D, Math.min(1.0D, freeFrac));
    }

    private void sampleClientWorkerAllocAdder(long nowNs) {
        long prevNs = this.lastClientAllocWallNs;
        if (prevNs == 0L) {
            this.workerAllocBytesAdder.reset();
            this.lastClientAllocWallNs = nowNs;
            return;
        }
        long elapsedNs = nowNs - prevNs;
        if (elapsedNs < 250_000_000L) {
            return;
        }
        long deltaBytes = this.workerAllocBytesAdder.sumThenReset();
        this.lastClientAllocWallNs = nowNs;
        if (deltaBytes <= 0L
                && TaskQueue.inFlightCount() == 0
                && ChunkEngine.get().featureLock().activeDispatchedCount() == 0) {
            double decayed = this.allocEwmaMbPerSec * 0.85D;
            this.allocEwmaMbPerSec = decayed < 0.1D ? 0.0D : decayed;
            this.allocRateMbPerSec = 0.0D;
            return;
        }
        double wallSec = elapsedNs / 1_000_000_000.0D;
        double mbPerSec = (Math.max(0L, deltaBytes) / (1024.0D * 1024.0D)) / wallSec;
        recordAllocationRateMbPerSec(mbPerSec);
    }

    private void sampleWorkerAllocationRate(long nowNs) {
        if (THREAD_ALLOC_BEAN == null) {
            return;
        }
        if (TaskQueue.inFlightCount() == 0) {
            double decayed = this.allocEwmaMbPerSec * 0.85D;
            this.allocEwmaMbPerSec = decayed < 0.1D ? 0.0D : decayed;
            this.allocRateMbPerSec = 0.0D;
            this.lastAllocWallNs = 0L;
            return;
        }
        long[] ids = ChunkEngine.get().workerPool().activeWorkerThreadIds();
        if (ids.length == 0) {
            this.lastAllocThreadIds = null;
            this.lastAllocTotalBytes = -1L;
            this.lastAllocWallNs = 0L;
            return;
        }
        if (this.lastAllocWallNs != 0L && (nowNs - this.lastAllocWallNs) < 500_000_000L) {
            return;
        }
        long[] bytes = THREAD_ALLOC_BEAN.getThreadAllocatedBytes(ids);
        long total = 0L;
        for (int i = 0; i < bytes.length; i++) {
            long b = bytes[i];
            if (b > 0L) {
                total += b;
            }
        }
        // reset baseline when worker thread set changes
        if (ids == this.lastAllocThreadIds && this.lastAllocTotalBytes >= 0L && this.lastAllocWallNs != 0L) {
            long delta = total - this.lastAllocTotalBytes;
            double wallSec = (nowNs - this.lastAllocWallNs) / 1_000_000_000.0D;
            if (delta >= 0L && wallSec >= 0.02D) {
                double mbPerSec = (delta / (1024.0D * 1024.0D)) / wallSec;
                recordAllocationRateMbPerSec(mbPerSec);
            }
        }
        this.lastAllocThreadIds = ids;
        this.lastAllocTotalBytes = total;
        this.lastAllocWallNs = nowNs;
    }

    private void applyControl(Level level) {
        boolean shouldWakeSchedulers = false;
        synchronized (this.controlLock) {
            Level prevEffective = this.effective;
            int prevElasticCap = this.clientElasticCap.get();
            float rate = this.sendRate;
            boolean serverPressured = isServerTickPressured();
            float activeFloor = serverPressured ? MIN_SEND_RATE : this.minSendRateFloor;

            switch (level) {
                case SEVERE -> {
                    calmIntervals = 0;
                    mildIntervals = 0;
                    rate = Math.max(activeFloor, rate * 0.75F);
                    effective = Level.SEVERE;
                }
                case MILD -> {
                    calmIntervals = 0;
                    mildIntervals++;
                    float mildFloor = serverPressured ? Math.max(MIN_SEND_RATE, 12.0F) : activeFloor;
                    rate = Math.max(mildFloor, rate * 0.90F);
                    if (effective == Level.CALM) {
                        effective = Level.MILD;
                    }
                }
                case CALM -> {
                    mildIntervals = 0;
                    calmIntervals++;
                    if (calmIntervals >= 2) {
                        rate = Math.min(MAX_LOCAL_SEND_RATE, rate + 4.0F);
                    }
                    if (calmIntervals % 2 == 0) {
                        if (effective == Level.SEVERE) {
                            effective = Level.MILD;
                        } else if (effective == Level.MILD) {
                            effective = Level.CALM;
                        }
                    }
                }
            }

            this.sendRate = rate;
            if (hasActiveClientFrames()) {
                int w = Math.max(1, this.maxWorkers);
                int maxCap = w + Math.max(3, w / 2);
                int rawCap = this.clientElasticCap.get();
                int curCap = rawCap > 0 ? rawCap : maxCap;
                boolean gcHeapSevere = isHeapHeadroomSevere();
                boolean gcHeapMild = isHeapHeadroomPressured();
                if (isInitialWorldLoadWindow()) {
                    int initMax = Math.max(3, (w * 2) / 3);
                    if (level == Level.SEVERE || gcHeapSevere) {
                        curCap = Math.max(2, w / 3);
                    } else if (level == Level.CALM && calmIntervals > 0 && (calmIntervals % 2) == 0 && curCap < initMax) {
                        curCap = Math.min(initMax, curCap + 1);
                    }
                } else if (level == Level.SEVERE || gcHeapSevere || this.clientRenderLoad >= 0.90F) {
                    int severeFloor = Math.max(1, w / 3);
                    curCap = Math.max(severeFloor, curCap - Math.max(1, curCap / 4));
                } else if (level == Level.MILD || gcHeapMild || this.clientRenderPipelineBusy) {
                    int mildCap = Math.max(2, (w * 3) / 4);
                    curCap = Math.max(Math.min(curCap, mildCap), Math.max(1, w / 3));
                } else if (calmIntervals >= 2) {
                    curCap = Math.min(maxCap, curCap + Math.max(1, w / 3));
                }
                int publishedCap = curCap;
                while (true) {
                    int latest = this.clientElasticCap.get();
                    if (latest == rawCap) {
                        if (this.clientElasticCap.compareAndSet(rawCap, curCap)) {
                            publishedCap = curCap;
                            break;
                        }
                    } else {
                        int latestVal = latest > 0 ? latest : maxCap;
                        int merged = Math.min(latestVal, curCap);
                        if (this.clientElasticCap.compareAndSet(latest, merged)) {
                            publishedCap = merged;
                            break;
                        }
                    }
                }
                if (publishedCap > prevElasticCap) {
                    shouldWakeSchedulers = true;
                }
            }
            if (this.effective.ordinal() < prevEffective.ordinal()) {
                shouldWakeSchedulers = true;
            }
            maybeLog(level);
        }
        if (shouldWakeSchedulers) {
            TaskQueue.wakeIfQueued();
            ChunkEngine.get().featureLock().pumpPending();
            wakeDispatchers();
        }
    }

    public void wakeDispatchers() {
        if (this.wakeupListeners.isEmpty()) {
            return;
        }
        boolean hasDead = false;
        for (WeakReference<Runnable> ref : this.wakeupListeners) {
            Runnable listener = ref.get();
            if (listener != null) {
                try {
                    listener.run();
                } catch (Throwable ignored) {
                }
            } else {
                hasDead = true;
            }
        }
        if (hasDead) {
            this.wakeupListeners.removeIf(ref -> ref.get() == null);
        }
    }

    private long totalGcPauseMs() {
        GarbageCollectorMXBean[] beans = this.gcBeans;
        long total = 0L;
        for (int i = 0; i < beans.length; i++) {
            long t = beans[i].getCollectionTime();
            if (t > 0L) {
                total += t;
            }
        }
        return total;
    }

    private void maybeLog(Level measured) {
        Consumer<String> sink = this.log;
        if (sink == null || !Boolean.getBoolean("chunking.governor_log")) {
            return;
        }
        long now = System.nanoTime();
        if (now - lastLogNs < 1_000_000_000L) {
            return;
        }
        lastLogNs = now;
        sink.accept(String.format(
                "[Governor] level=%s now=%s workers=%d/%d cap=%d sendRate=%.0f frame=%.1fms(base %.1f) spikes=%.1f%% tick=%.1fms(ewma %.1f) gc=%.1f%% alloc=%.0fMB/s heapFree=%.0f%%",
                measured, effective, targetWorkers, maxWorkers, clientElasticCap.get(), sendRate, frameEwmaMs, baselineMs,
                spikeRate * 100.0D, serverTickMs, serverTickEwmaMs, lastGcFraction * 100.0D, allocEwmaMbPerSec, heapFreeHeadroom * 100.0D));
    }

    private static Level max(Level a, Level b) {
        return a.ordinal() >= b.ordinal() ? a : b;
    }
}
