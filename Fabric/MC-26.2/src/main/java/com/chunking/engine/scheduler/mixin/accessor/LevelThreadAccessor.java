package com.chunking.engine.scheduler.mixin.accessor;

import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Level.class)
public interface LevelThreadAccessor {
    @Accessor("thread")
    Thread chunking$getThread();
}
