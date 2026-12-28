package com.chunking.engine.chunk.access.net;

import net.minecraft.world.level.chunk.LevelChunkSection;

public interface LocalChunkPacketAccess {
    LevelChunkSection[] chunking$localSections();

    void chunking$clearLocalSections();

    boolean chunking$isLocalPacket();
}
