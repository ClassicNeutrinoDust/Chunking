package com.chunking.engine.chunk.mixin;

import com.chunking.engine.chunk.access.ChunkAccessCleanup;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Collections;
import java.util.Map;

// Releases dead NoiseChunk graphs on ProtoChunks after CARVERS and returns Collections.emptyMap() when
// getAllStarts() is empty to eliminate per-call Collections$UnmodifiableMap wrapper allocations.
@Mixin(ChunkAccess.class)
public abstract class ChunkAccessMixin implements ChunkAccessCleanup {
    @Shadow
    protected NoiseChunk noiseChunk;

    @Shadow
    @Final
    private Map<Structure, StructureStart> structureStarts;

    @Override
    public void chunking$releaseNoiseChunk() {
        this.noiseChunk = null;
    }

    @Inject(method = "getAllStarts", at = @At("HEAD"), cancellable = true)
    private void chunking$returnEmptyStartsZeroAlloc(CallbackInfoReturnable<Map<Structure, StructureStart>> cir) {
        if (this.structureStarts.isEmpty()) {
            cir.setReturnValue(Collections.emptyMap());
        }
    }
}
