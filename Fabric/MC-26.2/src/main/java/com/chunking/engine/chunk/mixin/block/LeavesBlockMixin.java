package com.chunking.engine.chunk.mixin.block;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.OptionalInt;

// Caches leaf distance OptionalInt instances and skips no-op setBlock calls during leaf ticks.
@Mixin(LeavesBlock.class)
public abstract class LeavesBlockMixin {
    @Unique
    private static final OptionalInt[] CHUNKING$CACHED_OPT_INTS = {
            OptionalInt.of(0), OptionalInt.of(1), OptionalInt.of(2), OptionalInt.of(3),
            OptionalInt.of(4), OptionalInt.of(5), OptionalInt.of(6), OptionalInt.of(7)
    };

    @Unique
    private static OptionalInt chunking$optOf(int dist) {
        return (dist >= 0 && dist < CHUNKING$CACHED_OPT_INTS.length)
                ? CHUNKING$CACHED_OPT_INTS[dist]
                : OptionalInt.of(dist);
    }

    @Inject(method = "getOptionalDistanceAt", at = @At("HEAD"), cancellable = true)
    private static void chunking$fastAirDistance(BlockState state, CallbackInfoReturnable<OptionalInt> cir) {
        if (state.isAir()) {
            cir.setReturnValue(OptionalInt.empty());
        }
    }

    @Redirect(
            method = "getOptionalDistanceAt",
            at = @At(value = "INVOKE", target = "Ljava/util/OptionalInt;of(I)Ljava/util/OptionalInt;")
    )
    private static OptionalInt chunking$reuseCachedOptionalInt(int dist) {
        return chunking$optOf(dist);
    }

    @WrapOperation(
            method = "tick",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;I)Z"
            ),
            require = 0
    )
    private boolean chunking$skipNoOpSetBlockOnLeafTick(
            ServerLevel level,
            BlockPos pos,
            BlockState newState,
            int flags,
            Operation<Boolean> original,
            BlockState currentState
    ) {
        if (newState == currentState) {
            return false;
        }
        return original.call(level, pos, newState, flags);
    }
}
