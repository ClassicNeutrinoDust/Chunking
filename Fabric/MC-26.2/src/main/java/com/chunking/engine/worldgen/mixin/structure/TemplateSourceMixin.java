package com.chunking.engine.worldgen.mixin.structure;

import com.chunking.engine.worldgen.structure.FastStructureDataFix;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.datafixers.DataFixer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.levelgen.structure.templatesystem.loader.TemplateSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// Avoids running DFU over thousands of plain structure block entries that have no block entity NBT.
@Mixin(TemplateSource.class)
public abstract class TemplateSourceMixin {
    @WrapOperation(
            method = "readStructure(Lnet/minecraft/nbt/CompoundTag;)Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplate;",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/util/datafix/DataFixTypes;updateToCurrentVersion(Lcom/mojang/datafixers/DataFixer;Lnet/minecraft/nbt/CompoundTag;I)Lnet/minecraft/nbt/CompoundTag;"
            )
    )
    private CompoundTag chunking$fastUpdateStructureTag(
            DataFixTypes type,
            DataFixer fixer,
            CompoundTag tag,
            int dataVersion,
            Operation<CompoundTag> original
    ) {
        return FastStructureDataFix.updateStructureTag(
                tag,
                dataVersion,
                t -> original.call(type, fixer, t, dataVersion)
        );
    }
}
