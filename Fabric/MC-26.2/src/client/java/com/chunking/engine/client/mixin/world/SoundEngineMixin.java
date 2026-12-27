package com.chunking.engine.client.mixin.world;

import com.chunking.engine.base.config.ModConfig;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.resources.sounds.TickableSoundInstance;
import net.minecraft.client.sounds.SoundEngine;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

// Replaces the per-tick queuedTickableSounds.stream().filter(...).forEach(...) pipeline in
// SoundEngine.tickInGameSound with a zero-allocation indexed loop, and deduplicates distant (>16m)
// non-player sounds when play() bursts exceed 12 sounds in a single tick.
@Mixin(SoundEngine.class)
public abstract class SoundEngineMixin {
    @Shadow
    @Final
    private List<TickableSoundInstance> queuedTickableSounds;

    @Shadow
    public abstract SoundEngine.PlayResult play(SoundInstance sound);

    @Unique
    private long chunking$lastSoundTick;

    @Unique
    private int chunking$playsThisTick;

    @Unique
    private IntOpenHashSet chunking$seenDistantSounds;

    @Inject(method = "play", at = @At("HEAD"), cancellable = true)
    private void chunking$dedupDistantBurstSounds(SoundInstance sound, CallbackInfoReturnable<SoundEngine.PlayResult> cir) {
        if (!ModConfig.CLIENT_FPS_OPTIMIZATIONS || sound == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || !mc.isSameThread()) {
            return;
        }
        long tick = mc.level.getGameTime();
        if (tick != this.chunking$lastSoundTick) {
            this.chunking$lastSoundTick = tick;
            this.chunking$playsThisTick = 0;
            if (this.chunking$seenDistantSounds != null) {
                this.chunking$seenDistantSounds.clear();
            }
        }
        this.chunking$playsThisTick++;
        if (this.chunking$playsThisTick <= 12) {
            return;
        }
        if (sound.isRelative() || sound instanceof TickableSoundInstance || sound.getIdentifier() == null) {
            return;
        }
        SoundSource src = sound.getSource();
        if (src == SoundSource.PLAYERS || src == SoundSource.MASTER || src == SoundSource.MUSIC || src == SoundSource.VOICE) {
            return;
        }
        Camera cam = mc.gameRenderer != null ? mc.gameRenderer.mainCamera() : null;
        if (cam == null) {
            return;
        }
        Vec3 camPos = cam.position();
        double dx = sound.getX() - camPos.x;
        double dy = sound.getY() - camPos.y;
        double dz = sound.getZ() - camPos.z;
        if ((dx * dx + dy * dy + dz * dz) <= 256.0D) {
            return;
        }
        int key = (sound.getIdentifier().hashCode() * 31) ^ (src != null ? src.ordinal() : 0);
        IntOpenHashSet seen = this.chunking$seenDistantSounds;
        if (seen == null) {
            seen = new IntOpenHashSet(32);
            this.chunking$seenDistantSounds = seen;
        }
        if (!seen.add(key)) {
            cir.setReturnValue(SoundEngine.PlayResult.NOT_STARTED);
        }
    }

    @Inject(
            method = "tickInGameSound",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/List;stream()Ljava/util/stream/Stream;"
            )
    )
    private void chunking$drainQueuedTickableSounds(CallbackInfo ci) {
        if (!ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            return;
        }
        List<TickableSoundInstance> queued = this.queuedTickableSounds;
        int n = queued.size();
        if (n == 0) {
            return;
        }
        if (n == 1) {
            TickableSoundInstance sound = queued.remove(0);
            if (sound.canPlaySound()) {
                this.play(sound);
            }
            return;
        }
        TickableSoundInstance[] snapshot = queued.toArray(new TickableSoundInstance[n]);
        queued.clear();
        for (int i = 0; i < snapshot.length; i++) {
            TickableSoundInstance sound = snapshot[i];
            if (sound.canPlaySound()) {
                this.play(sound);
            }
        }
    }

    @WrapOperation(
            method = "tickInGameSound",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/List;stream()Ljava/util/stream/Stream;"
            )
    )
    private Stream<TickableSoundInstance> chunking$skipQueuedSoundsStream(
            List<TickableSoundInstance> list,
            Operation<Stream<TickableSoundInstance>> original
    ) {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS && list == this.queuedTickableSounds) {
            return Stream.empty();
        }
        return original.call(list);
    }

    @WrapOperation(
            method = "tickInGameSound",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/stream/Stream;filter(Ljava/util/function/Predicate;)Ljava/util/stream/Stream;"
            )
    )
    private Stream<TickableSoundInstance> chunking$skipQueuedSoundsFilter(
            Stream<TickableSoundInstance> stream,
            Predicate<TickableSoundInstance> predicate,
            Operation<Stream<TickableSoundInstance>> original
    ) {
        if (stream == null) {
            return null;
        }
        return original.call(stream, predicate);
    }

    @WrapOperation(
            method = "tickInGameSound",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/stream/Stream;forEach(Ljava/util/function/Consumer;)V"
            )
    )
    private void chunking$skipQueuedSoundsForEach(
            Stream<TickableSoundInstance> stream,
            Consumer<TickableSoundInstance> action,
            Operation<Void> original
    ) {
        if (stream == null) {
            return;
        }
        original.call(stream, action);
    }

    @WrapOperation(
            method = "tickInGameSound",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/List;clear()V"
            )
    )
    private void chunking$skipPostPlayClear(
            List<TickableSoundInstance> list,
            Operation<Void> original
    ) {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS && list == this.queuedTickableSounds) {
            // Already drained prior to play() so any sounds queued re-entrantly during play() are preserved.
            return;
        }
        original.call(list);
    }
}
