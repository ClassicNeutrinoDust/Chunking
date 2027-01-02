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

// frame budget for pollLightUpdates / runLightUpdates
@Mixin(ClientLevel.class)
public abstract class ClientLevelMixin {
    @Shadow
    @Final
    private Deque<Runnable> lightUpdateQueue;

    @Unique
    private long chunking$lastLightRunNs;

    @Unique
    private double chunking$lightRunEwmaNs;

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
        if (!lightEngine.hasLightWork()) {
            this.chunking$lastLightRunNs = 0L;
            this.chunking$lightRunEwmaNs *= 0.80D;
            return original.call(lightEngine);
        }
        // run whole BFS or sections flicker and rebuild
        long t0 = System.nanoTime();
        int result = original.call(lightEngine);
        long elapsed = Math.max(0L, System.nanoTime() - t0);
        this.chunking$lastLightRunNs = elapsed;
        this.chunking$lightRunEwmaNs += 0.30D * (elapsed - this.chunking$lightRunEwmaNs);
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
            boolean scalableLux = com.chunking.engine.base.MixinPlugin.isScalableLuxLoaded();
            boolean heavyPrevLight = scalableLux
                    ? (this.chunking$lastLightRunNs > 2_000_000L || this.chunking$lightRunEwmaNs > 1_500_000.0D)
                    : (this.chunking$lastLightRunNs > 2_000_000L || this.chunking$lightRunEwmaNs > 1_400_000.0D);
            boolean movingFast = ClientRuntime.get().isMovingFast();
            double baseMs = Math.max(2.2D, gov.frameBaselineMs());
            if (guiTransition) {
                budgetNs = 120_000L;
                target = 2;
            } else if (gov.isColdStartShieldWindow()) {
                budgetNs = 180_000L;
                target = Math.min(qSize, 2);
            } else if (heavyPrevLight) {
                budgetNs = 150_000L;
                target = Math.min(qSize, scalableLux ? 2 : 1);
            } else if (gov.isInFrameHitch() || localSpike) {
                budgetNs = 160_000L;
                target = Math.min(qSize, qSize > 128 ? 3 : 2);
            } else if (gov.isInitialWorldLoadWindow()) {
                budgetNs = Math.max(150_000L, Math.min(450_000L, (long) (baseMs * 35_000.0D)));
                target = Math.min(qSize, Math.max(2, Math.min(5, (int) Math.round(baseMs / 4.0D))));
            } else if (scalableLux) {
                budgetNs = Math.max(350_000L, Math.min(600_000L, (long) (baseMs * 50_000.0D)));
                target = Math.max(4, Math.min(8, (int) Math.round(baseMs / 2.5D)));
                if (turningFast
                        || gov.level() == FrameGuard.Level.SEVERE
                        || gov.level() == FrameGuard.Level.MILD
                        || gov.isFramePressured()) {
                    budgetNs = Math.max(200_000L, (budgetNs * 3L) / 4L);
                    target = Math.max(3, (target * 3) / 4);
                }
            } else {
                budgetNs = Math.max(200_000L, Math.min(550_000L, (long) (baseMs * 42_000.0D)));
                target = Math.max(3, Math.min(6, (int) Math.round(baseMs / 3.2D)));
                if (turningFast
                        || gov.level() == FrameGuard.Level.SEVERE
                        || gov.level() == FrameGuard.Level.MILD
                        || gov.isFramePressured()) {
                    budgetNs = Math.max(140_000L, (budgetNs * 3L) / 4L);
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
                int maxRampTarget = scalableLux ? 16 : 12;
                if (allowRamp) {
                    double ramp = Math.min(1.0D, (qSize - rampStart) / 384.0D);
                    long rampCap = Math.min(750_000L, Math.max(400_000L, (long) (baseMs * 65_000.0D)));
                    int rampTarget = Math.min(maxRampTarget, Math.max(target, target + (int) Math.round(ramp * 6.0D)));
                    long rampBudget = Math.round(budgetNs + ramp * (rampCap - budgetNs));
                    target = Math.min(qSize, Math.max(target, rampTarget));
                    budgetNs = Math.max(budgetNs, Math.min(rampCap, rampBudget));
                }
                if (qSize > 256 && !heavyPrevLight) {
                    target = Math.min(qSize, Math.min(maxRampTarget, Math.max(target, qSize >> 5)));
                }
                long sharedNs = ClientRuntime.remainingStreamingBudgetNs(budgetNs);
                long minFloor = qSize > 256 ? Math.min(budgetNs, 180_000L) : 80_000L;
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
