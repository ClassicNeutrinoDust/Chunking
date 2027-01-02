package com.chunking.engine.lighting.mixin;

import com.chunking.engine.lighting.access.DataLayerCowAccess;
import net.minecraft.world.level.chunk.DataLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.invoke.VarHandle;
import java.util.Arrays;

// zero-copy CoW for DataLayer + shared constant arrays for homogenous light
@Mixin(DataLayer.class)
public abstract class DataLayerMixin implements DataLayerCowAccess {
    @Unique
    private static final byte[][] CHUNKING$HOMOGENOUS_BYTES = chunking$buildHomogenousBytes();

    @Unique
    private static byte[][] chunking$buildHomogenousBytes() {
        byte[][] tbl = new byte[16][DataLayer.SIZE];
        for (int v = 1; v < 16; v++) {
            Arrays.fill(tbl[v], (byte) ((v << 4) | v));
        }
        return tbl;
    }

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
        byte[] d = this.data;
        if (d == null) {
            int val = this.defaultValue & 0xF;
            return CHUNKING$HOMOGENOUS_BYTES[val];
        }
        if (!this.chunking$cowShared) {
            this.chunking$cowShared = true;
            VarHandle.releaseFence();
        }
        return d;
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
        for (int v = 0; v < 16; v++) {
            if (bytes == CHUNKING$HOMOGENOUS_BYTES[v]) {
                this.chunking$cowShared = true;
                return;
            }
        }
    }
}
