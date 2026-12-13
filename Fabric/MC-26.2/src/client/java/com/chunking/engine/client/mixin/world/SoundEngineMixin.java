package com.chunking.engine.client.mixin.world;

import com.chunking.engine.base.config.ModConfig;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.resources.sounds.TickableSoundInstance;
import net.minecraft.client.sounds.SoundEngine;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.stream.Stream;

// Replaces the per-tick queuedTickableSounds.stream().filter(...).forEach(...) pipeline in
// SoundEngine.tickInGameSound with a zero-allocation indexed loop and fast empty-list skip.
@Mixin(SoundEngine.class)
public abstract class SoundEngineMixin {
    @Shadow
    @Final
    private List<TickableSoundInstance> queuedTickableSounds;

    @Shadow
    public abstract SoundEngine.PlayResult play(SoundInstance sound);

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

    @Redirect(
            method = "tickInGameSound",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/List;stream()Ljava/util/stream/Stream;"
            )
    )
    private Stream<TickableSoundInstance> chunking$skipQueuedSoundsStream(List<TickableSoundInstance> list) {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            return Stream.empty();
        }
        return list.stream();
    }

    @Redirect(
            method = "tickInGameSound",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/List;clear()V"
            )
    )
    private void chunking$skipPostPlayClear(List<TickableSoundInstance> list) {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            // Already drained prior to play() so any sounds queued re-entrantly during play() are preserved.
            return;
        }
        list.clear();
    }
}
