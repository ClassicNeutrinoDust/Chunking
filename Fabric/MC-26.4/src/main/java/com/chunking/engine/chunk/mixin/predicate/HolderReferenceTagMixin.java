package com.chunking.engine.chunk.mixin.predicate;

import com.chunking.engine.chunk.access.HolderTagFlagsAccess;
import net.minecraft.core.Holder;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collection;

// cache heightmap motion tag flags on Holder.Reference to skip SetN.contains
@Mixin(Holder.Reference.class)
public abstract class HolderReferenceTagMixin<T> implements HolderTagFlagsAccess {
    @Shadow
    public abstract boolean is(TagKey<T> tag);

    // bits: 0=init, 1=MOTION, 2=MOTION_NO_LEAVES
    @Unique
    private byte chunking$hmFlags;

    @Inject(method = "bindTags", at = @At("TAIL"))
    private void chunking$clearTagFlags(Collection<TagKey<T>> tags, CallbackInfo ci) {
        this.chunking$hmFlags = 0;
    }

    @Unique
    @SuppressWarnings("unchecked")
    private byte chunking$initHmFlags() {
        byte f = 1;
        if (this.is((TagKey<T>) BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP)) {
            f |= 2;
        }
        if (this.is((TagKey<T>) BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP_NO_LEAVES)) {
            f |= 4;
        }
        this.chunking$hmFlags = f;
        return f;
    }

    @Override
    public boolean chunking$isHeightmapMotion() {
        byte f = this.chunking$hmFlags;
        if (f == 0) {
            f = this.chunking$initHmFlags();
        }
        return (f & 2) != 0;
    }

    @Override
    public boolean chunking$isHeightmapMotionNoLeaves() {
        byte f = this.chunking$hmFlags;
        if (f == 0) {
            f = this.chunking$initHmFlags();
        }
        return (f & 4) != 0;
    }
}
