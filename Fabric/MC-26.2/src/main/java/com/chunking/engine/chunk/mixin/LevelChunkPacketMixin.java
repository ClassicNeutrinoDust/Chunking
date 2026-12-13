package com.chunking.engine.chunk.mixin;

import com.chunking.engine.chunk.net.LocalChunkTransfer;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// Installs pre-copied LevelChunkSection arrays on local singleplayer chunk loads, skipping
// LevelChunkSection.read(FriendlyByteBuf) deserialization.
@Mixin(LevelChunk.class)
public abstract class LevelChunkPacketMixin {
    @Inject(
            method = "replaceWithPacketData",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/LevelChunk;clearAllBlockEntities()V",
                    shift = At.Shift.AFTER
            )
    )
    private void chunking$installLocalSections(CallbackInfo ci) {
        LevelChunkSection[] incoming = LocalChunkTransfer.consumeIncomingSections();
        if (incoming != null) {
            LevelChunkSection[] dst = ((ChunkAccess) (Object) this).getSections();
            if (dst != null && dst.length == incoming.length) {
                System.arraycopy(incoming, 0, dst, 0, incoming.length);
                LocalChunkTransfer.setSkipSectionRead(true);
            }
        }
    }

    @WrapOperation(
            method = "replaceWithPacketData",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/LevelChunkSection;read(Lnet/minecraft/network/FriendlyByteBuf;)V"
            )
    )
    private void chunking$skipSectionReadIfLocal(
            LevelChunkSection section,
            FriendlyByteBuf buf,
            Operation<Void> original
    ) {
        if (LocalChunkTransfer.isSkipSectionRead()) {
            return;
        }
        original.call(section, buf);
    }

    @Inject(method = "replaceWithPacketData", at = @At("RETURN"))
    private void chunking$clearSkipSectionRead(CallbackInfo ci) {
        LocalChunkTransfer.setSkipSectionRead(false);
    }
}
