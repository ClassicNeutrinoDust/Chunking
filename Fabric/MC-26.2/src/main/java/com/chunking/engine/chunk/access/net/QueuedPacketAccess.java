package com.chunking.engine.chunk.access.net;

import net.minecraft.network.protocol.Packet;

public interface QueuedPacketAccess {
    Packet<?> chunking$packet();

    void chunking$handle();
}
