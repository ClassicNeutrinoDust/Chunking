package com.chunking.engine.client.mixin.render;

import com.chunking.engine.client.access.SectionUpdateTrackerAccess;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.RotatingSectionStorage;
import net.minecraft.client.SectionUpdateTracker;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SectionUpdateTracker.class)
public abstract class SectionUpdateTrackerMixin implements SectionUpdateTrackerAccess {
    @Unique
    private int chunking$dirtyEpoch;

    @Inject(method = "setDirty", at = @At("HEAD"))
    private void chunking$bumpDirtyEpoch(int x, int y, int z, boolean playerChanged, CallbackInfo ci) {
        this.chunking$dirtyEpoch++;
    }

    @WrapOperation(
            method = "repositionCamera",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/RotatingSectionStorage;repositionCenter(Lnet/minecraft/core/SectionPos;)Z"
            )
    )
    private boolean chunking$bumpDirtyEpochOnMove(
            RotatingSectionStorage<?> storage,
            SectionPos pos,
            Operation<Boolean> original
    ) {
        boolean moved = original.call(storage, pos);
        if (moved) {
            this.chunking$dirtyEpoch++;
        }
        return moved;
    }

    @Override
    public int chunking$dirtyEpoch() {
        return this.chunking$dirtyEpoch;
    }
}
