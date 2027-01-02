package com.chunking.engine.version;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;

// MC 26.2 version shim; keep API identical across branches
public final class McCompat {
    private static final boolean PACKET_RECORDER_LOADED = detectPacketRecorder();

    private McCompat() {}

    private static boolean detectPacketRecorder() {
        try {
            FabricLoader loader = FabricLoader.getInstance();
            return loader.isModLoaded("replaymod") || loader.isModLoaded("flashback");
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isPacketRecorderLoaded() {
        return PACKET_RECORDER_LOADED;
    }

    public static int chunkX(ClientboundLevelChunkWithLightPacket pkt) {
        return pkt.getX();
    }

    public static int chunkZ(ClientboundLevelChunkWithLightPacket pkt) {
        return pkt.getZ();
    }

    public static int lightX(ClientboundLightUpdatePacket pkt) {
        return pkt.getX();
    }

    public static int lightZ(ClientboundLightUpdatePacket pkt) {
        return pkt.getZ();
    }

    public static ClientboundLevelChunkPacketData chunkData(ClientboundLevelChunkWithLightPacket pkt) {
        return pkt.getChunkData();
    }

    public static net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData lightData(
            ClientboundLevelChunkWithLightPacket pkt) {
        return pkt.getLightData();
    }

    public static java.util.List<byte[]> skyUpdates(
            net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData data) {
        return data.getSkyUpdates();
    }

    public static long[] carvingMask(SerializableChunkData data) {
        return data.carvingMask();
    }

    public static void clearVersionWorldgenCaches() {
        com.chunking.engine.worldgen.surface.FastSurface.clearSessionCaches();
        com.chunking.engine.noise.JitSupport.clearSessionCaches();
        com.chunking.engine.noise.NoiseJit.clearSessionCaches();
    }

    public static void onDataPackReload() {
        com.chunking.engine.noise.NoiseJit.clearSessionCaches();
    }
}
