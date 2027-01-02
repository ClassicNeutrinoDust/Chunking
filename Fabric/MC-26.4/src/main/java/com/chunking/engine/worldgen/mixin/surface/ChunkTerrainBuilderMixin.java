package com.chunking.engine.worldgen.mixin.surface;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.HotPathAudit;
import com.chunking.engine.chunk.access.CarvingMaskAccess;
import com.chunking.engine.chunk.access.LevelChunkSectionAccess;
import com.chunking.engine.chunk.access.PalettedContainerAccess;
import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import com.chunking.engine.worldgen.mixin.accessor.noise.NoiseChunkAccessor;
import com.chunking.engine.worldgen.mixin.accessor.noise.NoiseColumnAccessor;
import com.chunking.engine.worldgen.mixin.accessor.surface.MaterialRuleContextAccessor;
import com.chunking.engine.worldgen.noise.Aquifer263Access;
import com.chunking.engine.worldgen.noise.NoiseChunkFastAccess;
import com.chunking.engine.worldgen.surface.FastMaterialRules;
import com.chunking.engine.worldgen.surface.MaterialSystemAccess;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.BlockColumn;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.ChunkTerrainBuilder;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseColumn;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceExtensions;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.material.rule.OreVeinRule;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

// Bulk section fill + per-section FastMaterialRules + skip-prepare hints for ChunkTerrainBuilder.
@Mixin(ChunkTerrainBuilder.class)
public abstract class ChunkTerrainBuilderMixin {
    @Unique
    private static final BlockState CHUNKING$AIR = Blocks.AIR.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$WATER = Blocks.WATER.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$LAVA = Blocks.LAVA.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$STONE = Blocks.STONE.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$DEEPSLATE = Blocks.DEEPSLATE.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$DIRT = Blocks.DIRT.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$GRASS_BLOCK = Blocks.GRASS_BLOCK.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$GRAVEL = Blocks.GRAVEL.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$GRANITE = Blocks.GRANITE.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$DIORITE = Blocks.DIORITE.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$ANDESITE = Blocks.ANDESITE.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$TUFF = Blocks.TUFF.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$BEDROCK = Blocks.BEDROCK.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$SAND = Blocks.SAND.defaultBlockState();

    @Shadow
    @Final
    private MaterialRuleContext ruleContext;

    @Shadow
    @Final
    private RuleEvaluator ruleEvaluator;

    @Shadow
    @Final
    private SurfaceExtensions surfaceExtensions;

    @Shadow
    @Final
    private BlockPos.MutableBlockPos mutablePos;

    @Shadow
    private BlockColumn createBlockColumn(ChunkAccess chunk, int x, int z, CarvingMask.Column column) {
        throw new AssertionError();
    }

    @Unique
    private MaterialRule chunking$materialRule;

    @Unique
    private Set<Holder<Biome>> chunking$possibleBiomes;

    @Unique
    private boolean chunking$hasBadlands;

    @Unique
    private boolean chunking$hasFrozenOcean;

    @Unique
    private LevelChunkSection[] chunking$sections;

    @Unique
    private int chunking$minSecY;

    @Unique
    private CarvingMaskAccess chunking$activeCarvingMask;

    @Unique
    private int chunking$activeCarvingBase;

    @Unique
    private FastMaterialRules.SectionSpec[] chunking$sectionSpecs;

    @Unique
    private IdentityHashMap<OreVeinRule, RuleEvaluator> chunking$sharedOre;

    @Unique
    private boolean[] chunking$bulkFilledSec;

    @Unique
    private boolean[] chunking$skipFullSec;

    @Unique
    private int chunking$chunkMinSurfY;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void chunking$captureRule(
            RandomState randomState,
            DensitySamplerSet samplers,
            DensityVolume volume,
            MaterialRule materialRule,
            BiomeResolver biomeResolver,
            Set<Holder<Biome>> biomes,
            CallbackInfo ci
    ) {
        this.chunking$materialRule = SharedConstants.DEBUG_DISABLE_SURFACE ? null : materialRule;
        this.chunking$possibleBiomes = biomes;
        boolean badlands = false;
        boolean frozen = false;
        if (biomes != null) {
            for (Holder<Biome> b : biomes) {
                if (!badlands && b.is(Biomes.ERODED_BADLANDS)) {
                    badlands = true;
                }
                if (!frozen && (b.is(Biomes.FROZEN_OCEAN) || b.is(Biomes.DEEP_FROZEN_OCEAN))) {
                    frozen = true;
                }
                if (badlands && frozen) {
                    break;
                }
            }
        } else {
            badlands = true;
            frozen = true;
        }
        this.chunking$hasBadlands = badlands;
        this.chunking$hasFrozenOcean = frozen;
    }

    // 1 = all solid (> 0), -1 = all non-solid (<= 0), 0 = mixed
    @Unique
    private static int chunking$classifySection(float[] vals, int sizeY, int yStart) {
        int strideX = 16 * sizeY;
        if (vals[yStart] > 0.0F) {
            for (int xi = 0; xi < 16; xi++) {
                int xOff = xi * strideX + yStart;
                for (int zi = 0; zi < 16; zi++) {
                    int base = xOff + zi * sizeY;
                    for (int dy = 0; dy < 16; dy++) {
                        if (vals[base + dy] <= 0.0F) {
                            return 0;
                        }
                    }
                }
            }
            return 1;
        }
        for (int xi = 0; xi < 16; xi++) {
            int xOff = xi * strideX + yStart;
            for (int zi = 0; zi < 16; zi++) {
                int base = xOff + zi * sizeY;
                for (int dy = 0; dy < 16; dy++) {
                    if (vals[base + dy] > 0.0F) {
                        return 0;
                    }
                }
            }
        }
        return -1;
    }

    /**
     * @author Chunking
     * @reason Bulk-fill uncarved const-rule sections directly into PalettedContainer long[], skip empty/bulk sections in prepareColumn & fillColumn, and batch surface noise.
     */
    @Overwrite
    public void fillChunk(ChunkAccess chunk, NoiseChunk noiseChunk, CarvingMask carvingMask) {
        DensityVolume vol = noiseChunk.volume();
        LevelChunkSection[] secs = chunk.getSections();
        int secCount = secs.length;
        for (int i = 0; i < secCount; i++) {
            secs[i].acquire();
        }

        MaterialSystemAccess matSysAcc = null;
        NoiseChunkFastAccess ncFast = (noiseChunk instanceof NoiseChunkFastAccess a) ? a : null;
        boolean setHints = false;
        try {
            com.chunking.engine.worldgen.surface.OreSlabPool.beginChunk();
            this.chunking$sections = secs;
            this.chunking$minSecY = chunk.getMinSectionY();
            this.chunking$sharedOre = null;
            this.chunking$bulkFilledSec = null;
            this.chunking$skipFullSec = null;
            this.chunking$chunkMinSurfY = Integer.MIN_VALUE;

            if (this.chunking$materialRule != null) {
                this.chunking$sectionSpecs = new FastMaterialRules.SectionSpec[secCount];
            } else {
                this.chunking$sectionSpecs = null;
            }

            int minSurfDepth = -8;
            if (vol.sizeX() == 16 && vol.sizeZ() == 16) {
                Object ms = ((MaterialRuleContextAccessor) (Object) this.ruleContext).chunking$system();
                if (ms instanceof MaterialSystemAccess msa) {
                    matSysAcc = msa;
                    minSurfDepth = matSysAcc.chunking$beginChunkSurfaceNoise(vol.minBlockX(), vol.minBlockZ());
                }
            }

            boolean cmHasBits = (carvingMask != null && !carvingMask.isEmpty());
            CarvingMaskAccess cmAcc = (carvingMask instanceof CarvingMaskAccess a) ? a : null;
            int cmMinSec = (carvingMask != null) ? (carvingMask.minY() >> 4) : 0;

            boolean hasBadlands = false;
            boolean hasFrozenOcean = false;
            if (this.chunking$hasBadlands || this.chunking$hasFrozenOcean) {
                for (int s = 0; s < secCount; s++) {
                    PalettedContainerRO<Holder<Biome>> bRo = secs[s].getBiomes();
                    if ((Object) bRo instanceof PalettedContainerAccess<?> rawAcc) {
                        @SuppressWarnings("unchecked")
                        PalettedContainerAccess<Holder<Biome>> acc = (PalettedContainerAccess<Holder<Biome>>) rawAcc;
                        Holder<Biome> single = acc.chunking$getSingleUniformValue();
                        if (single != null) {
                            if (this.chunking$hasBadlands && !hasBadlands && single.is(Biomes.ERODED_BADLANDS)) {
                                hasBadlands = true;
                            }
                            if (this.chunking$hasFrozenOcean && !hasFrozenOcean
                                    && (single.is(Biomes.FROZEN_OCEAN) || single.is(Biomes.DEEP_FROZEN_OCEAN))) {
                                hasFrozenOcean = true;
                            }
                            continue;
                        }
                        com.chunking.engine.chunk.access.PalettedDataAccess<Holder<Biome>> da = acc.chunking$dataAccess();
                        if (da != null) {
                            net.minecraft.world.level.chunk.Palette<Holder<Biome>> pal = da.chunking$palette();
                            int pSize = pal.getSize();
                            for (int pi = 0; pi < pSize; pi++) {
                                Holder<Biome> b = pal.valueFor(pi);
                                if (this.chunking$hasBadlands && !hasBadlands && b.is(Biomes.ERODED_BADLANDS)) {
                                    hasBadlands = true;
                                }
                                if (this.chunking$hasFrozenOcean && !hasFrozenOcean
                                        && (b.is(Biomes.FROZEN_OCEAN) || b.is(Biomes.DEEP_FROZEN_OCEAN))) {
                                    hasFrozenOcean = true;
                                }
                            }
                            continue;
                        }
                    }
                    hasBadlands = this.chunking$hasBadlands;
                    hasFrozenOcean = this.chunking$hasFrozenOcean;
                    break;
                }
            }

            // Bulk-fill uncarved sections directly into PalettedContainer long[] arrays
            if (!hasBadlands && this.chunking$materialRule != null && ncFast != null
                    && vol.sizeX() == 16 && vol.sizeZ() == 16
                    && vol.stepBlockX() == 1 && vol.stepBlockY() == 1 && vol.stepBlockZ() == 1) {
                ScopedDensityBuffer db = ((NoiseChunkAccessor) (Object) noiseChunk).chunking$densityBuffer();
                if (db != null) {
                    float[] vals = ((DensityBufferAccessor) (Object) db).chunking$values();
                    int volMinX = vol.minBlockX();
                    int volMinY = vol.minBlockY();
                    int volMinZ = vol.minBlockZ();
                    int volSizeY = vol.sizeY();
                    int chunkMinY = chunk.getMinY();
                    int chunkMaxY = chunk.getMaxY();
                    int minSecY = chunk.getMinSectionY();
                    int maxBlocksY = noiseChunk.volumeWithBlocks().maxBlockY();

                    ncFast.chunking$ensureSecUniformFluidPublic();
                    BlockState[] secUniFluid = ncFast.chunking$secUniformFluid();
                    int ufMinY = ncFast.chunking$secMinY();
                    Aquifer aquifer = noiseChunk.aquifer();
                    Aquifer263Access aqAcc = (aquifer instanceof Aquifer263Access a) ? a : null;
                    int skipAboveY = (aqAcc != null) ? aqAcc.chunking$skipSamplingAboveY() : Integer.MAX_VALUE;
                    int topBy = volMinY + volSizeY - 1;
                    boolean airAboveSkip = (aqAcc != null && skipAboveY < topBy)
                            && aqAcc.chunking$isGlobalFluidAirRange(volMinX, skipAboveY + 1, topBy, volMinZ);

                    int chunkMinSurfY = Integer.MIN_VALUE;
                    MaterialRuleContextAccessor ctxAcc = (MaterialRuleContextAccessor) (Object) this.ruleContext;
                    net.minecraft.world.level.levelgen.densityfunction.DensityBuffer pBuf = ctxAcc.chunking$preliminarySurfaceBuffer();
                    if (pBuf == null) {
                        this.ruleContext.updateXZ(volMinX, volMinZ, 0, 0);
                        this.ruleContext.getMinSurfaceLevel();
                        pBuf = ctxAcc.chunking$preliminarySurfaceBuffer();
                    }
                    if (pBuf != null && pBuf.size() == 256) {
                        float[] pVals = ((DensityBufferAccessor) pBuf).chunking$values();
                        float minP = Float.POSITIVE_INFINITY;
                        for (int i = 0; i < 256; i++) {
                            float v = pVals[i];
                            if (v < minP) minP = v;
                        }
                        if (Float.isFinite(minP)) {
                            chunkMinSurfY = net.minecraft.util.Mth.floor(minP) + minSurfDepth - 8;
                        }
                    }
                    this.chunking$chunkMinSurfY = chunkMinSurfY;

                    boolean[] bulkFilled = new boolean[secCount];
                    boolean[] carvedSec = new boolean[secCount];
                    boolean prof = HotPathAudit.ENABLED;

                    for (int s = 0; s < secCount; s++) {
                        int secMinY = (minSecY + s) << 4;
                        int secMaxY = secMinY + 15;
                        if (secMinY < chunkMinY || secMaxY > chunkMaxY || secMaxY > maxBlocksY
                                || secMinY < volMinY || secMaxY >= volMinY + volSizeY) {
                            continue;
                        }
                        boolean isCarved = false;
                        if (cmHasBits) {
                            isCarved = (cmAcc == null)
                                    || cmAcc.chunking$isSectionCarved((secMinY >> 4) - cmMinSec);
                            carvedSec[s] = isCarved;
                            if (isCarved && (cmAcc == null || secMaxY >= chunkMinSurfY)) {
                                continue;
                            }
                        }
                        int yOff = secMinY - volMinY;
                        int secKind = chunking$classifySection(vals, volSizeY, yOff);
                        BlockState uf = null;
                        if (secUniFluid != null) {
                            int ufIdx = (secMinY >> 4) - ufMinY;
                            if (ufIdx >= 0 && ufIdx < secUniFluid.length) {
                                uf = secUniFluid[ufIdx];
                            }
                        }
                        BlockState fastNonSolid = (uf != null)
                                ? uf
                                : (airAboveSkip && secMinY > skipAboveY ? NoiseColumn.AIR : null);

                        if (!isCarved && secKind == -1 && fastNonSolid == NoiseColumn.AIR) {
                            // 100% air section (already empty) - skip rule compilation too
                            bulkFilled[s] = true;
                            if (prof) {
                                HotPathAudit.BULK_SEC_UNIFORM_HITS.increment();
                            }
                            continue;
                        }

                        FastMaterialRules.SectionSpec spec = chunking$getOrCompileSpec(s, secs[s], secMaxY < chunkMinSurfY);
                        if (spec == null || spec.constBlock == null || !chunking$isKnownNonFluid(spec.constBlock)) {
                            continue;
                        }
                        if (isCarved && !chunking$isKnownCarvable(spec.constBlock)) {
                            continue;
                        }
                        LevelChunkSection sec = secs[s];
                        LevelChunkSectionAccess secAcc = (LevelChunkSectionAccess) sec;
                        boolean filled = false;

                        if (secKind == 1) {
                            if (secAcc.chunking$tryFillUniformSolid(spec.constBlock)) {
                                filled = true;
                                if (prof) {
                                    HotPathAudit.BULK_SEC_UNIFORM_HITS.increment();
                                }
                            }
                        } else if (secKind == -1 && fastNonSolid != null) {
                            BlockState fillSt = (fastNonSolid == NoiseColumn.AIR) ? CHUNKING$AIR : fastNonSolid;
                            if (fillSt == CHUNKING$AIR || secAcc.chunking$tryFillUniformSolid(fillSt)) {
                                filled = true;
                                if (prof) {
                                    HotPathAudit.BULK_SEC_UNIFORM_HITS.increment();
                                }
                            }
                        } else if (secKind == 0 && sec.hasOnlyAir()) {
                            if (fastNonSolid != null) {
                                BlockState ns = (fastNonSolid == NoiseColumn.AIR) ? CHUNKING$AIR : fastNonSolid;
                                if (secAcc.chunking$fillSectionFromDensityF32(
                                        vals, volSizeY, yOff, spec.constBlock, ns,
                                        null, null, null, null, secMinY)) {
                                    filled = true;
                                    if (prof) {
                                        HotPathAudit.BULK_SEC_MIXED_HITS.increment();
                                    }
                                }
                            } else if (secAcc.chunking$fillAquiferSectionFromDensityF32(
                                    vals, volSizeY, yOff, spec.constBlock, CHUNKING$WATER, CHUNKING$LAVA,
                                    aquifer, airAboveSkip, skipAboveY,
                                    null, null, null, null,
                                    chunk, this.mutablePos, volMinX, secMinY, volMinZ)) {
                                filled = true;
                                if (prof) {
                                    HotPathAudit.BULK_SEC_AQUIFER_HITS.increment();
                                }
                            }
                        }
                        if (filled) {
                            if (isCarved && cmAcc != null) {
                                cmAcc.chunking$applyCarvingToSection(
                                        secMinY, vals, volSizeY, yOff, aquifer, sec, chunk, this.mutablePos, volMinX, volMinZ);
                            }
                            bulkFilled[s] = true;
                        }
                    }

                    // Bottom-up: bulk-filled sections below any non-bulk rule needing stoneDepth/water
                    // can skip fillColumn completely.
                    boolean[] skipFull = new boolean[secCount];
                    boolean anyBelowNeedsState = false;
                    for (int s = 0; s < secCount; s++) {
                        int secMinY = (minSecY + s) << 4;
                        if (secMinY > maxBlocksY) {
                            continue;
                        }
                        if (bulkFilled[s]) {
                            skipFull[s] = !anyBelowNeedsState;
                        } else {
                            FastMaterialRules.SectionSpec sp = this.chunking$sectionSpecs[s];
                            if (sp == null) {
                                int secMaxY = secMinY + 15;
                                sp = chunking$getOrCompileSpec(s, secs[s], secMaxY < chunkMinSurfY);
                            }
                            if (carvedSec[s]) {
                                int secMaxY = secMinY + 15;
                                if (secMaxY >= chunkMinSurfY || sp == null || sp.hasStoneDepth || sp.hasWater) {
                                    anyBelowNeedsState = true;
                                }
                            } else if (sp == null || sp.hasStoneDepth || sp.hasWater) {
                                anyBelowNeedsState = true;
                            }
                        }
                    }

                    // Top-down: skipped sections with nothing above needing ceilingBelow can also
                    // skip prepareColumn completely.
                    boolean[] skipPrep = new boolean[secCount];
                    boolean anyAboveNeedsCeiling = false;
                    for (int s = secCount - 1; s >= 0; s--) {
                        int secMinY = (minSecY + s) << 4;
                        if (secMinY > maxBlocksY) {
                            continue;
                        }
                        if (skipFull[s]) {
                            skipPrep[s] = !anyAboveNeedsCeiling;
                        } else if (carvedSec[s]) {
                            anyAboveNeedsCeiling = true;
                        } else {
                            FastMaterialRules.SectionSpec sp = this.chunking$sectionSpecs[s];
                            if (sp == null || sp.hasStoneDepth) {
                                anyAboveNeedsCeiling = true;
                            }
                        }
                    }

                    this.chunking$bulkFilledSec = bulkFilled;
                    this.chunking$skipFullSec = skipFull;
                    ncFast.chunking$setBulkSectionHints(skipFull, skipPrep);
                    setHints = true;
                }
            }

            int sizeX = vol.sizeX();
            int sizeZ = vol.sizeZ();
            int cmHeight = cmAcc != null ? cmAcc.chunking$height() : chunk.getHeight();
            Aquifer aquifer = noiseChunk.aquifer();
            boolean needTopBiome = hasBadlands || hasFrozenOcean;

            for (int ix = 0; ix < sizeX; ix++) {
                int bx = vol.blockX(ix);
                for (int iz = 0; iz < sizeZ; iz++) {
                    int bz = vol.blockZ(iz);
                    NoiseColumn col = noiseChunk.prepareColumn(ix, iz);
                    int topPlusOne = col.topBlockY() + 1;
                    Holder<Biome> topBiome = needTopBiome ? chunk.getBiome(bx, topPlusOne, bz) : null;
                    if (hasBadlands && topBiome.is(Biomes.ERODED_BADLANDS)) {
                        this.surfaceExtensions.extendErodedBadlands(col, bx, bz);
                    }
            boolean isFrozenCol = hasFrozenOcean
                    && (topBiome.is(Biomes.FROZEN_OCEAN) || topBiome.is(Biomes.DEEP_FROZEN_OCEAN));
            CarvingMask.Column carvingCol = null;
            if (cmHasBits && cmAcc != null) {
                this.chunking$activeCarvingMask = cmAcc;
                this.chunking$activeCarvingBase = (iz + (ix << 4)) * cmHeight;
            } else {
                this.chunking$activeCarvingMask = null;
                if (cmHasBits) {
                    carvingCol = carvingMask.getColumn(ix, iz);
                }
            }
            this.fillColumn(chunk, col, bx, bz, carvingCol, aquifer);
            if (isFrozenCol) {
                if (carvingCol == null && cmHasBits) {
                    carvingCol = carvingMask.getColumn(ix, iz);
                }
                BlockColumn blockCol = this.createBlockColumn(chunk, bx, bz, carvingCol);
                this.surfaceExtensions.extendFrozenOcean(
                        this.ruleContext.getMinSurfaceLevel(),
                        topBiome.value(),
                        blockCol,
                        bx,
                        bz,
                        topPlusOne
                );
            }
                }
            }
        } finally {
            com.chunking.engine.worldgen.surface.OreSlabPool.endChunk();
            if (setHints && ncFast != null) {
                ncFast.chunking$setBulkSectionHints(null, null);
            }
            if (matSysAcc != null) {
                matSysAcc.chunking$endChunkSurfaceNoise();
            }
            this.chunking$activeCarvingMask = null;
            this.chunking$sections = null;
            this.chunking$sectionSpecs = null;
            this.chunking$sharedOre = null;
            this.chunking$bulkFilledSec = null;
            this.chunking$skipFullSec = null;
            this.chunking$chunkMinSurfY = Integer.MIN_VALUE;
            for (int i = 0; i < secCount; i++) {
                secs[i].release();
            }
        }
    }

    @Unique
    @SuppressWarnings("unchecked")
    private FastMaterialRules.SectionSpec chunking$getOrCompileSpec(int secIdx, LevelChunkSection sec, boolean belowPrelim) {
        FastMaterialRules.SectionSpec[] specs = this.chunking$sectionSpecs;
        if (specs == null || sec == null || secIdx < 0 || secIdx >= specs.length) {
            return null;
        }
        FastMaterialRules.SectionSpec spec = specs[secIdx];
        if (spec != null) {
            return spec;
        }
        int secMinY = (this.chunking$minSecY + secIdx) << 4;
        Set<Holder<Biome>> secBiomes = this.chunking$possibleBiomes;
        Holder<Biome> single = null;
        if ((Object) sec.getBiomes() instanceof PalettedContainerAccess<?> acc) {
            single = ((PalettedContainerAccess<Holder<Biome>>) acc).chunking$getSingleUniformValue();
            if (single != null) {
                Object cachedConst = FastMaterialRules.lookupConstSectionBlock(this.chunking$materialRule, single, secMinY, belowPrelim);
                if (cachedConst instanceof BlockState cb) {
                    FastMaterialRules.SectionSpec cs = FastMaterialRules.constSectionSpec(cb);
                    specs[secIdx] = cs;
                    return cs;
                }
                secBiomes = Collections.singleton(single);
            }
        }
        IdentityHashMap<OreVeinRule, RuleEvaluator> sharedOre = this.chunking$sharedOre;
        if (sharedOre == null) {
            sharedOre = new IdentityHashMap<>();
            this.chunking$sharedOre = sharedOre;
        }
        spec = FastMaterialRules.specializeForSection(
                this.chunking$materialRule, this.ruleContext, secMinY, secMinY + 15, belowPrelim, sharedOre, secBiomes);
        if (single != null) {
            // Cache BEFORE pruneEmptyOre since pruneEmptyOre depends on chunk-specific ore vein noise
            FastMaterialRules.recordConstSectionBlock(this.chunking$materialRule, single, secMinY, belowPrelim, spec.constBlock);
        }
        spec = FastMaterialRules.pruneEmptyOre(spec, secMinY, secMinY + 15);
        specs[secIdx] = spec;
        return spec;
    }

    @Unique
    private static boolean chunking$isKnownCarvable(BlockState s) {
        return s == CHUNKING$STONE || s == CHUNKING$DEEPSLATE || s == CHUNKING$DIRT
                || s == CHUNKING$GRAVEL || s == CHUNKING$GRANITE || s == CHUNKING$DIORITE
                || s == CHUNKING$ANDESITE || s == CHUNKING$TUFF;
    }

    @Unique
    private static boolean chunking$isKnownNonFluid(BlockState s) {
        return s == CHUNKING$STONE || s == CHUNKING$DEEPSLATE || s == CHUNKING$DIRT
                || s == CHUNKING$GRASS_BLOCK || s == CHUNKING$BEDROCK
                || s == CHUNKING$SAND || s == CHUNKING$GRAVEL;
    }

    /**
     * @author Chunking
     * @reason Section-specialized FastMaterialRules with bulk-fill skip and cached unchecked section writes.
     */
    @Overwrite
    public void fillColumn(
            ChunkAccess chunk,
            NoiseColumn column,
            int bx,
            int bz,
            CarvingMask.Column carvingCol,
            Aquifer aquifer
    ) {
        BlockPos.MutableBlockPos mutPos = this.mutablePos;
        mutPos.setX(bx).setZ(bz);
        int lx = SectionPos.sectionRelative(bx);
        int lz = SectionPos.sectionRelative(bz);
        LevelHeightAccessor heightAccessor = chunk.getHeightAccessorForGeneration();
        int minY = heightAccessor.getMinY();
        int maxY = heightAccessor.getMaxY();

        MaterialRuleContext ctx = this.ruleContext;
        ctx.updateXZ(bx, bz, column.surfaceGradientX(), column.surfaceGradientZ());

        LevelChunkSection[] sections = this.chunking$sections;
        int minSecY;
        if (sections != null) {
            minSecY = this.chunking$minSecY;
        } else {
            sections = chunk.getSections();
            minSecY = chunk.getMinSectionY();
        }
        int secCount = sections.length;
        FastMaterialRules.SectionSpec[] specs = this.chunking$sectionSpecs;
        boolean[] bulkFilled = this.chunking$bulkFilledSec;
        boolean[] skipFull = this.chunking$skipFullSec;
        RuleEvaluator fallbackEval = this.ruleEvaluator;
        int minSurf = (specs != null) ? ctx.getMinSurfaceLevel() : Integer.MIN_VALUE;
        BlockState[] rawBlocks = ((NoiseColumnAccessor) (Object) column).chunking$blocks();
        int colMinY = column.minBlockY();

        int lastSecIdx = Integer.MIN_VALUE;
        LevelChunkSection lastSec = null;
        FastMaterialRules.SectionSpec lastSpec = null;
        int lastDeepThresh = Integer.MAX_VALUE;

        int stoneDepthAbove = 0;
        int waterHeight = Integer.MIN_VALUE;
        int ceilingBelowIdx = Integer.MAX_VALUE;
        boolean hitCarvedSurface = false;

        CarvingMaskAccess cmDirect = (carvingCol == null) ? this.chunking$activeCarvingMask : null;
        int cmBase = this.chunking$activeCarvingBase;
        for (int idx = column.topIndexY(); idx >= 0; idx--) {
            int y = colMinY + idx;
            boolean inRange = y >= minY && y <= maxY;
            int secIdx = (y >> 4) - minSecY;

            // O(1) skip for bulk-filled sections (including carved underground sections already patched)
            if (skipFull != null && inRange && !hitCarvedSurface
                    && secIdx >= 0 && secIdx < skipFull.length && skipFull[secIdx]
                    && (y & 15) == 15 && idx >= 15) {
                idx -= 15;
                continue;
            }

            boolean carved = carvingCol != null ? carvingCol.isCarved(y)
                    : (cmDirect != null && cmDirect.chunking$isCarvedAt(cmBase, y));
            BlockState raw = rawBlocks[idx];
            boolean isBulk = (bulkFilled != null && inRange && !hitCarvedSurface
                    && secIdx >= 0 && secIdx < bulkFilled.length && bulkFilled[secIdx]);

            if (raw == NoiseColumn.AIR) {
                stoneDepthAbove = 0;
                waterHeight = Integer.MIN_VALUE;
                hitCarvedSurface &= carved;
                continue;
            }
            if (raw != NoiseColumn.SOLID) {
                if (waterHeight == Integer.MIN_VALUE) {
                    waterHeight = y + 1;
                }
                if (inRange && !isBulk) {
                    if (secIdx != lastSecIdx) {
                        lastSecIdx = secIdx;
                        lastSec = (secIdx >= 0 && secIdx < secCount) ? sections[secIdx] : null;
                        lastSpec = null;
                        lastDeepThresh = Integer.MAX_VALUE;
                    }
                    if (lastSec != null) {
                        ((LevelChunkSectionAccess) lastSec).chunking$setBlockStateUnchecked(lx, y & 15, lz, raw);
                    }
                    if (column.scheduleFluidUpdateForIndex(idx)) {
                        mutPos.setY(y);
                        chunk.markPosForPostProcessing(mutPos);
                    }
                }
                hitCarvedSurface &= carved;
                continue;
            }

            if (idx <= ceilingBelowIdx) {
                ceilingBelowIdx = column.getCeilingBelowIndex(idx);
            }
            stoneDepthAbove++;
            if (!inRange || isBulk) {
                continue;
            }

            if (secIdx != lastSecIdx) {
                lastSecIdx = secIdx;
                lastSec = (secIdx >= 0 && secIdx < secCount) ? sections[secIdx] : null;
                lastSpec = chunking$getOrCompileSpec(secIdx, lastSec, ((this.chunking$minSecY + secIdx) << 4) + 15 < this.chunking$chunkMinSurfY);
                lastDeepThresh = (lastSpec != null && lastSpec.deepRule != null)
                        ? lastSpec.computeDeepThreshold(ctx) : Integer.MAX_VALUE;
            } else if (lastSpec == null && specs != null && lastSec != null) {
                lastSpec = chunking$getOrCompileSpec(secIdx, lastSec, ((this.chunking$minSecY + secIdx) << 4) + 15 < this.chunking$chunkMinSurfY);
                lastDeepThresh = (lastSpec != null && lastSpec.deepRule != null)
                        ? lastSpec.computeDeepThreshold(ctx) : Integer.MAX_VALUE;
            }

            if (lastSpec != null && lastSpec.constBlock != null && carvingCol == null && cmDirect == null && !hitCarvedSurface && lastSec != null) {
                BlockState cBlock = lastSpec.constBlock;
                LevelChunkSectionAccess secAcc = (LevelChunkSectionAccess) lastSec;
                boolean nonFluid = chunking$isKnownNonFluid(cBlock) || cBlock.getFluidState().isEmpty();
                int secFloorY = Math.max(minY, (secIdx + minSecY) << 4);
                secAcc.chunking$setBlockStateUnchecked(lx, y & 15, lz, cBlock);
                if (!nonFluid) {
                    mutPos.setY(y);
                    chunk.markPosForPostProcessing(mutPos);
                }
                while (idx > 0 && (colMinY + idx - 1) >= secFloorY && rawBlocks[idx - 1] == NoiseColumn.SOLID) {
                    idx--;
                    int ny = colMinY + idx;
                    if (idx <= ceilingBelowIdx) {
                        ceilingBelowIdx = column.getCeilingBelowIndex(idx);
                    }
                    stoneDepthAbove++;
                    secAcc.chunking$setBlockStateUnchecked(lx, ny & 15, lz, cBlock);
                    if (!nonFluid) {
                        mutPos.setY(ny);
                        chunk.markPosForPostProcessing(mutPos);
                    }
                }
                continue;
            }

            if (lastSpec != null && lastSpec.belowPrelimConstBlock != null && y < minSurf
                    && carvingCol == null && cmDirect == null && !hitCarvedSurface && lastSec != null) {
                BlockState cBlock = lastSpec.belowPrelimConstBlock;
                LevelChunkSectionAccess secAcc = (LevelChunkSectionAccess) lastSec;
                boolean nonFluid = chunking$isKnownNonFluid(cBlock) || cBlock.getFluidState().isEmpty();
                int secFloorY = Math.max(minY, (secIdx + minSecY) << 4);
                secAcc.chunking$setBlockStateUnchecked(lx, y & 15, lz, cBlock);
                if (!nonFluid) {
                    mutPos.setY(y);
                    chunk.markPosForPostProcessing(mutPos);
                }
                while (idx > 0 && (colMinY + idx - 1) >= secFloorY && (colMinY + idx - 1) < minSurf
                        && rawBlocks[idx - 1] == NoiseColumn.SOLID) {
                    idx--;
                    int ny = colMinY + idx;
                    if (idx <= ceilingBelowIdx) {
                        ceilingBelowIdx = column.getCeilingBelowIndex(idx);
                    }
                    stoneDepthAbove++;
                    secAcc.chunking$setBlockStateUnchecked(lx, ny & 15, lz, cBlock);
                    if (!nonFluid) {
                        mutPos.setY(ny);
                        chunk.markPosForPostProcessing(mutPos);
                    }
                }
                continue;
            }

            int stoneDepthBelow = idx - ceilingBelowIdx + 1;
            BlockState placed;
            if (lastSpec != null && lastSpec.constBlock != null) {
                placed = lastSpec.constBlock;
            } else {
                RuleEvaluator eval;
                if (lastSpec != null) {
                    if (lastSpec.belowPrelimRule != null && y < minSurf) {
                        eval = lastSpec.belowPrelimRule;
                    } else if (lastSpec.deepRule != null && stoneDepthAbove >= lastDeepThresh) {
                        eval = lastSpec.deepRule;
                    } else {
                        eval = lastSpec.rule;
                    }
                } else {
                    eval = fallbackEval;
                }
                ctx.updateY(stoneDepthAbove, stoneDepthBelow, waterHeight, y);
                placed = eval.tryApply(bx, y, bz);
            }

            if (carved && (placed == null || chunking$isKnownCarvable(placed) || !placed.is(BlockTags.UNCARVABLE))) {
                BlockState carverState = aquifer.computeSubstance(bx, y, bz, 0.0D);
                if (carverState == NoiseColumn.AIR) {
                    hitCarvedSurface |= (stoneDepthAbove == 1);
                    continue;
                }
                if (carverState != NoiseColumn.SOLID) {
                    hitCarvedSurface |= (stoneDepthAbove == 1);
                    if (lastSec != null) {
                        ((LevelChunkSectionAccess) lastSec).chunking$setBlockStateUnchecked(lx, y & 15, lz, carverState);
                    }
                    if (aquifer.shouldScheduleFluidUpdate()) {
                        mutPos.setY(y);
                        chunk.markPosForPostProcessing(mutPos);
                    }
                    continue;
                }
            }

            if (hitCarvedSurface) {
                if (placed != null && placed == CHUNKING$DIRT) {
                    ctx.updateY(1, stoneDepthBelow, waterHeight, y);
                    RuleEvaluator eval = (lastSpec != null) ? lastSpec.rule : fallbackEval;
                    placed = eval.tryApply(bx, y, bz);
                }
                hitCarvedSurface = false;
            }

            if (placed == null) {
                continue;
            }
            if (lastSec != null) {
                ((LevelChunkSectionAccess) lastSec).chunking$setBlockStateUnchecked(lx, y & 15, lz, placed);
            }
            if (!chunking$isKnownNonFluid(placed) && !placed.getFluidState().isEmpty()) {
                mutPos.setY(y);
                chunk.markPosForPostProcessing(mutPos);
            }
        }
    }
}
