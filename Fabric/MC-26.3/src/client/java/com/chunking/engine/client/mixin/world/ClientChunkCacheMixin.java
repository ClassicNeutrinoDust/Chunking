package com.chunking.engine.client.mixin.world;

import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ClientChunkCache.class)
public abstract class ClientChunkCacheMixin {
    @Inject(method = "replaceWithPacketData", at = @At("RETURN"))
    private void chunking$onClientChunkLoaded(
            int x,
            int z,
            ClientboundLevelChunkPacketData chunkData,
            CallbackInfoReturnable<LevelChunk> cir
    ) {
        LevelChunk chunk = cir.getReturnValue();
        if (chunk != null) {
            com.chunking.engine.base.core.LiveStats.get().recordClientChunkLoaded();
        }
    }
}
