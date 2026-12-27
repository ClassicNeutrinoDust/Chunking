package com.chunking.engine.client.mixin.world;

import com.chunking.engine.client.ClientRuntime;
import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.scheduler.FrameGuard;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Deque;

// Enforces an independent governor-adaptive nanosecond Render-thread budget on
// ClientLevel.pollLightUpdates() and accounts LevelLightEngine.runLightUpdates() against the shared
// streaming budget so light update queues never cause frame spikes during GUI transitions, initial
// world load, fast turns, or high-speed chunk streaming.
@Mixin(ClientLevel.class)
public abstract class ClientLevelMixin {
    @Shadow
    @Final
    private Deque<Runnable> lightUpdateQueue;

    @Unique
    private long chunking$lastLightRunNs;

    @WrapOperation(
            method = "update",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/lighting/LevelLightEngine;runLightUpdates()I"
            ),
            require = 0
    )
    private int chunking$accountClientRunLightUpdates(
            LevelLightEngine lightEngine,
            Operation<Integer> original
    ) {
        long t0;
        int result;
        // Run client light updates atomically without mid-BFS aborts so sections never flicker or
        // trigger repeated multi-frame Sodium mesh rebuilds.
        t0 = System.nanoTime();
        result = original.call(lightEngine);
        long elapsed = System.nanoTime() - t0;
        this.chunking$lastLightRunNs = Math.max(0L, elapsed);
        if (elapsed > 0L) {
            ClientRuntime.consumeStreamingBudget(elapsed);
            ClientRuntime.addLightRunNs(elapsed);
        }
        return result;
    }

    @Inject(method = "pollLightUpdates", at = @At("HEAD"), cancellable = true)
    private void chunking$budgetLightUpdates(CallbackInfo ci) {
        if (this.lightUpdateQueue.isEmpty()) {
            ClientRuntime.recordClientLightQueueSize(0);
            ci.cancel();
            return;
        }
        int qSize = this.lightUpdateQueue.size();
        ClientRuntime.recordClientLightQueueSize(qSize);
        FrameGuard gov = FrameGuard.get();
        boolean localSpike = ClientRuntime.isInLocalFrameSpike();
        boolean turningFast = ClientRuntime.get().isTurningFast();
        boolean guiTransition = ClientRuntime.isInGuiTransition();
        int target;
        long budgetNs;

        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            boolean heavyPrevLight = this.chunking$lastLightRunNs > 2_000_000L;
            boolean movingFast = ClientRuntime.get().isMovingFast();
            double baseMs = Math.max(4.0D, gov.frameBaselineMs());
            if (guiTransition) {
                budgetNs = 120_000L;
                target = 2;
            } else if (heavyPrevLight) {
                budgetNs = 150_000L;
                target = Math.min(qSize, 2);
            } else if (gov.isInFrameHitch() || localSpike) {
                budgetNs = 160_000L;
                target = Math.min(qSize, qSize > 128 ? 3 : 2);
            } else if (gov.isInitialWorldLoadWindow()) {
                budgetNs = Math.max(200_000L, Math.min(400_000L, (long) (baseMs * 32_000.0D)));
                target = Math.min(qSize, Math.max(2, Math.min(4, (int) Math.round(baseMs / 4.0D))));
            } else {
                budgetNs = Math.max(220_000L, Math.min(600_000L, (long) (baseMs * 40_000.0D)));
                target = Math.max(3, Math.min(8, (int) Math.round(baseMs / 3.0D)));
                if (turningFast
                        || gov.level() == FrameGuard.Level.SEVERE
                        || gov.level() == FrameGuard.Level.MILD
                        || gov.isFramePressured()) {
                    budgetNs = Math.max(180_000L, (budgetNs * 3L) / 4L);
                    target = Math.max(2, (target * 3) / 4);
                }
            }

            if (!guiTransition) {
                int rampStart = movingFast ? 64 : 96;
                boolean allowRamp = !turningFast
                        && !heavyPrevLight
                        && !gov.isInitialWorldLoadWindow()
                        && !localSpike
                        && !gov.isInFrameHitch()
                        && qSize > rampStart;
                if (allowRamp) {
                    double ramp = Math.min(1.0D, (qSize - rampStart) / 384.0D);
                    long rampCap = Math.min(1_100_000L, Math.max(850_000L, (long) (baseMs * 65_000.0D)));
                    int rampTarget = Math.min(16, Math.max(8, target + (int) Math.round(ramp * 8.0D)));
                    long rampBudget = Math.round(budgetNs + ramp * (rampCap - budgetNs));
                    target = Math.min(qSize, Math.max(target, rampTarget));
                    budgetNs = Math.max(budgetNs, Math.min(rampCap, rampBudget));
                }
                if (qSize > 256 && !heavyPrevLight) {
                    target = Math.min(qSize, Math.min(16, Math.max(target, qSize >> 4)));
                }
                long sharedNs = ClientRuntime.remainingStreamingBudgetNs(budgetNs);
                long minFloor = qSize > 256 ? Math.min(budgetNs, 240_000L) : 120_000L;
                budgetNs = Math.min(budgetNs, Math.max(minFloor, sharedNs));
            }
        } else {
            target = Math.max(8, Math.min(192, qSize / 4));
            if (guiTransition) {
                budgetNs = 150_000L;
                target = Math.min(target, 12);
            } else if (gov.isInitialWorldLoadWindow()) {
                budgetNs = 300_000L;
                target = Math.min(target, 32);
            } else {
                FrameGuard.Level lvl = gov.level();
                if (lvl == FrameGuard.Level.SEVERE) {
                    budgetNs = 250_000L;
                    target = Math.min(target, 24);
                } else if (gov.isInFrameHitch() || localSpike) {
                    budgetNs = 350_000L;
                    target = Math.min(target, 32);
                } else if (lvl == FrameGuard.Level.MILD || gov.isFramePressured()) {
                    budgetNs = 420_000L;
                    target = Math.min(target, 48);
                } else {
                    budgetNs = qSize >= 2000 ? 650_000L : 500_000L;
                }
            }
            if (!guiTransition) {
                if (turningFast && !gov.isInitialWorldLoadWindow()) {
                    target = Math.min(target, 16);
                    budgetNs = Math.min(budgetNs, 300_000L);
                } else if (qSize > 128 && !localSpike && !gov.isInFrameHitch()) {
                    double ramp = Math.min(1.0D, (qSize - 128) / 1400.0D);
                    int rampTarget = (int) Math.round(target + ramp * (384 - target));
                    target = Math.min(qSize, Math.max(target, rampTarget));
                    long rampBudget = (long) Math.round(budgetNs + ramp * (1_200_000L - budgetNs));
                    budgetNs = Math.max(budgetNs, rampBudget);
                }
                long sharedNs = ClientRuntime.remainingStreamingBudgetNs(budgetNs);
                long minFloor = qSize > 512 ? Math.min(budgetNs, 500_000L) : 200_000L;
                budgetNs = Math.min(budgetNs, Math.max(minFloor, sharedNs));
            }
        }

        long startNs = System.nanoTime();
        for (int i = 0; i < target; i++) {
            Runnable task = this.lightUpdateQueue.poll();
            if (task == null) {
                break;
            }
            task.run();
            if ((System.nanoTime() - startNs) >= budgetNs) {
                break;
            }
        }
        long pollElapsed = System.nanoTime() - startNs;
        ClientRuntime.recordClientLightQueueSize(this.lightUpdateQueue.size());
        ClientRuntime.consumeStreamingBudget(pollElapsed);
        ClientRuntime.addLightPollNs(pollElapsed);
        ci.cancel();
    }
}
