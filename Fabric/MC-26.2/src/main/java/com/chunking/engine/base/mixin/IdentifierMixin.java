package com.chunking.engine.base.mixin;

import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Identifier.class)
public abstract class IdentifierMixin {
    @Shadow
    @Final
    private String namespace;

    @Shadow
    @Final
    private String path;

    // no inline init on @Unique (Mixin/JEP 513 quirk)
    @Unique
    private String chunking$cachedString;

    @Inject(method = "toString", at = @At("HEAD"), cancellable = true, require = 0)
    private void chunking$cachedToString(CallbackInfoReturnable<String> cir) {
        String cached = this.chunking$cachedString;
        if (cached == null) {
            cached = this.namespace + ":" + this.path;
            this.chunking$cachedString = cached;
        }
        cir.setReturnValue(cached);
    }
}
