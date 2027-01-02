package com.chunking.engine.client.mixin.render;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.client.ClientRuntime;
import com.chunking.engine.client.DirtySectionSelector;
import com.chunking.engine.client.access.LevelRendererVisibleAccess;
import com.chunking.engine.client.access.RenderRegionCacheAccess;
import com.chunking.engine.client.access.SectionUpdateTrackerAccess;
import com.chunking.engine.scheduler.FrameGuard;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.SectionUpdateTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.RenderRegionCache;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// nearest dirty sections first; player edits bypass cap
@Mixin(LevelExtractor.class)
public abstract class LevelExtractorMixin {
    @Unique
    private static final int AVAILABLE_PROCESSORS = Runtime.getRuntime().availableProcessors();

    @Shadow
    private ClientLevel level;

    @Shadow
    private SectionUpdateTracker sectionUpdateTracker;

    @Unique
    private long chunking$extractStartNs;

    @Unique
    private int chunking$sectionsExtracted;

    @Unique
    private int chunking$minSections;

    @Unique
    private int chunking$maxSections;

    @Unique
    private long chunking$budgetNs;

    @Unique
    private double chunking$camX;

    @Unique
    private double chunking$camY;

    @Unique
    private double chunking$camZ;

    @Unique
    private double chunking$lookX;

    @Unique
    private double chunking$lookY;

    @Unique
    private double chunking$lookZ;

    @Unique
    private ObjectArrayList<SectionRenderDispatcher.RenderSection> chunking$selectedSections;

    @Unique
    private SectionRenderDispatcher.RenderSection[] chunking$heapSections;

    @Unique
    private double[] chunking$heapScores;

    @Unique
    private RenderRegionCache chunking$reusableRegionCache;

    @Unique
    private int chunking$lastCleanEpoch;

    @Unique
    private int chunking$lastCleanVisibleVersion;

    @Unique
    private SectionUpdateTracker chunking$lastCleanTracker;

    @Unique
    private boolean chunking$hasCleanCache;

    @WrapOperation(
            method = "extract",
            at = @At(value = "NEW", target = "net/minecraft/client/renderer/chunk/RenderRegionCache"),
            require = 0
    )
    private RenderRegionCache chunking$reuseRenderRegionCache(Operation<RenderRegionCache> original) {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            RenderRegionCache cache = this.chunking$reusableRegionCache;
            if (cache == null) {
                cache = original.call();
                this.chunking$reusableRegionCache = cache;
            }
            return cache;
        }
        return original.call();
    }

    @Inject(method = "extract", at = @At("HEAD"))
    private void chunking$beginExtractFrame(DeltaTracker deltaTracker, Camera camera, float partialTick, CallbackInfo ci) {
        this.chunking$sectionsExtracted = 0;
        this.chunking$extractStartNs = 0L;
        if (camera != null) {
            Vec3 camPos = camera.position();
            if (camPos != null) {
                this.chunking$camX = camPos.x;
                this.chunking$camY = camPos.y;
                this.chunking$camZ = camPos.z;
            }
            var fwd = camera.forwardVector();
            if (fwd != null) {
                this.chunking$lookX = fwd.x();
                this.chunking$lookY = fwd.y();
                this.chunking$lookZ = fwd.z();
            }
        }

        FrameGuard gov = FrameGuard.get();
        FrameGuard.Level lvl = gov.level();
        boolean guiTransition = ClientRuntime.isInGuiTransition();
        boolean localSpike = ClientRuntime.isInLocalFrameSpike();
        boolean turningFast = ClientRuntime.get().isTurningFast();
        if (guiTransition) {
            this.chunking$minSections = 2;
            this.chunking$maxSections = 6;
            this.chunking$budgetNs = 350_000L;
        } else if (gov.isColdStartShieldWindow()) {
            this.chunking$minSections = 2;
            this.chunking$maxSections = 4;
            this.chunking$budgetNs = 300_000L;
        } else if (lvl == FrameGuard.Level.SEVERE || gov.isInitialWorldLoadWindow()) {
            this.chunking$minSections = 4;
            this.chunking$maxSections = 8;
            this.chunking$budgetNs = 450_000L;
        } else if (lvl == FrameGuard.Level.MILD
                || gov.isFramePressured()
                || gov.isInFrameHitch()
                || localSpike) {
            this.chunking$minSections = 4;
            this.chunking$maxSections = 12;
            this.chunking$budgetNs = 650_000L;
        } else {
            int cpus = AVAILABLE_PROCESSORS;
            if (turningFast) {
                this.chunking$minSections = 2;
                this.chunking$maxSections = cpus <= 4 ? 10 : (cpus <= 8 ? 16 : 20);
                this.chunking$budgetNs = cpus <= 4 ? 500_000L : 700_000L;
            } else if (ClientRuntime.get().isMovingFast()) {
                this.chunking$minSections = 4;
                this.chunking$maxSections = cpus <= 4 ? 16 : (cpus <= 8 ? 24 : 36);
                this.chunking$budgetNs = cpus <= 4 ? 900_000L : 1_200_000L;
            } else {
                this.chunking$minSections = 4;
                this.chunking$maxSections = cpus <= 4 ? 24 : (cpus <= 8 ? 36 : 48);
                this.chunking$budgetNs = cpus <= 4 ? 1_000_000L : 1_300_000L;
            }
        }
        double baseMs = gov.frameBaselineMs();
        if (baseMs < 3.5D && !guiTransition && !gov.isColdStartShieldWindow()) {
            double scale = Math.max(0.28D, baseMs / 3.5D);
            this.chunking$maxSections = Math.max(6, (int) Math.round(this.chunking$maxSections * scale));
            this.chunking$budgetNs = Math.max(200_000L, (long) (this.chunking$budgetNs * scale));
        }
        long floorNs = guiTransition ? 250_000L : (turningFast ? 300_000L : (baseMs < 3.5D ? 200_000L : 400_000L));
        long sharedNs = ClientRuntime.remainingStreamingBudgetNs(this.chunking$budgetNs);
        this.chunking$budgetNs = Math.min(this.chunking$budgetNs, Math.max(floorNs, sharedNs));
    }

    @WrapOperation(
            method = "extract",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/LevelRenderer;visibleSections()Lit/unimi/dsi/fastutil/objects/ObjectArrayList;"
            ),
            require = 0
    )
    private ObjectArrayList<SectionRenderDispatcher.RenderSection> chunking$selectRadialDirtySections(
            LevelRenderer renderer,
            Operation<ObjectArrayList<SectionRenderDispatcher.RenderSection>> original
    ) {
        ObjectArrayList<SectionRenderDispatcher.RenderSection> all = original.call(renderer);
        SectionUpdateTracker tracker = this.sectionUpdateTracker;
        ClientLevel lvl = this.level;
        if (tracker == null || lvl == null || all == null || all.isEmpty()) {
            return all;
        }

        int curEpoch = (tracker instanceof SectionUpdateTrackerAccess ta) ? ta.chunking$dirtyEpoch() : Integer.MIN_VALUE;
        int curVisVer = (renderer instanceof LevelRendererVisibleAccess va) ? va.chunking$visibleVersion() : Integer.MIN_VALUE;
        if (this.chunking$hasCleanCache
                && tracker == this.chunking$lastCleanTracker
                && curEpoch != Integer.MIN_VALUE && curEpoch == this.chunking$lastCleanEpoch
                && curVisVer != Integer.MIN_VALUE && curVisVer == this.chunking$lastCleanVisibleVersion) {
            ObjectArrayList<SectionRenderDispatcher.RenderSection> selected = this.chunking$selectedSections;
            if (selected == null) {
                selected = new ObjectArrayList<>(128);
                this.chunking$selectedSections = selected;
            }
            selected.clear();
            return selected;
        }

        int cap = this.chunking$maxSections;
        SectionRenderDispatcher disp = renderer.sectionRenderDispatcher();
        int compileQ = disp != null ? disp.getCompileQueueSize() : 0;
        int meshThreads = Math.max(2, AVAILABLE_PROCESSORS - 2);
        int softQ = Math.max(24, Math.min(128, meshThreads * 5));
        int hardQ = softQ * 2;
        if (compileQ >= hardQ) {
            cap = Math.min(cap, Math.max(4, softQ / 10));
        } else if (compileQ >= softQ) {
            cap = Math.min(cap, Math.max(10, softQ / 5));
        }
        if (this.chunking$heapSections == null || this.chunking$heapSections.length < cap) {
            this.chunking$heapSections = new SectionRenderDispatcher.RenderSection[cap];
            this.chunking$heapScores = new double[cap];
        }
        SectionRenderDispatcher.RenderSection[] hSections = this.chunking$heapSections;
        double[] hScores = this.chunking$heapScores;

        ObjectArrayList<SectionRenderDispatcher.RenderSection> selected = this.chunking$selectedSections;
        if (selected == null) {
            selected = new ObjectArrayList<>(128);
            this.chunking$selectedSections = selected;
        }
        selected.clear();

        double cx = this.chunking$camX;
        double cy = this.chunking$camY;
        double cz = this.chunking$camZ;
        double lx = this.chunking$lookX;
        double ly = this.chunking$lookY;
        double lz = this.chunking$lookZ;
        boolean cullBehind = ClientRuntime.get().smoothedSpeedBps() > 35.0D && compileQ >= 8;
        int filled = 0;
        boolean anyDirtySeen = false;

        for (int i = 0, n = all.size(); i < n; i++) {
            SectionRenderDispatcher.RenderSection sec = all.get(i);
            long node = sec.getSectionNode();
            SectionUpdateTracker.SectionDirtyState dirty = tracker.getDirtyState(node);
            if (dirty == null || !dirty.isDirty()) {
                continue;
            }
            anyDirtySeen = true;
            if (dirty.isDirtyFromPlayer()) {
                selected.add(sec);
                continue;
            }

            double dx = (SectionPos.sectionToBlockCoord(SectionPos.x(node)) + 8.0D) - cx;
            double dy = (SectionPos.sectionToBlockCoord(SectionPos.y(node)) + 8.0D) - cy;
            double dz = (SectionPos.sectionToBlockCoord(SectionPos.z(node)) + 8.0D) - cz;
            if (cullBehind) {
                double distSq = dx * dx + dy * dy + dz * dz;
                if (distSq > 48.0D * 48.0D) {
                    double dotRaw = dx * lx + dy * ly + dz * lz;
                    if (dotRaw < 0.0D && dotRaw * dotRaw > 0.1225D * distSq) {
                        continue;
                    }
                }
            }
            double score = DirtySectionSelector.scoreSectionWithLook(dx, dy, dz, lx, ly, lz);

            if (filled >= cap && score >= hScores[0]) {
                continue;
            }
            if (sec.sectionMesh.get() == CompiledSectionMesh.UNCOMPILED
                    && !tracker.hasAllNeighbors(lvl, node)) {
                continue;
            }

            filled = DirtySectionSelector.insertCandidate(hScores, hSections, filled, cap, score, sec);
        }

        if (filled > 0) {
            DirtySectionSelector.sortAscending(hScores, hSections, filled, cap);
            for (int i = 0; i < filled; i++) {
                selected.add(hSections[i]);
            }
            DirtySectionSelector.clearReferences(hSections, filled);
        }
        if (!anyDirtySeen && curEpoch != Integer.MIN_VALUE && curVisVer != Integer.MIN_VALUE) {
            this.chunking$lastCleanTracker = tracker;
            this.chunking$lastCleanEpoch = curEpoch;
            this.chunking$lastCleanVisibleVersion = curVisVer;
            this.chunking$hasCleanCache = true;
        } else {
            this.chunking$hasCleanCache = false;
        }
        return selected;
    }

    @Unique
    private long chunking$lastSectionExtractNs;

    @WrapOperation(
            method = "extract",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/SectionUpdateTracker$SectionDirtyState;isDirty()Z"
            ),
            require = 0
    )
    private boolean chunking$budgetSectionExtraction(
            SectionUpdateTracker.SectionDirtyState state,
            Operation<Boolean> original
    ) {
        if (!original.call(state)) {
            return false;
        }
        if (state.isDirtyFromPlayer()) {
            return true;
        }
        long now = System.nanoTime();
        if (this.chunking$extractStartNs == 0L) {
            this.chunking$extractStartNs = now;
        }
        this.chunking$lastSectionExtractNs = now;
        if (this.chunking$sectionsExtracted >= this.chunking$minSections
                && (now - this.chunking$extractStartNs) >= this.chunking$budgetNs) {
            return false;
        }
        this.chunking$sectionsExtracted++;
        return true;
    }

    @Inject(method = "extract", at = @At("RETURN"))
    private void chunking$clearSelectedSections(CallbackInfo ci) {
        if (this.chunking$extractStartNs != 0L) {
            long spent = Math.max(0L, this.chunking$lastSectionExtractNs - this.chunking$extractStartNs);
            if (spent > 0L) {
                ClientRuntime.consumeStreamingBudget(spent);
            }
            this.chunking$extractStartNs = 0L;
            this.chunking$lastSectionExtractNs = 0L;
        }
        if (this.chunking$selectedSections != null) {
            this.chunking$selectedSections.clear();
        }
        if (this.chunking$reusableRegionCache instanceof RenderRegionCacheAccess rca) {
            rca.chunking$clearCache();
        }
    }
}
