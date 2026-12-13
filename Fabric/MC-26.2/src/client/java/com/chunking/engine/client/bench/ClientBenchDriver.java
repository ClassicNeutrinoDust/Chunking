package com.chunking.engine.client.bench;

import com.chunking.engine.ChunkingMod;
import com.chunking.engine.client.ClientRuntime;
import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.LiveStats;
import com.chunking.engine.scheduler.FrameGuard;
import com.chunking.engine.scheduler.LoadPacer;
import com.chunking.engine.scheduler.TaskQueue;
import com.chunking.engine.scheduler.TickBudget;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.InactivityFpsLimit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;

import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

// Self-contained, zero-overhead automated live-client benchmark driver. Completely inert unless
// -Dchunking.client_bench=true is passed at launch. Works identically in both active mode and
// -Dchunking.passive=true mode for apples-to-apples comparisons.
public final class ClientBenchDriver {
    public static final boolean ENABLED = Boolean.getBoolean("chunking.client_bench");
    private static final boolean XRAY_WATCHDOG = Boolean.getBoolean("chunking.client_bench_xray");
    private static final boolean RAPID_CAMERA_PAN = Boolean.getBoolean("chunking.client_bench_pan");
    private static final boolean SPARK_PROFILE = Boolean.getBoolean("chunking.client_bench_spark");

    private static final String WORLD_NAME = "chunking_bench_world";
    private static final long WORLD_SEED = Long.getLong("chunking.client_bench_seed", 114862964781274189L);
    private static final double START_X = parseDoubleProp("chunking.client_bench_start_x", 0.0D);
    private static final double START_Y = 115.0D;
    private static final double START_Z = parseDoubleProp("chunking.client_bench_start_z", 0.0D);
    private static final float FIXED_YAW = 180.0F;
    private static final float FIXED_PITCH = 15.0F;
    private static final double FLIGHT_SPEED_BPS = parseSpeedBps();
    private static final double FLIGHT_BLOCKS_PER_TICK = -(FLIGHT_SPEED_BPS / 20.0D);
    private static final int BENCH_RD = parseBenchRd();

    private static double parseDoubleProp(String key, double fallback) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            double v = Double.parseDouble(raw.trim());
            return Double.isFinite(v) ? v : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static double parseSpeedBps() {
        String raw = System.getProperty("chunking.client_bench_speed_bps");
        if (raw == null || raw.isBlank()) {
            return 42.0D;
        }
        try {
            double v = Double.parseDouble(raw.trim());
            return Double.isFinite(v) && v > 0.0D ? v : 42.0D;
        } catch (NumberFormatException ignored) {
            return 42.0D;
        }
    }

    private static int parseBenchRd() {
        int rd = Integer.getInteger("chunking.client_bench_rd", 16);
        return Math.max(4, Math.min(32, rd));
    }

    private static final long WARMUP_DURATION_NS =
            Math.max(0L, Long.getLong("chunking.client_bench_warmup_sec", 8L)) * 1_000_000_000L;
    private static final long PHASE1_DURATION_NS = 15_000_000_000L;
    private static final long PHASE2_DURATION_SEC = Math.max(12L, Long.getLong("chunking.client_bench_flight_sec", 20L));
    private static final long PHASE2_DURATION_NS = PHASE2_DURATION_SEC * 1_000_000_000L;

    private static final int MAX_FRAME_SAMPLES = 65_536;
    private static final int MAX_TICK_SAMPLES = 4_096;

    private enum Phase {
        WAITING_TITLE,
        WAITING_WORLD,
        WARMUP,
        PHASE1_STATIONARY,
        PHASE2_FLIGHT,
        WAITING_SPARK_FLUSH,
        DONE
    }

    private static Phase phase = Phase.WAITING_TITLE;
    private static boolean registered;
    private static boolean worldCreateTriggered;
    private static long phaseStartNs;
    private static long sparkFlushStartNs;
    private static long lastFrameNs;
    private static double flightZ = START_Z;
    private static int lastServerTickCount = -1;

    private static final long[] phase1FramesNs = ENABLED ? new long[MAX_FRAME_SAMPLES] : null;
    private static final long[] phase2FramesNs = ENABLED ? new long[MAX_FRAME_SAMPLES] : null;
    private static int phase1FrameCount;
    private static int phase2FrameCount;

    private static final long[] phase1ServerTicksNs = ENABLED ? new long[MAX_TICK_SAMPLES] : null;
    private static final long[] phase2ServerTicksNs = ENABLED ? new long[MAX_TICK_SAMPLES] : null;
    private static int phase1TickCount;
    private static int phase2TickCount;

    private static final AtomicLong clientChunksLoaded = new AtomicLong();
    private static long phase1StartServerSent;
    private static long phase2StartServerSent;
    private static long phase1StartClientChunks;
    private static long phase2StartClientChunks;

    private static List<GarbageCollectorMXBean> gcBeans;
    private static long p1StartGcCount;
    private static long p1StartGcTimeMs;
    private static long p1EndGcCount;
    private static long p1EndGcTimeMs;
    private static long p2StartGcCount;
    private static long p2StartGcTimeMs;

    private static volatile Thread renderThread;
    private static volatile Thread serverThread;
    private static volatile long activeFrameStartNs;
    private static volatile long activeFrameId;
    private static long prevFrameGcCount;
    private static long prevFrameGcTimeMs;
    private static final List<String> spikeLogs = ENABLED ? new ArrayList<>(64) : null;
    private static final List<String> phase2Timeline = ENABLED ? new ArrayList<>(32) : null;
    private static long secBucketStartNs;
    private static int secBucketFrameStartIdx;
    private static long secBucketClientChunks;
    private static long secBucketServerSent;
    private static long secBucketMinorCount;
    private static long secBucketMinorMs;
    private static long secBucketMajorCount;
    private static long secBucketMajorMs;
    private static long secBucketPktNs;
    private static long secBucketLightPollNs;
    private static long secBucketLightRunNs;
    private static int secIndex;
    private static int secBusySamples;
    private static int secTickSamples;
    private static boolean watchdogStarted;

    private ClientBenchDriver() {}

    // Registers tick/chunk/HUD hooks only when ENABLED is true.
    public static void register() {
        if (!ENABLED || registered) {
            return;
        }
        registered = true;
        gcBeans = new ArrayList<>();
        try {
            for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
                gcBeans.add(bean);
            }
        } catch (Throwable ignored) {
        }

        ClientChunkEvents.CHUNK_LOAD.register((world, chunk) -> clientChunksLoaded.incrementAndGet());

        // Ensures frame timing works even when -Dchunking.passive=true skips LevelRendererMixin.
        HudElementRegistry.attachElementBefore(
                VanillaHudElements.CHAT,
                Identifier.fromNamespaceAndPath("chunking", "client_bench_probe"),
                (graphics, deltaTracker) -> onFrame(System.nanoTime())
        );

        ClientTickEvents.END_CLIENT_TICK.register(ClientBenchDriver::onClientTick);
        if (XRAY_WATCHDOG) {
            startWatchdog();
        }
        ChunkingMod.LOGGER.info(
                "[CLIENT-BENCH] Enabled (label={}, passive={})",
                System.getProperty("chunking.client_bench_label", "v31"),
                Boolean.getBoolean("chunking.passive")
        );
    }

    private static void startWatchdog() {
        if (!ENABLED || watchdogStarted) {
            return;
        }
        watchdogStarted = true;
        Thread t = new Thread(() -> {
            long lastDumpedFrameId = -1L;
            while (phase != Phase.DONE) {
                try {
                    Thread.sleep(5L);
                } catch (InterruptedException ignored) {
                    return;
                }
                Phase current = phase;
                if (current != Phase.PHASE1_STATIONARY && current != Phase.PHASE2_FLIGHT) {
                    continue;
                }
                long frameStart = activeFrameStartNs;
                long frameId = activeFrameId;
                if (frameStart == 0L || frameId == lastDumpedFrameId) {
                    continue;
                }
                long stallNs = System.nanoTime() - frameStart;
                if (stallNs < 14_000_000L) {
                    continue;
                }
                lastDumpedFrameId = frameId;
                double elapsedSec = phaseStartNs != 0L ? (System.nanoTime() - phaseStartNs) / 1_000_000_000.0D : 0.0D;
                String rStack = formatStack(renderThread, 12);
                String sStack = formatStack(serverThread, 8);
                String line = String.format(Locale.ROOT,
                        "[WATCHDOG-FRAME] phase=%s t=%.2fs stall=%.1fms inFlight=%d loadPacer=%d srvLast=%.2fms | R=[%s] | S=[%s]",
                        current.name(), elapsedSec, stallNs / 1_000_000.0D,
                        TaskQueue.inFlightCount(), LoadPacer.pendingCount(), TickBudget.lastRecordedTickMs(),
                        rStack, sStack);
                recordSpikeLog(line);
            }
        }, "Chunking-SpikeWatchdog");
        t.setDaemon(true);
        t.setPriority(Thread.MAX_PRIORITY - 1);
        t.start();
    }

    private static void recordSpikeLog(String line) {
        if (spikeLogs == null) {
            return;
        }
        synchronized (spikeLogs) {
            if (spikeLogs.size() < 40) {
                spikeLogs.add(line);
            }
        }
    }

    private static String formatStack(Thread thread, int maxFrames) {
        if (thread == null) {
            return "null";
        }
        StackTraceElement[] trace;
        try {
            trace = thread.getStackTrace();
        } catch (Throwable ignored) {
            return "err";
        }
        StringBuilder sb = new StringBuilder(160);
        int limit = Math.min(maxFrames, trace.length);
        for (int i = 0; i < limit; i++) {
            if (i > 0) sb.append(" <- ");
            StackTraceElement el = trace[i];
            String cls = el.getClassName();
            int dot = cls.lastIndexOf('.');
            sb.append(dot >= 0 ? cls.substring(dot + 1) : cls).append('.').append(el.getMethodName()).append(':').append(el.getLineNumber());
        }
        return sb.toString();
    }

    // Called once per rendered frame from the single HudElementRegistry probe.
    public static void onFrame(long nowNs) {
        if (!ENABLED) {
            return;
        }
        Phase current = phase;
        if (current != Phase.PHASE1_STATIONARY && current != Phase.PHASE2_FLIGHT) {
            lastFrameNs = nowNs;
            activeFrameStartNs = 0L;
            return;
        }
        activeFrameStartNs = nowNs;
        activeFrameId++;
        if (RAPID_CAMERA_PAN) {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.player != null) {
                float yaw = currentYaw(nowNs);
                float pitch = currentPitch(nowNs);
                mc.player.setYRot(yaw);
                mc.player.setXRot(pitch);
                mc.player.yRotO = yaw;
                mc.player.xRotO = pitch;
            }
        }
        long prev = lastFrameNs;
        lastFrameNs = nowNs;
        if (prev == 0L) {
            long[] gc = snapshotGc();
            prevFrameGcCount = gc[0];
            prevFrameGcTimeMs = gc[1];
            return;
        }
        long dtNs = nowNs - prev;
        if (dtNs <= 0L || dtNs > 5_000_000_000L) {
            return;
        }
        if (dtNs > 15_000_000L) {
            long[] gc = snapshotGc();
            long gcDC = gc[0] - prevFrameGcCount;
            long gcDT = gc[1] - prevFrameGcTimeMs;
            prevFrameGcCount = gc[0];
            prevFrameGcTimeMs = gc[1];
            double elapsedSec = phaseStartNs != 0L ? (nowNs - phaseStartNs) / 1_000_000_000.0D : 0.0D;
            recordSpikeLog(String.format(Locale.ROOT,
                    "[FRAME-SPIKE] phase=%s t=%.2fs dt=%.2fms gcDelta=%d/%dms srvLast=%.2fms inFlight=%d loadPacer=%d",
                    current.name(), elapsedSec, dtNs / 1_000_000.0D, gcDC, gcDT,
                    TickBudget.lastRecordedTickMs(), TaskQueue.inFlightCount(), LoadPacer.pendingCount()));
        }
        if (current == Phase.PHASE1_STATIONARY) {
            if (phase1FrameCount < MAX_FRAME_SAMPLES) {
                phase1FramesNs[phase1FrameCount++] = dtNs;
            }
        } else {
            if (phase2FrameCount < MAX_FRAME_SAMPLES) {
                phase2FramesNs[phase2FrameCount++] = dtNs;
            }
        }
    }

    private static void onClientTick(Minecraft mc) {
        if (mc == null || phase == Phase.DONE) {
            return;
        }
        if (renderThread == null) {
            renderThread = Thread.currentThread();
        }
        if (serverThread == null && mc.getSingleplayerServer() != null) {
            serverThread = mc.getSingleplayerServer().getRunningThread();
        }
        if (mc.getFramerateLimitTracker() != null) {
            mc.getFramerateLimitTracker().onInputReceived();
        }
        switch (phase) {
            case WAITING_TITLE -> handleWaitingTitle(mc);
            case WAITING_WORLD -> handleWaitingWorld(mc);
            case WARMUP -> handleWarmup(mc);
            case PHASE1_STATIONARY -> handlePhase1(mc);
            case PHASE2_FLIGHT -> handlePhase2(mc);
            case WAITING_SPARK_FLUSH -> handleWaitingSparkFlush(mc);
            case DONE -> {}
        }
    }

    private static void handleWaitingTitle(Minecraft mc) {
        if (worldCreateTriggered || mc.gui == null || !(mc.gui.screen() instanceof TitleScreen titleScreen)) {
            return;
        }
        forceUncappedBenchOptions(mc);
        worldCreateTriggered = true;
        Path saveDir = mc.gameDirectory.toPath().resolve("saves").resolve(WORLD_NAME);
        deleteDirectoryQuietly(saveDir);

        LevelSettings settings = new LevelSettings(
                WORLD_NAME,
                GameType.CREATIVE,
                new LevelSettings.DifficultySettings(Difficulty.PEACEFUL, false, false),
                true,
                WorldDataConfiguration.DEFAULT
        );
        WorldOptions options = new WorldOptions(WORLD_SEED, true, false);
        ChunkingMod.LOGGER.info("[CLIENT-BENCH] Creating fresh world '{}' (seed={})", WORLD_NAME, WORLD_SEED);
        mc.createWorldOpenFlows().createFreshLevel(
                WORLD_NAME,
                settings,
                options,
                WorldPresets::createNormalWorldDimensions,
                titleScreen
        );
        phase = Phase.WAITING_WORLD;
    }

    private static void handleWaitingWorld(Minecraft mc) {
        if (mc.player == null || mc.level == null || mc.getSingleplayerServer() == null) {
            return;
        }
        if (mc.gui != null && mc.gui.screen() != null) {
            return;
        }
        forceUncappedBenchOptions(mc);
        IntegratedServer server = mc.getSingleplayerServer();
        server.execute(() -> {
            CommandSourceStack src = server.createCommandSourceStack();
            runCommandQuietly(server, src, "gamemode creative @a");
            runCommandQuietly(server, src, "gamerule advance_time false");
            runCommandQuietly(server, src, "gamerule advance_weather false");
            runCommandQuietly(server, src, "gamerule doDaylightCycle false");
            runCommandQuietly(server, src, "gamerule doWeatherCycle false");
            runCommandQuietly(server, src, "time set 6000");
            runCommandQuietly(server, src, "weather clear");
            runCommandQuietly(server, src, "tp @a 0 115 0 180 15");
        });
        holdPlayerPose(mc, START_X, START_Y, START_Z);
        phaseStartNs = System.nanoTime();
        lastFrameNs = phaseStartNs;
        phase = Phase.WARMUP;
        ChunkingMod.LOGGER.info("[CLIENT-BENCH] World ready. Starting {}s warmup...", WARMUP_DURATION_NS / 1_000_000_000L);
    }

    private static void handleWarmup(Minecraft mc) {
        holdPlayerPose(mc, START_X, START_Y, START_Z);
        long now = System.nanoTime();
        if (now - phaseStartNs >= WARMUP_DURATION_NS) {
            long[] gc = snapshotGc();
            p1StartGcCount = gc[0];
            p1StartGcTimeMs = gc[1];
            phase1FrameCount = 0;
            phase1TickCount = 0;
            phase1StartClientChunks = clientChunksLoaded.get();
            phase1StartServerSent = LiveStats.get().totalServerChunksSent();
            IntegratedServer server = mc.getSingleplayerServer();
            lastServerTickCount = server != null ? server.getTickCount() : -1;
            lastFrameNs = now;
            phaseStartNs = now;
            phase = Phase.PHASE1_STATIONARY;
            ChunkingMod.LOGGER.info("[CLIENT-BENCH] Starting Phase 1 (Stationary High-FPS, 15s)...");
        }
    }

    private static void handlePhase1(Minecraft mc) {
        holdPlayerPose(mc, START_X, START_Y, START_Z);
        harvestServerTicks(mc, phase1ServerTicksNs, true);
        long now = System.nanoTime();
        if (now - phaseStartNs >= PHASE1_DURATION_NS) {
            long[] gc = snapshotGc();
            p1EndGcCount = gc[0];
            p1EndGcTimeMs = gc[1];
            p2StartGcCount = gc[0];
            p2StartGcTimeMs = gc[1];
            phase2FrameCount = 0;
            phase2TickCount = 0;
            phase2StartClientChunks = clientChunksLoaded.get();
            phase2StartServerSent = LiveStats.get().totalServerChunksSent();
            if (phase2Timeline != null) {
                phase2Timeline.clear();
            }
            long[] gcSplit = snapshotGcSplit();
            secBucketStartNs = now;
            secBucketFrameStartIdx = 0;
            secBucketClientChunks = phase2StartClientChunks;
            secBucketServerSent = phase2StartServerSent;
            secBucketMinorCount = gcSplit[0];
            secBucketMinorMs = gcSplit[1];
            secBucketMajorCount = gcSplit[2];
            secBucketMajorMs = gcSplit[3];
            secBucketPktNs = ClientRuntime.totalPktChunkNs();
            secBucketLightPollNs = ClientRuntime.totalLightPollNs();
            secBucketLightRunNs = ClientRuntime.totalLightRunNs();
            secIndex = 0;
            secBusySamples = 0;
            secTickSamples = 0;
            flightZ = START_Z;
            IntegratedServer server = mc.getSingleplayerServer();
            lastServerTickCount = server != null ? server.getTickCount() : -1;
            if (SPARK_PROFILE && server != null) {
                String sparkCmd = "spark profiler start --thread * --timeout " + PHASE2_DURATION_SEC + " --save-to-file";
                ChunkingMod.LOGGER.info("[CLIENT-BENCH] Starting Spark profiler: /{}", sparkCmd);
                server.execute(() -> runCommandQuietly(server, server.createCommandSourceStack(), sparkCmd));
            }
            lastFrameNs = now;
            phaseStartNs = now;
            phase = Phase.PHASE2_FLIGHT;
            ChunkingMod.LOGGER.info("[CLIENT-BENCH] Starting Phase 2 (Live Flight {} bps north, {}s)...",
                    String.format(Locale.ROOT, "%.0f", FLIGHT_SPEED_BPS), PHASE2_DURATION_SEC);
        }
    }

    private static void handlePhase2(Minecraft mc) {
        flightZ += FLIGHT_BLOCKS_PER_TICK;
        holdPlayerPose(mc, START_X, START_Y, flightZ);
        harvestServerTicks(mc, phase2ServerTicksNs, false);
        secTickSamples++;
        if (FrameGuard.get().isClientRenderPipelineBusy()) {
            secBusySamples++;
        }
        long now = System.nanoTime();
        if (phase2Timeline != null && (now - secBucketStartNs) >= 1_000_000_000L) {
            recordTimelineBucket(mc, now);
        }
        if (now - phaseStartNs >= PHASE2_DURATION_NS) {
            if (phase2Timeline != null && phase2FrameCount > secBucketFrameStartIdx) {
                recordTimelineBucket(mc, now);
            }
            double actualPhase2Sec = (now - phaseStartNs) / 1_000_000_000.0D;
            long[] gc = snapshotGc();
            long p2EndGcCount = gc[0];
            long p2EndGcTimeMs = gc[1];
            long p2ClientChunks = clientChunksLoaded.get() - phase2StartClientChunks;
            long p2ServerSent = LiveStats.get().totalServerChunksSent() - phase2StartServerSent;
            String report = buildReport(
                    mc,
                    actualPhase2Sec,
                    p2ClientChunks,
                    p2ServerSent,
                    p1EndGcCount - p1StartGcCount,
                    p1EndGcTimeMs - p1StartGcTimeMs,
                    p2EndGcCount - p2StartGcCount,
                    p2EndGcTimeMs - p2StartGcTimeMs
            );
            System.out.println(report);
            ChunkingMod.LOGGER.info("\n{}", report);
            writeReport(mc, report);
            if (SPARK_PROFILE) {
                sparkFlushStartNs = System.nanoTime();
                phase = Phase.WAITING_SPARK_FLUSH;
                ChunkingMod.LOGGER.info("[CLIENT-BENCH] Waiting 7s for Spark profiler flush...");
            } else {
                phase = Phase.DONE;
                mc.stop();
            }
        }
    }

    private static void handleWaitingSparkFlush(Minecraft mc) {
        holdPlayerPose(mc, START_X, START_Y, flightZ);
        if (System.nanoTime() - sparkFlushStartNs >= 7_000_000_000L) {
            phase = Phase.DONE;
            mc.stop();
        }
    }

    private static float currentYaw(long nowNs) {
        if (!RAPID_CAMERA_PAN || phaseStartNs == 0L
                || (phase != Phase.PHASE1_STATIONARY && phase != Phase.PHASE2_FLIGHT)) {
            return FIXED_YAW;
        }
        double sec = (nowNs - phaseStartNs) * 1.0E-9D;
        return (float) (FIXED_YAW + 180.0D * Math.sin(sec * 6.5D) + 65.0D * Math.cos(sec * 13.7D));
    }

    private static float currentPitch(long nowNs) {
        if (!RAPID_CAMERA_PAN || phaseStartNs == 0L
                || (phase != Phase.PHASE1_STATIONARY && phase != Phase.PHASE2_FLIGHT)) {
            return FIXED_PITCH;
        }
        double sec = (nowNs - phaseStartNs) * 1.0E-9D;
        return (float) Math.max(-65.0D, Math.min(65.0D, 10.0D + 40.0D * Math.sin(sec * 4.3D) + 15.0D * Math.cos(sec * 9.1D)));
    }

    private static void holdPlayerPose(Minecraft mc, double x, double y, double z) {
        LocalPlayer player = mc.player;
        if (player == null) {
            return;
        }
        long nowNs = System.nanoTime();
        float yaw = currentYaw(nowNs);
        float pitch = currentPitch(nowNs);
        if (!player.getAbilities().flying) {
            player.getAbilities().flying = true;
            player.onUpdateAbilities();
        }
        player.setPos(x, y, z);
        player.setDeltaMovement(0.0D, 0.0D, 0.0D);
        player.setYRot(yaw);
        player.setXRot(pitch);
        player.yRotO = yaw;
        player.xRotO = pitch;

        IntegratedServer server = mc.getSingleplayerServer();
        if (server != null) {
            final double targetZ = z;
            final float targetYaw = yaw;
            final float targetPitch = pitch;
            server.execute(() -> {
                for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
                    if (!sp.getAbilities().flying) {
                        sp.getAbilities().flying = true;
                        sp.onUpdateAbilities();
                    }
                    sp.setPos(x, y, targetZ);
                    sp.setDeltaMovement(0.0D, 0.0D, 0.0D);
                    sp.setYRot(targetYaw);
                    sp.setXRot(targetPitch);
                }
            });
        }
    }

    private static void harvestServerTicks(Minecraft mc, long[] target, boolean isPhase1) {
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            return;
        }
        int curTick = server.getTickCount();
        long[] ring = server.getTickTimesNanos();
        if (ring == null || ring.length == 0) {
            return;
        }
        if (lastServerTickCount < 0) {
            lastServerTickCount = curTick;
            return;
        }
        int delta = curTick - lastServerTickCount;
        if (delta <= 0) {
            return;
        }
        int start = Math.max(lastServerTickCount + 1, curTick - ring.length + 1);
        for (int t = start; t <= curTick; t++) {
            long ns = ring[Math.floorMod(t, ring.length)];
            if (ns <= 0L) {
                continue;
            }
            if (ns > 20_000_000L) {
                long[] gc = snapshotGc();
                recordSpikeLog(String.format(Locale.ROOT,
                        "[MSPT-SPIKE] phase=%s tick=%.2fms inFlight=%d loadPacer=%d gcTotal=%d/%dms",
                        isPhase1 ? "P1" : "P2", ns / 1_000_000.0D,
                        TaskQueue.inFlightCount(), LoadPacer.pendingCount(), gc[0], gc[1]));
            }
            if (isPhase1) {
                if (phase1TickCount < MAX_TICK_SAMPLES) {
                    target[phase1TickCount++] = ns;
                }
            } else {
                if (phase2TickCount < MAX_TICK_SAMPLES) {
                    target[phase2TickCount++] = ns;
                }
            }
        }
        lastServerTickCount = curTick;
    }

    private static void forceUncappedBenchOptions(Minecraft mc) {
        if (mc.options == null) {
            return;
        }
        mc.options.enableVsync().set(false);
        mc.options.framerateLimit().set(260);
        mc.options.renderDistance().set(BENCH_RD);
        mc.options.simulationDistance().set(12);
        mc.options.inactivityFpsLimit().set(InactivityFpsLimit.MINIMIZED);
        mc.options.pauseOnLostFocus = false;
    }

    private static String buildReport(
            Minecraft mc,
            double phase2Sec,
            long p2ClientChunks,
            long p2ServerSent,
            long p1GcCount,
            long p1GcMs,
            long p2GcCount,
            long p2GcMs
    ) {
        String label = System.getProperty("chunking.client_bench_label", "v31");
        boolean passive = Boolean.getBoolean("chunking.passive");
        boolean vsync = mc.options != null && Boolean.TRUE.equals(mc.options.enableVsync().get());
        int maxFps = mc.options != null ? mc.options.framerateLimit().get() : -1;
        int rd = mc.options != null ? mc.options.renderDistance().get() : -1;
        int sd = mc.options != null ? mc.options.simulationDistance().get() : -1;
        String inactivity = mc.options != null && mc.options.inactivityFpsLimit().get() != null
                ? mc.options.inactivityFpsLimit().get().name()
                : "unknown";
        double p2ClientCps = phase2Sec > 0.0D ? p2ClientChunks / phase2Sec : 0.0D;
        double p2ServerCps = phase2Sec > 0.0D ? p2ServerSent / phase2Sec : 0.0D;

        StringBuilder sb = new StringBuilder(1024);
        sb.append("[CLIENT-BENCH] === ").append(label)
                .append(" (passive=").append(passive)
                .append(", seed=").append(WORLD_SEED)
                .append(", vsync=").append(vsync)
                .append(", maxFps=").append(maxFps)
                .append(", RD=").append(rd)
                .append(", SD=").append(sd)
                .append(", inactivity=").append(inactivity)
                .append(", pan=").append(RAPID_CAMERA_PAN)
                .append(", client_fps_optimizations=").append(ModConfig.CLIENT_FPS_OPTIMIZATIONS)
                .append(") ===\n");
        appendPhaseStats(sb, "Phase 1 (Stationary 15s)", phase1FramesNs, phase1FrameCount,
                phase1ServerTicksNs, phase1TickCount, p1GcCount, p1GcMs);
        appendPhaseStats(sb,
                String.format(Locale.ROOT, "Phase 2 (Flight %.0fbps %ds)", FLIGHT_SPEED_BPS, PHASE2_DURATION_SEC),
                phase2FramesNs, phase2FrameCount,
                phase2ServerTicksNs, phase2TickCount, p2GcCount, p2GcMs);
        sb.append(String.format(Locale.ROOT,
                "[CLIENT-BENCH] Flight Chunks: clientLoaded=%d (%.1f cps) | serverSent=%d (%.1f cps) | distance=%.1f blocks\n",
                p2ClientChunks, p2ClientCps, p2ServerSent, p2ServerCps, Math.abs(flightZ - START_Z)));
        sb.append("[CLIENT-BENCH] Phase1 clientChunksLoaded=")
                .append(phase2StartClientChunks - phase1StartClientChunks)
                .append(" serverSent=").append(phase2StartServerSent - phase1StartServerSent)
                .append("\n");
        if (phase2Timeline != null && !phase2Timeline.isEmpty()) {
            sb.append("[CLIENT-BENCH] === PHASE 2 PER-SECOND TIMELINE ===\n");
            for (String line : phase2Timeline) {
                sb.append(line).append("\n");
            }
        }
        if (spikeLogs != null) {
            synchronized (spikeLogs) {
                sb.append("[CLIENT-BENCH] === SPIKE DIAGNOSTICS (count=").append(spikeLogs.size()).append(") ===\n");
                for (String line : spikeLogs) {
                    sb.append(line).append("\n");
                }
            }
        }
        return sb.toString();
    }

    private static void appendPhaseStats(
            StringBuilder sb,
            String name,
            long[] framesNs,
            int frameCount,
            long[] ticksNs,
            int tickCount,
            long gcCount,
            long gcMs
    ) {
        if (frameCount <= 0) {
            sb.append("[CLIENT-BENCH] ").append(name).append(": no frames recorded\n");
            return;
        }
        long[] sortedF = Arrays.copyOf(framesNs, frameCount);
        Arrays.sort(sortedF);
        double sumMs = 0.0D;
        int spikes16 = 0;
        int spikes20 = 0;
        for (long ns : sortedF) {
            double ms = ns / 1_000_000.0D;
            sumMs += ms;
            if (ms > 16.67D) spikes16++;
            if (ms > 20.0D) spikes20++;
        }
        double avgMs = sumMs / frameCount;
        double avgFps = avgMs > 0.0D ? 1000.0D / avgMs : 0.0D;
        double p50Ms = percentileMs(sortedF, 0.50D);
        double p95Ms = percentileMs(sortedF, 0.95D);
        double p99Ms = percentileMs(sortedF, 0.99D);
        double maxMs = sortedF[frameCount - 1] / 1_000_000.0D;
        double low1Fps = tailLowFps(sortedF, 0.01D);
        double low01Fps = tailLowFps(sortedF, 0.001D);

        double srvAvg = 0.0D;
        double srvP95 = 0.0D;
        double srvMax = 0.0D;
        if (tickCount > 0) {
            long[] sortedT = Arrays.copyOf(ticksNs, tickCount);
            Arrays.sort(sortedT);
            double tSum = 0.0D;
            for (long ns : sortedT) {
                tSum += ns / 1_000_000.0D;
            }
            srvAvg = tSum / tickCount;
            srvP95 = percentileMs(sortedT, 0.95D);
            srvMax = sortedT[tickCount - 1] / 1_000_000.0D;
        }

        sb.append(String.format(Locale.ROOT,
                "[CLIENT-BENCH] %s | frames=%d | FPS avg=%.1f 1%%low=%.1f 0.1%%low=%.1f | frame(ms) p50=%.2f p95=%.2f p99=%.2f max=%.2f | spikes(>16.67ms=%d, >20ms=%d) | MSPT(ticks=%d) avg=%.2f p95=%.2f max=%.2f | GC=%d (%dms)\n",
                name, frameCount, avgFps, low1Fps, low01Fps, p50Ms, p95Ms, p99Ms, maxMs,
                spikes16, spikes20, tickCount, srvAvg, srvP95, srvMax, gcCount, gcMs));
    }

    private static double percentileMs(long[] sortedNs, double p) {
        if (sortedNs.length == 0) return 0.0D;
        int idx = Math.min(sortedNs.length - 1, Math.max(0, (int) Math.floor(p * (sortedNs.length - 1))));
        return sortedNs[idx] / 1_000_000.0D;
    }

    private static double tailLowFps(long[] sortedNs, double fraction) {
        int n = sortedNs.length;
        if (n == 0) return 0.0D;
        int count = Math.max(1, (int) Math.ceil(n * fraction));
        double sumMs = 0.0D;
        for (int i = n - count; i < n; i++) {
            sumMs += sortedNs[i] / 1_000_000.0D;
        }
        double avgMs = sumMs / count;
        return avgMs > 0.0D ? 1000.0D / avgMs : 0.0D;
    }

    private static void recordTimelineBucket(Minecraft mc, long nowNs) {
        secIndex++;
        int fCount = Math.max(0, phase2FrameCount - secBucketFrameStartIdx);
        double secAvgFps = 0.0D;
        double secP99Ms = 0.0D;
        double secMaxMs = 0.0D;
        if (fCount > 0) {
            long[] slice = Arrays.copyOfRange(phase2FramesNs, secBucketFrameStartIdx, phase2FrameCount);
            Arrays.sort(slice);
            double sumMs = 0.0D;
            for (long ns : slice) {
                sumMs += ns / 1_000_000.0D;
            }
            double avgMs = sumMs / fCount;
            secAvgFps = avgMs > 0.0D ? 1000.0D / avgMs : 0.0D;
            secP99Ms = percentileMs(slice, 0.99D);
            secMaxMs = slice[fCount - 1] / 1_000_000.0D;
        }
        long curClientCh = clientChunksLoaded.get();
        long curServerCh = LiveStats.get().totalServerChunksSent();
        long dClientCh = curClientCh - secBucketClientChunks;
        long dServerCh = curServerCh - secBucketServerSent;
        long[] gcSplit = snapshotGcSplit();
        long dMinC = gcSplit[0] - secBucketMinorCount;
        long dMinMs = gcSplit[1] - secBucketMinorMs;
        long dMajC = gcSplit[2] - secBucketMajorCount;
        long dMajMs = gcSplit[3] - secBucketMajorMs;
        long curPktNs = ClientRuntime.totalPktChunkNs();
        long curLpNs = ClientRuntime.totalLightPollNs();
        long curLrNs = ClientRuntime.totalLightRunNs();
        double dPktMs = (curPktNs - secBucketPktNs) / 1_000_000.0D;
        double dLpMs = (curLpNs - secBucketLightPollNs) / 1_000_000.0D;
        double dLrMs = (curLrNs - secBucketLightRunNs) / 1_000_000.0D;
        int cliLoaded = mc.level != null ? mc.level.getChunkSource().getLoadedChunksCount() : -1;
        int srvLoaded = (mc.getSingleplayerServer() != null && mc.getSingleplayerServer().overworld() != null)
                ? mc.getSingleplayerServer().overworld().getChunkSource().getLoadedChunksCount()
                : -1;
        int pktQ = ClientRuntime.clientPacketQueueSize();
        int lightQ = ClientRuntime.clientLightQueueSize();
        float rLoad = ClientRuntime.clientRenderLoad();
        long heapUsedMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024L * 1024L);
        int busyPct = secTickSamples > 0 ? (secBusySamples * 100 / secTickSamples) : 0;
        String biome = "?";
        if (mc.level != null && mc.player != null) {
            var holder = mc.level.getBiome(mc.player.blockPosition());
            biome = holder.unwrapKey().map(k -> k.identifier().getPath()).orElse("?");
        }
        phase2Timeline.add(String.format(Locale.ROOT,
                "[SEC %2d] fps=%5.1f p99=%5.2fms max=%5.2fms | ch=%3d/%3d cliCh=%4d srvCh=%4d | q=%2d/%3d rMs(p/lp/lr)=%4.1f/%4.1f/%4.1f | mspt=%5.2f inF=%2d lp=%2d | gov=%-6s busy=%3d%% rLoad=%.2f | gcMin=%d/%dms | z=%6.0f biome=%s",
                secIndex, secAvgFps, secP99Ms, secMaxMs,
                dClientCh, dServerCh, cliLoaded, srvLoaded,
                pktQ, lightQ, dPktMs, dLpMs, dLrMs,
                TickBudget.lastRecordedTickMs(), TaskQueue.inFlightCount(), LoadPacer.pendingCount(),
                FrameGuard.get().level().name(), busyPct, rLoad,
                dMinC, dMinMs,
                flightZ, biome));
        secBucketStartNs = nowNs;
        secBucketFrameStartIdx = phase2FrameCount;
        secBucketClientChunks = curClientCh;
        secBucketServerSent = curServerCh;
        secBucketMinorCount = gcSplit[0];
        secBucketMinorMs = gcSplit[1];
        secBucketMajorCount = gcSplit[2];
        secBucketMajorMs = gcSplit[3];
        secBucketPktNs = curPktNs;
        secBucketLightPollNs = curLpNs;
        secBucketLightRunNs = curLrNs;
        secBusySamples = 0;
        secTickSamples = 0;
    }

    private static long[] snapshotGcSplit() {
        long minC = 0L, minMs = 0L, majC = 0L, majMs = 0L;
        if (gcBeans != null) {
            for (GarbageCollectorMXBean bean : gcBeans) {
                long c = bean.getCollectionCount();
                long t = bean.getCollectionTime();
                if (c < 0L) c = 0L;
                if (t < 0L) t = 0L;
                String name = bean.getName();
                if (name != null && (name.contains("Major") || name.contains("Old"))) {
                    majC += c;
                    majMs += t;
                } else {
                    minC += c;
                    minMs += t;
                }
            }
        }
        return new long[]{minC, minMs, majC, majMs};
    }

    private static long[] snapshotGc() {
        long count = 0L;
        long timeMs = 0L;
        if (gcBeans != null) {
            for (GarbageCollectorMXBean bean : gcBeans) {
                long c = bean.getCollectionCount();
                long t = bean.getCollectionTime();
                if (c > 0L) count += c;
                if (t > 0L) timeMs += t;
            }
        }
        return new long[]{count, timeMs};
    }

    private static void writeReport(Minecraft mc, String report) {
        String outProp = System.getProperty("chunking.client_bench_out");
        Path outPath = (outProp != null && !outProp.isBlank())
                ? Path.of(outProp)
                : mc.gameDirectory.toPath().resolve("client_bench_result.txt");
        try {
            Path parent = outPath.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(outPath, report, StandardCharsets.UTF_8);
            ChunkingMod.LOGGER.info("[CLIENT-BENCH] Wrote report to {}", outPath.toAbsolutePath());
        } catch (IOException e) {
            ChunkingMod.LOGGER.warn("[CLIENT-BENCH] Failed to write report to {}: {}", outPath, e.toString());
        }
    }

    private static void runCommandQuietly(IntegratedServer server, CommandSourceStack src, String cmd) {
        try {
            server.getCommands().performPrefixedCommand(src, cmd);
        } catch (Throwable ignored) {
        }
    }

    private static void deleteDirectoryQuietly(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
