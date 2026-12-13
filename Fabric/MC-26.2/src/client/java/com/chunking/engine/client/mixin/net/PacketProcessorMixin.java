package com.chunking.engine.client.mixin.net;

import com.chunking.engine.client.ClientRuntime;
import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.MixinPlugin;
import com.chunking.engine.scheduler.FrameGuard;
import com.chunking.engine.chunk.access.net.QueuedPacketAccess;
import net.minecraft.client.Minecraft;
import net.minecraft.network.PacketProcessor;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Queue;

// Enforces an adaptive frame-time & chunk-count budget on queued ClientboundLevelChunkWithLightPacket
// instances on Minecraft's client render thread, preserving strict FIFO packet ordering so gameplay,
// unload, light, and batch-finish ACKs never stall while chunk-load bursts no longer destroy 0.1% / 1%
// low FPS.
@Mixin(PacketProcessor.class)
public abstract class PacketProcessorMixin {
    @Unique
    private static final int AVAILABLE_PROCESSORS = Runtime.getRuntime().availableProcessors();

    @Shadow
    @Final
    private Thread runningThread;

    @Shadow
    @Final
    private Queue<Object> packetsToBeHandled;

    @Shadow
    private boolean closed;

    @Inject(method = "processQueuedPackets", at = @At("HEAD"), cancellable = true)
    private void chunking$budgetClientChunkPacketsFifo(CallbackInfo ci) {
        if (this.closed || Thread.currentThread() != this.runningThread) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.packetProcessor() != (Object) this) {
            return;
        }
        Object head = this.packetsToBeHandled.peek();
        if (head == null) {
            ci.cancel();
            return;
        }
        if (!(head instanceof QueuedPacketAccess)) {
            return;
        }

        if (mc.level == null) {
            return;
        }
        boolean guiTransition = ClientRuntime.isInGuiTransition();
        int qSize = this.packetsToBeHandled.size();
        ClientRuntime.recordClientPacketQueueSize(qSize);
        FrameGuard gov = FrameGuard.get();
        long budgetNs = gov.packetBudgetNs();
        int minChunks = gov.minChunkPacketsPerFrame();
        int maxChunks = gov.maxChunkPacketsPerFrame();
        boolean localSpike = ClientRuntime.isInLocalFrameSpike();
        boolean frameHitch = gov.isInFrameHitch() || localSpike;
        boolean movingFast = ClientRuntime.get().isMovingFast();
        boolean turningFast = ClientRuntime.get().isTurningFast();
        boolean lookingAround = ClientRuntime.get().isLookingAround();
        if (guiTransition) {
            budgetNs = Math.min(budgetNs, 350_000L);
            minChunks = 1;
            maxChunks = Math.min(maxChunks, 2);
        } else if (frameHitch) {
            budgetNs = Math.min(budgetNs, ModConfig.CLIENT_FPS_OPTIMIZATIONS ? 550_000L : 600_000L);
            maxChunks = Math.min(maxChunks, Math.max(minChunks, 4));
        } else if (!gov.isInitialWorldLoadWindow()) {
            if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
                double baseMs = Math.max(1.0D, gov.frameBaselineMs());
                long baseBudget = gov.packetBudgetNs();
                if (turningFast) {
                    if (movingFast || ClientRuntime.isRecentlyMovedFast()) {
                        budgetNs = Math.min(baseBudget, 500_000L);
                        maxChunks = Math.min(maxChunks, 2);
                    } else {
                        budgetNs = Math.min(baseBudget, 600_000L);
                        maxChunks = Math.min(maxChunks, 3);
                    }
                } else if (lookingAround && movingFast) {
                    budgetNs = Math.min(baseBudget, 750_000L);
                    maxChunks = Math.min(maxChunks, 3);
                } else if (movingFast) {
                    budgetNs = Math.max(700_000L, Math.min(1_250_000L, (long) (baseBudget * 1.10D)));
                    maxChunks = Math.max(minChunks, baseMs < 5.0D ? 3 : (baseMs < 10.0D ? 4 : 6));
                } else {
                    budgetNs = Math.max(500_000L, Math.min(1_000_000L, baseBudget));
                    maxChunks = Math.max(minChunks, baseMs < 5.0D ? 3 : 5);
                }
            } else {
                int cpus = AVAILABLE_PROCESSORS;
                if (turningFast && !movingFast) {
                    budgetNs = Math.min(Math.max(budgetNs, 1_000_000L), 1_200_000L);
                    maxChunks = Math.min(maxChunks, cpus <= 4 ? 4 : 8);
                } else if (movingFast) {
                    budgetNs = Math.max(budgetNs, cpus <= 4 ? 1_800_000L : (cpus <= 8 ? 2_200_000L : 2_500_000L));
                    maxChunks = Math.max(maxChunks, cpus <= 4 ? 10 : (cpus <= 8 ? 16 : 24));
                } else {
                    budgetNs = Math.max(budgetNs, cpus <= 4 ? 1_500_000L : 2_000_000L);
                    maxChunks = Math.max(maxChunks, cpus <= 4 ? 8 : (cpus <= 8 ? 12 : 16));
                }
            }
        }
        if (!guiTransition && !frameHitch) {
            long floorNs = ModConfig.CLIENT_FPS_OPTIMIZATIONS
                    ? (movingFast ? 500_000L : 300_000L)
                    : (movingFast ? 1_200_000L : 500_000L);
            long sharedNs = ClientRuntime.remainingStreamingBudgetNs(budgetNs);
            budgetNs = Math.min(budgetNs, Math.max(floorNs, sharedNs));
        }
        // Smooth proportional catch-up if an external burst grows the queue (paused during hitches or fast turns).
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS && !guiTransition && !frameHitch && !turningFast && !lookingAround && qSize > 32) {
            double ramp = Math.min(1.0D, (qSize - 32) / 96.0D);
            int targetMin = 1 + (int) Math.round(ramp * (movingFast ? 3.0D : 2.0D));
            long targetBudget = Math.round(budgetNs + ramp * (1_600_000L - budgetNs));
            minChunks = Math.max(minChunks, targetMin);
            budgetNs = Math.max(budgetNs, Math.min(1_600_000L, targetBudget));
            maxChunks = Math.max(maxChunks, Math.min(8, targetMin + 2));
        }
        minChunks = Math.max(1, minChunks);
        maxChunks = Math.max(minChunks, maxChunks);

        int chunksHandled = 0;
        long chunkSpentNs = 0L;
        long prevChunkEndNs = 0L;

        while (!this.closed) {
            Object next = this.packetsToBeHandled.peek();
            if (next == null) {
                break;
            }
            if (!(next instanceof QueuedPacketAccess acc)) {
                return;
            }
            Packet<?> pkt = acc.chunking$packet();
            boolean isChunkPkt = pkt instanceof ClientboundLevelChunkWithLightPacket;

            if (isChunkPkt && chunksHandled >= minChunks) {
                if (chunksHandled >= maxChunks || chunkSpentNs >= budgetNs) {
                    break;
                }
            }

            Object item = this.packetsToBeHandled.poll();
            if (item == null) {
                break;
            }
            if (isChunkPkt) {
                long t0 = prevChunkEndNs != 0L ? prevChunkEndNs : System.nanoTime();
                ((QueuedPacketAccess) item).chunking$handle();
                long t1 = System.nanoTime();
                chunkSpentNs += Math.max(0L, t1 - t0);
                prevChunkEndNs = t1;
                chunksHandled++;
            } else {
                prevChunkEndNs = 0L;
                ((QueuedPacketAccess) item).chunking$handle();
            }
        }
        if (chunksHandled > 0) {
            ClientRuntime.consumeStreamingBudget(chunkSpentNs);
            ClientRuntime.addPktChunkNs(chunkSpentNs);
        }
        ci.cancel();
    }
}
