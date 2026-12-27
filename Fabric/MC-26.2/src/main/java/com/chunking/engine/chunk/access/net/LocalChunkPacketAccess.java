package com.chunking.engine.chunk.access.net;

import net.minecraft.world.level.chunk.LevelChunkSection;

// Exposes directly copied LevelChunkSection arrays and section/BE density metadata on local
// singleplayer chunk packets so client deserialization bypasses byte encoding and paces Sodium load.
public interface LocalChunkPacketAccess {
    LevelChunkSection[] chunking$localSections();

    void chunking$clearLocalSections();

    boolean chunking$isLocalPacket();
}
