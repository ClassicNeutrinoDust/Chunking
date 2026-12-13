package com.chunking.engine.client.mixin.net;

import com.chunking.engine.chunk.access.net.LocalChunkPacketAccess;
import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.MixinPlugin;
import com.chunking.engine.chunk.net.LocalChunkTransfer;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.function.Consumer;

// Feeds zero-copy singleplayer LevelChunkSection arrays into ClientChunkCache.replaceWithPacketData
// and skips vanilla's redundant 216-section setSectionRangeDirty sweep on brand-new chunks when
// Sodium's ChunkTracker already handles initial block+light readiness.
@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerMixin {
    // Non-static @Unique fields must have no inline initializers (JEP 513 / Mixin 0.8.7).
    @Unique
    private LongOpenHashSet chunking$newlyLoadedChunks;

    @WrapOperation(
            method = "updateLevelChunk(IILnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/multiplayer/ClientChunkCache;replaceWithPacketData(IILnet/minecraft/network/FriendlyByteBuf;Ljava/util/Map;Ljava/util/function/Consumer;)Lnet/minecraft/world/level/chunk/LevelChunk;"
            )
    )
    private LevelChunk chunking$handoffLocalChunkSections(
            ClientChunkCache instance,
            int x,
            int z,
            FriendlyByteBuf buf,
            Map<Heightmap.Types, long[]> heightmaps,
            Consumer<ClientboundLevelChunkPacketData.BlockEntityTagOutput> blockEntities,
            Operation<LevelChunk> original,
            @Local(argsOnly = true) ClientboundLevelChunkPacketData packetData
    ) {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS && MixinPlugin.isSodiumLoaded()) {
            boolean wasLoaded = instance.getChunk(x, z, false) != null;
            if (!wasLoaded) {
                LongOpenHashSet set = this.chunking$newlyLoadedChunks;
                if (set == null) {
                    set = new LongOpenHashSet(256);
                    this.chunking$newlyLoadedChunks = set;
                } else if (set.size() > 4096) {
                    set.clear();
                }
                set.add(ChunkPos.pack(x, z));
            }
        }
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS
                && (Object) packetData instanceof LocalChunkPacketAccess acc) {
            LevelChunkSection[] local = acc.chunking$localSections();
            if (local != null) {
                LocalChunkTransfer.setIncomingSections(local);
                try {
                    return original.call(instance, x, z, buf, heightmaps, blockEntities);
                } finally {
                    LocalChunkTransfer.clearIncomingSections();
                }
            }
        }
        return original.call(instance, x, z, buf, heightmaps, blockEntities);
    }

    @WrapOperation(
            method = "enableChunkLight(Lnet/minecraft/world/level/chunk/LevelChunk;II)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/multiplayer/ClientLevel;setSectionRangeDirty(IIIIII)V"
            )
    )
    private void chunking$skipRedundantInitialDirtySweep(
            ClientLevel level,
            int minX,
            int minY,
            int minZ,
            int maxX,
            int maxY,
            int maxZ,
            Operation<Void> original,
            @Local(argsOnly = true, ordinal = 0) int cx,
            @Local(argsOnly = true, ordinal = 1) int cz
    ) {
        if (MixinPlugin.isSodiumLoaded()
                && ModConfig.CLIENT_FPS_OPTIMIZATIONS
                && this.chunking$newlyLoadedChunks != null
                && this.chunking$newlyLoadedChunks.remove(ChunkPos.pack(cx, cz))) {
            return;
        }
        original.call(level, minX, minY, minZ, maxX, maxY, maxZ);
    }

    @Inject(method = {"handleLogin", "handleRespawn"}, at = @At("HEAD"))
    private void chunking$clearNewlyLoadedChunks(CallbackInfo ci) {
        if (this.chunking$newlyLoadedChunks != null) {
            this.chunking$newlyLoadedChunks.clear();
        }
    }
}
