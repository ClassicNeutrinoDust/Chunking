package com.chunking.engine.client.mixin.render;

import com.chunking.engine.client.ClientRuntime;
import com.chunking.engine.base.MixinPlugin;
import com.chunking.engine.scheduler.FrameGuard;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.PrioritizeChunkUpdates;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

// Drives the frame-rate governor, initializes the unified per-frame streaming budget, and suppresses
// render-thread synchronous section compiles during fast flight or non-CALM frame headroom without
// injecting any custom draw passes (keeping Iris, Voxy, and Distant Horizons rendering pipelines 100%
// untouched).
@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin {
    @Unique
    private long chunking$syncCompileDeadlineNs;

    @Unique
    private int chunking$syncCompilesThisFrame;

    @Unique
    private int chunking$maxSyncCompilesThisFrame;

    @Unique
    private static boolean chunking$renderThreadPinned;

    @Unique
    private boolean chunking$boostedRenderPriority;

    @Unique
    private boolean chunking$gpuProbed;

    @Unique
    private static volatile boolean chunking$irisProbeInit;

    @Unique
    private static volatile VarHandle chunking$irisShadowActiveHandle;

    @Unique
    private static boolean chunking$isIrisShadowPass() {
        if (!MixinPlugin.isIrisLoaded()) {
            return false;
        }
        if (!chunking$irisProbeInit) {
            chunking$irisProbeInit = true;
            try {
                Class<?> sr = Class.forName("net.irisshaders.iris.shadows.ShadowRenderer");
                chunking$irisShadowActiveHandle = MethodHandles.lookup().findStaticVarHandle(sr, "ACTIVE", boolean.class);
            } catch (Throwable ignored) {
                chunking$irisShadowActiveHandle = null;
            }
        }
        VarHandle h = chunking$irisShadowActiveHandle;
        if (h != null) {
            try {
                return (boolean) h.get();
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    @Inject(method = "compileSections", at = @At("HEAD"), require = 0)
    private void chunking$beginCompileSectionsFrame(CameraRenderState cameraRenderState, CallbackInfo ci) {
        this.chunking$syncCompilesThisFrame = 0;
        ClientRuntime runtime = ClientRuntime.get();
        FrameGuard gov = FrameGuard.get();
        if (runtime.isMovingFast()
                || runtime.isTurningFast()
                || gov.isInitialWorldLoadWindow()
                || gov.isFramePressured()
                || gov.isInFrameHitch()
                || ClientRuntime.isInLocalFrameSpike()
                || ClientRuntime.isInGuiTransition()
                || ClientRuntime.isStreamingBudgetExhausted()
                || gov.level() != FrameGuard.Level.CALM) {
            this.chunking$maxSyncCompilesThisFrame = 0;
            this.chunking$syncCompileDeadlineNs = 0L;
        } else {
            long syncBudgetNs = ClientRuntime.remainingStreamingBudgetNs(600_000L);
            if (syncBudgetNs < 150_000L) {
                this.chunking$maxSyncCompilesThisFrame = 0;
                this.chunking$syncCompileDeadlineNs = 0L;
            } else {
                this.chunking$maxSyncCompilesThisFrame = 1;
                this.chunking$syncCompileDeadlineNs = System.nanoTime() + syncBudgetNs;
            }
        }
    }

    // Prevents non-player-edited arriving/lit chunks under PrioritizeChunkUpdates.NEARBY from running
    // synchronous render-thread compileSync rebuilds while keeping instant fade-in disabled for nearby
    // sections.
    @WrapOperation(
            method = "compileSections",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/client/renderer/state/OptionsRenderState;prioritizeChunkUpdates:Lnet/minecraft/client/PrioritizeChunkUpdates;",
                    opcode = Opcodes.GETFIELD
            ),
            require = 0
    )
    private PrioritizeChunkUpdates chunking$avoidStreamingSyncCompiles(
            OptionsRenderState options,
            Operation<PrioritizeChunkUpdates> original
    ) {
        PrioritizeChunkUpdates mode = original.call(options);
        if (MixinPlugin.isSodiumLoaded() || MixinPlugin.isVulkanModLoaded()) {
            return mode;
        }
        return mode == PrioritizeChunkUpdates.NEARBY ? PrioritizeChunkUpdates.PLAYER_AFFECTED : mode;
    }

    // Offloads all section rebuilds to asynchronous workers during flight or frame-time pressure, and
    // bounds stationary player-initiated synchronous rebuilds to at most 1 section / 0.6 ms per frame
    // accounted against the unified streaming budget.
    @WrapOperation(
            method = "compileSections",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection;compileSync(Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;)V"
            ),
            require = 0
    )
    private void chunking$budgetSyncSectionCompile(
            SectionRenderDispatcher.RenderSection section,
            RenderSectionRegion region,
            Operation<Void> original
    ) {
        if (MixinPlugin.isSodiumLoaded() || MixinPlugin.isVulkanModLoaded()) {
            original.call(section, region);
            return;
        }
        long nowNs = System.nanoTime();
        if (this.chunking$syncCompilesThisFrame < this.chunking$maxSyncCompilesThisFrame
                && nowNs < this.chunking$syncCompileDeadlineNs) {
            this.chunking$syncCompilesThisFrame++;
            original.call(section, region);
            ClientRuntime.consumeStreamingBudget(System.nanoTime() - nowNs);
        } else {
            section.compileAsync(region);
        }
    }

    @Unique
    private long chunking$lastRenderPassNs;

    @Unique
    private long chunking$renderPassStartNs;

    @Unique
    private int chunking$renderPassDepth;

    @Inject(method = "render", at = @At("HEAD"))
    private void chunking$updateCameraAndGovernor(
            GraphicsResourceAllocator allocator,
            DeltaTracker deltaTracker,
            boolean renderBlockOutline,
            CameraRenderState cameraRenderState,
            Matrix4fc modelViewMatrix,
            GpuBufferSlice fogBuffer,
            Vector4f skyColor,
            boolean shouldRenderSky,
            CallbackInfo ci
    ) {
        if (!this.chunking$boostedRenderPriority) {
            this.chunking$boostedRenderPriority = true;
            try {
                // Keep Render thread at NORM_PRIORITY (matching Server, Workers, ZGC, and OpenGL
                // driver threads) by default to prevent Windows priority-inversion stalls.
                // -Dchunking.client_render_boost=true remains available as an opt-in override.
                if (Boolean.parseBoolean(System.getProperty("chunking.client_render_boost", "false"))) {
                    Thread cur = Thread.currentThread();
                    int targetPrio = Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 1);
                    if (cur.getPriority() != targetPrio) {
                        cur.setPriority(targetPrio);
                    }
                }
                com.chunking.engine.base.core.ThreadHints.preferHighPerformanceCurrentThread();
            } catch (Throwable ignored) {
            }
        }
        if (!chunking$renderThreadPinned) {
            chunking$renderThreadPinned = true;
            try {
                com.chunking.engine.base.core.ThreadHints.preferPCoreCurrentThread();
            } catch (Throwable ignored) {
            }
        }
        if (!this.chunking$gpuProbed) {
            this.chunking$gpuProbed = true;
            try {
                com.mojang.blaze3d.systems.GpuDevice dev = com.mojang.blaze3d.systems.RenderSystem.tryGetDevice();
                if (dev != null) {
                    com.mojang.blaze3d.systems.DeviceInfo info = dev.getDeviceInfo();
                    if (info != null) {
                        com.mojang.blaze3d.systems.DeviceType type = info.type();
                        boolean igpu = FrameGuard.classifyIntegratedGpu(
                                info.vendorName(),
                                info.name(),
                                type == com.mojang.blaze3d.systems.DeviceType.INTEGRATED
                                        || type == com.mojang.blaze3d.systems.DeviceType.CPU,
                                type == com.mojang.blaze3d.systems.DeviceType.DISCRETE
                        );
                        FrameGuard.get().setIntegratedGpu(igpu);
                        com.chunking.engine.ChunkingMod.LOGGER.info(
                                "Chunking GPU profile: {} ({}, type={}) -> {}",
                                info.name(), info.vendorName(), type, igpu ? "iGPU-optimized" : "discrete");
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (this.chunking$renderPassDepth > 0) {
            long nowCheck = System.nanoTime();
            if (this.chunking$renderPassStartNs != 0L && (nowCheck - this.chunking$renderPassStartNs) > 1_000_000_000L) {
                this.chunking$renderPassDepth = 0;
                this.chunking$renderPassStartNs = 0L;
            } else {
                this.chunking$renderPassDepth++;
                return;
            }
        }
        if (ClientRuntime.isIrisShadowPass()) {
            return;
        }
        long nowNs = System.nanoTime();
        // Skip duplicate render-pass invocations (mirror/secondary passes) so frame baselines stay accurate.
        if (this.chunking$lastRenderPassNs != 0L && (nowNs - this.chunking$lastRenderPassNs) < 500_000L) {
            return;
        }
        this.chunking$renderPassDepth = 1;
        this.chunking$lastRenderPassNs = nowNs;
        this.chunking$renderPassStartNs = nowNs;
        Minecraft mcFrame = Minecraft.getInstance();
        FrameGuard gov = FrameGuard.get();
        if (mcFrame == null || mcFrame.isWindowActive() || com.chunking.engine.client.bench.ClientBenchDriver.ENABLED) {
            gov.onFrame(nowNs);
        }
        ClientRuntime.onRenderFrame(nowNs, gov.frameBaselineMs());
        com.chunking.engine.base.core.LiveStats.get().onFrame(nowNs);

        if (cameraRenderState == null || cameraRenderState.pos == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.options == null || mc.level == null) {
            return;
        }

        ClientRuntime.get().updateCameraMotion(
                cameraRenderState.pos.x,
                cameraRenderState.pos.y,
                cameraRenderState.pos.z,
                cameraRenderState.yRot,
                cameraRenderState.xRot,
                nowNs
        );
    }

    @Inject(method = "render", at = @At("RETURN"))
    private void chunking$endRenderPassTiming(CallbackInfo ci) {
        if (this.chunking$renderPassDepth <= 0) {
            return;
        }
        if (--this.chunking$renderPassDepth > 0) {
            return;
        }
        long startNs = this.chunking$renderPassStartNs;
        if (startNs != 0L) {
            this.chunking$renderPassStartNs = 0L;
            ClientRuntime.recordRenderPassDurationNs(System.nanoTime() - startNs);
            ClientRuntime.beginFrameStreamingBudget(ClientRuntime.computeFrameStreamingBudgetNs(FrameGuard.get()));
        }
    }

    @Inject(method = "resetLevelRenderData", at = @At("HEAD"))
    private void chunking$onResetLevelRenderData(CallbackInfo ci) {
        this.chunking$renderPassDepth = 0;
        this.chunking$renderPassStartNs = 0L;
        ClientRuntime.get().onWorldReset();
    }
}
