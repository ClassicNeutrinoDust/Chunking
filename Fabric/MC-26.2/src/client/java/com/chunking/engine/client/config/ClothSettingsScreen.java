package com.chunking.engine.client.config;

import com.chunking.engine.ChunkingMod;
import com.chunking.engine.base.MixinPlugin;
import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.ChunkEngine;
import com.chunking.engine.client.ClientRuntime;
import com.chunking.engine.client.DebugHud;
import com.chunking.engine.scheduler.FrameGuard;
import me.shedaniel.clothconfig2.api.ConfigBuilder;
import me.shedaniel.clothconfig2.api.ConfigCategory;
import me.shedaniel.clothconfig2.api.ConfigEntryBuilder;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

// keep separate so Cloth never loads if missing
final class ClothSettingsScreen {
    private ClothSettingsScreen() {}

    static Screen create(Screen parent) {
        ConfigBuilder builder = ConfigBuilder.create()
                .setParentScreen(parent)
                .setTitle(Component.literal("Chunking Settings"));
        builder.setSavingRunnable(() -> {
            ModConfig.save();
            ClientRuntime.refreshRenderDistanceSlider();
        });

        ConfigEntryBuilder entries = builder.entryBuilder();

        ConfigCategory speed = builder.getOrCreateCategory(Component.literal("Speed & Smoothness"));

        int maxSliderWorkers = Math.max(4, Math.min(64, Runtime.getRuntime().availableProcessors()));
        int currentWorkers = Math.max(0, Math.min(maxSliderWorkers, ModConfig.CONFIGURED_WORLDGEN_WORKERS));
        speed.addEntry(entries.startIntSlider(Component.literal("World Generation Threads"), currentWorkers, 0, maxSliderWorkers)
                .setDefaultValue(0)
                .setTextGetter(val -> val == 0
                        ? Component.literal("Auto (" + ModConfig.defaultWorldgenWorkers() + ")")
                        : Component.literal(val + (val == 1 ? " thread" : " threads")))
                .setTooltip(Component.literal("How many CPU threads build new chunks at once. Auto picks a safe number for your PC. Restart recommended after changing."))
                .requireRestart()
                .setSaveConsumer(val -> {
                    ModConfig.setConfiguredWorkers(val);
                    if (!MixinPlugin.isC2meLoaded() && !Boolean.getBoolean("chunking.passive")) {
                        ChunkEngine.get().workerPool().setParallelism(ModConfig.WORLDGEN_WORKERS);
                    }
                })
                .build());

        speed.addEntry(entries.startBooleanToggle(Component.literal("Keep Gameplay Smooth"), ModConfig.ADAPTIVE_GOVERNOR)
                .setDefaultValue(true)
                .setTooltip(Component.literal("Gently paces background chunk work so your FPS and ticks stay steady while flying or exploring. Steps aside during Chunky pre-generation."))
                .setSaveConsumer(val -> {
                    ModConfig.ADAPTIVE_GOVERNOR = val;
                    if (!MixinPlugin.isC2meLoaded() && !Boolean.getBoolean("chunking.passive")) {
                        if (val) {
                            FrameGuard.get().start(ChunkEngine.get().workerPool().parallelism(), ChunkingMod.LOGGER::info);
                        } else {
                            FrameGuard.get().stop();
                        }
                    }
                })
                .build());

        speed.addEntry(entries.startIntSlider(Component.literal("Chunk Loading Speed"), ModConfig.CHUNK_SEND_SPEED, 50, 200)
                .setDefaultValue(100)
                .setTextGetter(val -> val == 100
                        ? Component.literal("100% (Balanced)")
                        : Component.literal(val + "%"))
                .setTooltip(Component.literal("How fast finished chunks are sent to you. Lower is gentler on older PCs; higher loads chunks in faster."))
                .setSaveConsumer(ModConfig::setChunkSendSpeed)
                .build());

        speed.addEntry(entries.startBooleanToggle(Component.literal("Load Chunks Ahead of You"), ModConfig.VELOCITY_CONE_SCHEDULER)
                .setDefaultValue(true)
                .setTooltip(Component.literal("Prioritizes building chunks in the direction you're flying or running first."))
                .setSaveConsumer(val -> ModConfig.VELOCITY_CONE_SCHEDULER = val)
                .build());

        speed.addEntry(entries.startBooleanToggle(Component.literal("Extra FPS Smoothing"), ModConfig.CLIENT_FPS_OPTIMIZATIONS)
                .setDefaultValue(true)
                .setTooltip(Component.literal("Reduces frame spikes during fast travel and busy scenes."))
                .setSaveConsumer(val -> ModConfig.CLIENT_FPS_OPTIMIZATIONS = val)
                .build());

        speed.addEntry(entries.startBooleanToggle(Component.literal("Smart CPU Core Placement"), ModConfig.PREFER_P_CORES)
                .setDefaultValue(true)
                .setTooltip(Component.literal("On newer hybrid CPUs, keeps the heaviest work on performance cores first."))
                .setSaveConsumer(val -> ModConfig.PREFER_P_CORES = val)
                .build());

        ConfigCategory worldgen = builder.getOrCreateCategory(Component.literal("World Generation"));

        worldgen.addEntry(entries.startBooleanToggle(Component.literal("Multi-Core World Generation"), ModConfig.PARALLEL_STATUS_TASKS)
                .setDefaultValue(true)
                .setTooltip(Component.literal("Runs safe worldgen steps at the same time across your threads."))
                .setSaveConsumer(val -> ModConfig.PARALLEL_STATUS_TASKS = val)
                .build());

        worldgen.addEntry(entries.startBooleanToggle(Component.literal("Fast Terrain Math"), ModConfig.SIMD_NOISE)
                .setDefaultValue(true)
                .setTooltip(Component.literal("Speeds up terrain noise calculations while keeping worlds identical to vanilla."))
                .setSaveConsumer(val -> ModConfig.SIMD_NOISE = val)
                .build());

        worldgen.addEntry(entries.startBooleanToggle(Component.literal("Hardware CPU Boost (AVX2)"), ModConfig.NATIVE_ACCELERATION)
                .setDefaultValue(true)
                .setTooltip(Component.literal("Uses built-in native CPU speedups when supported. Falls back to normal Java automatically if not."))
                .setSaveConsumer(val -> ModConfig.NATIVE_ACCELERATION = val)
                .build());

        worldgen.addEntry(entries.startBooleanToggle(Component.literal("Fast Terrain Compiler"), ModConfig.FAST_DENSITY_COMPILER)
                .setDefaultValue(true)
                .setTooltip(Component.literal("Compiles terrain formulas once in memory so new chunks generate faster."))
                .setSaveConsumer(val -> ModConfig.FAST_DENSITY_COMPILER = val)
                .build());

        worldgen.addEntry(entries.startBooleanToggle(Component.literal("Fast Biome Surfaces"), ModConfig.FAST_SURFACE_RULES)
                .setDefaultValue(true)
                .setTooltip(Component.literal("Speeds up placing grass, sand, snow, and stone layers on terrain."))
                .setSaveConsumer(val -> ModConfig.FAST_SURFACE_RULES = val)
                .build());

        worldgen.addEntry(entries.startBooleanToggle(Component.literal("Fast Built-in Lighting"), ModConfig.FAST_LIGHTING)
                .setDefaultValue(true)
                .setTooltip(Component.literal("Turns on Chunking's lighting speedups. Automatically turns off if ScalableLux or Starlight is installed."))
                .requireRestart()
                .setSaveConsumer(val -> ModConfig.FAST_LIGHTING = val)
                .build());

        ConfigCategory saving = builder.getOrCreateCategory(Component.literal("Saving & Memory"));

        saving.addEntry(entries.startBooleanToggle(Component.literal("Fast Background Saving"), ModConfig.FAST_ASYNC_SAVING)
                .setDefaultValue(true)
                .setTooltip(Component.literal("Writes chunks in the background so saving doesn't stutter the game."))
                .setSaveConsumer(val -> ModConfig.FAST_ASYNC_SAVING = val)
                .build());

        saving.addEntry(entries.startBooleanToggle(Component.literal("Low-Memory Chunk Saving"), ModConfig.FAST_CHUNK_ENCODER)
                .setDefaultValue(true)
                .setTooltip(Component.literal("Packs saved chunks with less temporary memory. Falls back to vanilla automatically for special modded data."))
                .setSaveConsumer(val -> ModConfig.FAST_CHUNK_ENCODER = val)
                .build());

        saving.addEntry(entries.startIntSlider(Component.literal("Chunk Compression Level"), ModConfig.COMPRESSION_LEVEL, 1, 9)
                .setDefaultValue(1)
                .setTextGetter(val -> switch (val) {
                    case 1 -> Component.literal("1 (Fastest)");
                    case 4 -> Component.literal("4 (Balanced)");
                    case 6 -> Component.literal("6 (Vanilla)");
                    case 9 -> Component.literal("9 (Smallest)");
                    default -> Component.literal("Level " + val);
                })
                .setTooltip(Component.literal("Higher levels shrink world file size at a small CPU cost during saving. Safe to change anytime on existing or new worlds."))
                .setSaveConsumer(ModConfig::setCompressionLevel)
                .build());

        saving.addEntry(entries.startBooleanToggle(Component.literal("Smart Idle Autosave"), ModConfig.IDLE_AUTOSAVE)
                .setDefaultValue(true)
                .setTooltip(Component.literal("Quietly saves a chunk during calm idle moments so big autosaves feel smoother."))
                .setSaveConsumer(val -> ModConfig.IDLE_AUTOSAVE = val)
                .build());

        saving.addEntry(entries.startBooleanToggle(Component.literal("Clean Up Unused Village Data"), ModConfig.UNLOAD_UNUSED_POI)
                .setDefaultValue(true)
                .setTooltip(Component.literal("Frees memory from village and point-of-interest data once faraway chunks unload."))
                .setSaveConsumer(val -> ModConfig.UNLOAD_UNUSED_POI = val)
                .build());

        ConfigCategory visuals = builder.getOrCreateCategory(Component.literal("Visuals & HUD"));

        int sliderVal = ModConfig.CONFIGURED_FULL_CHUNK_RADIUS == 0
                ? 31
                : Math.max(32, Math.min(64, ModConfig.CONFIGURED_FULL_CHUNK_RADIUS));
        var rdEntry = entries.startIntSlider(Component.literal("Max Render Distance"), sliderVal, 31, 64)
                .setDefaultValue(31)
                .setTextGetter(val -> val <= 31
                        ? Component.literal("Auto (" + ModConfig.defaultFullChunkRadius() + " ch)")
                        : Component.literal(val + " chunks"))
                .setTooltip(Component.literal("Highest Render Distance allowed on the Video Settings slider. Auto picks a safe cap for your RAM (4 GB = 32, 8 GB = 48, 16 GB = 64)."))
                .setSaveConsumer(val -> ModConfig.setConfiguredFullChunkRadius(val <= 31 ? 0 : val));
        if (MixinPlugin.isSodiumLoaded()) {
            rdEntry.requireRestart();
        }
        visuals.addEntry(rdEntry.build());

        visuals.addEntry(entries.startBooleanToggle(Component.literal("Better Nether & End Fog"), ModConfig.SCALE_DIMENSION_FOG)
                .setDefaultValue(true)
                .setTooltip(Component.literal("Pushes Nether and End fog farther out to match your Render Distance. Automatically yields to Voxy and Distant Horizons."))
                .setSaveConsumer(val -> ModConfig.SCALE_DIMENSION_FOG = val)
                .build());

        visuals.addEntry(entries.startBooleanToggle(Component.literal("Clear Menu Backgrounds"), ModConfig.REDUCE_SCREEN_BLUR)
                .setDefaultValue(false)
                .setTooltip(Component.literal("Turns off the blur behind in-game menus for a sharper look."))
                .setSaveConsumer(val -> ModConfig.REDUCE_SCREEN_BLUR = val)
                .build());

        visuals.addEntry(entries.startBooleanToggle(Component.literal("Show Performance Overlay on Startup"), ModConfig.LIVE_BENCHMARK_HUD)
                .setDefaultValue(false)
                .setTooltip(Component.literal("Shows FPS, MSPT, and chunk speed as soon as the game opens. Tap F7 in-game anytime to hide or show it."))
                .setSaveConsumer(val -> {
                    ModConfig.LIVE_BENCHMARK_HUD = val;
                    DebugHud.setVisible(val);
                })
                .build());

        return builder.build();
    }
}
