package com.chunking.engine.client.mixin.world;

import com.chunking.engine.base.config.ModConfig;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// Skips no-op Block.animateTick calls on common terrain blocks and reuses the already-fetched
// BlockState's fluid state in ClientLevel.doAnimateTick.
@Mixin(ClientLevel.class)
public abstract class ClientLevelAnimateMixin {
    // Non-static @Unique fields must have no inline initializers (JEP 513 / Mixin 0.8.7).
    @Unique
    private BlockState chunking$lastAnimateState;

    @Unique
    private static final ClassValue<Boolean> CHUNKING$HAS_ANIMATE_TICK = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("animateTick", BlockState.class, Level.class, BlockPos.class, RandomSource.class)
                        .getDeclaringClass() != Block.class;
            } catch (Throwable ignored) {
                return Boolean.TRUE;
            }
        }
    };

    @com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(
            method = "doAnimateTick",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/block/Block;animateTick(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/util/RandomSource;)V"
            )
    )
    private void chunking$skipCommonAnimateTick(
            Block block,
            BlockState state,
            Level level,
            BlockPos pos,
            RandomSource random,
            com.llamalad7.mixinextras.injector.wrapoperation.Operation<Void> original
    ) {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            this.chunking$lastAnimateState = state;
            if (state.isAir() || !CHUNKING$HAS_ANIMATE_TICK.get(block.getClass())) {
                return;
            }
        }
        original.call(block, state, level, pos, random);
    }

    @com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(
            method = "doAnimateTick",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/multiplayer/ClientLevel;getFluidState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/material/FluidState;"
            )
    )
    private FluidState chunking$reuseBlockFluidState(
            ClientLevel instance,
            BlockPos pos,
            com.llamalad7.mixinextras.injector.wrapoperation.Operation<FluidState> original
    ) {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            BlockState state = this.chunking$lastAnimateState;
            this.chunking$lastAnimateState = null;
            if (state != null) {
                return state.getFluidState();
            }
        }
        return original.call(instance, pos);
    }

    @Inject(method = "doAnimateTick", at = @At("RETURN"))
    private void chunking$clearLastAnimateState(CallbackInfo ci) {
        this.chunking$lastAnimateState = null;
    }
}
