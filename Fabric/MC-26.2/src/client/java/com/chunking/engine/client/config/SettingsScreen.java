package com.chunking.engine.client.config;

import com.chunking.engine.ChunkingMod;
import com.chunking.engine.base.MixinPlugin;
import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.ChunkEngine;
import com.chunking.engine.client.ClientRuntime;
import com.chunking.engine.client.DebugHud;
import com.chunking.engine.scheduler.FrameGuard;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

// fallback without Cloth - don't import Cloth here please :)
public final class SettingsScreen extends Screen {
    private static final int[] RENDER_DISTANCE_STEPS = {0, 32, 40, 48, 56, 64};
    private static final int[] SEND_SPEED_STEPS = {50, 75, 100, 125, 150, 200};
    private static final int[] COMPRESSION_STEPS = {1, 3, 4, 6, 9};

    private final Screen parent;
    private final int initialWorkers;
    private final int initialRenderDistance;
    private final boolean initialFastLighting;

    private int page;
    private int renderDistance;
    private int configuredWorkers;
    private int chunkSendSpeed;
    private boolean smoothMode;
    private boolean extraFpsSmoothing;
    private boolean fastSaving;
    private boolean fastChunkEncoder;
    private int compressionLevel;
    private boolean idleAutosave;
    private boolean unloadUnusedPoi;
    private boolean fastTerrainMath;
    private boolean nativeBoost;
    private boolean fastCompiler;
    private boolean fastLighting;
    private boolean scaleFog;
    private boolean clearMenuBg;
    private boolean liveHudOnLaunch;

    private SettingsScreen(Screen parent) {
        super(Component.literal("Chunking Settings"));
        this.parent = parent;
        int rawRd = ModConfig.CONFIGURED_FULL_CHUNK_RADIUS;
        this.renderDistance = rawRd <= 0 ? 0 : Math.max(32, Math.min(64, rawRd));
        this.configuredWorkers = Math.max(0, Math.min(maxWorkerChoices(), ModConfig.CONFIGURED_WORLDGEN_WORKERS));
        this.chunkSendSpeed = ModConfig.CHUNK_SEND_SPEED;
        this.smoothMode = ModConfig.ADAPTIVE_GOVERNOR;
        this.extraFpsSmoothing = ModConfig.CLIENT_FPS_OPTIMIZATIONS;
        this.fastSaving = ModConfig.FAST_ASYNC_SAVING;
        this.fastChunkEncoder = ModConfig.FAST_CHUNK_ENCODER;
        this.compressionLevel = ModConfig.COMPRESSION_LEVEL;
        this.idleAutosave = ModConfig.IDLE_AUTOSAVE;
        this.unloadUnusedPoi = ModConfig.UNLOAD_UNUSED_POI;
        this.fastTerrainMath = ModConfig.SIMD_NOISE;
        this.nativeBoost = ModConfig.NATIVE_ACCELERATION;
        this.fastCompiler = ModConfig.FAST_DENSITY_COMPILER;
        this.fastLighting = ModConfig.FAST_LIGHTING;
        this.scaleFog = ModConfig.SCALE_DIMENSION_FOG;
        this.clearMenuBg = ModConfig.REDUCE_SCREEN_BLUR;
        this.liveHudOnLaunch = ModConfig.LIVE_BENCHMARK_HUD;

        this.initialWorkers = this.configuredWorkers;
        this.initialRenderDistance = this.renderDistance;
        this.initialFastLighting = this.fastLighting;
    }

    public static Screen create(Screen parent) {
        if (FabricLoader.getInstance().isModLoaded("cloth-config")) {
            try {
                return ClothSettingsScreen.create(parent);
            } catch (LinkageError | RuntimeException e) {
                ChunkingMod.LOGGER.warn("[Chunking] Cloth Config screen failed; using built-in settings screen", e);
            }
        }
        return new SettingsScreen(parent);
    }

    private static int maxWorkerChoices() {
        return Math.max(4, Math.min(64, Runtime.getRuntime().availableProcessors()));
    }

    private static int nextStep(int[] steps, int current) {
        for (int step : steps) {
            if (step > current) {
                return step;
            }
        }
        return steps[0];
    }

    private static int nextWorkers(int current, int max) {
        if (current == 0) {
            return 1;
        }
        if (current < 8) {
            return Math.min(max, current + 1);
        }
        if (current < max) {
            return Math.min(max, current + 4);
        }
        return 0;
    }

    private static Component renderDistanceLabel(int configured) {
        if (configured <= 0) {
            return Component.literal("Max Render: Auto (" + ModConfig.defaultFullChunkRadius() + ")");
        }
        return Component.literal("Max Render: " + configured + " ch");
    }

    private static Component sendSpeedLabel(int pct) {
        return pct == 100
                ? Component.literal("Chunk Speed: 100%")
                : Component.literal("Chunk Speed: " + pct + "%");
    }

    private static Component workersLabel(int configured) {
        if (configured == 0) {
            return Component.literal("Threads: Auto (" + ModConfig.defaultWorldgenWorkers() + ")");
        }
        return Component.literal("Threads: " + configured);
    }

    private static Component compressionLabel(int level) {
        return switch (level) {
            case 1 -> Component.literal("Compression: 1 (Fast)");
            case 4 -> Component.literal("Compression: 4 (Bal)");
            case 6 -> Component.literal("Compression: 6 (Van)");
            case 9 -> Component.literal("Compression: 9 (Min)");
            default -> Component.literal("Compression: " + level);
        };
    }

    private static Component toggleLabel(String name, boolean on) {
        return Component.literal(name + ": " + (on ? "ON" : "OFF"));
    }

    private boolean needsRestart() {
        return this.configuredWorkers != this.initialWorkers
                || this.fastLighting != this.initialFastLighting
                || (MixinPlugin.isSodiumLoaded() && this.renderDistance != this.initialRenderDistance);
    }

    @Override
    protected void init() {
        int colW = 160;
        int leftX = this.width / 2 - colW - 4;
        int rightX = this.width / 2 + 4;
        int topY = Math.max(28, this.height / 6 - 6);
        int rowH = 22;
        int maxWorkers = maxWorkerChoices();

        addRenderableWidget(Button.builder(
                Component.literal(this.page == 0 ? "Page 1: General & Visuals" : "Page 2: World Gen & Saving"),
                btn -> {
                    this.page = (this.page + 1) & 1;
                    rebuildWidgets();
                }).bounds(this.width / 2 - 100, topY - 2, 200, 20).build());

        int r0 = topY + rowH;
        if (this.page == 0) {
            addRenderableWidget(Button.builder(workersLabel(this.configuredWorkers), btn -> {
                this.configuredWorkers = nextWorkers(this.configuredWorkers, maxWorkers);
                btn.setMessage(workersLabel(this.configuredWorkers));
            }).bounds(leftX, r0, colW, 20).build());

            addRenderableWidget(Button.builder(toggleLabel("Smooth Gameplay", this.smoothMode), btn -> {
                this.smoothMode = !this.smoothMode;
                btn.setMessage(toggleLabel("Smooth Gameplay", this.smoothMode));
            }).bounds(rightX, r0, colW, 20).build());

            addRenderableWidget(Button.builder(sendSpeedLabel(this.chunkSendSpeed), btn -> {
                this.chunkSendSpeed = nextStep(SEND_SPEED_STEPS, this.chunkSendSpeed);
                btn.setMessage(sendSpeedLabel(this.chunkSendSpeed));
            }).bounds(leftX, r0 + rowH, colW, 20).build());

            addRenderableWidget(Button.builder(toggleLabel("Extra FPS Smooth", this.extraFpsSmoothing), btn -> {
                this.extraFpsSmoothing = !this.extraFpsSmoothing;
                btn.setMessage(toggleLabel("Extra FPS Smooth", this.extraFpsSmoothing));
            }).bounds(rightX, r0 + rowH, colW, 20).build());

            addRenderableWidget(Button.builder(renderDistanceLabel(this.renderDistance), btn -> {
                this.renderDistance = nextStep(RENDER_DISTANCE_STEPS, this.renderDistance);
                btn.setMessage(renderDistanceLabel(this.renderDistance));
            }).bounds(leftX, r0 + rowH * 2, colW, 20).build());

            addRenderableWidget(Button.builder(toggleLabel("Nether/End Fog", this.scaleFog), btn -> {
                this.scaleFog = !this.scaleFog;
                btn.setMessage(toggleLabel("Nether/End Fog", this.scaleFog));
            }).bounds(rightX, r0 + rowH * 2, colW, 20).build());

            addRenderableWidget(Button.builder(toggleLabel("Clear Menu Bg", this.clearMenuBg), btn -> {
                this.clearMenuBg = !this.clearMenuBg;
                btn.setMessage(toggleLabel("Clear Menu Bg", this.clearMenuBg));
            }).bounds(leftX, r0 + rowH * 3, colW, 20).build());

            addRenderableWidget(Button.builder(toggleLabel("HUD on Startup", this.liveHudOnLaunch), btn -> {
                this.liveHudOnLaunch = !this.liveHudOnLaunch;
                btn.setMessage(toggleLabel("HUD on Startup", this.liveHudOnLaunch));
            }).bounds(rightX, r0 + rowH * 3, colW, 20).build());
        } else {
            addRenderableWidget(Button.builder(toggleLabel("Fast Terrain Math", this.fastTerrainMath), btn -> {
                this.fastTerrainMath = !this.fastTerrainMath;
                btn.setMessage(toggleLabel("Fast Terrain Math", this.fastTerrainMath));
            }).bounds(leftX, r0, colW, 20).build());

            addRenderableWidget(Button.builder(toggleLabel("CPU Boost (AVX2)", this.nativeBoost), btn -> {
                this.nativeBoost = !this.nativeBoost;
                btn.setMessage(toggleLabel("CPU Boost (AVX2)", this.nativeBoost));
            }).bounds(rightX, r0, colW, 20).build());

            addRenderableWidget(Button.builder(toggleLabel("Terrain Compiler", this.fastCompiler), btn -> {
                this.fastCompiler = !this.fastCompiler;
                btn.setMessage(toggleLabel("Terrain Compiler", this.fastCompiler));
            }).bounds(leftX, r0 + rowH, colW, 20).build());

            addRenderableWidget(Button.builder(toggleLabel("Built-in Lighting", this.fastLighting), btn -> {
                this.fastLighting = !this.fastLighting;
                btn.setMessage(toggleLabel("Built-in Lighting", this.fastLighting));
            }).bounds(rightX, r0 + rowH, colW, 20).build());

            addRenderableWidget(Button.builder(toggleLabel("Fast Chunk Save", this.fastSaving), btn -> {
                this.fastSaving = !this.fastSaving;
                btn.setMessage(toggleLabel("Fast Chunk Save", this.fastSaving));
            }).bounds(leftX, r0 + rowH * 2, colW, 20).build());

            addRenderableWidget(Button.builder(toggleLabel("Low-Mem Saving", this.fastChunkEncoder), btn -> {
                this.fastChunkEncoder = !this.fastChunkEncoder;
                btn.setMessage(toggleLabel("Low-Mem Saving", this.fastChunkEncoder));
            }).bounds(rightX, r0 + rowH * 2, colW, 20).build());

            addRenderableWidget(Button.builder(toggleLabel("Idle Autosave", this.idleAutosave), btn -> {
                this.idleAutosave = !this.idleAutosave;
                btn.setMessage(toggleLabel("Idle Autosave", this.idleAutosave));
            }).bounds(leftX, r0 + rowH * 3, colW, 20).build());

            addRenderableWidget(Button.builder(toggleLabel("Free Village Mem", this.unloadUnusedPoi), btn -> {
                this.unloadUnusedPoi = !this.unloadUnusedPoi;
                btn.setMessage(toggleLabel("Free Village Mem", this.unloadUnusedPoi));
            }).bounds(rightX, r0 + rowH * 3, colW, 20).build());

            addRenderableWidget(Button.builder(compressionLabel(this.compressionLevel), btn -> {
                this.compressionLevel = nextStep(COMPRESSION_STEPS, this.compressionLevel);
                btn.setMessage(compressionLabel(this.compressionLevel));
            }).bounds(this.width / 2 - 80, r0 + rowH * 4, 160, 20).build());
        }

        addRenderableWidget(Button.builder(Component.literal("Reset Defaults"), btn -> {
            this.configuredWorkers = 0;
            this.chunkSendSpeed = 100;
            this.smoothMode = true;
            this.extraFpsSmoothing = true;
            this.fastSaving = true;
            this.fastChunkEncoder = true;
            this.compressionLevel = 1;
            this.idleAutosave = true;
            this.unloadUnusedPoi = true;
            this.fastTerrainMath = true;
            this.nativeBoost = true;
            this.fastCompiler = true;
            this.fastLighting = true;
            this.renderDistance = 0;
            this.scaleFog = true;
            this.clearMenuBg = false;
            this.liveHudOnLaunch = false;
            rebuildWidgets();
        }).bounds(this.width / 2 - 75, r0 + rowH * 5 + 2, 150, 20).build());

        int bottomY = Math.min(this.height - 26, r0 + rowH * 6 + 16);
        addRenderableWidget(Button.builder(Component.literal("Done"), btn -> {
            saveAndApply();
            onClose();
        }).bounds(this.width / 2 - 100, bottomY, 200, 20).build());
    }

    private void saveAndApply() {
        ModConfig.setConfiguredFullChunkRadius(this.renderDistance);
        ModConfig.setConfiguredWorkers(this.configuredWorkers);
        ModConfig.setChunkSendSpeed(this.chunkSendSpeed);
        ModConfig.ADAPTIVE_GOVERNOR = this.smoothMode;
        ModConfig.CLIENT_FPS_OPTIMIZATIONS = this.extraFpsSmoothing;
        ModConfig.FAST_ASYNC_SAVING = this.fastSaving;
        ModConfig.FAST_CHUNK_ENCODER = this.fastChunkEncoder;
        ModConfig.setCompressionLevel(this.compressionLevel);
        ModConfig.IDLE_AUTOSAVE = this.idleAutosave;
        ModConfig.UNLOAD_UNUSED_POI = this.unloadUnusedPoi;
        ModConfig.SIMD_NOISE = this.fastTerrainMath;
        ModConfig.NATIVE_ACCELERATION = this.nativeBoost;
        ModConfig.FAST_DENSITY_COMPILER = this.fastCompiler;
        ModConfig.FAST_LIGHTING = this.fastLighting;
        ModConfig.SCALE_DIMENSION_FOG = this.scaleFog;
        ModConfig.REDUCE_SCREEN_BLUR = this.clearMenuBg;
        ModConfig.LIVE_BENCHMARK_HUD = this.liveHudOnLaunch;

        DebugHud.setVisible(this.liveHudOnLaunch);
        if (!MixinPlugin.isC2meLoaded() && !Boolean.getBoolean("chunking.passive")) {
            ChunkEngine.get().workerPool().setParallelism(ModConfig.WORLDGEN_WORKERS);
            if (this.smoothMode) {
                FrameGuard.get().start(ChunkEngine.get().workerPool().parallelism(), ChunkingMod.LOGGER::info);
            } else {
                FrameGuard.get().stop();
            }
        }
        ModConfig.save();
        ClientRuntime.refreshRenderDistanceSlider();
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float a) {
        super.extractRenderState(graphics, mouseX, mouseY, a);
        graphics.centeredText(this.font, this.title, this.width / 2, 14, 0xFFFFFFFF);
        if (needsRestart()) {
            int msgY = Math.min(this.height - 42, Math.max(28, this.height / 6 - 6) + 24 + 22 * 5 + 24);
            graphics.centeredText(
                    this.font,
                    Component.literal("Restart Minecraft to apply thread, lighting, or render changes."),
                    this.width / 2,
                    msgY,
                    0xFFFACC15
            );
        }
    }

    @Override
    public void onClose() {
        if (this.minecraft != null && this.minecraft.gui != null) {
            this.minecraft.gui.setScreen(this.parent);
        }
    }
}
