package com.chunking.engine.chunk.mixin.accessor.predicate;

import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

@Mixin(HolderSet.Named.class)
public interface HolderSetNamedAccessor {
    @Accessor("contents")
    List<Holder<?>> chunking$getContents();
}
