package com.chunking.engine.scheduler.mixin;

import com.chunking.engine.scheduler.EntitySectionGuard;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.entity.Visibility;
import org.spongepowered.asm.mixin.Mixin;

// Guards PersistentEntitySectionManager.updateChunkStatus(ChunkPos, Visibility) so entity section
// streams are snapshotted while stopTicking/stopTracking/startTicking/startTracking callbacks run.
@Mixin(PersistentEntitySectionManager.class)
public abstract class PersistentEntitySectionManagerMixin {
    @WrapMethod(method = "updateChunkStatus(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/world/level/entity/Visibility;)V")
    private void chunking$guardUpdateChunkStatus(ChunkPos pos, Visibility visibility, Operation<Void> original) {
        EntitySectionGuard.enter();
        try {
            original.call(pos, visibility);
        } finally {
            EntitySectionGuard.exit();
        }
    }
}
