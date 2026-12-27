package com.chunking.engine.base.config;

import com.chunking.engine.ChunkingMod;
import com.chunking.engine.base.core.ChunkEngine;
import com.chunking.engine.base.MixinPlugin;
import com.chunking.engine.scheduler.FrameGuard;
import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

// Runtime settings for Chunking. System properties (-Dchunking.*) override config/chunking.properties.
public final class ModConfig {
    private static final Path CONFIG_PATH = resolveConfigPath();
    private static volatile Properties FILE = loadFile();
    private static boolean missingKeys;

    public static volatile int CONFIGURED_FULL_CHUNK_RADIUS;
    public static volatile int FULL_CHUNK_RADIUS;
    public static volatile boolean PARALLEL_STATUS_TASKS;
    public static volatile boolean SIMD_NOISE;
    public static volatile boolean FAST_SURFACE_RULES;
    public static volatile boolean VELOCITY_CONE_SCHEDULER;
    public static volatile boolean ADAPTIVE_GOVERNOR;
    public static volatile boolean FAST_ASYNC_SAVING;
    public static volatile boolean LIVE_BENCHMARK_HUD;
    public static volatile boolean SCALE_DIMENSION_FOG;
    public static volatile boolean REDUCE_SCREEN_BLUR;
    public static volatile boolean PREFER_P_CORES;
    public static volatile boolean CLIENT_FPS_OPTIMIZATIONS = true;
    public static volatile int CONFIGURED_WORLDGEN_WORKERS;
    public static volatile int WORLDGEN_WORKERS;
    public static final int MAX_CONCURRENT_DISPATCHES;

    static {
        applyProperties();
        boolean missingInFile = missingKeys;
        MAX_CONCURRENT_DISPATCHES = integer(
                "chunking.max_concurrent_dispatches",
                "max_concurrent_dispatches",
                Math.max(4, Math.min(2048, WORLDGEN_WORKERS * 4)),
                2,
                2048
        );
        if (!Files.isRegularFile(CONFIG_PATH) || missingInFile) {
            save();
        }
    }

    private ModConfig() {}

    private static void applyProperties() {
        missingKeys = false;
        int rawRadius = integer("chunking.full_chunk_radius", "full_chunk_radius", 0, 0, 64);
        setConfiguredFullChunkRadius(rawRadius);
        PARALLEL_STATUS_TASKS = bool("chunking.parallel_status_tasks", "parallel_status_tasks", true);
        SIMD_NOISE = bool("chunking.simd_noise", "simd_noise", true);
        FAST_SURFACE_RULES = bool("chunking.fast_surface_rules", "fast_surface_rules", true);
        VELOCITY_CONE_SCHEDULER = bool("chunking.velocity_cone_scheduler", "velocity_cone_scheduler", true);
        ADAPTIVE_GOVERNOR = bool("chunking.adaptive_governor", "adaptive_governor", true);
        FAST_ASYNC_SAVING = bool("chunking.fast_async_saving", "fast_async_saving", true);
        LIVE_BENCHMARK_HUD = bool("chunking.live_benchmark_hud", "live_benchmark_hud", false);
        SCALE_DIMENSION_FOG = bool("chunking.scale_dimension_fog", "scale_dimension_fog", true);
        REDUCE_SCREEN_BLUR = bool("chunking.reduce_screen_blur", "reduce_screen_blur", false);
        PREFER_P_CORES = bool("chunking.prefer_p_cores", "prefer_p_cores", true);
        CLIENT_FPS_OPTIMIZATIONS = bool("chunking.client_fps_optimizations", "client_fps_optimizations", true);

        int rawWorkers = integer("chunking.worldgen_workers", "worldgen_workers", 0, 0, 256);
        CONFIGURED_WORLDGEN_WORKERS = rawWorkers;
        WORLDGEN_WORKERS = rawWorkers == 0 ? defaultWorldgenWorkers() : rawWorkers;
    }

    public static void setConfiguredFullChunkRadius(int configured) {
        if (configured <= 0) {
            CONFIGURED_FULL_CHUNK_RADIUS = 0;
            FULL_CHUNK_RADIUS = defaultFullChunkRadius();
        } else {
            int clamped = Math.max(32, Math.min(64, configured));
            CONFIGURED_FULL_CHUNK_RADIUS = clamped;
            FULL_CHUNK_RADIUS = clamped;
        }
    }

    public static int defaultFullChunkRadius() {
        if (!isClientEnvironment()) {
            return 64;
        }
        long maxHeapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L);
        return recommendedClientRenderDistance(maxHeapMb);
    }

    public static int recommendedClientRenderDistance(long maxHeapMb) {
        if (maxHeapMb <= 4608L) {
            return 32;
        }
        if (maxHeapMb <= 7168L) {
            return 40;
        }
        if (maxHeapMb <= 10240L) {
            return 48;
        }
        if (maxHeapMb <= 13312L) {
            return 56;
        }
        return 64;
    }

    public static void setConfiguredWorkers(int configured) {
        int clamped = Math.max(0, Math.min(256, configured));
        CONFIGURED_WORLDGEN_WORKERS = clamped;
        WORLDGEN_WORKERS = clamped == 0 ? defaultWorldgenWorkers() : clamped;
    }

    private static Path resolveConfigPath() {
        try {
            return FabricLoader.getInstance().getConfigDir().resolve("chunking.properties");
        } catch (Throwable ignored) {
            return Path.of("config", "chunking.properties");
        }
    }

    public static boolean isClientEnvironment() {
        try {
            return FabricLoader.getInstance().getEnvironmentType() == EnvType.CLIENT;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static int defaultWorldgenWorkers() {
        int cpus = Runtime.getRuntime().availableProcessors();
        int byCpu;
        if (cpus <= 2) {
            byCpu = 1;
        } else if (cpus <= 8) {
            byCpu = cpus - Math.max(1, cpus / 4);
        } else {
            int reserved = cpus <= 24 ? 4 : Math.max(4, Math.min(12, cpus / 10));
            byCpu = Math.min(256, Math.max(8, cpus - reserved));
        }
        // Keep a ~1 GB reserve on small heaps so low-RAM clients do not OOM.
        long maxHeapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L);
        int byHeap = maxHeapMb <= 2560L
                ? (int) Math.max(1L, Math.min(3L, Math.max(0L, maxHeapMb - 1024L) / 350L))
                : (int) Math.max(1L, Math.min(256L, maxHeapMb / 220L));
        int result = Math.max(1, Math.min(byCpu, byHeap));
        if (isClientEnvironment()) {
            int byClientCpu;
            if (maxHeapMb <= 4608L) {
                byClientCpu = Math.max(2, Math.min(4, cpus / 4));
            } else if (cpus >= 16) {
                int eCoreCount = com.chunking.engine.base.core.CpuTopology.get().eCoreCount();
                byClientCpu = Math.max(cpus / 3, Math.min(10, eCoreCount));
            } else {
                byClientCpu = Math.max(2, cpus / 3);
            }
            int clientWorkers = Math.min(result, byClientCpu);
            return MixinPlugin.isLodModLoaded() ? Math.max(1, clientWorkers - 2) : clientWorkers;
        }
        return result;
    }

    public static int effectiveMaxConcurrentDispatches() {
        int w = Math.max(1, WORLDGEN_WORKERS);
        return Math.max(4, Math.min(2048, w * 4));
    }

    public static int effectiveFullChunkRadius(int requestedRenderDistance) {
        return Math.max(2, Math.min(FULL_CHUNK_RADIUS, requestedRenderDistance));
    }

    public static int maxSliderRenderDistance() {
        return Math.max(32, FULL_CHUNK_RADIUS);
    }

    public static int maxPlayerTicketDistance() {
        return Math.max(64, Math.min(124, FULL_CHUNK_RADIUS));
    }

    public static synchronized void reload() {
        FILE = loadFile();
        applyProperties();
        ChunkEngine.get().workerPool().setParallelism(WORLDGEN_WORKERS);
        if (ADAPTIVE_GOVERNOR) {
            FrameGuard.get().start(WORLDGEN_WORKERS, ChunkingMod.LOGGER::info);
        } else {
            FrameGuard.get().stop();
        }
    }

    public static synchronized void save() {
        String text = ""
                + "# ===================================================================\n"
                + "# Chunking Engine Configuration\n"
                + "# Most changes apply immediately, or on restart if noted.\n"
                + "# ===================================================================\n\n"
                + "# --- Performance ---\n\n"
                + "# Number of world generation threads (0 = Auto, 1-256 = manual).\n"
                + "# Auto picks a safe count for your CPU and RAM. Restart recommended after changing.\n"
                + "worldgen_workers=" + CONFIGURED_WORLDGEN_WORKERS + "\n\n"
                + "# Smooth Gameplay Mode: paces background chunk loading so FPS and TPS stay smooth\n"
                + "# while flying or exploring. Automatically bypassed during Chunky pregeneration.\n"
                + "adaptive_governor=" + ADAPTIVE_GOVERNOR + "\n\n"
                + "# Fast Chunk Saving: writes chunk data asynchronously in the background for faster\n"
                + "# saving. Turn off only if you want strict per-write disk flushes.\n"
                + "fast_async_saving=" + FAST_ASYNC_SAVING + "\n\n"
                + "# Parallel Status Tasks: runs eligible chunk status stages concurrently across workers.\n"
                + "parallel_status_tasks=" + PARALLEL_STATUS_TASKS + "\n\n"
                + "# SIMD Noise: enables vectorized noise acceleration (falls back cleanly to pure Java).\n"
                + "simd_noise=" + SIMD_NOISE + "\n\n"
                + "# Fast Surface Rules: enables optimized surface rule evaluation.\n"
                + "fast_surface_rules=" + FAST_SURFACE_RULES + "\n\n"
                + "# Velocity Cone Scheduler: prioritizes chunks ahead of fast-moving players.\n"
                + "velocity_cone_scheduler=" + VELOCITY_CONE_SCHEDULER + "\n\n"
                + "# Prefer P-Cores: pins primary worldgen/render threads to P-cores first on hybrid CPUs.\n"
                + "prefer_p_cores=" + PREFER_P_CORES + "\n\n"
                + "# Client FPS Optimizations: enables proportional high-FPS pacing and zero-alloc client paths.\n"
                + "client_fps_optimizations=" + CLIENT_FPS_OPTIMIZATIONS + "\n\n"
                + "# --- Visuals & HUD ---\n\n"
                + "# Maximum Render Distance allowed on the Video Settings slider (0 = Auto by RAM, 32-64 = manual).\n"
                + "# Recommended RAM for singleplayer: 32 ch ~= 4 GB, 48 ch ~= 8 GB, 64 ch ~= 14-16 GB.\n"
                + "# Note: If Sodium is installed, restart the game after changing this.\n"
                + "full_chunk_radius=" + CONFIGURED_FULL_CHUNK_RADIUS + "\n\n"
                + "# Better Nether & End Fog: extends Nether and End fog to match your Render Distance.\n"
                + "# Automatically yields if Voxy or Distant Horizons is installed.\n"
                + "scale_dimension_fog=" + SCALE_DIMENSION_FOG + "\n\n"
                + "# Reduce Screen Blur: disables menu background blur for sharper visuals.\n"
                + "reduce_screen_blur=" + REDUCE_SCREEN_BLUR + "\n\n"
                + "# Show Performance HUD on Launch: displays live FPS, MSPT, and chunk speed on startup.\n"
                + "# Press F7 in-game anytime to temporarily show or hide the HUD.\n"
                + "live_benchmark_hud=" + LIVE_BENCHMARK_HUD + "\n";

        try {
            Path parent = CONFIG_PATH.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (OutputStream out = Files.newOutputStream(CONFIG_PATH)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            ChunkingMod.LOGGER.warn("Could not write {}: {}", CONFIG_PATH.toAbsolutePath(), e.toString());
        }
    }

    private static Properties loadFile() {
        Properties props = new Properties();
        if (!Files.isRegularFile(CONFIG_PATH)) return props;
        try (InputStream in = Files.newInputStream(CONFIG_PATH)) {
            props.load(in);
        } catch (IOException ignored) {
        }
        return props;
    }

    private static boolean bool(String sysKey, String fileKey, boolean fallback) {
        String fileVal = FILE.getProperty(fileKey);
        if (fileVal == null) {
            missingKeys = true;
        }
        String val = System.getProperty(sysKey);
        if (val == null) val = fileVal;
        return val == null ? fallback : Boolean.parseBoolean(val.trim());
    }

    private static int integer(String sysKey, String fileKey, int fallback, int min, int max) {
        String fileVal = FILE.getProperty(fileKey);
        if (fileVal == null) {
            missingKeys = true;
        }
        String val = System.getProperty(sysKey);
        if (val == null) val = fileVal;
        if (val == null) return fallback;
        String trimmed = val.trim();
        if ("auto".equalsIgnoreCase(trimmed)) {
            return 0;
        }
        try {
            int parsed = Integer.parseInt(trimmed);
            return Math.max(min, Math.min(max, parsed));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
