package com.chunking.engine.chunk.mixin.net;

import com.chunking.engine.base.MixinPlugin;
import com.chunking.engine.lighting.LightMaps;
import com.chunking.engine.lighting.access.LightEngineAccess;
import com.chunking.engine.base.config.ModConfig;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.BitSet;
import java.util.List;

// Avoids redundant DataLayer wrapper allocations, skips unset light sections via
// BitSet.nextSetBit(int), and preserves homogenous DataLayer immutability without mutating shared
// visible light layers when constructing light update packets.
@Mixin(ClientboundLightUpdatePacketData.class)
public abstract class ClientboundLightUpdatePacketDataMixin {
    @Shadow
    @Final
    private BitSet skyYMask;

    @Shadow
    @Final
    private BitSet blockYMask;

    @Shadow
    @Final
    private BitSet emptySkyYMask;

    @Shadow
    @Final
    private BitSet emptyBlockYMask;

    @Shadow
    @Final
    private List<byte[]> skyUpdates;

    @Shadow
    @Final
    private List<byte[]> blockUpdates;

    @Shadow
    protected abstract void prepareSectionData(
            ChunkPos chunkPos,
            LevelLightEngine lightEngine,
            LightLayer layer,
            int sectionIndex,
            BitSet mask,
            BitSet emptyMask,
            List<byte[]> updates
    );

    @WrapOperation(
            method = "<init>(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/world/level/lighting/LevelLightEngine;Ljava/util/BitSet;Ljava/util/BitSet;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/lighting/LevelLightEngine;getLightSectionCount()I"
            )
    )
    private int chunking$skipLinearSectionScan(LevelLightEngine lightEngine, Operation<Integer> original) {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            return 0;
        }
        return original.call(lightEngine);
    }

    @Inject(
            method = "<init>(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/world/level/lighting/LevelLightEngine;Ljava/util/BitSet;Ljava/util/BitSet;)V",
            at = @At("TAIL")
    )
    private void chunking$prepareSparseSections(
            ChunkPos chunkPos,
            LevelLightEngine lightEngine,
            BitSet skyChangedLightSectionFilter,
            BitSet blockChangedLightSectionFilter,
            CallbackInfo ci
    ) {
        if (!ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            return;
        }
        int sectionCount = lightEngine.getLightSectionCount();
        int minLightSec = lightEngine.getMinLightSection();
        int cx = chunkPos.x();
        int cz = chunkPos.z();
        chunking$prepareLayerSections(
                chunkPos, cx, cz, minLightSec, sectionCount,
                lightEngine, LightLayer.SKY, skyChangedLightSectionFilter,
                this.skyYMask, this.emptySkyYMask, this.skyUpdates
        );
        chunking$prepareLayerSections(
                chunkPos, cx, cz, minLightSec, sectionCount,
                lightEngine, LightLayer.BLOCK, blockChangedLightSectionFilter,
                this.blockYMask, this.emptyBlockYMask, this.blockUpdates
        );
    }

    @Unique
    private void chunking$prepareLayerSections(
            ChunkPos chunkPos,
            int cx,
            int cz,
            int minLightSec,
            int sectionCount,
            LevelLightEngine lightEngine,
            LightLayer layer,
            BitSet filter,
            BitSet mask,
            BitSet emptyMask,
            List<byte[]> updates
    ) {
        LayerLightEventListener listener = lightEngine.getLayerListener(layer);
        LayerLightSectionStorage<?> storage = (listener instanceof LightEngineAccess lea
                && ((Object) lea.chunking$getStorage()) instanceof LayerLightSectionStorage<?> s) ? s : null;
        if (storage != null) {
            if (filter == null) {
                for (int i = 0; i < sectionCount; i++) {
                    chunking$recordDataLayer(
                            storage.getDataLayerData(SectionPos.asLong(cx, minLightSec + i, cz)),
                            i, mask, emptyMask, updates
                    );
                }
            } else {
                for (int i = filter.nextSetBit(0);
                     i >= 0 && i < sectionCount;
                     i = filter.nextSetBit(i + 1)) {
                    chunking$recordDataLayer(
                            storage.getDataLayerData(SectionPos.asLong(cx, minLightSec + i, cz)),
                            i, mask, emptyMask, updates
                    );
                }
            }
            return;
        }
        if (filter == null) {
            for (int i = 0; i < sectionCount; i++) {
                this.prepareSectionData(chunkPos, lightEngine, layer, i, mask, emptyMask, updates);
            }
        } else {
            for (int i = filter.nextSetBit(0);
                 i >= 0 && i < sectionCount;
                 i = filter.nextSetBit(i + 1)) {
                this.prepareSectionData(chunkPos, lightEngine, layer, i, mask, emptyMask, updates);
            }
        }
    }

    @Unique
    private static void chunking$recordDataLayer(
            DataLayer dataLayer,
            int sectionIndex,
            BitSet mask,
            BitSet emptyMask,
            List<byte[]> updates
    ) {
        if (dataLayer == null) {
            return;
        }
        if (dataLayer.isEmpty()) {
            emptyMask.set(sectionIndex);
        } else {
            mask.set(sectionIndex);
            updates.add(LightMaps.snapshotDataLayerBytes(dataLayer));
        }
    }

    @WrapOperation(
            method = "prepareSectionData",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/DataLayer;copy()Lnet/minecraft/world/level/chunk/DataLayer;"
            )
    )
    private DataLayer chunking$skipDataLayerCopyWrapper(DataLayer layer, Operation<DataLayer> original) {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS
                && !MixinPlugin.isScalableLuxLoaded()
                && !MixinPlugin.isMoonriseLoaded()) {
            return layer;
        }
        return original.call(layer);
    }

    @WrapOperation(
            method = "prepareSectionData",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/DataLayer;getData()[B"
            )
    )
    private byte[] chunking$cloneDataLayerBytes(DataLayer layer, Operation<byte[]> original) {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS && layer != null) {
            if (MixinPlugin.isScalableLuxLoaded() || MixinPlugin.isMoonriseLoaded()) {
                return original.call(layer);
            }
            return LightMaps.snapshotDataLayerBytes(layer);
        }
        return original.call(layer);
    }
}
