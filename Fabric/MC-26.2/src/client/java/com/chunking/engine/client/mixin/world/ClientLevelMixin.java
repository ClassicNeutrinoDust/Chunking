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
        long t0 = System.nanoTime();
        int result = original.call(lightEngine);
        long elapsed = System.nanoTime() - t0;
        if (elapsed > 0L) {
            ClientRuntime.consumeStreamingBudget(elapsed);
            ClientRuntime.addLightRunNs(elapsed);
        }
        return result;
    }

    @Inject(method = "pollLightUpdates", at = @At("HEAD"), cancellable = true)
    private void chunking$budgetLightUpdates(CallbackInfo ci) {
        int qSize = this.lightUpdateQueue.size();
        ClientRuntime.recordClientLightQueueSize(qSize);
        if (qSize == 0) {
            ci.cancel();
            return;
        }
        FrameGuard gov = FrameGuard.get();
        boolean localSpike = ClientRuntime.isInLocalFrameSpike();
        boolean turningFast = ClientRuntime.get().isTurningFast();
        boolean guiTransition = ClientRuntime.isInGuiTransition();
        int target;
        long budgetNs;

        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            double baseMs = Math.max(1.0D, gov.frameBaselineMs());
            boolean lookingAround = ClientRuntime.get().isLookingAround();
            if (guiTransition) {
                budgetNs = 150_000L;
                target = 1;
            } else if (gov.isInitialWorldLoadWindow()) {
                budgetNs = 300_000L;
                target = Math.min(qSize, Math.max(4, Math.min(24, qSize / 4)));
            } else if (gov.level() == FrameGuard.Level.SEVERE) {
                budgetNs = 200_000L;
                target = 2;
            } else if (gov.isInFrameHitch() || localSpike) {
                budgetNs = 220_000L;
                target = 2;
            } else if (turningFast) {
                budgetNs = ClientRuntime.isRecentlyMovedFast() ? 180_000L : 220_000L;
                target = 2;
            } else if (lookingAround) {
                budgetNs = 280_000L;
                target = 3;
            } else if (gov.level() == FrameGuard.Level.MILD || gov.isFramePressured()) {
                budgetNs = 360_000L;
                target = baseMs < 9.0D ? 4 : 5;
            } else if (baseMs < 6.0D) {
                target = 6;
                budgetNs = 450_000L;
            } else if (baseMs < 11.0D) {
                target = 6;
                budgetNs = 480_000L;
            } else {
                target = 6;
                budgetNs = 480_000L;
            }

            if (!guiTransition) {
                if (!turningFast
                        && !lookingAround
                        && !localSpike
                        && !gov.isInFrameHitch()
                        && !gov.isInitialWorldLoadWindow()
                        && qSize > 64) {
                    double ramp = Math.min(1.0D, (qSize - 64) / 512.0D);
                    int rampTarget = target + (int) Math.round(ramp * 12.0D);
                    long rampBudget = Math.round(budgetNs + ramp * (900_000L - budgetNs));
                    target = Math.min(qSize, Math.max(target, rampTarget));
                    budgetNs = Math.max(budgetNs, Math.min(900_000L, rampBudget));
                }
                long sharedNs = ClientRuntime.remainingStreamingBudgetNs(budgetNs);
                long minFloor = qSize > 256 ? Math.min(budgetNs, 350_000L) : 150_000L;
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
        ClientRuntime.consumeStreamingBudget(pollElapsed);
        ClientRuntime.addLightPollNs(pollElapsed);
        ci.cancel();
    }
}
