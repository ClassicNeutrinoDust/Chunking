package com.chunking.engine.worldgen.mixin.noise;

import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;

// Lock-free CHM get() fast path before computeIfAbsent to eliminate w=28 contention.
@Mixin(RandomState.class)
public abstract class RandomStateMixin {
    @Shadow
    @Final
    private Map<ResourceKey<NormalNoise>, Noise> noiseInstances;

    @Shadow
    @Final
    private Map<Identifier, PositionalRandomFactory> positionalRandoms;

    @Inject(method = "getOrCreateNoise", at = @At("HEAD"), cancellable = true)
    private void chunking$fastGetNoise(
            ResourceKey<NormalNoise> key,
            CallbackInfoReturnable<Noise> cir
    ) {
        Noise hit = this.noiseInstances.get(key);
        if (hit != null) {
            cir.setReturnValue(hit);
        }
    }

    @Inject(method = "getOrCreateRandomFactory", at = @At("HEAD"), cancellable = true)
    private void chunking$fastGetRandomFactory(
            Identifier id,
            CallbackInfoReturnable<PositionalRandomFactory> cir
    ) {
        PositionalRandomFactory hit = this.positionalRandoms.get(id);
        if (hit != null) {
            cir.setReturnValue(hit);
        }
    }
}
