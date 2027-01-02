package com.chunking.engine.worldgen.mixin.noise;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.ChunkEngine;
import com.chunking.engine.chunk.access.LevelChunkSectionAccess;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import com.chunking.engine.worldgen.noise.Aquifer263Access;
import com.chunking.engine.worldgen.noise.DoFillHints;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.tags.BlockTags;
import java.util.function.Function;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

// fast doFill: single full-height sampleVolume (preserves 2D
// + section-level uniform sky/solid/fluid short-circuiting + unchecked
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class NoiseGeneratorExecMixin extends ChunkGenerator {
    @Shadow
    @Final
    private Holder<NoiseGeneratorSettings> settings;

    protected NoiseGeneratorExecMixin(BiomeSource biomeSource) {
        super(biomeSource);
    }

    @Unique
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    @Unique
    private static final BlockState WATER = Blocks.WATER.defaultBlockState();
    @Unique
    private static final BlockState LAVA = Blocks.LAVA.defaultBlockState();
    @Unique
    private static final BlockState STONE = Blocks.STONE.defaultBlockState();
    @Unique
    private static final BlockState DEEPSLATE = Blocks.DEEPSLATE.defaultBlockState();
    @Unique
    private static final BlockState DIRT = Blocks.DIRT.defaultBlockState();
    @Unique
    private static final BlockState GRAVEL = Blocks.GRAVEL.defaultBlockState();
    @Unique
    private static final BlockState GRANITE = Blocks.GRANITE.defaultBlockState();
    @Unique
    private static final BlockState DIORITE = Blocks.DIORITE.defaultBlockState();
    @Unique
    private static final BlockState ANDESITE = Blocks.ANDESITE.defaultBlockState();
    @Unique
    private static final BlockState TUFF = Blocks.TUFF.defaultBlockState();
    @Unique
    private static final BlockState GRASS_BLOCK = Blocks.GRASS_BLOCK.defaultBlockState();
    @Unique
    private static final BlockState MYCELIUM = Blocks.MYCELIUM.defaultBlockState();

    @Unique
    private static final ThreadLocal<BlockPos.MutableBlockPos> CHUNKING$CARVE_BELOW_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    /**
     * @author Chunking
     * @reason Cache LevelChunkSection per section index and fast-path common carvable/surface states.
     */
    @Overwrite
    private void applyCarvingMask(
            ChunkAccess chunk,
            CarvingMask mask,
            RandomState randomState,
            MaterialRule materialRule,
            WorldGenerationContext worldGenContext,
            NoiseChunk noiseChunk,
            Function<BlockPos, Holder<Biome>> biomeGetter,
            CarvingMask.Filter filter
    ) {
        ChunkPos chunkPos = chunk.getPos();
        int minBX = chunkPos.getMinBlockX();
        int minBZ = chunkPos.getMinBlockZ();
        BlockPos.MutableBlockPos pos = CHUNKING$MUT_POS.get();
        BlockPos.MutableBlockPos belowPos = CHUNKING$CARVE_BELOW_POS.get();
        Aquifer aquifer = noiseChunk.aquifer();
        Aquifer263Access fastAq = (aquifer instanceof Aquifer263Access a) ? a : null;
        LevelChunkSection[] sections = chunk.getSections();
        int minSecY = chunk.getMinSectionY();
        int secCount = sections.length;

        mask.visit((lx, lz, minY, maxY) -> {
            boolean hitSurface = false;
            int bx = minBX + lx;
            int bz = minBZ + lz;
            int lastSecIdx = Integer.MIN_VALUE;
            LevelChunkSection lastSec = null;

            for (int y = maxY; y >= minY; y--) {
                if (filter != null && !filter.test(lx, y, lz)) {
                    continue;
                }
                int secIdx = (y >> 4) - minSecY;
                if (secIdx != lastSecIdx) {
                    lastSecIdx = secIdx;
                    lastSec = (secIdx >= 0 && secIdx < secCount) ? sections[secIdx] : null;
                }
                if (lastSec == null) {
                    continue;
                }
                BlockState cur = lastSec.getBlockState(lx, y & 15, lz);
                boolean knownCarvable = (cur == STONE || cur == DEEPSLATE || cur == DIRT
                        || cur == GRAVEL || cur == GRANITE || cur == DIORITE
                        || cur == ANDESITE || cur == TUFF);
                if (!knownCarvable && cur.is(BlockTags.UNCARVABLE)) {
                    continue;
                }
                if (!knownCarvable && (cur == GRASS_BLOCK || cur == MYCELIUM
                        || cur.is(Blocks.GRASS_BLOCK) || cur.is(Blocks.MYCELIUM))) {
                    hitSurface = true;
                }
                BlockState carved = (fastAq != null)
                        ? fastAq.chunking$computeSubstanceFast(bx, y, bz, 0.0D)
                        : aquifer.computeSubstance(bx, y, bz, 0.0D);
                if (carved == null) {
                    continue;
                }
                boolean schedFluid = (fastAq != null)
                        ? fastAq.chunking$shouldScheduleFluidUpdateFast()
                        : aquifer.shouldScheduleFluidUpdate();
                if (carved != cur) {
                    pos.set(bx, y, bz);
                    chunk.setBlockState(pos, carved);
                    if (schedFluid && !carved.getFluidState().isEmpty()) {
                        chunk.markPosForPostProcessing(pos);
                    }
                } else if (schedFluid && !carved.getFluidState().isEmpty()) {
                    pos.set(bx, y, bz);
                    chunk.markPosForPostProcessing(pos);
                }
                if (hitSurface) {
                    belowPos.set(bx, y - 1, bz);
                    BlockState below;
                    int belowSecIdx = ((y - 1) >> 4) - minSecY;
                    if (belowSecIdx == lastSecIdx) {
                        below = lastSec.getBlockState(lx, (y - 1) & 15, lz);
                    } else {
                        below = chunk.getBlockState(belowPos);
                    }
                    if (below == DIRT || below.is(Blocks.DIRT)) {
                        boolean hasFluid = !carved.getFluidState().isEmpty();
                        randomState.surfaceSystem().topMaterial(
                                materialRule, randomState, worldGenContext, biomeGetter,
                                chunk, noiseChunk.cachingSamplers(), belowPos, hasFluid
                        ).ifPresent(top -> {
                            chunk.setBlockState(belowPos, top);
                            if (!top.getFluidState().isEmpty()) {
                                chunk.markPosForPostProcessing(belowPos);
                            }
                        });
                    }
                }
            }
        });
    }

    @Unique
    private volatile boolean chunking$carverUniformChecked;
    @Unique
    private BiomeGenerationSettings chunking$uniformCarverSettings;

    @Unique
    private static final class CarverCache {
        final long[] keys = new long[512];
        final BiomeGenerationSettings[] values = new BiomeGenerationSettings[512];
        BiomeResolver lastResolver;
    }

    @Unique
    private static final ThreadLocal<CarverCache> CHUNKING$CARVER_CACHE =
            ThreadLocal.withInitial(CarverCache::new);

    @Inject(method = "getBiomeGenerationSettingsForCarver", at = @At("HEAD"), cancellable = true)
    private void chunking$fastCarverSettings(
            BiomeResolver resolver,
            ChunkPos pos,
            CallbackInfoReturnable<BiomeGenerationSettings> cir
    ) {
        if (!this.chunking$carverUniformChecked) {
            BiomeGenerationSettings uniform = null;
            List<Holder<?>> refList = null;
            Set<Holder<Biome>> possible = this.biomeSource.possibleBiomes();
            if (possible != null && !possible.isEmpty()) {
                boolean allSame = true;
                for (Holder<Biome> b : possible) {
                    BiomeGenerationSettings gs = this.getBiomeGenerationSettings(b);
                    List<Holder<?>> cur = new ArrayList<>();
                    for (Holder<?> c : gs.getCarvers()) {
                        cur.add(c);
                    }
                    if (refList == null) {
                        refList = cur;
                        uniform = gs;
                    } else if (!refList.equals(cur)) {
                        allSame = false;
                        break;
                    }
                }
                if (!allSame) {
                    uniform = null;
                }
            }
            this.chunking$uniformCarverSettings = uniform;
            this.chunking$carverUniformChecked = true;
        }
        BiomeGenerationSettings uniform = this.chunking$uniformCarverSettings;
        if (uniform != null) {
            cir.setReturnValue(uniform);
            return;
        }
        CarverCache cache = CHUNKING$CARVER_CACHE.get();
        if (cache.lastResolver != resolver) {
            java.util.Arrays.fill(cache.values, null);
            cache.lastResolver = resolver;
        }
        long key = pos.pack();
        int slot = ((int) (key ^ (key >>> 32))) & 511;
        BiomeGenerationSettings hit = cache.values[slot];
        if (hit != null && cache.keys[slot] == key) {
            cir.setReturnValue(hit);
            return;
        }
        int qx = QuartPos.fromBlock(pos.getMinBlockX());
        int qz = QuartPos.fromBlock(pos.getMinBlockZ());
        BiomeGenerationSettings gs = this.getBiomeGenerationSettings(resolver.getNoiseBiome(qx, 0, qz));
        cache.keys[slot] = key;
        cache.values[slot] = gs;
        cir.setReturnValue(gs);
    }

    @Unique
    private static final ThreadLocal<BlockPos.MutableBlockPos> CHUNKING$MUT_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    // Keep buildTerrain on Chunking workers instead of escaping onto vanilla
    @WrapOperation(
            method = "buildTerrain",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"
            )
    )
    private <U> CompletableFuture<U> chunking$routeBuildTerrain(
            Supplier<U> supplier,
            Executor executor,
            Operation<CompletableFuture<U>> original
    ) {
        if (!ModConfig.PARALLEL_STATUS_TASKS) {
            return original.call(supplier, executor);
        }
        if (Thread.currentThread().getName().startsWith("Chunking-Worker")) {
            return CompletableFuture.completedFuture(supplier.get());
        }
        return original.call(supplier, ChunkEngine.get().workerPool().executor());
    }

    // 1 = all solid (> 0), -1 = all non-solid (<= 0), 0 = mixed
    @Unique
    private static int chunking$classifySection(float[] vals, int sizeY, int yStart) {
        int strideZ = 16 * sizeY;
        if (vals[yStart] > 0.0F) {
            for (int zi = 0; zi < 16; zi++) {
                int zOff = zi * strideZ + yStart;
                for (int xi = 0; xi < 16; xi++) {
                    int base = zOff + xi * sizeY;
                    for (int dy = 0; dy < 16; dy++) {
                        if (vals[base + dy] <= 0.0F) {
                            return 0;
                        }
                    }
                }
            }
            return 1;
        }
        for (int zi = 0; zi < 16; zi++) {
            int zOff = zi * strideZ + yStart;
            for (int xi = 0; xi < 16; xi++) {
                int base = zOff + xi * sizeY;
                for (int dy = 0; dy < 16; dy++) {
                    if (vals[base + dy] > 0.0F) {
                        return 0;
                    }
                }
            }
        }
        return -1;
    }

    @Unique
    private static void chunking$updateUniformHeightmaps(
            Heightmap oceanFloor,
            Heightmap worldSurface,
            long[] oceanDone,
            long[] surfDone,
            int topY,
            BlockState state
    ) {
        boolean allOcean = (oceanDone[0] & oceanDone[1] & oceanDone[2] & oceanDone[3]) == -1L;
        boolean allSurf = (surfDone[0] & surfDone[1] & surfDone[2] & surfDone[3]) == -1L;
        if (allOcean && allSurf) {
            return;
        }
        for (int zi = 0; zi < 16; zi++) {
            int colBase = zi << 4;
            for (int xi = 0; xi < 16; xi++) {
                int col = colBase | xi;
                long bit = 1L << (col & 63);
                int word = col >>> 6;
                if ((oceanDone[word] & bit) == 0L && oceanFloor.update(xi, topY, zi, state)) {
                    oceanDone[word] |= bit;
                }
                if ((surfDone[word] & bit) == 0L && worldSurface.update(xi, topY, zi, state)) {
                    surfDone[word] |= bit;
                }
            }
        }
    }

    @Inject(method = "doFill", at = @At("HEAD"), cancellable = true)
    private void chunking$fastDoFill(NoiseChunk noiseChunk, ChunkAccess chunk, CallbackInfo ci) {
        if (!ModConfig.SIMD_NOISE || SharedConstants.DEBUG_AQUIFERS) {
            return;
        }
        Aquifer aquifer = noiseChunk.aquifer();
        boolean isNoiseAquifer = aquifer instanceof Aquifer.NoiseBasedAquifer;
        NoiseGeneratorSettings genSettings = this.settings.value();
        BlockState defaultBlock = genSettings.defaultBlock();
        Heightmap oceanFloor = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG);
        Heightmap worldSurface = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);
        BlockPos.MutableBlockPos mutPos = CHUNKING$MUT_POS.get();
        DensityVolume vol = noiseChunk.volume();
        int sizeX = vol.sizeX();
        int sizeY = vol.sizeY();
        int sizeZ = vol.sizeZ();
        int minBX = vol.minBlockX();
        int minBY = vol.minBlockY();
        int minBZ = vol.minBlockZ();
        int stepX = vol.stepBlockX();
        int stepY = vol.stepBlockY();
        int stepZ = vol.stepBlockZ();
        int minSecY = chunk.getMinSectionY();
        LevelChunkSection[] sections = chunk.getSections();
        int secCount = sections.length;

        DensitySampler.Bound finalDensity = noiseChunk.cachingSamplers().get(genSettings.noiseRouter().finalDensity());
        Aquifer263Access aqAcc = (aquifer instanceof Aquifer263Access acc) ? acc : null;

        // eval full chunk volume once for 2D cache
        // and sizeY>=48 hits AVX2 Perlin kernels
        ScopedDensityBuffer buf;
        if (isNoiseAquifer && aqAcc != null) {
            DoFillHints.setSignOnlyAboveY(aqAcc.chunking$skipSamplingAboveY());
            try {
                buf = finalDensity.sampleVolume(vol);
            } finally {
                DoFillHints.clear();
            }
        } else {
            buf = finalDensity.sampleVolume(vol);
        }
        try (buf) {
            float[] vals = ((DensityBufferAccessor) buf).chunking$values();

            if (isNoiseAquifer && stepX == 1 && stepY == 1 && stepZ == 1
                    && sizeX == 16 && sizeZ == 16 && (minBY & 15) == 0 && (sizeY & 15) == 0) {
                int numSecSlices = sizeY >> 4;
                int strideZ = 16 * sizeY;
                int skipAboveY = aqAcc != null ? aqAcc.chunking$skipSamplingAboveY() : Integer.MAX_VALUE;
                boolean airAboveSkip = aqAcc != null
                        && skipAboveY < (minBY + sizeY - 1)
                        && aqAcc.chunking$isGlobalFluidAirRange(minBX, skipAboveY + 1, minBY + sizeY - 1, minBZ);
                long[] oceanDone = new long[4];
                long[] surfDone = new long[4];

                for (int slice = numSecSlices - 1; slice >= 0; slice--) {
                    int yStart = slice << 4;
                    int secBaseY = minBY + yStart;
                    int secIdx = (secBaseY >> 4) - minSecY;
                    LevelChunkSection sec = (secIdx >= 0 && secIdx < secCount) ? sections[secIdx] : null;
                    if (sec == null) {
                        continue;
                    }
                    LevelChunkSectionAccess secAcc = (LevelChunkSectionAccess) sec;

                    int secKind = chunking$classifySection(vals, sizeY, yStart);
                    if (secKind == -1 && secBaseY > skipAboveY
                            && aqAcc != null && aqAcc.chunking$isGlobalFluidAirRange(minBX, secBaseY, secBaseY + 15, minBZ)) {
                        continue;
                    }
                    if (secKind == 1) {
                        if (!secAcc.chunking$tryFillUniformSolid(defaultBlock)) {
                            secAcc.chunking$fillUniformSolidCell(0, 0, 0, 16, 16, defaultBlock);
                        }
                        chunking$updateUniformHeightmaps(oceanFloor, worldSurface, oceanDone, surfDone, secBaseY + 15, defaultBlock);
                        continue;
                    }

                    BlockState uniformFluid = aqAcc != null
                            ? aqAcc.chunking$getUniformBoxFluid(minBX, secBaseY, minBZ, 16, 16)
                            : null;
                    if (secKind == -1 && uniformFluid != null) {
                        if (uniformFluid != AIR) {
                            secAcc.chunking$fillUniformSolidCell(0, 0, 0, 16, 16, uniformFluid);
                            chunking$updateUniformHeightmaps(oceanFloor, worldSurface, oceanDone, surfDone, secBaseY + 15, uniformFluid);
                        }
                        continue;
                    }

                    BlockState fastNonSolid = (uniformFluid != null)
                            ? uniformFluid
                            : (airAboveSkip && secBaseY > skipAboveY ? AIR : null);
                    if (fastNonSolid != null && sec.hasOnlyAir()
                            && secAcc.chunking$fillSectionFromDensityF32(
                                    vals, sizeY, yStart, defaultBlock, fastNonSolid,
                                    oceanFloor, worldSurface, oceanDone, surfDone, secBaseY)) {
                        continue;
                    }

                    if (sec.hasOnlyAir()
                            && secAcc.chunking$fillAquiferSectionFromDensityF32(
                                    vals, sizeY, yStart, defaultBlock, WATER, LAVA,
                                    aquifer, airAboveSkip, skipAboveY,
                                    oceanFloor, worldSurface, oceanDone, surfDone,
                                    chunk, mutPos, minBX, secBaseY, minBZ)) {
                        continue;
                    }

                    for (int zi = 0; zi < 16; zi++) {
                        int bz = minBZ + zi;
                        int zOff = zi * strideZ + yStart;
                        int colBase = zi << 4;
                        for (int xi = 0; xi < 16; xi++) {
                            int bx = minBX + xi;
                            int zxOff = zOff + xi * sizeY;
                            int col = colBase | xi;
                            long bit = 1L << (col & 63);
                            int word = col >>> 6;
                            boolean oDone = (oceanDone[word] & bit) != 0L;
                            boolean sDone = (surfDone[word] & bit) != 0L;

                            for (int yi = 15; yi >= 0; yi--) {
                                int by = secBaseY + yi;
                                float d = vals[zxOff + yi];
                                BlockState state;
                                boolean schedFluid = false;
                                if (d > 0.0F) {
                                    state = defaultBlock;
                                } else if (uniformFluid != null) {
                                    if (uniformFluid == AIR) {
                                        continue;
                                    }
                                    state = uniformFluid;
                                } else if (airAboveSkip && by > skipAboveY) {
                                    continue;
                                } else {
                                    state = aquifer.computeSubstance(bx, by, bz, d);
                                    if (state == null) {
                                        state = defaultBlock;
                                    } else if (state == AIR) {
                                        continue;
                                    } else {
                                        schedFluid = aquifer.shouldScheduleFluidUpdate();
                                    }
                                }

                                secAcc.chunking$setBlockStateUnchecked(xi, yi, zi, state);
                                if (!oDone && oceanFloor.update(xi, by, zi, state)) {
                                    oDone = true;
                                    oceanDone[word] |= bit;
                                }
                                if (!sDone && worldSurface.update(xi, by, zi, state)) {
                                    sDone = true;
                                    surfDone[word] |= bit;
                                }
                                if (schedFluid && !state.getFluidState().isEmpty()) {
                                    chunk.markPosForPostProcessing(mutPos.set(bx, by, bz));
                                }
                            }
                        }
                    }
                }
                ci.cancel();
                return;
            }

            // Generic fallback for non-standard volume steps or custom Aquifer implementations
            int strideZ = sizeX * sizeY;
            LevelChunkSection cachedSec = null;
            LevelChunkSectionAccess cachedAcc = null;
            int cachedSecIdx = Integer.MIN_VALUE;

            for (int zi = 0; zi < sizeZ; zi++) {
                int bz = minBZ + zi * stepZ;
                int lz = bz & 15;
                int zOff = zi * strideZ;
                for (int xi = 0; xi < sizeX; xi++) {
                    int bx = minBX + xi * stepX;
                    int lx = bx & 15;
                    int zxOff = zOff + xi * sizeY;
                    for (int yi = sizeY - 1; yi >= 0; yi--) {
                        int by = minBY + yi * stepY;
                        float d = vals[zxOff + yi];
                        BlockState state;
                        boolean schedFluid = false;
                        if (isNoiseAquifer && d > 0.0F) {
                            state = defaultBlock;
                        } else {
                            state = aquifer.computeSubstance(bx, by, bz, d);
                            if (state == null) {
                                state = defaultBlock;
                            } else if (state == AIR) {
                                continue;
                            } else {
                                schedFluid = aquifer.shouldScheduleFluidUpdate();
                            }
                        }

                        int secIdx = (by >> 4) - minSecY;
                        if (secIdx != cachedSecIdx) {
                            cachedSecIdx = secIdx;
                            cachedSec = (secIdx >= 0 && secIdx < secCount) ? sections[secIdx] : null;
                            cachedAcc = cachedSec != null ? (LevelChunkSectionAccess) cachedSec : null;
                        }
                        if (cachedAcc == null) {
                            continue;
                        }

                        cachedAcc.chunking$setBlockStateUnchecked(lx, by & 15, lz, state);
                        oceanFloor.update(lx, by, lz, state);
                        worldSurface.update(lx, by, lz, state);
                        if (schedFluid && !state.getFluidState().isEmpty()) {
                            chunk.markPosForPostProcessing(mutPos.set(bx, by, bz));
                        }
                    }
                }
            }
        }
        ci.cancel();
    }
}
