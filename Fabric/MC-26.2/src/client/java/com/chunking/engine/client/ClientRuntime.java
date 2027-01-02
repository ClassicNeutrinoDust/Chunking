package com.chunking.engine.client;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.scheduler.FrameGuard;
import net.minecraft.client.Minecraft;

// render-thread state: camera, budget, spikes, GUI grace
public final class ClientRuntime {
    private static final ClientRuntime INSTANCE = new ClientRuntime();
    private static final double FAST_MOVEMENT_THRESHOLD_BPS = 12.0D;
    private static final double FAST_TURN_THRESHOLD_DPS = 140.0D;

    // on right away after reset before first frame
    private static final long INITIAL_WORLD_LOAD_BUDGET_NS = 750_000L;

    private static final long GUI_TRANSITION_GRACE_NS = 140_000_000L;

    // render-thread only
    private double prevCamX = Double.NaN;
    private double prevCamY = Double.NaN;
    private double prevCamZ = Double.NaN;
    private float prevCamYaw = Float.NaN;
    private float prevCamPitch = Float.NaN;
    private long prevCamNs = 0L;
    private double smoothedSpeedBps = 0.0D;
    private double smoothedTurnDegPerSec = 0.0D;

    private static volatile long streamingBudgetTotalNs = 0L;
    private static volatile long streamingBudgetSpentNs = 0L;

    // written on render thread, read by integrated server
    private static long lastRenderFrameNs = 0L;
    private static long localFrameEwmaNs = 16_666_667L;
    private static long renderPassEwmaNs = 4_000_000L;
    private static volatile int localSpikeCooldownFrames = 0;

    private static volatile long guiTransitionUntilNs = 0L;

    // skips EWMA lag on rapid camera flicks
    private static volatile long snapTurnUntilNs = 0L;

    // written on render thread, read cross-thread
    private static volatile int clientPacketQueueSize = 0;
    private static volatile int clientLightQueueSize = 0;
    private static volatile long recentFastMoveUntilNs = 0L;
    private static volatile boolean renderPipelineBusy = false;
    private static volatile float clientRenderLoad = 0.0F;
    private static long totalPktChunkNs = 0L;
    private static long totalLightPollNs = 0L;
    private static long totalLightRunNs = 0L;
    private static volatile boolean irisProbeInit = false;
    private static volatile java.lang.invoke.VarHandle irisShadowActiveHandle = null;
    private static volatile java.lang.invoke.MethodHandle irisShadowsRenderingHandle = null;
    private static volatile boolean irisApiProbeInit = false;
    private static volatile Object irisApiInstance = null;
    private static volatile java.lang.invoke.MethodHandle irisShaderPackInUseHandle = null;
    private static volatile boolean irisProbeLoggedFailure = false;

    private ClientRuntime() {}

    public static float clientRenderLoad() {
        return clientRenderLoad;
    }

    public static int clientPacketQueueSize() {
        return clientPacketQueueSize;
    }

    public static int clientLightQueueSize() {
        return clientLightQueueSize;
    }

    public static void addPktChunkNs(long ns) {
        if (ns > 0L) {
            totalPktChunkNs += ns;
        }
    }

    public static void addLightPollNs(long ns) {
        if (ns > 0L) {
            totalLightPollNs += ns;
        }
    }

    public static void addLightRunNs(long ns) {
        if (ns > 0L) {
            totalLightRunNs += ns;
        }
    }

    public static long totalPktChunkNs() {
        return totalPktChunkNs;
    }

    public static long totalLightPollNs() {
        return totalLightPollNs;
    }

    public static long totalLightRunNs() {
        return totalLightRunNs;
    }

    public static void recordClientPacketQueueSize(int size) {
        clientPacketQueueSize = size;
        FrameGuard.get().setClientPacketQueueSize(size);
    }

    public static void recordClientLightQueueSize(int size) {
        clientLightQueueSize = size;
        FrameGuard.get().setClientLightQueueSize(size);
    }

    public static boolean isIrisShadowPass() {
        if (!com.chunking.engine.base.MixinPlugin.isIrisLoaded()) {
            return false;
        }
        if (!irisProbeInit) {
            irisProbeInit = true;
            try {
                Class<?> sr = Class.forName("net.irisshaders.iris.shadows.ShadowRenderer");
                irisShadowActiveHandle = java.lang.invoke.MethodHandles.lookup()
                        .findStaticVarHandle(sr, "ACTIVE", boolean.class);
            } catch (Throwable t) {
                irisShadowActiveHandle = null;
                if (!irisProbeLoggedFailure) {
                    irisProbeLoggedFailure = true;
                    com.chunking.engine.ChunkingMod.LOGGER.warn("Chunking could not probe Iris ShadowRenderer.ACTIVE: {}", t.toString());
                }
            }
            try {
                Class<?> srs = Class.forName("net.irisshaders.iris.shadows.ShadowRenderingState");
                irisShadowsRenderingHandle = java.lang.invoke.MethodHandles.publicLookup()
                        .findStatic(srs, "areShadowsCurrentlyBeingRendered",
                                java.lang.invoke.MethodType.methodType(boolean.class));
            } catch (Throwable t) {
                irisShadowsRenderingHandle = null;
                if (!irisProbeLoggedFailure) {
                    irisProbeLoggedFailure = true;
                    com.chunking.engine.ChunkingMod.LOGGER.warn("Chunking could not probe Iris ShadowRenderingState.areShadowsCurrentlyBeingRendered: {}", t.toString());
                }
            }
        }
        java.lang.invoke.VarHandle h = irisShadowActiveHandle;
        if (h != null) {
            try {
                if ((boolean) h.get()) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        java.lang.invoke.MethodHandle mh = irisShadowsRenderingHandle;
        if (mh != null) {
            try {
                if ((boolean) mh.invokeExact()) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    public static boolean isIrisShadersInUse() {
        if (!com.chunking.engine.base.MixinPlugin.isIrisLoaded()) {
            return false;
        }
        if (!irisApiProbeInit) {
            irisApiProbeInit = true;
            try {
                Class<?> apiCls = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
                Object api = apiCls.getMethod("getInstance").invoke(null);
                irisApiInstance = api;
                irisShaderPackInUseHandle = java.lang.invoke.MethodHandles.publicLookup()
                        .findVirtual(apiCls, "isShaderPackInUse",
                                java.lang.invoke.MethodType.methodType(boolean.class));
            } catch (Throwable ignored) {
                irisApiInstance = null;
                irisShaderPackInUseHandle = null;
            }
        }
        Object api = irisApiInstance;
        java.lang.invoke.MethodHandle mh = irisShaderPackInUseHandle;
        if (api != null && mh != null) {
            try {
                return (boolean) mh.invoke(api);
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    public static boolean isRecentlyMovedFast() {
        long until = recentFastMoveUntilNs;
        return until != 0L && (until - System.nanoTime()) > 0L;
    }

    public static boolean isRenderPipelineBusy() {
        return renderPipelineBusy;
    }

    public static ClientRuntime get() {
        return INSTANCE;
    }

    // brief pause so GUI open skips streaming bursts
    public static void notifyGuiTransition() {
        long until = System.nanoTime() + GUI_TRANSITION_GRACE_NS;
        guiTransitionUntilNs = until == 0L ? 1L : until;
    }

    public static boolean isInGuiTransition() {
        long until = guiTransitionUntilNs;
        return until != 0L && (until - System.nanoTime()) > 0L;
    }

    // active render time only, no limiter sleep
    public static void recordRenderPassDurationNs(long durationNs) {
        if (durationNs <= 0L || durationNs > 250_000_000L) {
            return;
        }
        long prev = renderPassEwmaNs;
        // fast attack, slower decay
        long next = durationNs > prev
                ? prev + ((durationNs - prev) >> 2)
                : prev + ((durationNs - prev) >> 3);
        renderPassEwmaNs = Math.max(500_000L, next);
    }

    public static void onRenderFrame(long nowNs, double governorBaselineMs) {
        long prevNs = lastRenderFrameNs;
        lastRenderFrameNs = nowNs;
        if (prevNs == 0L) {
            return;
        }
        long dtNs = nowNs - prevNs;
        // ignore minimize / loading pauses
        if (dtNs <= 0L || dtNs > 500_000_000L) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && !mc.isWindowActive()) {
            localSpikeCooldownFrames = 0;
            return;
        }
        long ewma = localFrameEwmaNs;
        ewma += (dtNs - ewma) >> 3;
        long floorNs = ModConfig.CLIENT_FPS_OPTIMIZATIONS ? 1_000_000L : 2_000_000L;
        localFrameEwmaNs = Math.max(floorNs, ewma);

        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            long govBaseNs = (long) (Math.max(4.0D, governorBaselineMs) * 1_000_000.0D);
            // floor at 120 FPS so fast drops don't self-choke
            long effectiveBaseNs = Math.max(8_333_333L, Math.min(ewma, govBaseNs));
            long spikeThresholdNs = Math.max(18_000_000L, Math.max((long) (effectiveBaseNs * 2.0D), (long) (ewma * 1.60D)));
            if (dtNs > spikeThresholdNs) {
                int cooldown = dtNs > (effectiveBaseNs * 4L) ? 5 : 2;
                if (cooldown > localSpikeCooldownFrames) {
                    localSpikeCooldownFrames = cooldown;
                }
            } else if (localSpikeCooldownFrames > 0) {
                localSpikeCooldownFrames--;
            }
            double ratio = (double) ewma / (double) effectiveBaseNs;
            float frameLoad = (float) Math.max(0.0D, Math.min(1.0D, (ratio - 1.35D) / 0.85D));
            // only trigger under 30 FPS, leave steady 60-75 alone
            if (ewma > 33_333_333L) {
                float absLoad = (float) Math.min(1.0D, (ewma - 33_333_333L) / 16_000_000.0D);
                if (absLoad > frameLoad) {
                    frameLoad = absLoad;
                }
            }
            float pktLoad = clientPacketQueueSize > 32
                    ? Math.min(0.60F, (clientPacketQueueSize - 32) / 96.0F)
                    : 0.0F;
            float lightLoad = clientLightQueueSize > 512
                    ? Math.min(0.55F, (clientLightQueueSize - 512) / 1024.0F)
                    : 0.0F;
            // treat render pass as busy past 82% duty cycle
            long dutyDenomNs = Math.max(ewma, 16_666_667L);
            double renderDuty = (double) renderPassEwmaNs / (double) dutyDenomNs;
            float dutyLoad = ewma > 20_000_000L
                    ? (float) Math.max(0.0D, Math.min(1.0D, (renderDuty - 0.82D) / 0.35D))
                    : 0.0F;
            float targetLoad = Math.max(Math.max(frameLoad, dutyLoad), Math.max(pktLoad, lightLoad));
            if (localSpikeCooldownFrames > 0) {
                targetLoad = Math.max(targetLoad, 0.75F);
            }
            float prevLoad = clientRenderLoad;
            float alpha = targetLoad > prevLoad ? 0.22F : 0.10F;
            float nextLoad = prevLoad + alpha * (targetLoad - prevLoad);
            clientRenderLoad = nextLoad;

            // hysteresis: enter >= 0.62, exit <= 0.34
            boolean wasBusy = renderPipelineBusy;
            boolean busy = wasBusy
                    ? (nextLoad > 0.34F || localSpikeCooldownFrames > 0)
                    : (nextLoad >= 0.62F || localSpikeCooldownFrames > 0);
            renderPipelineBusy = busy;
            FrameGuard gov = FrameGuard.get();
            gov.setClientRenderLoad(nextLoad);
            gov.setClientRenderPipelineBusy(busy);
            return;
        }

        long govBaseNs = (long) (Math.max(4.0D, governorBaselineMs) * 1_000_000.0D);
        long baseNs = Math.max(4_000_000L, Math.min(ewma, govBaseNs));
        long spikeThresholdNs = Math.max(18_000_000L, (long) (baseNs * 1.85D));
        if (dtNs > spikeThresholdNs) {
            int cooldown = dtNs > (baseNs * 3L) ? 6 : 3;
            if (cooldown > localSpikeCooldownFrames) {
                localSpikeCooldownFrames = cooldown;
            }
        } else if (localSpikeCooldownFrames > 0) {
            localSpikeCooldownFrames--;
        }
    }

    public static boolean isInLocalFrameSpike() {
        return localSpikeCooldownFrames > 0;
    }

    // scale budget to frame time so high Hz stays smooth
    public static long computeFrameStreamingBudgetNs(FrameGuard gov) {
        FrameGuard.Level lvl = gov.level();
        boolean initialLoad = gov.isInitialWorldLoadWindow();
        boolean hitch = gov.isInFrameHitch();
        boolean localSpike = localSpikeCooldownFrames > 0;
        ClientRuntime rt = INSTANCE;
        boolean turningFast = rt.isTurningFast();
        boolean movingFast = rt.isMovingFast();

        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            long baselineNs = (long) (Math.max(2.2D, gov.frameBaselineMs()) * 1_000_000.0D);
            if (initialLoad) {
                long scaled = (long) (baselineNs * 0.16D);
                return Math.max(380_000L, Math.min(1_300_000L, scaled));
            }
            if (lvl == FrameGuard.Level.SEVERE || hitch) {
                long scaled = (long) (baselineNs * 0.14D);
                return Math.max(280_000L, Math.min(1_100_000L, scaled));
            }
            if (lvl == FrameGuard.Level.MILD || gov.isFramePressured() || localSpike) {
                long scaled = (long) (baselineNs * 0.20D);
                return Math.max(360_000L, Math.min(2_400_000L, scaled));
            }
            if (turningFast) {
                long scaled = (long) (baselineNs * 0.20D);
                return Math.max(360_000L, Math.min(2_400_000L, scaled));
            }
            if (movingFast) {
                long scaled = (long) (baselineNs * 0.24D);
                return Math.max(500_000L, Math.min(3_500_000L, scaled));
            }
            long scaled = (long) (baselineNs * 0.22D);
            return Math.max(420_000L, Math.min(2_800_000L, scaled));
        }

        long baselineNs = (long) (Math.max(4.0D, gov.frameBaselineMs()) * 1_000_000.0D);
        if (lvl == FrameGuard.Level.SEVERE || hitch) {
            long scaled = (long) (baselineNs * 0.18D);
            return Math.max(1_000_000L, Math.min(1_500_000L, scaled));
        }
        if (initialLoad || lvl == FrameGuard.Level.MILD || gov.isFramePressured() || localSpike) {
            if (turningFast) {
                long scaled = (long) (baselineNs * 0.20D);
                return Math.max(1_200_000L, Math.min(1_800_000L, scaled));
            }
            long scaled = (long) (baselineNs * 0.24D);
            return Math.max(1_500_000L, Math.min(2_400_000L, scaled));
        }
        if (turningFast) {
            long scaled = (long) (baselineNs * 0.22D);
            return Math.max(1_400_000L, Math.min(2_200_000L, scaled));
        }
        if (movingFast) {
            long scaled = (long) (baselineNs * 0.38D);
            return Math.max(3_200_000L, Math.min(4_500_000L, scaled));
        }
        long scaled = (long) (baselineNs * 0.30D);
        return Math.max(2_200_000L, Math.min(3_500_000L, scaled));
    }

    public static void beginFrameStreamingBudget(long totalBudgetNs) {
        long prevTotal = streamingBudgetTotalNs;
        long prevSpent = streamingBudgetSpentNs;
        long debtNs = 0L;
        if (prevTotal > 0L && prevSpent > prevTotal) {
            debtNs = Math.min(prevSpent - prevTotal, prevTotal >> 1);
        }
        streamingBudgetTotalNs = Math.max(0L, totalBudgetNs);
        streamingBudgetSpentNs = debtNs;
    }

    public static long remainingStreamingBudgetNs(long subsystemCapNs) {
        long cap = Math.max(0L, subsystemCapNs);
        long total = streamingBudgetTotalNs;
        if (total <= 0L) {
            return cap;
        }
        long remaining = total - streamingBudgetSpentNs;
        if (remaining <= 0L) {
            return 0L;
        }
        return Math.min(cap, remaining);
    }

    public static void consumeStreamingBudget(long elapsedNs) {
        if (elapsedNs > 0L) {
            streamingBudgetSpentNs += elapsedNs;
        }
    }

    public static boolean isStreamingBudgetExhausted() {
        return streamingBudgetTotalNs > 0L && streamingBudgetSpentNs >= streamingBudgetTotalNs;
    }

    public double smoothedSpeedBps() {
        return this.smoothedSpeedBps;
    }

    public boolean isMovingFast() {
        return this.smoothedSpeedBps > FAST_MOVEMENT_THRESHOLD_BPS;
    }

    public boolean isTurningFast() {
        long until = snapTurnUntilNs;
        return this.smoothedTurnDegPerSec > FAST_TURN_THRESHOLD_DPS
                || (until != 0L && (until - System.nanoTime()) > 0L);
    }

    public void updateCameraMotion(
            double camX,
            double camY,
            double camZ,
            float yaw,
            float pitch,
            long nowNs
    ) {
        long prevNs = this.prevCamNs;
        if (!Double.isNaN(this.prevCamX) && prevNs != 0L) {
            long dtNs = nowNs - prevNs;
            if (dtNs > 0L) {
                double dtSec = dtNs * 1.0E-9D;
                double dx = camX - this.prevCamX;
                double dy = camY - this.prevCamY;
                double dz = camZ - this.prevCamZ;
                double distSq = dx * dx + dy * dy + dz * dz;
                if (distSq < 256.0D * 256.0D) {
                    if (dtSec > 0.5D) {
                        this.smoothedSpeedBps = Math.sqrt(distSq) / dtSec;
                    } else if (dtSec >= 1.0E-4D) {
                        double speedBps = Math.sqrt(distSq) / dtSec;
                        // ~100ms time constant regardless of FPS
                        double alpha = dtSec / (dtSec + 0.095D);
                        this.smoothedSpeedBps += alpha * (speedBps - this.smoothedSpeedBps);
                    }
                    if (this.smoothedSpeedBps > FAST_MOVEMENT_THRESHOLD_BPS) {
                        long until = nowNs + 1_500_000_000L;
                        recentFastMoveUntilNs = until == 0L ? 1L : until;
                    }
                }
                if (!Float.isNaN(this.prevCamYaw) && Float.isFinite(yaw) && Float.isFinite(pitch)) {
                    double dYaw = yaw - this.prevCamYaw;
                    dYaw = ((dYaw + 180.0D) % 360.0D + 360.0D) % 360.0D - 180.0D;
                    double dPitch = pitch - this.prevCamPitch;
                    double deg = Math.sqrt(dYaw * dYaw + dPitch * dPitch);
                    if (Double.isFinite(deg)) {
                        if (dtSec >= 1.0E-4D && dtSec <= 0.5D) {
                            double clampedDeg = Math.min(deg, 180.0D);
                            double turnDps = clampedDeg / dtSec;
                            if (clampedDeg >= 6.0D || turnDps >= 180.0D) {
                                long until = nowNs + 160_000_000L;
                                snapTurnUntilNs = until == 0L ? 1L : until;
                            }
                            double alpha = turnDps > this.smoothedTurnDegPerSec
                                    ? dtSec / (dtSec + 0.035D)
                                    : dtSec / (dtSec + 0.140D);
                            this.smoothedTurnDegPerSec += alpha * (turnDps - this.smoothedTurnDegPerSec);
                        } else if (dtSec > 0.5D) {
                            this.smoothedTurnDegPerSec = 0.0D;
                        }
                    }
                }
            }
        }
        this.prevCamX = camX;
        this.prevCamY = camY;
        this.prevCamZ = camZ;
        if (Float.isFinite(yaw) && Float.isFinite(pitch)) {
            this.prevCamYaw = yaw;
            this.prevCamPitch = pitch;
        }
        this.prevCamNs = nowNs;
    }

    public void onWorldReset() {
        FrameGuard.get().resetSession();
        com.chunking.engine.base.core.LiveStats.get().resetSession();
        FrameGuard.get().notifyWorldLoadStart();
        this.prevCamX = Double.NaN;
        this.prevCamY = Double.NaN;
        this.prevCamZ = Double.NaN;
        this.prevCamYaw = Float.NaN;
        this.prevCamPitch = Float.NaN;
        this.prevCamNs = 0L;
        this.smoothedSpeedBps = 0.0D;
        this.smoothedTurnDegPerSec = 0.0D;
        streamingBudgetTotalNs = INITIAL_WORLD_LOAD_BUDGET_NS;
        streamingBudgetSpentNs = 0L;
        lastRenderFrameNs = 0L;
        localFrameEwmaNs = 16_666_667L;
        renderPassEwmaNs = 4_000_000L;
        localSpikeCooldownFrames = 0;
        guiTransitionUntilNs = 0L;
        snapTurnUntilNs = 0L;
        clientPacketQueueSize = 0;
        clientLightQueueSize = 0;
        recentFastMoveUntilNs = 0L;
        renderPipelineBusy = false;
        clientRenderLoad = 0.0F;
        totalPktChunkNs = 0L;
        totalLightPollNs = 0L;
        totalLightRunNs = 0L;
        DebugHud.resetDisplay();
    }

    // widen option range/codec for >32 render distance
    public static void applyWidenedRenderDistanceRange(net.minecraft.client.OptionInstance<Integer> renderDistance) {
        if (renderDistance == null) {
            return;
        }
        int maxRadius = ModConfig.maxSliderRenderDistance();
        net.minecraft.client.OptionInstance.IntRange widenedRange =
                new net.minecraft.client.OptionInstance.IntRange(2, maxRadius, false);
        @SuppressWarnings("unchecked")
        com.chunking.engine.client.mixin.accessor.OptionInstanceAccessor<Integer> accessor =
                (com.chunking.engine.client.mixin.accessor.OptionInstanceAccessor<Integer>) (Object) renderDistance;
        accessor.chunking$setValues(widenedRange);
        accessor.chunking$setCodec(widenedRange.codec());
        Integer current = renderDistance.get();
        if (current != null && current > maxRadius) {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.levelRenderer != null) {
                renderDistance.set(maxRadius);
            }
        }
    }

    public static void refreshRenderDistanceSlider() {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.options != null) {
            applyWidenedRenderDistanceRange(mc.options.renderDistance());
        }
    }
}
