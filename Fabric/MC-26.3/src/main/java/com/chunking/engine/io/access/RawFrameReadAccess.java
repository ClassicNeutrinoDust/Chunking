package com.chunking.engine.io.access;

import net.minecraft.world.level.ChunkPos;

import java.io.IOException;

// raw deflate read so workers do inflate/decode
public interface RawFrameReadAccess {
    byte[] EMPTY_ABSENT_FRAME = new byte[0];

    // absent sentinel if missing, null to fall back to vanilla
    byte[] chunking$readRawDeflateFrame(ChunkPos pos) throws IOException;
}
