package com.chunking.engine.noise.mixin;

import com.chunking.engine.noise.access.NoiseSliceEval;
import com.chunking.engine.noise.access.SliceProviderAccess;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// Implements SliceProviderAccess on NoiseChunk$1 (sliceFillingContextProvider) so 2D vertical-slice
// caches can read the invariant (blockX, blockZ) context without mutating interpolationCounter, and
// delegates fillAllDirectly to the compiled JIT kernel.
@Mixin(targets = "net.minecraft.world.level.levelgen.NoiseChunk$1")
public abstract class NoiseSliceProviderMixin implements SliceProviderAccess {
    @Shadow
    @Final
    NoiseChunk this$0;

    @Override
    public NoiseChunk chunking$getNoiseChunk() {
        return this.this$0;
    }

    @Inject(method = "fillAllDirectly", at = @At("HEAD"), cancellable = true)
    private void chunking$jitFillVerticalSlice(double[] out, DensityFunction function, CallbackInfo ci) {
        if (((NoiseSliceEval) this.this$0).chunking$tryFillVerticalSlice(out, function)) {
            ci.cancel();
        }
    }
}
