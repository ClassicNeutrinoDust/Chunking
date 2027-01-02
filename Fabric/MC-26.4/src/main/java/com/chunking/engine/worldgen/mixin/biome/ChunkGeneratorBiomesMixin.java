package com.chunking.engine.worldgen.mixin.biome;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.ChunkEngine;
import com.chunking.engine.worldgen.biome.access.CachedBiomeResolverAccess;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.CachedChunkBiomeResolver;
import net.minecraft.world.level.biome.NoiseBiomeResolver;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

// keep createBiomes on Chunking workers and pool CachedChunkBiomeResolver per thread
@Mixin(ChunkGenerator.class)
public abstract class ChunkGeneratorBiomesMixin {
    @Unique
    private static final ThreadLocal<CachedChunkBiomeResolver> CHUNKING$BIOME_RESOLVER_TL = new ThreadLocal<>();

    @Inject(method = "lambda$createBiomes$0", at = @At("HEAD"), cancellable = true)
    private static void chunking$reuseBiomeResolver(
            ChunkAccess chunk,
            NoiseBiomeResolver source,
            RandomState randomState,
            CallbackInfoReturnable<ChunkAccess> cir
    ) {
        if (!ModConfig.SIMD_NOISE) {
            return;
        }
        long seed = BiomeManager.obfuscateSeed(randomState.seed());
        CachedChunkBiomeResolver resolver = CHUNKING$BIOME_RESOLVER_TL.get();
        if (resolver == null) {
            resolver = new CachedChunkBiomeResolver(chunk, source, seed);
            CHUNKING$BIOME_RESOLVER_TL.set(resolver);
        } else {
            ((CachedBiomeResolverAccess) resolver).chunking$reinit(chunk, source, seed);
        }
        chunk.fillBiomes(resolver);
        cir.setReturnValue(chunk);
    }

    @WrapOperation(
            method = {"createNoiseBiomes", "createBiomes"},
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"
            )
    )
    private <U> CompletableFuture<U> chunking$routeCreateBiomes(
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
