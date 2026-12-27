package com.chunking.engine.client.mixin.accessor;

import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

// Zero-overhead accessor for ClientboundSectionBlocksUpdatePacket.sectionPos replacing VarHandle reflection.
@Mixin(ClientboundSectionBlocksUpdatePacket.class)
public interface SectionBlocksUpdatePacketAccessor {
    @Accessor("sectionPos")
    SectionPos chunking$sectionPos();
}
