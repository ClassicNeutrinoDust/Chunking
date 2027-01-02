package com.chunking.engine.chunk.access.net;

import com.chunking.engine.chunk.net.LocalChunkTransfer;
import net.minecraft.world.level.chunk.LevelChunkSection;

public interface LocalChunkPacketAccess {
    LevelChunkSection[] chunking$localSections();

    default LocalChunkTransfer.LocalSectionSnapshot chunking$localSnapshot() {
        return null;
    }

    default byte[] chunking$rawBuffer() {
        return null;
    }

    void chunking$clearLocalSections();

    boolean chunking$isLocalPacket();

    default void chunking$ensureBufferMaterialized() {}
}
