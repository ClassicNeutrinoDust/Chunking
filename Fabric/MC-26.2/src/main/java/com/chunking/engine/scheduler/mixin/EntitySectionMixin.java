package com.chunking.engine.scheduler.mixin;

import com.chunking.engine.scheduler.EntitySectionGuard;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import org.spongepowered.asm.mixin.Mixin;

import java.util.stream.Stream;

// Returns a snapshot stream from EntitySection.getEntities() only while inside
// PersistentEntitySectionManager.updateChunkStatus so modded entity callbacks that mutate
// section membership during chunk demotion/promotion never throw ConcurrentModificationException.
@Mixin(EntitySection.class)
public abstract class EntitySectionMixin<T extends EntityAccess> {
    @org.spongepowered.asm.mixin.Shadow
    public abstract boolean isEmpty();

    @WrapMethod(method = "getEntities()Ljava/util/stream/Stream;")
    private Stream<T> chunking$snapshotEntitiesDuringStatusUpdate(Operation<Stream<T>> original) {
        if (EntitySectionGuard.isActive()) {
            if (this.isEmpty()) {
                return Stream.empty();
            }
            return original.call().toList().stream();
        }
        return original.call();
    }
}
