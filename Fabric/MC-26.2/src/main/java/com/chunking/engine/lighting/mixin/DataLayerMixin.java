package com.chunking.engine.lighting.mixin;

import com.chunking.engine.lighting.LightMaps;
import com.chunking.engine.lighting.access.DataLayerCowAccess;
import net.minecraft.world.level.chunk.DataLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.invoke.VarHandle;

// zero-copy CoW for DataLayer + shared constant arrays for homogenous light
@Mixin(DataLayer.class)
public abstract class DataLayerMixin implements DataLayerCowAccess {
    @Shadow
    protected byte[] data;

    @Shadow
    private int defaultValue;

    @Unique
    private volatile boolean chunking$cowShared;

    @Override
    public boolean chunking$isCowShared() {
        return this.chunking$cowShared;
    }

    @Override
    public void chunking$markCowShared() {
        if (!this.chunking$cowShared) {
            this.chunking$cowShared = true;
            VarHandle.releaseFence();
        }
    }

    @Override
    public byte[] chunking$snapshotCowBytes() {
        if (!this.chunking$cowShared) {
            this.chunking$cowShared = true;
            VarHandle.releaseFence();
        }
        byte[] d = this.data;
        if (d == null) {
            return LightMaps.homogenousBytes(this.defaultValue);
        }
        return d;
    }

    @Inject(method = "getData", at = @At("HEAD"))
    private void chunking$cowDetachOnGetData(CallbackInfoReturnable<byte[]> cir) {
        chunking$detachIfCow();
    }

    @Unique
    private void chunking$detachIfCow() {
        if (this.chunking$cowShared) {
            byte[] d = this.data;
            if (d != null) {
                this.data = d.clone();
            }
            this.chunking$cowShared = false;
        }
    }

    @Inject(method = "set(II)V", at = @At("HEAD"))
    private void chunking$cowDetachOnSet(int index, int value, CallbackInfo ci) {
        chunking$detachIfCow();
    }

    @Inject(method = "fill(I)V", at = @At("HEAD"))
    private void chunking$cowDetachOnFill(int value, CallbackInfo ci) {
        this.chunking$cowShared = false;
    }

    @Inject(method = "<init>([B)V", at = @At("RETURN"))
    private void chunking$markWrappedArrayCow(byte[] bytes, CallbackInfo ci) {
        if (bytes == null) {
            return;
        }
        if (com.chunking.engine.chunk.net.LocalChunkTransfer.isApplyingLocalLight()) {
            this.chunking$cowShared = true;
            return;
        }
        if (LightMaps.findHomogenousValue(bytes) >= 0) {
            this.chunking$cowShared = true;
        }
    }
}
