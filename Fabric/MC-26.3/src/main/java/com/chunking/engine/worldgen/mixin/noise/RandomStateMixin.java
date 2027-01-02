package com.chunking.engine.worldgen.mixin.noise;

import net.minecraft.core.HolderGetter;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.levelgen.Noises;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Map;

// Lock-free CHM get() fast path before computeIfAbsent to eliminate w=28 contention.
@Mixin(RandomState.class)
public abstract class RandomStateMixin {
    @Shadow
    @Final
    private PositionalRandomFactory random;

    @Shadow
    @Final
    private HolderGetter<NormalNoise> noises;

    @Shadow
    @Final
    private Map<ResourceKey<NormalNoise>, Noise> noiseInstances;

    @Shadow
    @Final
    private Map<Identifier, PositionalRandomFactory> positionalRandoms;

    /**
     * @author Chunking
     * @reason Lock-free get() fast path before computeIfAbsent with zero CIR allocation.
     */
    @Overwrite
    public Noise getOrCreateNoise(ResourceKey<NormalNoise> key) {
        Noise hit = this.noiseInstances.get(key);
        if (hit != null) {
            return hit;
        }
        return this.noiseInstances.computeIfAbsent(key, k -> Noises.instantiate(this.noises, this.random, k));
    }

    /**
     * @author Chunking
     * @reason Lock-free get() fast path before computeIfAbsent with zero CIR allocation.
     */
    @Overwrite
    public PositionalRandomFactory getOrCreateRandomFactory(Identifier id) {
        PositionalRandomFactory hit = this.positionalRandoms.get(id);
        if (hit != null) {
            return hit;
        }
        return this.positionalRandoms.computeIfAbsent(id, k -> this.random.fromHashOf(k).forkPositional());
    }
}
