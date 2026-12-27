package com.chunking.engine.client.bench;

import com.chunking.engine.ChunkingMod;
import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.LiveStats;
import com.chunking.engine.client.ClientRuntime;
import com.chunking.engine.scheduler.FrameGuard;
import com.chunking.engine.scheduler.LoadPacer;
import com.chunking.engine.scheduler.TaskQueue;
import com.chunking.engine.scheduler.TickBudget;
import com.sun.management.OperatingSystemMXBean;
import com.sun.management.ThreadMXBean;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.InactivityFpsLimit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;

import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.ThreadInfo;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

// Automated hidden-window benchmark driver supporting multi-phase 5+ minute real-world gameplay
// suites (stationary, sprinting, fast flight with turns, elytra dive/glide, jungle+rain, rapid
// 360 panning + GUI open/close). Works identically in active Chunking, passive, and C2ME bench-only modes.
public final class ClientBenchDriver {
    public static final boolean ENABLED = Boolean.getBoolean("chunking.client_bench");
    private static final boolean BENCH_ONLY = Boolean.getBoolean("chunking.bench_only");
    private static final boolean PASSIVE = Boolean.getBoolean("chunking.passive");
    private static final boolean CHUNKING_ACTIVE = !BENCH_ONLY && !PASSIVE;
    private static final boolean XRAY_WATCHDOG = Boolean.getBoolean("chunking.client_bench_xray");
    private static final boolean SPARK_PROFILE = Boolean.getBoolean("chunking.client_bench_spark");
    private static final boolean SPARK_ALLOC = Boolean.getBoolean("chunking.client_bench_spark_alloc");
    private static final String SUITE = System.getProperty("chunking.client_bench_suite", "full_5m").trim().toLowerCase(Locale.ROOT);

    private static final String WORLD_NAME = "chunking_bench_world";
    private static final long WORLD_SEED = Long.getLong("chunking.client_bench_seed", 114862964781274189L);
    private static final double START_X = parseDoubleProp("chunking.client_bench_start_x", 0.0D);
    private static final double START_Y = 115.0D;
    private static final double START_Z = parseDoubleProp("chunking.client_bench_start_z", 0.0D);
    private static final int BENCH_RD = Math.max(4, Math.min(64, Integer.getInteger("chunking.client_bench_rd", 12)));
    private static final int BENCH_SD = Math.max(4, Math.min(32, Integer.getInteger("chunking.client_bench_sd", 8)));
    private static final long WARMUP_NS = Math.max(0L, Long.getLong("chunking.client_bench_warmup_sec", 10L)) * 1_000_000_000L;

    private enum State {
        WAITING_TITLE,
        WAITING_WORLD,
        WARMUP,
        RUNNING_PHASE,
        WAITING_SPARK_FLUSH,
        DONE
    }

    private static final class LongBuffer {
        long[] data;
        int size;

        LongBuffer(int initialCap) {
            this.data = new long[initialCap];
        }

        void add(long v) {
            if (size == data.length) {
                data = Arrays.copyOf(data, data.length << 1);
            }
            data[size++] = v;
        }

        long[] toArray() {
            return Arrays.copyOf(data, size);
        }
    }

    private static final class IntBuffer {
        int[] data;
        int size;

        IntBuffer(int initialCap) {
            this.data = new int[initialCap];
        }

        void add(int v) {
            if (size == data.length) {
                data = Arrays.copyOf(data, data.length << 1);
            }
            data[size++] = v;
        }

        int[] toArray() {
            return Arrays.copyOf(data, size);
        }
    }

    private static final class SpikeEntry {
        final double dtMs;
        final String text;

        SpikeEntry(double dtMs, String text) {
            this.dtMs = dtMs;
            this.text = text;
        }
    }

    private static final class PhaseSpec {
        final String id;
        final String label;
        final long durationNs;

        PhaseSpec(String id, String label, int durationSec) {
            this.id = id;
            this.label = label;
            this.durationNs = durationSec * 1_000_000_000L;
        }
    }

    private static final class PhaseMetrics {
        final PhaseSpec spec;
        final LongBuffer framesNs = new LongBuffer(32_768);
        final LongBuffer ticksNs = new LongBuffer(4_096);
        final IntBuffer pktQ = new IntBuffer(2_048);
        final IntBuffer lightQ = new IntBuffer(2_048);
        final IntBuffer chunksPerSec = new IntBuffer(128);
        long lastChunkCountSample;
        long lastChunkTickSample;
        long lastChunkLoadedNs;
        long lastSecBucketNs;
        long maxChunkGapNs;
        int stallCount1500ms;
        boolean inCurrentStall;
        long startNs;
        long endNs;
        long startClientChunks;
        long endClientChunks;
        long startServerSent;
        long endServerSent;
        long startGcCount;
        long startGcMs;
        long endGcCount;
        long endGcMs;
        long startAllocBytes;
        long endAllocBytes;
        long startHeapSumMb;
        long heapSamples;
        long peakHeapMb;
        double procCpuSum;
        double sysCpuSum;
        int cpuSamples;
        int lastTickCount = -1;
        Map<Long, Long> startThreadCpu = new HashMap<>();
        long renderCpuDeltaNs;
        long serverCpuDeltaNs;
        long chunkingWorkerCpuDeltaNs;
        long sodiumCpuDeltaNs;
        double distanceTraveled;
        int guiOpens;
        boolean rainEnabled;
        String biomeHint = "?";

        PhaseMetrics(PhaseSpec spec) {
            this.spec = spec;
        }
    }

    private static final PhaseSpec[] PHASES = buildPhaseSpecs();
    private static State state = State.WAITING_TITLE;
    private static int phaseIdx;
    private static PhaseMetrics activePhase;
    private static boolean registered;
    private static boolean worldCreateTriggered;
    private static long stateStartNs;
    private static long lastFrameNs;
    private static long sparkFlushStartNs;
    private static long sparkBaselineMtimeMs;
    private static long sparkCandidateSize = -1L;
    private static long sparkCandidateStableNs;

    private static double curX = START_X;
    private static double curY = START_Y;
    private static double curZ = START_Z;
    private static float curYaw = 180.0F;
    private static float curPitch = 15.0F;
    private static double headingRad = -Math.PI * 0.5D; // north (-Z)
    private static int phaseTicks;
    private static double jungleBaseX = START_X + 1200.0D;
    private static double jungleBaseZ = START_Z - 1200.0D;
    private static boolean jungleLocated;

    private static final AtomicLong clientChunksLoaded = new AtomicLong();
    private static final List<PhaseMetrics> completedPhases = ENABLED ? new ArrayList<>() : null;
    private static final LongBuffer warmupFrames = ENABLED ? new LongBuffer(4_096) : null;
    private static final List<SpikeEntry> topSpikes = ENABLED ? new ArrayList<>(32) : null;
    private static final List<String> watchdogLogs = ENABLED ? new ArrayList<>(32) : null;

    private static List<GarbageCollectorMXBean> gcBeans;
    private static MemoryMXBean memoryBean;
    private static OperatingSystemMXBean osBean;
    private static ThreadMXBean threadBean;

    private static volatile Thread renderThread;
    private static volatile Thread serverThread;
    private static volatile long activeFrameStartNs;
    private static volatile long activeFrameId;
    private static volatile String activePhaseName = "INIT";
    private static volatile double latestProcCpuPct = -1.0D;
    private static volatile double latestSysCpuPct = -1.0D;
    private static boolean watchdogStarted;
    private static boolean cpuSamplerStarted;

    private ClientBenchDriver() {}

    private static PhaseSpec[] buildPhaseSpecs() {
        if ("fly_100bps".equals(SUITE)) {
            return new PhaseSpec[]{
                    new PhaseSpec("F1_Straight100bps", "Straight 100bps Creative Fly", 30),
                    new PhaseSpec("F2_Curved100bps", "Curved 100bps Region Crossings", 30),
                    new PhaseSpec("F3_ElytraCruise60bps", "Elytra 60bps Cruise", 30)
            };
        }
        if ("quick_90s".equals(SUITE)) {
            return new PhaseSpec[]{
                    new PhaseSpec("P1_Stationary", "Stationary Baseline", 12),
                    new PhaseSpec("P2_SprintJump", "Surface Sprint+Jump", 18),
                    new PhaseSpec("P3_FlightTurns", "Flight 36bps + Turns", 18),
                    new PhaseSpec("P4_Elytra", "Elytra Dive/Glide", 18),
                    new PhaseSpec("P5_JungleRain", "Jungle Canopy + Rain", 12),
                    new PhaseSpec("P6_PanAndGui", "360 Pan + GUI", 12)
            };
        }
        return new PhaseSpec[]{
                new PhaseSpec("P1_Stationary", "Stationary Baseline", 20),
                new PhaseSpec("P2_SprintJump", "Surface Sprint+Jump", 60),
                new PhaseSpec("P3_FlightTurns", "Flight 36bps + Turns", 60),
                new PhaseSpec("P4_Elytra", "Elytra Dive/Glide", 60),
                new PhaseSpec("P5_JungleRain", "Jungle Canopy + Rain", 60),
                new PhaseSpec("P6_PanAndGui", "360 Pan + GUI", 60)
        };
    }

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

    public static void register() {
        if (!ENABLED || registered) {
            return;
        }
        registered = true;
        gcBeans = new ArrayList<>();
        try {
            gcBeans.addAll(ManagementFactory.getGarbageCollectorMXBeans());
            memoryBean = ManagementFactory.getMemoryMXBean();
            if (ManagementFactory.getOperatingSystemMXBean() instanceof OperatingSystemMXBean o) {
                osBean = o;
            }
            if (ManagementFactory.getThreadMXBean() instanceof ThreadMXBean t) {
                threadBean = t;
                try {
                    t.setThreadCpuTimeEnabled(true);
                    t.setThreadAllocatedMemoryEnabled(true);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }

        ClientChunkEvents.CHUNK_LOAD.register((world, chunk) -> clientChunksLoaded.incrementAndGet());
        HudElementRegistry.attachElementBefore(
                VanillaHudElements.CHAT,
                Identifier.fromNamespaceAndPath("chunking", "client_bench_probe"),
                (graphics, deltaTracker) -> onFrame(System.nanoTime())
        );
        ClientTickEvents.END_CLIENT_TICK.register(ClientBenchDriver::onClientTick);
        if (XRAY_WATCHDOG) {
            startWatchdog();
        }
        startCpuSampler();
        ChunkingMod.LOGGER.info(
                "[CLIENT-BENCH] Enabled (label={}, suite={}, passive={}, bench_only={}, rd={}, sd={})",
                System.getProperty("chunking.client_bench_label", "v48"), SUITE, PASSIVE, BENCH_ONLY, BENCH_RD, BENCH_SD);
    }

    private static void startCpuSampler() {
        if (!ENABLED || cpuSamplerStarted || osBean == null) {
            return;
        }
        cpuSamplerStarted = true;
        // PDH CPU load queries block 20-40ms on Windows; keep them strictly off the Render thread.
        Thread t = new Thread(() -> {
            while (state != State.DONE) {
                try {
                    double p = osBean.getProcessCpuLoad();
                    double s = osBean.getCpuLoad();
                    if (p >= 0.0D) latestProcCpuPct = p * 100.0D;
                    if (s >= 0.0D) latestSysCpuPct = s * 100.0D;
                    Thread.sleep(500L);
                } catch (InterruptedException ignored) {
                    return;
                } catch (Throwable ignored) {
                }
            }
        }, "Chunking-BenchCpuSampler");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private static void startWatchdog() {
        if (!ENABLED || watchdogStarted) {
            return;
        }
        watchdogStarted = true;
        Thread t = new Thread(() -> {
            long lastDumpedId = -1L;
            while (state != State.DONE) {
                try {
                    Thread.sleep(5L);
                } catch (InterruptedException ignored) {
                    return;
                }
                if (state != State.RUNNING_PHASE) {
                    continue;
                }
                long fStart = activeFrameStartNs;
                long fId = activeFrameId;
                if (fStart == 0L || fId == lastDumpedId) {
                    continue;
                }
                long stallNs = System.nanoTime() - fStart;
                if (stallNs < 22_000_000L) {
                    continue;
                }
                lastDumpedId = fId;
                String rStack = formatStack(renderThread, 14);
                String sStack = formatStack(serverThread, 8);
                String line = String.format(Locale.ROOT,
                        "[WATCHDOG] phase=%s stall=%.1fms inF=%d lp=%d srvLast=%.2fms | R=[%s] | S=[%s]",
                        activePhaseName, stallNs / 1_000_000.0D,
                        CHUNKING_ACTIVE ? TaskQueue.inFlightCount() : -1,
                        CHUNKING_ACTIVE ? LoadPacer.pendingCount() : -1,
                        CHUNKING_ACTIVE ? TickBudget.lastRecordedTickMs() : -1.0D,
                        rStack, sStack);
                synchronized (watchdogLogs) {
                    if (watchdogLogs.size() < 40) {
                        watchdogLogs.add(line);
                    }
                }
            }
        }, "Chunking-SpikeWatchdog");
        t.setDaemon(true);
        t.setPriority(Thread.MAX_PRIORITY - 1);
        t.start();
    }

    private static String formatStack(Thread thread, int maxFrames) {
        if (thread == null) {
            return "null";
        }
        try {
            StackTraceElement[] trace = thread.getStackTrace();
            StringBuilder sb = new StringBuilder(192);
            int limit = Math.min(maxFrames, trace.length);
            for (int i = 0; i < limit; i++) {
                if (i > 0) sb.append(" <- ");
                StackTraceElement el = trace[i];
                String cls = el.getClassName();
                int dot = cls.lastIndexOf('.');
                sb.append(dot >= 0 ? cls.substring(dot + 1) : cls)
                        .append('.').append(el.getMethodName())
                        .append(':').append(el.getLineNumber());
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "err";
        }
    }

    public static void onFrame(long nowNs) {
        if (!ENABLED) {
            return;
        }
        if (state == State.WARMUP) {
            activeFrameStartNs = 0L;
            long prev = lastFrameNs;
            lastFrameNs = nowNs;
            if (prev != 0L && warmupFrames != null) {
                long dtNs = nowNs - prev;
                if (dtNs > 0L && dtNs <= 5_000_000_000L) {
                    warmupFrames.add(dtNs);
                }
            }
            return;
        }
        if (state != State.RUNNING_PHASE || activePhase == null) {
            lastFrameNs = nowNs;
            activeFrameStartNs = 0L;
            return;
        }
        activeFrameStartNs = nowNs;
        activeFrameId++;

        if ("P6_PanAndGui".equals(activePhase.spec.id)) {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.player != null) {
                double sec = (nowNs - activePhase.startNs) * 1.0E-9D;
                float yaw = (float) (sec * 360.0D);
                float pitch = (float) Math.max(-65.0D, Math.min(65.0D, 35.0D * Math.sin(sec * 5.2D)));
                mc.player.setYRot(yaw);
                mc.player.setXRot(pitch);
                mc.player.yRotO = yaw;
                mc.player.xRotO = pitch;
            }
        }

        long prev = lastFrameNs;
        lastFrameNs = nowNs;
        if (prev == 0L) {
            return;
        }
        long dtNs = nowNs - prev;
        if (dtNs <= 0L || dtNs > 5_000_000_000L) {
            return;
        }
        activePhase.framesNs.add(dtNs);
        double dtMs = dtNs / 1_000_000.0D;
        if (dtMs > 22.0D) {
            recordTopSpike(dtMs, activePhase, (nowNs - activePhase.startNs) * 1.0E-9D);
        }
    }

    private static void recordTopSpike(double dtMs, PhaseMetrics pm, double tSec) {
        int pkt = CHUNKING_ACTIVE ? ClientRuntime.clientPacketQueueSize() : -1;
        int lgt = CHUNKING_ACTIVE ? ClientRuntime.clientLightQueueSize() : -1;
        double mspt = CHUNKING_ACTIVE ? TickBudget.lastRecordedTickMs() : -1.0D;
        String line = String.format(Locale.ROOT,
                "[SPIKE] phase=%s t=%.2fs dt=%.2fms pktQ=%d lightQ=%d mspt=%.2fms biome=%s pos=(%.0f,%.0f,%.0f)",
                pm.spec.id, tSec, dtMs, pkt, lgt, mspt, pm.biomeHint, curX, curY, curZ);
        synchronized (topSpikes) {
            if (topSpikes.size() < 20) {
                topSpikes.add(new SpikeEntry(dtMs, line));
                topSpikes.sort((a, b) -> Double.compare(b.dtMs, a.dtMs));
            } else if (dtMs > topSpikes.get(topSpikes.size() - 1).dtMs) {
                topSpikes.set(topSpikes.size() - 1, new SpikeEntry(dtMs, line));
                topSpikes.sort((a, b) -> Double.compare(b.dtMs, a.dtMs));
            }
        }
    }

    private static void onClientTick(Minecraft mc) {
        if (mc == null || state == State.DONE) {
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
        switch (state) {
            case WAITING_TITLE -> handleWaitingTitle(mc);
            case WAITING_WORLD -> handleWaitingWorld(mc);
            case WARMUP -> handleWarmup(mc);
            case RUNNING_PHASE -> handleRunningPhase(mc);
            case WAITING_SPARK_FLUSH -> handleWaitingSparkFlush(mc);
            case DONE -> {}
        }
    }

    private static void handleWaitingTitle(Minecraft mc) {
        if (worldCreateTriggered || mc.gui == null || !(mc.gui.screen() instanceof TitleScreen titleScreen)) {
            return;
        }
        forceBenchOptions(mc);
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
        state = State.WAITING_WORLD;
    }

    private static void handleWaitingWorld(Minecraft mc) {
        if (mc.player == null || mc.level == null || mc.getSingleplayerServer() == null) {
            return;
        }
        if (mc.gui != null && mc.gui.screen() != null) {
            return;
        }
        forceBenchOptions(mc);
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
            runCommandQuietly(server, src, String.format(Locale.ROOT, "tp @a %.1f %.1f %.1f 180 15", START_X, START_Y, START_Z));
        });
        curX = START_X;
        curY = START_Y;
        curZ = START_Z;
        applyPose(mc, curX, curY, curZ, 180.0F, 15.0F, true, false, false);
        stateStartNs = System.nanoTime();
        lastFrameNs = stateStartNs;
        if (warmupFrames != null) {
            warmupFrames.size = 0;
        }
        state = State.WARMUP;
        ChunkingMod.LOGGER.info("[CLIENT-BENCH] World ready. Starting {}s warmup...", WARMUP_NS / 1_000_000_000L);
    }

    private static void handleWarmup(Minecraft mc) {
        applyPose(mc, curX, curY, curZ, 180.0F, 15.0F, true, false, false);
        if (System.nanoTime() - stateStartNs < WARMUP_NS) {
            return;
        }
        if (SPARK_PROFILE || SPARK_ALLOC) {
            IntegratedServer server = mc.getSingleplayerServer();
            if (server != null) {
                sparkBaselineMtimeMs = newestSparkProfileMtimeMs(mc);
                String cmd = SPARK_ALLOC ? "spark profiler start --alloc --thread *" : "spark profiler start --thread *";
                ChunkingMod.LOGGER.info("[CLIENT-BENCH] Starting Spark profiler: /{}", cmd);
                server.execute(() -> runCommandQuietly(server, server.createCommandSourceStack(), cmd));
            }
        }
        phaseIdx = 0;
        startPhase(mc, PHASES[0]);
        state = State.RUNNING_PHASE;
    }

    private static void startPhase(Minecraft mc, PhaseSpec spec) {
        PhaseMetrics pm = new PhaseMetrics(spec);
        long now = System.nanoTime();
        pm.startNs = now;
        pm.startClientChunks = clientChunksLoaded.get();
        pm.lastChunkCountSample = pm.startClientChunks;
        pm.lastChunkTickSample = pm.startClientChunks;
        pm.lastChunkLoadedNs = now;
        pm.lastSecBucketNs = now;
        pm.startServerSent = CHUNKING_ACTIVE ? LiveStats.get().totalServerChunksSent() : 0L;
        long[] gc = snapshotGc();
        pm.startGcCount = gc[0];
        pm.startGcMs = gc[1];
        pm.startAllocBytes = totalAllocatedBytes();
        pm.startThreadCpu = snapshotThreadCpuTimes();
        IntegratedServer server = mc.getSingleplayerServer();
        pm.lastTickCount = server != null ? server.getTickCount() : -1;
        activePhase = pm;
        activePhaseName = spec.id;
        phaseTicks = 0;
        lastFrameNs = now;

        if ("P4_Elytra".equals(spec.id) || "F3_ElytraCruise60bps".equals(spec.id)) {
            if (server != null) {
                server.execute(() -> {
                    for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
                        sp.setItemSlot(EquipmentSlot.CHEST, new ItemStack(Items.ELYTRA));
                    }
                });
            }
        } else if ("P5_JungleRain".equals(spec.id) && server != null) {
            server.execute(() -> runCommandQuietly(server, server.createCommandSourceStack(), "weather clear"));
        } else if ("P6_PanAndGui".equals(spec.id) && server != null) {
            server.execute(() -> runCommandQuietly(server, server.createCommandSourceStack(), "weather clear"));
        }
        ChunkingMod.LOGGER.info("[CLIENT-BENCH] Starting {} ({}, {}s)...", spec.id, spec.label, spec.durationNs / 1_000_000_000L);
    }

    private static void locateJungle(IntegratedServer server) {
        try {
            ServerLevel level = server.overworld();
            TagKey<Biome> jungleTag = TagKey.create(Registries.BIOME, Identifier.withDefaultNamespace("is_jungle"));
            var result = level.findClosestBiome3d(
                    holder -> holder.is(jungleTag),
                    BlockPos.containing(curX, 90, curZ),
                    3200,
                    32,
                    64
            );
            if (result != null) {
                BlockPos pos = result.getFirst();
                jungleBaseX = pos.getX();
                jungleBaseZ = pos.getZ();
                ChunkingMod.LOGGER.info("[CLIENT-BENCH] Located jungle biome at ({}, {})", jungleBaseX, jungleBaseZ);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void finishActivePhase(Minecraft mc, long now) {
        PhaseMetrics pm = activePhase;
        pm.endNs = now;
        pm.endClientChunks = clientChunksLoaded.get();
        pm.endServerSent = CHUNKING_ACTIVE ? LiveStats.get().totalServerChunksSent() : 0L;
        long[] gc = snapshotGc();
        pm.endGcCount = gc[0];
        pm.endGcMs = gc[1];
        pm.endAllocBytes = totalAllocatedBytes();
        accumulateThreadCpuDeltas(pm);
        completedPhases.add(pm);
        if (mc.gui != null && mc.gui.screen() instanceof PauseScreen) {
            mc.gui.setScreen(null);
        }
    }

    private static void handleRunningPhase(Minecraft mc) {
        PhaseMetrics pm = activePhase;
        phaseTicks++;
        double prevX = curX;
        double prevZ = curZ;
        IntegratedServer server = mc.getSingleplayerServer();

        switch (pm.spec.id) {
            case "F1_Straight100bps" -> {
                double speed = 100.0D / 20.0D;
                curX += Math.cos(headingRad) * speed;
                curZ += Math.sin(headingRad) * speed;
                curY = 120.0D;
                curYaw = (float) Math.toDegrees(Math.atan2(-Math.cos(headingRad), Math.sin(headingRad)));
                curPitch = 10.0F;
                applyPose(mc, curX, curY, curZ, curYaw, curPitch, true, false, false);
            }
            case "F2_Curved100bps" -> {
                double speed = 100.0D / 20.0D;
                headingRad += Math.sin(phaseTicks * 0.025D) * 0.025D;
                curX += Math.cos(headingRad) * speed;
                curZ += Math.sin(headingRad) * speed;
                curY = 122.0D + Math.sin(phaseTicks * 0.04D) * 6.0D;
                curYaw = (float) Math.toDegrees(Math.atan2(-Math.cos(headingRad), Math.sin(headingRad)));
                curPitch = 12.0F;
                applyPose(mc, curX, curY, curZ, curYaw, curPitch, true, false, false);
            }
            case "F3_ElytraCruise60bps" -> {
                double t = phaseTicks / 20.0D;
                double speed = 60.0D / 20.0D;
                headingRad += Math.cos(t * 0.30D) * 0.015D;
                curX += Math.cos(headingRad) * speed;
                curZ += Math.sin(headingRad) * speed;
                double prevY = curY;
                double targetY = 128.0D + 30.0D * Math.sin(t * 0.5D);
                curY += Math.max(-3.0D, Math.min(3.0D, targetY - curY));
                curYaw = (float) Math.toDegrees(Math.atan2(-Math.cos(headingRad), Math.sin(headingRad)));
                curPitch = (float) Math.max(-45.0D, Math.min(45.0D, -(curY - prevY) * 16.0D));
                applyPose(mc, curX, curY, curZ, curYaw, curPitch, false, false, true);
            }
            case "P1_Stationary" -> applyPose(mc, curX, curY, curZ, 180.0F, 15.0F, true, false, false);
            case "P2_SprintJump" -> {
                double speed = 5.6D / 20.0D; // sprint speed ~5.6 b/s
                headingRad += Math.sin(phaseTicks * 0.03D) * 0.015D;
                curX += Math.cos(headingRad) * speed;
                curZ += Math.sin(headingRad) * speed;
                double groundY = sampleGroundY(mc, curX, curZ, 80.0D);
                double jumpArc = (phaseTicks % 14 < 8) ? Math.sin((phaseTicks % 14) / 8.0D * Math.PI) * 1.25D : 0.0D;
                curY = groundY + jumpArc;
                curYaw = (float) Math.toDegrees(Math.atan2(-Math.cos(headingRad), Math.sin(headingRad)));
                curPitch = 5.0F;
                applyPose(mc, curX, curY, curZ, curYaw, curPitch, false, true, false);
            }
            case "P3_FlightTurns" -> {
                double speed = 36.0D / 20.0D;
                int leg = phaseTicks / 160;
                if (phaseTicks % 160 == 0 && phaseTicks > 0) {
                    headingRad += (leg % 2 == 0) ? Math.PI : Math.PI * 0.5D;
                }
                curX += Math.cos(headingRad) * speed;
                curZ += Math.sin(headingRad) * speed;
                curY = 112.0D + Math.sin(phaseTicks * 0.05D) * 8.0D;
                curYaw = (float) Math.toDegrees(Math.atan2(-Math.cos(headingRad), Math.sin(headingRad)));
                curPitch = 14.0F;
                applyPose(mc, curX, curY, curZ, curYaw, curPitch, true, false, false);
            }
            case "P4_Elytra" -> {
                double t = phaseTicks / 20.0D;
                double speed = (48.0D + 12.0D * Math.sin(t * 0.7D)) / 20.0D;
                headingRad += Math.cos(t * 0.35D) * 0.012D;
                curX += Math.cos(headingRad) * speed;
                curZ += Math.sin(headingRad) * speed;
                double prevY = curY;
                double targetY = 128.0D + 42.0D * Math.sin(t * 0.6D);
                curY += Math.max(-3.0D, Math.min(3.0D, targetY - curY));
                curYaw = (float) Math.toDegrees(Math.atan2(-Math.cos(headingRad), Math.sin(headingRad)));
                curPitch = (float) Math.max(-45.0D, Math.min(45.0D, -(curY - prevY) * 18.0D));
                applyPose(mc, curX, curY, curZ, curYaw, curPitch, false, false, true);
            }
            case "P5_JungleRain" -> {
                if (!pm.rainEnabled && phaseTicks >= (pm.spec.durationNs / 1_000_000_000L) * 10L && server != null) {
                    pm.rainEnabled = true;
                    server.execute(() -> runCommandQuietly(server, server.createCommandSourceStack(), "weather rain"));
                }
                double speed = 28.0D / 20.0D;
                headingRad += Math.sin(phaseTicks * 0.025D) * 0.01D;
                curX += Math.cos(headingRad) * speed;
                curZ += Math.sin(headingRad) * speed;
                double surface = sampleGroundY(mc, curX, curZ, 92.0D);
                double targetY = Math.max(95.0D, surface + 14.0D);
                curY += Math.max(-2.5D, Math.min(2.5D, targetY - curY));
                curYaw = (float) Math.toDegrees(Math.atan2(-Math.cos(headingRad), Math.sin(headingRad)));
                curPitch = 20.0F;
                applyPose(mc, curX, curY, curZ, curYaw, curPitch, true, false, false);
            }
            case "P6_PanAndGui" -> {
                double speed = 24.0D / 20.0D;
                curX += Math.cos(headingRad) * speed;
                curZ += Math.sin(headingRad) * speed;
                curY += Math.max(-2.5D, Math.min(2.5D, 110.0D - curY));
                applyPose(mc, curX, curY, curZ, curYaw, curPitch, true, false, false);
                if (mc.gui != null) {
                    if (phaseTicks % 240 == 120 && mc.gui.screen() == null) {
                        mc.gui.setScreen(new PauseScreen(true));
                        pm.guiOpens++;
                    } else if (phaseTicks % 240 == 145 && mc.gui.screen() instanceof PauseScreen) {
                        mc.gui.setScreen(null);
                    }
                }
            }
        }

        pm.distanceTraveled += Math.hypot(curX - prevX, curZ - prevZ);
        harvestServerTicks(mc, pm);
        if (CHUNKING_ACTIVE) {
            pm.pktQ.add(ClientRuntime.clientPacketQueueSize());
            pm.lightQ.add(ClientRuntime.clientLightQueueSize());
        }
        if (phaseTicks % 5 == 0) {
            if (memoryBean != null) {
                long usedMb = memoryBean.getHeapMemoryUsage().getUsed() / (1024L * 1024L);
                pm.startHeapSumMb += usedMb;
                pm.heapSamples++;
                if (usedMb > pm.peakHeapMb) pm.peakHeapMb = usedMb;
            }
            double pCpu = latestProcCpuPct;
            double sCpu = latestSysCpuPct;
            if (pCpu >= 0.0D && sCpu >= 0.0D) {
                pm.procCpuSum += pCpu;
                pm.sysCpuSum += sCpu;
                pm.cpuSamples++;
            }
            if (mc.level != null && mc.player != null) {
                Holder<Biome> holder = mc.level.getBiome(mc.player.blockPosition());
                pm.biomeHint = holder.unwrapKey().map(k -> k.identifier().getPath()).orElse("?");
            }
        }

        long now = System.nanoTime();
        long curCliChunks = clientChunksLoaded.get();
        if (curCliChunks > pm.lastChunkTickSample) {
            pm.lastChunkTickSample = curCliChunks;
            pm.lastChunkLoadedNs = now;
            pm.inCurrentStall = false;
        } else if (pm.distanceTraveled > 16.0D) {
            long gapNs = now - pm.lastChunkLoadedNs;
            if (gapNs > pm.maxChunkGapNs) {
                pm.maxChunkGapNs = gapNs;
            }
            if (gapNs >= 1_500_000_000L && !pm.inCurrentStall) {
                pm.stallCount1500ms++;
                pm.inCurrentStall = true;
            }
        }
        if (now - pm.lastSecBucketNs >= 1_000_000_000L) {
            pm.chunksPerSec.add((int) Math.max(0L, curCliChunks - pm.lastChunkCountSample));
            pm.lastChunkCountSample = curCliChunks;
            pm.lastSecBucketNs = now;
        }
        if (now - pm.startNs >= pm.spec.durationNs) {
            finishActivePhase(mc, now);
            phaseIdx++;
            if (phaseIdx < PHASES.length) {
                startPhase(mc, PHASES[phaseIdx]);
                return;
            }
            String report = buildReport(mc);
            System.out.println(report);
            ChunkingMod.LOGGER.info("\n{}", report);
            writeReport(mc, report);
            if (SPARK_PROFILE || SPARK_ALLOC) {
                sparkFlushStartNs = System.nanoTime();
                sparkCandidateSize = -1L;
                sparkCandidateStableNs = 0L;
                if (server != null) {
                    ChunkingMod.LOGGER.info("[CLIENT-BENCH] Stopping Spark profiler...");
                    server.execute(() -> runCommandQuietly(server, server.createCommandSourceStack(), "spark profiler stop --save-to-file"));
                }
                state = State.WAITING_SPARK_FLUSH;
            } else {
                state = State.DONE;
                mc.stop();
            }
        }
    }

    private static double sampleGroundY(Minecraft mc, double x, double z, double fallback) {
        if (mc.level == null) {
            return fallback;
        }
        int bx = (int) Math.floor(x);
        int bz = (int) Math.floor(z);
        int y = mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING, bx, bz);
        return (y > mc.level.getMinY() && y < mc.level.getMaxY()) ? y : fallback;
    }

    private static void applyPose(
            Minecraft mc,
            double x, double y, double z,
            float yaw, float pitch,
            boolean flying, boolean sprinting, boolean fallFlying
    ) {
        LocalPlayer player = mc.player;
        if (player == null) {
            return;
        }
        if (player.getAbilities().flying != flying) {
            player.getAbilities().flying = flying;
            player.onUpdateAbilities();
        }
        player.setSprinting(sprinting);
        player.setPos(x, y, z);
        player.setDeltaMovement(0.0D, 0.0D, 0.0D);
        if (!"P6_PanAndGui".equals(activePhaseName)) {
            player.setYRot(yaw);
            player.setXRot(pitch);
            player.yRotO = yaw;
            player.xRotO = pitch;
        }
        IntegratedServer server = mc.getSingleplayerServer();
        if (server != null) {
            server.execute(() -> {
                for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
                    if (sp.getAbilities().flying != flying) {
                        sp.getAbilities().flying = flying;
                        sp.onUpdateAbilities();
                    }
                    sp.setSprinting(sprinting);
                    sp.setPos(x, y, z);
                    sp.setDeltaMovement(0.0D, 0.0D, 0.0D);
                    sp.setYRot(yaw);
                    sp.setXRot(pitch);
                    if (fallFlying && !sp.isFallFlying()) {
                        sp.startFallFlying();
                    } else if (!fallFlying && sp.isFallFlying()) {
                        sp.stopFallFlying();
                    }
                }
            });
        }
    }

    private static void harvestServerTicks(Minecraft mc, PhaseMetrics pm) {
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            return;
        }
        int curTick = server.getTickCount();
        long[] ring = server.getTickTimesNanos();
        if (ring == null || ring.length == 0) {
            return;
        }
        if (pm.lastTickCount < 0) {
            pm.lastTickCount = curTick;
            return;
        }
        if (curTick <= pm.lastTickCount) {
            return;
        }
        int start = Math.max(pm.lastTickCount + 1, curTick - ring.length + 1);
        for (int t = start; t <= curTick; t++) {
            long ns = ring[Math.floorMod(t, ring.length)];
            if (ns > 0L) {
                pm.ticksNs.add(ns);
            }
        }
        pm.lastTickCount = curTick;
    }

    private static void handleWaitingSparkFlush(Minecraft mc) {
        long now = System.nanoTime();
        Path newest = findNewSparkProfile(mc, sparkBaselineMtimeMs);
        if (newest != null) {
            try {
                long size = Files.size(newest);
                if (size > 0L) {
                    if (size != sparkCandidateSize) {
                        sparkCandidateSize = size;
                        sparkCandidateStableNs = now;
                    } else if (now - sparkCandidateStableNs >= 500_000_000L) {
                        ChunkingMod.LOGGER.info("[CLIENT-BENCH] Spark profile flushed: {} ({} bytes)", newest.getFileName(), size);
                        state = State.DONE;
                        mc.stop();
                        return;
                    }
                }
            } catch (IOException ignored) {
            }
        }
        if (now - sparkFlushStartNs >= 25_000_000_000L) {
            ChunkingMod.LOGGER.info("[CLIENT-BENCH] Spark flush wait timed out after 25s.");
            state = State.DONE;
            mc.stop();
        }
    }

    private static long newestSparkProfileMtimeMs(Minecraft mc) {
        Path sparkDir = mc.gameDirectory.toPath().resolve("config").resolve("spark");
        if (!Files.isDirectory(sparkDir)) return 0L;
        long max = 0L;
        try (Stream<Path> s = Files.list(sparkDir)) {
            for (Path p : s.toList()) {
                if (p.getFileName().toString().endsWith(".sparkprofile")) {
                    max = Math.max(max, Files.getLastModifiedTime(p).toMillis());
                }
            }
        } catch (IOException ignored) {
        }
        return max;
    }

    private static Path findNewSparkProfile(Minecraft mc, long baselineMtimeMs) {
        Path sparkDir = mc.gameDirectory.toPath().resolve("config").resolve("spark");
        if (!Files.isDirectory(sparkDir)) return null;
        Path best = null;
        long bestMtime = baselineMtimeMs;
        try (Stream<Path> s = Files.list(sparkDir)) {
            for (Path p : s.toList()) {
                if (p.getFileName().toString().endsWith(".sparkprofile")) {
                    long m = Files.getLastModifiedTime(p).toMillis();
                    if (m > bestMtime) {
                        bestMtime = m;
                        best = p;
                    }
                }
            }
        } catch (IOException ignored) {
        }
        return best;
    }

    private static void forceBenchOptions(Minecraft mc) {
        if (mc.options == null) return;
        mc.options.enableVsync().set(false);
        mc.options.framerateLimit().set(260);
        mc.options.renderDistance().set(BENCH_RD);
        mc.options.simulationDistance().set(BENCH_SD);
        mc.options.inactivityFpsLimit().set(InactivityFpsLimit.MINIMIZED);
        mc.options.pauseOnLostFocus = false;
    }

    private static String buildReport(Minecraft mc) {
        String label = System.getProperty("chunking.client_bench_label", "v48");
        int rd = mc.options != null ? mc.options.renderDistance().get() : BENCH_RD;
        int sd = mc.options != null ? mc.options.simulationDistance().get() : BENCH_SD;

        LongBuffer allFrames = new LongBuffer(262_144);
        LongBuffer allTicks = new LongBuffer(16_384);
        long totalCliChunks = 0L;
        long totalSrvSent = 0L;
        long totalGcCount = 0L;
        long totalGcMs = 0L;
        long totalAllocBytes = 0L;
        double totalDurSec = 0.0D;
        double totalDist = 0.0D;

        StringBuilder sb = new StringBuilder(4096);
        sb.append("[CLIENT-BENCH] === ").append(label)
                .append(" (suite=").append(SUITE)
                .append(", mode=").append(BENCH_ONLY ? "BENCH_ONLY" : (PASSIVE ? "PASSIVE" : "CHUNKING"))
                .append(", seed=").append(WORLD_SEED)
                .append(", RD=").append(rd)
                .append(", SD=").append(sd)
                .append(", workers=").append(CHUNKING_ACTIVE ? ModConfig.WORLDGEN_WORKERS : -1)
                .append(") ===\n");
        sb.append("SEED: ").append(WORLD_SEED).append('\n');
        if (warmupFrames != null && warmupFrames.size > 0) {
            long[] sortedW = warmupFrames.toArray();
            Arrays.sort(sortedW);
            double wAvgMs = avgMs(sortedW);
            double wAvgFps = wAvgMs > 0.0D ? 1000.0D / wAvgMs : 0.0D;
            double wLow1 = tailLowFps(sortedW, 0.01D);
            double wLow01 = tailLowFps(sortedW, 0.001D);
            double wMaxMs = sortedW[sortedW.length - 1] / 1_000_000.0D;
            sb.append(String.format(Locale.ROOT,
                    "INITIAL_LOAD (0..%ds): avg=%.1f 1%%=%.1f 0.1%%=%.1f max=%.2fms frames=%d\n",
                    WARMUP_NS / 1_000_000_000L, wAvgFps, wLow1, wLow01, wMaxMs, sortedW.length));
        } else {
            sb.append(String.format(Locale.ROOT,
                    "INITIAL_LOAD (0..%ds): avg=0.0 1%%=0.0 0.1%%=0.0 max=0.00ms frames=0\n",
                    WARMUP_NS / 1_000_000_000L));
        }

        for (PhaseMetrics pm : completedPhases) {
            double durSec = Math.max(0.001D, (pm.endNs - pm.startNs) * 1.0E-9D);
            long[] fArr = pm.framesNs.toArray();
            long[] tArr = pm.ticksNs.toArray();
            for (long f : fArr) allFrames.add(f);
            for (long t : tArr) allTicks.add(t);
            long dCli = pm.endClientChunks - pm.startClientChunks;
            long dSrv = pm.endServerSent - pm.startServerSent;
            long dGcC = pm.endGcCount - pm.startGcCount;
            long dGcMs = pm.endGcMs - pm.startGcMs;
            long dAlloc = Math.max(0L, pm.endAllocBytes - pm.startAllocBytes);
            totalCliChunks += dCli;
            totalSrvSent += dSrv;
            totalGcCount += dGcC;
            totalGcMs += dGcMs;
            totalAllocBytes += dAlloc;
            totalDurSec += durSec;
            totalDist += pm.distanceTraveled;
            appendPhaseLine(sb, pm.spec.id, fArr, tArr, durSec, dCli, dSrv, dGcC, dGcMs, dAlloc, pm);
        }

        appendOverallSummary(sb, allFrames.toArray(), allTicks.toArray(), totalDurSec,
                totalCliChunks, totalSrvSent, totalGcCount, totalGcMs, totalAllocBytes, totalDist);

        synchronized (topSpikes) {
            sb.append("[CLIENT-BENCH] === TOP WORST FRAMETIME SPIKES (count=").append(topSpikes.size()).append(") ===\n");
            int limit = Math.min(15, topSpikes.size());
            for (int i = 0; i < limit; i++) {
                sb.append(topSpikes.get(i).text).append("\n");
            }
        }
        if (watchdogLogs != null && !watchdogLogs.isEmpty()) {
            synchronized (watchdogLogs) {
                sb.append("[CLIENT-BENCH] === XRAY WATCHDOG STALLS (count=").append(watchdogLogs.size()).append(") ===\n");
                for (String w : watchdogLogs) {
                    sb.append(w).append("\n");
                }
            }
        }
        return sb.toString();
    }

    private static void appendPhaseLine(
            StringBuilder sb, String name, long[] frames, long[] ticks, double durSec,
            long dCli, long dSrv, long dGcC, long dGcMs, long dAlloc, PhaseMetrics pm
    ) {
        if (frames.length == 0) {
            sb.append("[PHASE ").append(name).append("] no frames\n");
            return;
        }
        long[] sortedF = frames.clone();
        Arrays.sort(sortedF);
        double avgMs = avgMs(sortedF);
        double avgFps = avgMs > 0.0D ? 1000.0D / avgMs : 0.0D;
        double low1 = tailLowFps(sortedF, 0.01D);
        double low01 = tailLowFps(sortedF, 0.001D);
        double low001 = tailLowFps(sortedF, 0.0001D);
        double p99 = percentileMs(sortedF, 0.99D);
        double p999 = percentileMs(sortedF, 0.999D);
        double max = sortedF[sortedF.length - 1] / 1_000_000.0D;
        double[] jitter = computeJitter(frames);
        int[] hist = computeHistogram(frames);
        double srvAvg = 0.0D, srvP95 = 0.0D, srvMax = 0.0D;
        if (ticks.length > 0) {
            long[] st = ticks.clone();
            Arrays.sort(st);
            srvAvg = avgMs(st);
            srvP95 = percentileMs(st, 0.95D);
            srvMax = st[st.length - 1] / 1_000_000.0D;
        }
        double allocMbS = (dAlloc / (1024.0D * 1024.0D)) / durSec;
        double avgHeap = pm.heapSamples > 0 ? (double) pm.startHeapSumMb / pm.heapSamples : 0.0D;
        double procCpu = pm.cpuSamples > 0 ? pm.procCpuSum / pm.cpuSamples : 0.0D;
        double sysCpu = pm.cpuSamples > 0 ? pm.sysCpuSum / pm.cpuSamples : 0.0D;
        int pktMax = maxInt(pm.pktQ);
        int lgtMax = maxInt(pm.lightQ);

        sb.append(String.format(Locale.ROOT,
                "[PHASE %-14s] dur=%.1fs frames=%d | FPS avg=%5.1f 1%%=%5.1f 0.1%%=%5.1f 0.01%%=%5.1f | ms p50=%4.2f p95=%4.2f p99=%5.2f p99.9=%5.2f max=%6.2f jitter(p99=%.2f max=%.2f) | CPS cli=%.1f srv=%.1f dist=%.0f stalls1.5s=%d maxGap=%.2fs | MSPT avg=%.2f p95=%.2f max=%.2f | qMax=%d/%d | GC=%d/%dms alloc=%.0fMB/s heap=%.0f/%.0fMB | CPU p=%.0f%% s=%.0f%% (R=%.1f%% S=%.1f%% W=%.1f%% Na=%.1f%%) | hist[<4,%d 4-8,%d 8-12,%d 12-16.7,%d 16.7-25,%d 25-50,%d 50-100,%d >100,%d]\n",
                name, durSec, frames.length,
                avgFps, low1, low01, low001,
                percentileMs(sortedF, 0.50D), percentileMs(sortedF, 0.95D), p99, p999, max, jitter[0], jitter[1],
                dCli / durSec, dSrv / durSec, pm.distanceTraveled,
                pm.stallCount1500ms, pm.maxChunkGapNs * 1.0E-9D,
                srvAvg, srvP95, srvMax, pktMax, lgtMax,
                dGcC, dGcMs, allocMbS, avgHeap, (double) pm.peakHeapMb,
                procCpu, sysCpu,
                pctOfWall(pm.renderCpuDeltaNs, durSec), pctOfWall(pm.serverCpuDeltaNs, durSec),
                pctOfWall(pm.chunkingWorkerCpuDeltaNs, durSec), pctOfWall(pm.sodiumCpuDeltaNs, durSec),
                hist[0], hist[1], hist[2], hist[3], hist[4], hist[5], hist[6], hist[7]));
    }

    private static void appendOverallSummary(
            StringBuilder sb, long[] frames, long[] ticks, double durSec,
            long dCli, long dSrv, long dGcC, long dGcMs, long dAlloc, double dist
    ) {
        if (frames.length == 0) return;
        long[] sortedF = frames.clone();
        Arrays.sort(sortedF);
        double avgMs = avgMs(sortedF);
        int[] hist = computeHistogram(frames);
        double srvAvg = 0.0D, srvP95 = 0.0D, srvMax = 0.0D;
        if (ticks.length > 0) {
            long[] st = ticks.clone();
            Arrays.sort(st);
            srvAvg = avgMs(st);
            srvP95 = percentileMs(st, 0.95D);
            srvMax = st[st.length - 1] / 1_000_000.0D;
        }
        sb.append(String.format(Locale.ROOT,
                "[OVERALL] dur=%.1fs frames=%d | FPS avg=%.1f 1%%low=%.1f 0.1%%low=%.1f 0.01%%low=%.1f | frame(ms) p50=%.2f p95=%.2f p99=%.2f p99.9=%.2f p99.99=%.2f max=%.2f | CPS cli=%.1f (%d) srv=%.1f (%d) dist=%.0f | MSPT avg=%.2f p95=%.2f max=%.2f | GC=%d (%dms) alloc=%.0fMB/s | hist[<4:%d 4-8:%d 8-12:%d 12-16.7:%d 16.7-25:%d 25-50:%d 50-100:%d >100:%d]\n",
                durSec, frames.length,
                avgMs > 0.0D ? 1000.0D / avgMs : 0.0D,
                tailLowFps(sortedF, 0.01D), tailLowFps(sortedF, 0.001D), tailLowFps(sortedF, 0.0001D),
                percentileMs(sortedF, 0.50D), percentileMs(sortedF, 0.95D), percentileMs(sortedF, 0.99D),
                percentileMs(sortedF, 0.999D), percentileMs(sortedF, 0.9999D), sortedF[sortedF.length - 1] / 1_000_000.0D,
                dCli / durSec, dCli, dSrv / durSec, dSrv, dist,
                srvAvg, srvP95, srvMax, dGcC, dGcMs, (dAlloc / (1024.0D * 1024.0D)) / durSec,
                hist[0], hist[1], hist[2], hist[3], hist[4], hist[5], hist[6], hist[7]));
    }

    private static double pctOfWall(long cpuNs, double wallSec) {
        return wallSec > 0.0D ? (cpuNs * 1.0E-9D / wallSec) * 100.0D : 0.0D;
    }

    private static int maxInt(IntBuffer b) {
        int m = 0;
        for (int i = 0; i < b.size; i++) {
            if (b.data[i] > m) m = b.data[i];
        }
        return m;
    }

    private static double[] computeJitter(long[] framesNs) {
        if (framesNs.length < 2) return new double[]{0.0D, 0.0D};
        long[] deltas = new long[framesNs.length - 1];
        for (int i = 1; i < framesNs.length; i++) {
            deltas[i - 1] = Math.abs(framesNs[i] - framesNs[i - 1]);
        }
        Arrays.sort(deltas);
        return new double[]{percentileMs(deltas, 0.99D), deltas[deltas.length - 1] / 1_000_000.0D};
    }

    private static int[] computeHistogram(long[] framesNs) {
        int[] h = new int[8];
        for (long ns : framesNs) {
            double ms = ns / 1_000_000.0D;
            if (ms < 4.0D) h[0]++;
            else if (ms < 8.0D) h[1]++;
            else if (ms < 12.0D) h[2]++;
            else if (ms < 16.67D) h[3]++;
            else if (ms < 25.0D) h[4]++;
            else if (ms < 50.0D) h[5]++;
            else if (ms < 100.0D) h[6]++;
            else h[7]++;
        }
        return h;
    }

    private static double avgMs(long[] sortedNs) {
        double sum = 0.0D;
        for (long ns : sortedNs) sum += ns / 1_000_000.0D;
        return sum / sortedNs.length;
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
        for (int i = n - count; i < n; i++) sumMs += sortedNs[i] / 1_000_000.0D;
        double avg = sumMs / count;
        return avg > 0.0D ? 1000.0D / avg : 0.0D;
    }

    private static long totalAllocatedBytes() {
        if (threadBean == null) return 0L;
        try {
            long[] ids = threadBean.getAllThreadIds();
            long[] bytes = threadBean.getThreadAllocatedBytes(ids);
            long sum = 0L;
            for (long b : bytes) if (b > 0L) sum += b;
            return sum;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static Map<Long, Long> snapshotThreadCpuTimes() {
        Map<Long, Long> map = new HashMap<>();
        if (threadBean == null) return map;
        try {
            for (long id : threadBean.getAllThreadIds()) {
                long t = threadBean.getThreadCpuTime(id);
                if (t >= 0L) map.put(id, t);
            }
        } catch (Throwable ignored) {
        }
        return map;
    }

    private static void accumulateThreadCpuDeltas(PhaseMetrics pm) {
        if (threadBean == null) return;
        try {
            for (long id : threadBean.getAllThreadIds()) {
                long end = threadBean.getThreadCpuTime(id);
                if (end < 0L) continue;
                long delta = end - pm.startThreadCpu.getOrDefault(id, 0L);
                if (delta <= 0L) continue;
                ThreadInfo info = threadBean.getThreadInfo(id, 0);
                if (info == null) continue;
                String name = info.getThreadName();
                if ("Render thread".equals(name)) pm.renderCpuDeltaNs += delta;
                else if ("Server thread".equals(name)) pm.serverCpuDeltaNs += delta;
                else if (name.startsWith("Chunking-")) pm.chunkingWorkerCpuDeltaNs += delta;
                else if (name.contains("Chunk Render Task Executor") || name.contains("Sodium")) pm.sodiumCpuDeltaNs += delta;
            }
        } catch (Throwable ignored) {
        }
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
            if (parent != null) Files.createDirectories(parent);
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
        if (!Files.exists(dir)) return;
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
