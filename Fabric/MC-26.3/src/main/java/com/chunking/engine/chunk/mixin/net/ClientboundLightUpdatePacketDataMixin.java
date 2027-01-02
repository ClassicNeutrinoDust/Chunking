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
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.BitSet;
import java.util.List;

// skips empty light sections via nextSetBit
@Mixin(ClientboundLightUpdatePacketData.class)
public abstract class ClientboundLightUpdatePacketDataMixin {
    @Shadow
    @Final
    @Mutable
    private BitSet skyYMask;

    @Shadow
    @Final
    @Mutable
    private BitSet blockYMask;

    @Shadow
    @Final
    @Mutable
    private BitSet emptySkyYMask;

    @Shadow
    @Final
    @Mutable
    private BitSet emptyBlockYMask;

    @Shadow
    @Final
    @Mutable
    private List<byte[]> skyUpdates;

    @Shadow
    @Final
    @Mutable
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
        if (com.chunking.engine.chunk.net.LocalChunkTransfer.isBuildingLocal()
                && !com.chunking.engine.version.McCompat.isPacketRecorderLoaded()) {
            // Transfer ownership directly instead of cloning 4 BitSets + copying 2 ArrayLists.
            var snap = new com.chunking.engine.chunk.net.LocalChunkTransfer.LocalLightSnapshot(
                    this.skyYMask,
                    this.blockYMask,
                    this.emptySkyYMask,
                    this.emptyBlockYMask,
                    this.skyUpdates,
                    this.blockUpdates
            );
            byte[] token = com.chunking.engine.chunk.net.LocalChunkTransfer.registerLocalLight(snap);
            this.skyYMask = new BitSet();
            this.blockYMask = new BitSet();
            this.emptySkyYMask = new BitSet();
            this.emptyBlockYMask = new BitSet();
            List<byte[]> tokenList = new java.util.ArrayList<>(1);
            tokenList.add(token);
            this.skyUpdates = tokenList;
            this.blockUpdates = new java.util.ArrayList<>(0);
        }
    }

    @Inject(
            method = "<init>(Ljava/util/BitSet;Ljava/util/BitSet;Ljava/util/BitSet;Ljava/util/BitSet;Ljava/util/List;Ljava/util/List;)V",
            at = @At("RETURN")
    )
    private void chunking$unwrapLocalLightToken(
            BitSet skyYMask,
            BitSet blockYMask,
            BitSet emptySkyYMask,
            BitSet emptyBlockYMask,
            List<byte[]> skyUpdates,
            List<byte[]> blockUpdates,
            CallbackInfo ci
    ) {
        if (this.skyUpdates != null && this.skyUpdates.size() == 1
                && (this.blockUpdates == null || this.blockUpdates.isEmpty())
                && this.skyYMask.isEmpty() && this.blockYMask.isEmpty()
                && this.emptySkyYMask.isEmpty() && this.emptyBlockYMask.isEmpty()) {
            long token = com.chunking.engine.chunk.net.LocalChunkTransfer.decodeLightToken(this.skyUpdates.get(0));
            if (token != 0L) {
                var snap = com.chunking.engine.chunk.net.LocalChunkTransfer.takeLocalLight(token);
                if (snap != null) {
                    this.skyYMask = snap.skyYMask;
                    this.blockYMask = snap.blockYMask;
                    this.emptySkyYMask = snap.emptySkyYMask;
                    this.emptyBlockYMask = snap.emptyBlockYMask;
                    this.skyUpdates = snap.skyUpdates;
                    this.blockUpdates = snap.blockUpdates;
                } else {
                    // don't leave a 12-byte token in skyUpdates
                    this.skyUpdates.clear();
                }
            }
        }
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
        // ScalableLux SWMRNibbleArray.toVanillaNibble() already returns a freshly cloned DataLayer
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS && !MixinPlugin.isMoonriseLoaded()) {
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
