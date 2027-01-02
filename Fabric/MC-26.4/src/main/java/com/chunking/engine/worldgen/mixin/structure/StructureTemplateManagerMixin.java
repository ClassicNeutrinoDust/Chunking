package com.chunking.engine.worldgen.mixin.structure;

import net.minecraft.resources.Identifier;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;
import java.util.Optional;

// Lock-free CHM get() fast path before computeIfAbsent in StructureTemplateManager.get.
@Mixin(StructureTemplateManager.class)
public abstract class StructureTemplateManagerMixin {
    @Shadow
    @Final
    private Map<Identifier, Optional<StructureTemplate>> structureRepository;

    @Inject(method = "get", at = @At("HEAD"), cancellable = true)
    private void chunking$fastGetTemplate(
            Identifier id,
            CallbackInfoReturnable<Optional<StructureTemplate>> cir
    ) {
        Optional<StructureTemplate> hit = this.structureRepository.get(id);
        if (hit != null) {
            cir.setReturnValue(hit);
        }
    }
}
