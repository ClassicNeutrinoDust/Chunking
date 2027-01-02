package com.chunking.engine.worldgen.mixin.biome;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.ChunkEngine;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.chunk.ChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

// keep createBiomes on Chunking workers instead of vanilla Worker-Main
@Mixin(ChunkGenerator.class)
public abstract class ChunkGeneratorBiomesMixin {
    @WrapOperation(
            method = "createBiomes",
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
