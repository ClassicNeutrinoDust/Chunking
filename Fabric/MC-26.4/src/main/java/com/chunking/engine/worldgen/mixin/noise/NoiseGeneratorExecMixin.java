package com.chunking.engine.worldgen.mixin.noise;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.ChunkEngine;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.NoiseBiomeResolver;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

// Route buildTerrain onto Chunking workers and cache carver biome settings
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class NoiseGeneratorExecMixin extends ChunkGenerator {
    protected NoiseGeneratorExecMixin(BiomeSource biomeSource) {
        super(biomeSource);
    }

    @Unique
    private volatile boolean chunking$carverUniformChecked;
    @Unique
    private BiomeGenerationSettings chunking$uniformCarverSettings;

    @Unique
    private static final class CarverCache {
        final long[] keys = new long[512];
        final BiomeGenerationSettings[] values = new BiomeGenerationSettings[512];
        NoiseBiomeResolver lastResolver;
    }

    @Unique
    private static final ThreadLocal<CarverCache> CHUNKING$CARVER_CACHE =
            ThreadLocal.withInitial(CarverCache::new);

    @Inject(method = "getBiomeGenerationSettingsForCarver", at = @At("HEAD"), cancellable = true)
    private void chunking$fastCarverSettings(
            NoiseBiomeResolver resolver,
            ChunkPos pos,
            CallbackInfoReturnable<BiomeGenerationSettings> cir
    ) {
        if (!this.chunking$carverUniformChecked) {
            BiomeGenerationSettings uniform = null;
            List<Holder<?>> refList = null;
            Set<Holder<Biome>> possible = this.biomeSource.possibleBiomes();
            if (possible != null && !possible.isEmpty()) {
                boolean allSame = true;
                for (Holder<Biome> b : possible) {
                    BiomeGenerationSettings gs = this.getBiomeGenerationSettings(b);
                    List<Holder<?>> cur = new ArrayList<>();
                    for (Holder<?> c : gs.getCarvers()) {
                        cur.add(c);
                    }
                    if (refList == null) {
                        refList = cur;
                        uniform = gs;
                    } else if (!refList.equals(cur)) {
                        allSame = false;
                        break;
                    }
                }
                if (!allSame) {
                    uniform = null;
                }
            }
            this.chunking$uniformCarverSettings = uniform;
            this.chunking$carverUniformChecked = true;
        }
        BiomeGenerationSettings uniform = this.chunking$uniformCarverSettings;
        if (uniform != null) {
            cir.setReturnValue(uniform);
            return;
        }
        CarverCache cache = CHUNKING$CARVER_CACHE.get();
        if (cache.lastResolver != resolver) {
            java.util.Arrays.fill(cache.values, null);
            cache.lastResolver = resolver;
        }
        long key = pos.pack();
        int slot = ((int) (key ^ (key >>> 32))) & 511;
        BiomeGenerationSettings hit = cache.values[slot];
        if (hit != null && cache.keys[slot] == key) {
            cir.setReturnValue(hit);
            return;
        }
        int qx = QuartPos.fromBlock(pos.getMinBlockX());
        int qz = QuartPos.fromBlock(pos.getMinBlockZ());
        BiomeGenerationSettings gs = this.getBiomeGenerationSettings(resolver.getNoiseBiome(qx, 0, qz));
        cache.keys[slot] = key;
        cache.values[slot] = gs;
        cir.setReturnValue(gs);
    }

    // Keep buildTerrain on Chunking workers instead of escaping onto vanilla
    @WrapOperation(
            method = "buildTerrain",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"
            )
    )
    private <U> CompletableFuture<U> chunking$routeBuildTerrain(
            Supplier<U> supplier,
            Executor executor,
            Operation<CompletableFuture<U>> original
    ) {
        if (!ModConfig.PARALLEL_STATUS_TASKS) {
            return original.call(supplier, executor);
        }
        if (Thread.currentThread().getName().startsWith("Chunking-Worker")) {
            return CompletableFuture.completedFuture(supplier.get());
        }
        return original.call(supplier, ChunkEngine.get().workerPool().executor());
    }
}
