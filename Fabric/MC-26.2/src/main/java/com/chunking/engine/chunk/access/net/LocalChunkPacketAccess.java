package com.chunking.engine.chunk.access.net;

import net.minecraft.world.level.chunk.LevelChunkSection;

// Exposes directly copied LevelChunkSection arrays on local singleplayer chunk packets so client
// deserialization can bypass byte-buffer encoding/decoding.
public interface LocalChunkPacketAccess {
    LevelChunkSection[] chunking$localSections();

    boolean chunking$isLocalPacket();
}
