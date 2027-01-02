package com.chunking.engine.chunk.mixin.block;

import com.chunking.engine.chunk.access.block.BlockIdAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(Block.class)
public abstract class BlockIdMixin implements BlockIdAccess {
    // stores blockId + 1 so 0 means unset
    @Unique
    private int chunking$blockIdPlusOne;

    @Override
    public int chunking$blockId() {
        int stored = this.chunking$blockIdPlusOne;
        if (stored > 0) {
            return stored - 1;
        }
        int id = BuiltInRegistries.BLOCK.getId((Block) (Object) this);
        if (id >= 0) {
            this.chunking$blockIdPlusOne = id + 1;
        }
        return id;
    }
}
