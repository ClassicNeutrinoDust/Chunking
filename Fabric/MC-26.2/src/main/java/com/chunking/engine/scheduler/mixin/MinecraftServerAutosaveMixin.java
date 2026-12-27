package com.chunking.engine.scheduler.mixin;

import com.chunking.engine.scheduler.access.IdleAutosaveAccess;
import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.ChunkEngine;
import com.chunking.engine.scheduler.FrameGuard;
import com.chunking.engine.scheduler.LoadPacer;
import com.chunking.engine.scheduler.MoveTracker;
import com.chunking.engine.scheduler.TaskQueue;
import com.chunking.engine.scheduler.TickBudget;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// Performs C2ME-style idle-slack eager chunk autosaving between server ticks, strictly bounded to at
// most one chunk per tick and only while worldgen is idle, players are stationary, and at least 10 ms
// of headroom remains before nextTickTimeNanos so the server thread sleeps cleanly.
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerAutosaveMixin {
    @Shadow
    private long nextTickTimeNanos;

    @Shadow
    private int tickCount;

    @Shadow
    public abstract Iterable<ServerLevel> getAllLevels();

    @Unique
    private int chunking$lastAutosaveTick;

    @Unique
    private boolean chunking$hasAutosaveTick;

    @Unique
    private int chunking$lastFastMoveTick;

    @Unique
    private boolean chunking$hasFastMoveTick;

    @Inject(method = "pollTaskInternal", at = @At("RETURN"), cancellable = true)
    private void chunking$idleSlackAutosave(CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ()
                || !ModConfig.CLIENT_FPS_OPTIMIZATIONS
                || !LoadPacer.isLiveGameplay()) {
            return;
        }
        int curTick = this.tickCount;
        if (this.chunking$hasAutosaveTick && curTick == this.chunking$lastAutosaveTick) {
            return;
        }
        int activeWorldgen = TaskQueue.inFlightCount();
        if (activeWorldgen > 2) {
            return;
        }
        FrameGuard gov = FrameGuard.get();
        if (gov.level() != FrameGuard.Level.CALM
                || gov.isServerTickPressured()
                || TickBudget.lastRecordedTickMs() > 20.0D) {
            return;
        }
        if (Util.getNanos() >= this.nextTickTimeNanos - 12_000_000L) {
            return;
        }
        MoveTracker.PlayerMotion[] motions = ChunkEngine.get().velocityTracker().getAnyActiveMotions();
        if (motions != null) {
            for (int i = 0; i < motions.length; i++) {
                MoveTracker.PlayerMotion m = motions[i];
                if (m != null && m.speedXZ >= 0.8D) {
                    this.chunking$lastFastMoveTick = curTick;
                    this.chunking$hasFastMoveTick = true;
                    return;
                }
            }
        }
        if (this.chunking$hasFastMoveTick && (curTick - this.chunking$lastFastMoveTick) < 40) {
            return;
        }
        this.chunking$lastAutosaveTick = curTick;
        this.chunking$hasAutosaveTick = true;
        for (ServerLevel level : this.getAllLevels()) {
            if (((Object) level.getChunkSource().chunkMap) instanceof IdleAutosaveAccess access) {
                if (access.chunking$saveOneEagerChunkIfIdle()) {
                    return;
                }
            }
        }
    }
}
