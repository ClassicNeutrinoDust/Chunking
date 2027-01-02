package com.chunking.engine.version;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;

// MC 26.3 version shim; keep API identical across branches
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
        return pkt.x();
    }

    public static int chunkZ(ClientboundLevelChunkWithLightPacket pkt) {
        return pkt.z();
    }

    public static int lightX(ClientboundLightUpdatePacket pkt) {
        return pkt.x();
    }

    public static int lightZ(ClientboundLightUpdatePacket pkt) {
        return pkt.z();
    }

    public static ClientboundLevelChunkPacketData chunkData(ClientboundLevelChunkWithLightPacket pkt) {
        return pkt.chunkData();
    }

    public static net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData lightData(
            ClientboundLevelChunkWithLightPacket pkt) {
        return pkt.lightData();
    }

    public static java.util.List<byte[]> skyUpdates(
            net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData data) {
        return data.skyUpdates();
    }

    public static long[] carvingMask(SerializableChunkData data) {
        return null;
    }

    public static void clearVersionWorldgenCaches() {
        // MC 26.3 uses the vanilla-matching noise/surface path without JIT caches
    }

    public static void onDataPackReload() {
        // no version-specific caches to clear on MC 26.3
    }
}
