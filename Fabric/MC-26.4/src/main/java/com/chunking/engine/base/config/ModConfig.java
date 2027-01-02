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

// -Dchunking.* overrides config/chunking.properties
public final class ModConfig {
    private static final Path CONFIG_PATH = resolveConfigPath();
    private static volatile Properties FILE = loadFile();
    private static boolean missingKeys;

    public static volatile int CONFIGURED_FULL_CHUNK_RADIUS;
    public static volatile int FULL_CHUNK_RADIUS;
    public static volatile boolean PARALLEL_STATUS_TASKS;
    public static volatile boolean SIMD_NOISE;
    public static volatile boolean NATIVE_ACCELERATION;
    public static volatile boolean FAST_DENSITY_COMPILER;
    public static volatile boolean FAST_SURFACE_RULES;
    public static volatile boolean FAST_LIGHTING;
    public static volatile boolean VELOCITY_CONE_SCHEDULER;
    public static volatile boolean ADAPTIVE_GOVERNOR;
    public static volatile boolean FAST_ASYNC_SAVING;
    public static volatile boolean FAST_CHUNK_ENCODER;
    public static volatile int COMPRESSION_LEVEL = 1;
    public static volatile boolean IDLE_AUTOSAVE;
    public static volatile boolean UNLOAD_UNUSED_POI;
    public static volatile boolean LIVE_BENCHMARK_HUD;
    public static volatile boolean SCALE_DIMENSION_FOG;
    public static volatile boolean REDUCE_SCREEN_BLUR;
    public static volatile boolean PREFER_P_CORES;
    public static volatile boolean CLIENT_FPS_OPTIMIZATIONS = true;
    public static volatile int CHUNK_SEND_SPEED;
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
        NATIVE_ACCELERATION = bool("chunking.native_acceleration", "native_acceleration", true);
        FAST_DENSITY_COMPILER = bool("chunking.fast_density_compiler", "fast_density_compiler", true);
        FAST_SURFACE_RULES = bool("chunking.fast_surface_rules", "fast_surface_rules", true);
        FAST_LIGHTING = bool("chunking.fast_lighting", "fast_lighting", true);
        VELOCITY_CONE_SCHEDULER = bool("chunking.velocity_cone_scheduler", "velocity_cone_scheduler", true);
        ADAPTIVE_GOVERNOR = bool("chunking.adaptive_governor", "adaptive_governor", true);
        FAST_ASYNC_SAVING = bool("chunking.fast_async_saving", "fast_async_saving", true);
        FAST_CHUNK_ENCODER = bool("chunking.fast_chunk_encoder", "fast_chunk_encoder", true);
        setCompressionLevel(integer("chunking.compression_level", "compression_level", 1, 1, 9));
        IDLE_AUTOSAVE = bool("chunking.idle_autosave", "idle_autosave", true);
        UNLOAD_UNUSED_POI = bool("chunking.unload_unused_poi", "unload_unused_poi", true);
        LIVE_BENCHMARK_HUD = bool("chunking.live_benchmark_hud", "live_benchmark_hud", false);
        SCALE_DIMENSION_FOG = bool("chunking.scale_dimension_fog", "scale_dimension_fog", true);
        REDUCE_SCREEN_BLUR = bool("chunking.reduce_screen_blur", "reduce_screen_blur", false);
        PREFER_P_CORES = bool("chunking.prefer_p_cores", "prefer_p_cores", true);
        CLIENT_FPS_OPTIMIZATIONS = bool("chunking.client_fps_optimizations", "client_fps_optimizations", true);
        CHUNK_SEND_SPEED = integer("chunking.chunk_send_speed", "chunk_send_speed", 100, 50, 200);

        int rawWorkers = integer("chunking.worldgen_workers", "worldgen_workers", 0, 0, 256);
        CONFIGURED_WORLDGEN_WORKERS = rawWorkers;
        WORLDGEN_WORKERS = rawWorkers == 0 ? defaultWorldgenWorkers() : rawWorkers;
    }

    public static void setChunkSendSpeed(int pct) {
        CHUNK_SEND_SPEED = Math.max(50, Math.min(200, pct));
    }

    public static void setCompressionLevel(int level) {
        COMPRESSION_LEVEL = Math.max(1, Math.min(9, level));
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
            int reserved = cpus <= 24 ? 4 : (cpus >= 48 ? Math.max(8, Math.min(16, cpus / 8)) : Math.max(4, Math.min(12, cpus / 10)));
            byCpu = Math.min(256, Math.max(8, cpus - reserved));
        }
        // leave ~1 GB headroom on small heaps
        long maxHeapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L);
        int byHeap = maxHeapMb <= 2560L
                ? (int) Math.max(1L, Math.min(3L, Math.max(0L, maxHeapMb - 1024L) / 350L))
                : (int) Math.max(1L, Math.min(256L, maxHeapMb / 220L));
        int result = Math.max(1, Math.min(byCpu, byHeap));
        if (isClientEnvironment()) {
            boolean lowHeap = maxHeapMb <= 4608L;
            int byClientCpu;
            if (cpus <= 4) {
                byClientCpu = 1;
            } else if (cpus <= 8) {
                byClientCpu = lowHeap ? 2 : 3;
            } else if (cpus <= 12) {
                byClientCpu = lowHeap ? 3 : 4;
            } else if (cpus <= 16) {
                byClientCpu = lowHeap ? 4 : 5;
            } else {
                byClientCpu = lowHeap ? 4 : 6;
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
                + "# Chunking Settings\n"
                + "# Most changes apply right away. Ones marked (restart) need a relaunch.\n"
                + "# ===================================================================\n\n"
                + "# --- Speed & Smoothness ---\n\n"
                + "# How many CPU threads build new chunks at the same time (0 = Auto, 1-256 = manual).\n"
                + "# Auto picks a safe number for your CPU and RAM. (restart recommended)\n"
                + "worldgen_workers=" + CONFIGURED_WORLDGEN_WORKERS + "\n\n"
                + "# Keeps FPS and server ticks smooth while flying or exploring.\n"
                + "# Automatically steps aside when Chunky is pre-generating a world.\n"
                + "adaptive_governor=" + ADAPTIVE_GOVERNOR + "\n\n"
                + "# How fast chunks are sent to players, as a percentage (50 to 200).\n"
                + "# 100 is balanced. Lower feels gentler on weaker PCs; higher loads chunks faster.\n"
                + "chunk_send_speed=" + CHUNK_SEND_SPEED + "\n\n"
                + "# Loads chunks in front of where you're flying or running first.\n"
                + "velocity_cone_scheduler=" + VELOCITY_CONE_SCHEDULER + "\n\n"
                + "# Extra client-side pacing to keep frame times steadier during fast travel.\n"
                + "client_fps_optimizations=" + CLIENT_FPS_OPTIMIZATIONS + "\n\n"
                + "# On newer Intel/AMD hybrid CPUs, keeps the heaviest work on fast cores first.\n"
                + "prefer_p_cores=" + PREFER_P_CORES + "\n\n"
                + "# --- World Generation ---\n\n"
                + "# Lets Chunking run safe worldgen steps at the same time across your threads.\n"
                + "parallel_status_tasks=" + PARALLEL_STATUS_TASKS + "\n\n"
                + "# Speeds up terrain math while keeping generated worlds identical to vanilla.\n"
                + "simd_noise=" + SIMD_NOISE + "\n\n"
                + "# Uses built-in native CPU speedups (AVX2) when your PC supports them.\n"
                + "# Falls back to normal Java automatically if unavailable.\n"
                + "native_acceleration=" + NATIVE_ACCELERATION + "\n\n"
                + "# Speeds up custom and vanilla terrain formulas by compiling them once in memory.\n"
                + "fast_density_compiler=" + FAST_DENSITY_COMPILER + "\n\n"
                + "# Faster biome surface painting (grass, sand, stone layers).\n"
                + "fast_surface_rules=" + FAST_SURFACE_RULES + "\n\n"
                + "# Turns on Chunking's built-in lighting speedups. (restart)\n"
                + "# Automatically turns itself off if ScalableLux or Starlight is installed.\n"
                + "fast_lighting=" + FAST_LIGHTING + "\n\n"
                + "# --- Saving & Memory ---\n\n"
                + "# Saves chunks in the background so saving doesn't cause hitches.\n"
                + "# Turn off only if you want every single write flushed immediately.\n"
                + "fast_async_saving=" + FAST_ASYNC_SAVING + "\n\n"
                + "# Uses a lighter way of packing chunk data when saving to cut RAM spikes.\n"
                + "# Automatically falls back to vanilla saving for special or modded chunk data.\n"
                + "fast_chunk_encoder=" + FAST_CHUNK_ENCODER + "\n\n"
                + "# Zlib compression level for saved chunks (1 = fastest, 4 = balanced, 6 = vanilla size, 9 = smallest).\n"
                + "# Safe to change anytime on existing or new worlds; applies immediately to newly saved chunks.\n"
                + "compression_level=" + COMPRESSION_LEVEL + "\n\n"
                + "# Quietly saves a chunk during calm idle moments so big autosaves hurt less.\n"
                + "idle_autosave=" + IDLE_AUTOSAVE + "\n\n"
                + "# Frees up village/POI memory when faraway chunks unload.\n"
                + "unload_unused_poi=" + UNLOAD_UNUSED_POI + "\n\n"
                + "# --- Visuals & HUD ---\n\n"
                + "# Highest Render Distance allowed on the Video Settings slider (0 = Auto by RAM, 32-64).\n"
                + "# Rough RAM guide for singleplayer: 32 ~= 4 GB, 48 ~= 8 GB, 64 ~= 14-16 GB.\n"
                + "# If Sodium is installed, restart after changing this.\n"
                + "full_chunk_radius=" + CONFIGURED_FULL_CHUNK_RADIUS + "\n\n"
                + "# Pushes Nether and End fog farther out to match your Render Distance.\n"
                + "# Automatically yields to Voxy and Distant Horizons.\n"
                + "scale_dimension_fog=" + SCALE_DIMENSION_FOG + "\n\n"
                + "# Removes the blur behind in-game menus for a crisper look.\n"
                + "reduce_screen_blur=" + REDUCE_SCREEN_BLUR + "\n\n"
                + "# Shows the live FPS/MSPT/chunk speed overlay as soon as the game launches.\n"
                + "# You can also tap F7 in-game anytime to hide or show it.\n"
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
