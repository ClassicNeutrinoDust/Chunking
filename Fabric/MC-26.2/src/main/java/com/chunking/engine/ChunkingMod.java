package com.chunking.engine;

import com.chunking.engine.base.command.ChunkingCommand;
import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.ChunkEngine;
import com.chunking.engine.base.core.CpuTopology;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ChunkingMod implements ModInitializer {
    public static final String MOD_ID = "chunking";
    public static final Logger LOGGER = LoggerFactory.getLogger("Chunking");
    private static volatile long serverTickStartNs;

    private static void resetSessionState() {
        serverTickStartNs = 0L;
        ChunkEngine.get().velocityTracker().clear();
        com.chunking.engine.scheduler.FrameGuard.get().resetSession();
        com.chunking.engine.scheduler.TaskQueue.resetSession();
        com.chunking.engine.scheduler.LoadPacer.resetSession();
        com.chunking.engine.scheduler.TickBudget.resetSession();
        com.chunking.engine.base.core.LiveStats.get().resetSession();
        ChunkEngine.get().stageProfiler().reset();
        com.chunking.engine.base.compat.ModCompat.resetSession();
        com.chunking.engine.chunk.BlockTagBits.invalidateTagCache();
        com.chunking.engine.io.EncodedCache.clear();
        com.chunking.engine.io.SectionWriter.clearSessionCaches();
        com.chunking.engine.worldgen.structure.FastStructureDataFix.clearSessionCaches();
        com.chunking.engine.io.SectionReader.clearSessionCaches();
        com.chunking.engine.worldgen.surface.FastSurface.clearSessionCaches();
        com.chunking.engine.noise.JitSupport.clearSessionCaches();
        com.chunking.engine.noise.NoiseJit.clearSessionCaches();
    }

    @Override
    public void onInitialize() {
        if (Boolean.getBoolean("chunking.passive")) {
            LOGGER.info("Chunking disabled (passive=true)");
            return;
        }
        if (com.chunking.engine.base.MixinPlugin.isC2meLoaded()) {
            LOGGER.warn("C2ME detected alongside Chunking; Chunking mixins are disabled to avoid conflicts.");
            return;
        }
        ChunkEngine engine = ChunkEngine.get();
        if (ModConfig.ADAPTIVE_GOVERNOR) {
            com.chunking.engine.scheduler.FrameGuard.get().start(engine.workerPool().parallelism(), LOGGER::info);
        }
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                ChunkingCommand.register(dispatcher));
        ServerLifecycleEvents.SERVER_STARTING.register(server -> resetSessionState());
        ServerLifecycleEvents.END_DATA_PACK_RELOAD.register((server, resourceManager, success) -> {
            if (success) {
                com.chunking.engine.chunk.BlockTagBits.invalidateTagCache();
                com.chunking.engine.noise.NoiseJit.clearSessionCaches();
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            resetSessionState();
            if (!ModConfig.isClientEnvironment()) {
                com.chunking.engine.scheduler.FrameGuard.get().stop();
                ChunkEngine.get().close();
            }
        });
        ServerTickEvents.START_SERVER_TICK.register(server -> {
            serverTickStartNs = System.nanoTime();
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            long start = serverTickStartNs;
            if (start == 0L) {
                return;
            }
            double fullMs = (System.nanoTime() - start) / 1_000_000.0D;
            int tick = server.getTickCount();
            com.chunking.engine.scheduler.TickBudget.recordFullTickMs(tick, fullMs);
            if (ModConfig.ADAPTIVE_GOVERNOR) {
                com.chunking.engine.scheduler.FrameGuard.get().onServerTick(
                        tick,
                        Math.max(fullMs, com.chunking.engine.scheduler.TickBudget.measureEffectiveTickMs(server)));
            }
        });
        String version = FabricLoader.getInstance()
                .getModContainer(MOD_ID)
                .map(c -> c.getMetadata().getVersion().getFriendlyString())
                .orElse("2.1.0");
        LOGGER.info(
                "Chunking {} initialized: workers={}, fullChunkRadius={}, simd={}, preferPCores={}, topology={}",
                version,
                engine.workerPool().parallelism(),
                ModConfig.FULL_CHUNK_RADIUS,
                ModConfig.SIMD_NOISE,
                ModConfig.PREFER_P_CORES,
                CpuTopology.get().summary()
        );
    }
}
