package com.chunking.engine.scheduler.mixin;

import com.chunking.engine.scheduler.EntitySectionGuard;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import org.spongepowered.asm.mixin.Mixin;

import java.util.stream.Stream;

// Returns a snapshot stream from EntitySectionStorage.getExistingSectionsInChunk while inside
// PersistentEntitySectionManager.updateChunkStatus so modded entity callbacks that add/remove
// sections during chunk status transitions never throw ConcurrentModificationException (C2ME #635).
@Mixin(EntitySectionStorage.class)
public abstract class EntitySectionStorageMixin<T extends EntityAccess> {
    @WrapMethod(method = "getExistingSectionsInChunk")
    private Stream<EntitySection<T>> chunking$snapshotSectionsDuringStatusUpdate(
            long packedChunkPos,
            Operation<Stream<EntitySection<T>>> original
    ) {
        if (EntitySectionGuard.isActive()) {
            return original.call(packedChunkPos).toList().stream();
        }
        return original.call(packedChunkPos);
    }
}
