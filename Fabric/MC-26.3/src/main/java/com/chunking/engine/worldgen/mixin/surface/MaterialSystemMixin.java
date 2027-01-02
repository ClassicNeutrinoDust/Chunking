package com.chunking.engine.worldgen.mixin.surface;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.chunk.access.LevelChunkSectionAccess;
import com.chunking.engine.chunk.access.PalettedContainerAccess;
import com.chunking.engine.chunk.access.PalettedDataAccess;
import com.chunking.engine.worldgen.biome.BiomeManagerAccess;
import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import com.chunking.engine.worldgen.mixin.accessor.random.XoroshiroPositionalAccessor;
import com.chunking.engine.worldgen.mixin.accessor.surface.MaterialRuleContextAccessor;
import com.chunking.engine.worldgen.noise.NoiseStackAccess;
import com.chunking.engine.worldgen.random.XoroshiroAccess;
import com.chunking.engine.worldgen.surface.FastMaterialRules;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.util.BitStorage;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.BlockColumn;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.MaterialSystem;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.material.rule.OreVeinRule;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import net.minecraft.world.level.levelgen.synth.Noise;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

// column-buffered buildSurface with hoisted bit extraction
// fast fluid/stone checks + zero-alloc getSurfaceDepth
@Mixin(MaterialSystem.class)
public abstract class MaterialSystemMixin {
    @Shadow
    @Final
    private BlockState defaultBlock;

    @Shadow
    @Final
    private PositionalRandomFactory noiseRandom;

    @Shadow
    @Final
    private Noise surfaceNoise;

    @Shadow
    private void erodedBadlandsExtension(BlockColumn column, int x, int z, int height, LevelHeightAccessor level) {
        throw new AssertionError();
    }

    @Shadow
    private void frozenOceanExtension(
            int minSurfaceLevel,
            Biome biome,
            BlockColumn column,
            BlockPos.MutableBlockPos pos,
            int x,
            int z,
            int height
    ) {
        throw new AssertionError();
    }

    @Shadow
    private static int getSurfaceGradientX(ChunkAccess chunk, int lx, int lz) {
        throw new AssertionError();
    }

    @Shadow
    private static int getSurfaceGradientZ(ChunkAccess chunk, int lx, int lz) {
        throw new AssertionError();
    }

    @Unique
    private static final BlockState CHUNKING$AIR = Blocks.AIR.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$CAVE_AIR = Blocks.CAVE_AIR.defaultBlockState();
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
    private static final BlockState CHUNKING$SAND = Blocks.SAND.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$NETHERRACK = Blocks.NETHERRACK.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$END_STONE = Blocks.END_STONE.defaultBlockState();

    @Unique
    private static final Set<BlockState> CHUNKING$FAST_OPAQUE_SURFACES = chunking$buildFastOpaqueSet();

    @Unique
    private static Set<BlockState> chunking$buildFastOpaqueSet() {
        Set<BlockState> set = Collections.newSetFromMap(new IdentityHashMap<>(32));
        set.add(CHUNKING$STONE);
        set.add(CHUNKING$DEEPSLATE);
        set.add(CHUNKING$DIRT);
        set.add(CHUNKING$GRASS_BLOCK);
        set.add(CHUNKING$SAND);
        set.add(Blocks.RED_SAND.defaultBlockState());
        set.add(Blocks.SANDSTONE.defaultBlockState());
        set.add(Blocks.RED_SANDSTONE.defaultBlockState());
        set.add(Blocks.GRAVEL.defaultBlockState());
        set.add(Blocks.BEDROCK.defaultBlockState());
        set.add(Blocks.TERRACOTTA.defaultBlockState());
        set.add(CHUNKING$NETHERRACK);
        set.add(Blocks.TUFF.defaultBlockState());
        set.add(Blocks.GRANITE.defaultBlockState());
        set.add(Blocks.DIORITE.defaultBlockState());
        set.add(Blocks.ANDESITE.defaultBlockState());
        set.add(Blocks.SNOW_BLOCK.defaultBlockState());
        set.add(Blocks.PACKED_ICE.defaultBlockState());
        set.add(Blocks.CLAY.defaultBlockState());
        set.add(Blocks.MUD.defaultBlockState());
        set.add(Blocks.CALCITE.defaultBlockState());
        set.add(Blocks.BASALT.defaultBlockState());
        set.add(Blocks.BLACKSTONE.defaultBlockState());
        set.add(CHUNKING$END_STONE);
        set.add(Blocks.PODZOL.defaultBlockState());
        set.add(Blocks.COARSE_DIRT.defaultBlockState());
        set.add(Blocks.MYCELIUM.defaultBlockState());
        set.add(Blocks.SOUL_SAND.defaultBlockState());
        set.add(Blocks.SOUL_SOIL.defaultBlockState());
        return set;
    }

    // no inline init on @Unique fields (Mixin 0.8.7)
    @Unique
    private boolean chunking$stoneDefaultBlock;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void chunking$initDefaultBlock(CallbackInfo ci) {
        BlockState def = this.defaultBlock;
        this.chunking$stoneDefaultBlock = def != null && !def.isAir() && def.getFluidState().isEmpty();
    }

    @Unique
    private static final class SurfaceNoiseCache {
        Object owner;
        int chunkX;
        int chunkZ;
        boolean active;
        final double[] primaryVals = new double[256];
        final long[] computedMask = new long[4];

        void begin(Object owner, int chunkX, int chunkZ) {
            this.owner = owner;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.computedMask[0] = 0L;
            this.computedMask[1] = 0L;
            this.computedMask[2] = 0L;
            this.computedMask[3] = 0L;
            this.active = true;
        }

        void end() {
            this.active = false;
            this.owner = null;
        }

        double getOrCompute(Object owner, Noise noise, int x, int z) {
            if (this.active && this.owner == owner && (x >> 4) == this.chunkX && (z >> 4) == this.chunkZ) {
                int idx = ((z & 15) << 4) | (x & 15);
                int word = idx >>> 6;
                long bit = 1L << (idx & 63);
                if ((this.computedMask[word] & bit) != 0L) {
                    return this.primaryVals[idx];
                }
                double val = noise.get(x, 0.0D, z);
                this.primaryVals[idx] = val;
                this.computedMask[word] |= bit;
                return val;
            }
            return noise.get(x, 0.0D, z);
        }
    }

    @Unique
    private static final class FastBiomeLookup implements Function<BlockPos, Holder<Biome>> {
        BiomeManager manager;
        Holder<Biome> soleBiome;
        int lastX;
        int lastY;
        int lastZ;
        Holder<Biome> lastBiome;

        void reset(BiomeManager manager, Holder<Biome> soleBiome) {
            this.manager = manager;
            this.soleBiome = soleBiome;
            this.lastY = Integer.MIN_VALUE;
            this.lastBiome = null;
        }

        void clear() {
            this.manager = null;
            this.soleBiome = null;
            this.lastBiome = null;
        }

        @Override
        public Holder<Biome> apply(BlockPos pos) {
            Holder<Biome> sole = this.soleBiome;
            if (sole != null) {
                return sole;
            }
            int x = pos.getX();
            int y = pos.getY();
            int z = pos.getZ();
            Holder<Biome> cached = this.lastBiome;
            if (cached != null && x == this.lastX && y == this.lastY && z == this.lastZ) {
                return cached;
            }
            Holder<Biome> resolved = this.manager.getBiome(pos);
            this.lastX = x;
            this.lastY = y;
            this.lastZ = z;
            this.lastBiome = resolved;
            return resolved;
        }
    }

    @Unique
    private static final class ReusableBlockColumn implements BlockColumn {
        ChunkAccess protoChunk;
        BlockPos.MutableBlockPos columnPos;
        int genMinY;
        int genMaxY;

        void reset(ChunkAccess protoChunk, BlockPos.MutableBlockPos columnPos, int genMinY, int genMaxY) {
            this.protoChunk = protoChunk;
            this.columnPos = columnPos;
            this.genMinY = genMinY;
            this.genMaxY = genMaxY;
        }

        void clear() {
            this.protoChunk = null;
            this.columnPos = null;
        }

        @Override
        public BlockState getBlock(int y) {
            return this.protoChunk.getBlockState(this.columnPos.setY(y));
        }

        @Override
        public void setBlock(int y, BlockState state) {
            if (y >= this.genMinY && y <= this.genMaxY) {
                this.protoChunk.setBlockState(this.columnPos.setY(y), state);
                if (!chunking$isFastFluidEmpty(state)) {
                    this.protoChunk.markPosForPostProcessing(this.columnPos);
                }
            }
        }
    }

    @Unique
    private static final class SurfaceScratch {
        BlockState[] colBuf = new BlockState[384];
        final DensityBuffer surfNoiseBuf = DensityBuffer.createUnpooled(256);
        DensityBuffer prelimBuf;
        final XoroshiroRandomSource depthRng = new XoroshiroRandomSource(0L, 0L);
        final SurfaceNoiseCache noiseCache = new SurfaceNoiseCache();
        final FastBiomeLookup biomeLookup = new FastBiomeLookup();
        final BlockPos.MutableBlockPos columnPos = new BlockPos.MutableBlockPos();
        final BlockPos.MutableBlockPos biomePos = new BlockPos.MutableBlockPos();
        final ReusableBlockColumn fallbackColumn = new ReusableBlockColumn();
        byte[] secMode = new byte[32]; // 0=air, 1=uniform, 2=fastRaw, 3=fallback
        BlockState[] secUniform = new BlockState[32];
        long[][] secRaw = new long[32][];
        int[] secBits = new int[32];
        int[] secPalSize = new int[32];
        Palette<?>[] secPal = new Palette<?>[32];
        BlockState[][] secPalLut = new BlockState[32][];
        int[] secStoneMask = new int[32];
        boolean[] secAllSolid = new boolean[32];
        boolean[] secSkip = new boolean[32];
        int[] secActiveMinY = new int[32];
        int[] secActiveMaxY = new int[32];
        FastMaterialRules.SectionSpec[] underSpecs = new FastMaterialRules.SectionSpec[32];
        boolean[] anyBelowNeedsStoneDepth = new boolean[32];

        DensityBuffer ensurePrelimBuf(int size) {
            DensityBuffer buf = this.prelimBuf;
            if (buf == null || buf.size() != size) {
                buf = DensityBuffer.createUnpooled(size);
                this.prelimBuf = buf;
            }
            return buf;
        }

        BlockState[] ensureCol(int height) {
            if (this.colBuf.length < height) {
                this.colBuf = new BlockState[height];
            }
            return this.colBuf;
        }

        void ensureSections(int count) {
            if (this.secMode.length < count) {
                this.secMode = new byte[count];
                this.secUniform = new BlockState[count];
                this.secRaw = new long[count][];
                this.secBits = new int[count];
                this.secPalSize = new int[count];
                this.secPal = new Palette<?>[count];
                this.secPalLut = new BlockState[count][];
                this.secStoneMask = new int[count];
                this.secAllSolid = new boolean[count];
                this.secSkip = new boolean[count];
                this.secActiveMinY = new int[count];
                this.secActiveMaxY = new int[count];
                this.underSpecs = new FastMaterialRules.SectionSpec[count];
                this.anyBelowNeedsStoneDepth = new boolean[count];
            }
        }

        void clearSectionSpecs(int count) {
            Arrays.fill(this.underSpecs, 0, count, null);
        }
    }

    @Unique
    private static final ThreadLocal<SurfaceScratch> CHUNKING$SCRATCH = ThreadLocal.withInitial(SurfaceScratch::new);

    @Unique
    private static boolean chunking$isFastOpaqueSurface(BlockState s) {
        if (s == CHUNKING$STONE || s == CHUNKING$DEEPSLATE || s == CHUNKING$DIRT
                || s == CHUNKING$GRASS_BLOCK || s == CHUNKING$SAND
                || s == CHUNKING$NETHERRACK || s == CHUNKING$END_STONE) {
            return true;
        }
        return CHUNKING$FAST_OPAQUE_SURFACES.contains(s);
    }

    @Unique
    private static boolean chunking$isFastAir(BlockState s) {
        if (s == CHUNKING$AIR || s == CHUNKING$CAVE_AIR) return true;
        if (s == CHUNKING$STONE || s == CHUNKING$DEEPSLATE || s == CHUNKING$WATER || s == CHUNKING$LAVA
                || s == CHUNKING$NETHERRACK || s == CHUNKING$END_STONE) return false;
        return s.isAir();
    }

    @Unique
    private static boolean chunking$isFastFluidEmpty(BlockState s) {
        if (s == CHUNKING$STONE || s == CHUNKING$DEEPSLATE || s == CHUNKING$AIR || s == CHUNKING$CAVE_AIR
                || s == CHUNKING$NETHERRACK || s == CHUNKING$END_STONE) return true;
        if (s == CHUNKING$WATER || s == CHUNKING$LAVA) return false;
        return s.getFluidState().isEmpty();
    }

    /**
     * @author Chunking
     * @reason Pointer-equality fast path for cached defaultBlock and common stone/air/fluid states before virtual FluidState.isEmpty().
     */
    @Overwrite
    private boolean isStone(BlockState state) {
        if (state == this.defaultBlock) {
            return this.chunking$stoneDefaultBlock;
        }
        if (ModConfig.FAST_SURFACE_RULES) {
            if (state == CHUNKING$STONE || state == CHUNKING$DEEPSLATE
                    || state == CHUNKING$NETHERRACK || state == CHUNKING$END_STONE) {
                return true;
            }
            if (state == CHUNKING$AIR || state == CHUNKING$CAVE_AIR
                    || state == CHUNKING$WATER || state == CHUNKING$LAVA) {
                return false;
            }
        }
        return !state.isAir() && state.getFluidState().isEmpty();
    }

    /**
     * @author Chunking
     * @reason Reuse thread-local 256-column SurfaceNoiseCache and XoroshiroRandomSource in getSurfaceDepth.
     */
    @Overwrite
    protected int getSurfaceDepth(int x, int z) {
        double d;
        double rand;
        if (ModConfig.FAST_SURFACE_RULES) {
            SurfaceScratch scratch = CHUNKING$SCRATCH.get();
            d = scratch.noiseCache.getOrCompute(this, this.surfaceNoise, x, z);
            if (this.noiseRandom instanceof XoroshiroPositionalAccessor xoro) {
                XoroshiroRandomSource rng = scratch.depthRng;
                long lo = Mth.getSeed(x, 0, z) ^ xoro.chunking$getSeedLo();
                long hi = xoro.chunking$getSeedHi();
                ((XoroshiroAccess) rng).chunking$reset128(lo, hi);
                rand = rng.nextDouble();
            } else {
                rand = this.noiseRandom.at(x, 0, z).nextDouble();
            }
        } else {
            d = this.surfaceNoise.get(x, 0.0D, z);
            rand = this.noiseRandom.at(x, 0, z).nextDouble();
        }
        return (int) (d * 2.75D + 3.0D + rand * 0.25D);
    }

    @Unique
    @SuppressWarnings("unchecked")
    private static void chunking$prepareSections(
            SurfaceScratch scratch,
            LevelChunkSection[] sections,
            int maxFilledSec
    ) {
        byte[] secMode = scratch.secMode;
        BlockState[] secUniform = scratch.secUniform;
        long[][] secRaw = scratch.secRaw;
        int[] secBits = scratch.secBits;
        int[] secPalSize = scratch.secPalSize;
        Palette<?>[] secPal = scratch.secPal;
        BlockState[][] secPalLut = scratch.secPalLut;
        for (int sIdx = 0; sIdx <= maxFilledSec; sIdx++) {
            LevelChunkSection sec = sections[sIdx];
            if (sec.hasOnlyAir()) {
                secMode[sIdx] = 0;
                continue;
            }
            PalettedContainer<BlockState> states = sec.getStates();
            PalettedContainerAccess<BlockState> pca = (PalettedContainerAccess<BlockState>) (Object) states;
            BlockState uniform = pca.chunking$getSingleUniformValue();
            if (uniform != null) {
                secMode[sIdx] = 1;
                secUniform[sIdx] = uniform;
                continue;
            }
            PalettedDataAccess<BlockState> dataAcc = pca.chunking$dataAccess();
            if (dataAcc != null) {
                BitStorage bs = dataAcc.chunking$storage();
                Palette<BlockState> pal = dataAcc.chunking$palette();
                int palSize = pal.getSize();
                if (bs instanceof SimpleBitStorage sbs && palSize > 0 && palSize <= 256) {
                    int bits = sbs.getBits();
                    if (bits >= 1 && bits <= 8) {
                        BlockState[] lut = secPalLut[sIdx];
                        if (lut == null || lut.length < palSize) {
                            lut = new BlockState[Math.max(64, palSize)];
                            secPalLut[sIdx] = lut;
                        }
                        for (int i = 0; i < palSize; i++) {
                            lut[i] = pal.valueFor(i);
                        }
                        secMode[sIdx] = 2;
                        secRaw[sIdx] = sbs.getRaw();
                        secBits[sIdx] = bits;
                        secPalSize[sIdx] = palSize;
                        secPal[sIdx] = pal;
                        if (bits == 4) {
                            int mask = 0;
                            boolean allSolid = true;
                            for (int i = 0; i < palSize; i++) {
                                BlockState st = lut[i];
                                if (!st.isAir() && st.getFluidState().isEmpty()) {
                                    mask |= (1 << i);
                                } else {
                                    allSolid = false;
                                }
                            }
                            scratch.secStoneMask[sIdx] = mask;
                            scratch.secAllSolid[sIdx] = allSolid;
                        } else {
                            scratch.secStoneMask[sIdx] = 0;
                            scratch.secAllSolid[sIdx] = false;
                        }
                        continue;
                    }
                }
            }
            secMode[sIdx] = 3;
        }
    }

    @Unique
    @SuppressWarnings("unchecked")
    private static void chunking$refreshPreparedSection(
            SurfaceScratch scratch,
            LevelChunkSection sec,
            int sIdx
    ) {
        if (sec.hasOnlyAir()) {
            scratch.secMode[sIdx] = 0;
            return;
        }
        PalettedContainer<BlockState> states = sec.getStates();
        PalettedContainerAccess<BlockState> pca = (PalettedContainerAccess<BlockState>) (Object) states;
        BlockState uniform = pca.chunking$getSingleUniformValue();
        if (uniform != null) {
            scratch.secMode[sIdx] = 1;
            scratch.secUniform[sIdx] = uniform;
            return;
        }
        PalettedDataAccess<BlockState> dataAcc = pca.chunking$dataAccess();
        if (dataAcc != null) {
            BitStorage bs = dataAcc.chunking$storage();
            Palette<BlockState> pal = dataAcc.chunking$palette();
            int palSize = pal.getSize();
            if (bs instanceof SimpleBitStorage sbs && palSize > 0 && palSize <= 256) {
                int bits = sbs.getBits();
                if (bits >= 1 && bits <= 8) {
                    BlockState[] lut = scratch.secPalLut[sIdx];
                    if (lut == null || lut.length < palSize) {
                        lut = new BlockState[Math.max(64, palSize)];
                        scratch.secPalLut[sIdx] = lut;
                    }
                    for (int i = 0; i < palSize; i++) {
                        lut[i] = pal.valueFor(i);
                    }
                    scratch.secMode[sIdx] = 2;
                    scratch.secRaw[sIdx] = sbs.getRaw();
                    scratch.secBits[sIdx] = bits;
                    scratch.secPalSize[sIdx] = palSize;
                    scratch.secPal[sIdx] = pal;
                    if (bits == 4) {
                        int mask = 0;
                        boolean allSolid = true;
                        for (int i = 0; i < palSize; i++) {
                            BlockState st = lut[i];
                            if (!st.isAir() && st.getFluidState().isEmpty()) {
                                mask |= (1 << i);
                            } else {
                                allSolid = false;
                            }
                        }
                        scratch.secStoneMask[sIdx] = mask;
                        scratch.secAllSolid[sIdx] = allSolid;
                    } else {
                        scratch.secStoneMask[sIdx] = 0;
                        scratch.secAllSolid[sIdx] = false;
                    }
                    return;
                }
            }
        }
        scratch.secMode[sIdx] = 3;
    }

    @Unique
    @SuppressWarnings("unchecked")
    private static void chunking$extractSectionColumnRaw(
            BlockState[] colBuf,
            int secBaseIdx,
            int minLy,
            int maxLy,
            int colXZ,
            long[] raw,
            int bits,
            int palSize,
            BlockState[] lut,
            Palette<?> rawPal
    ) {
        Palette<BlockState> pal = (Palette<BlockState>) rawPal;
        switch (bits) {
            case 4 -> {
                int longBase = colXZ >>> 4;
                int shift = (colXZ & 15) << 2;
                for (int ly = minLy; ly <= maxLy; ly++) {
                    int id = (int) ((raw[longBase + (ly << 4)] >>> shift) & 15L);
                    colBuf[secBaseIdx + ly] = (id < palSize) ? lut[id] : pal.valueFor(id);
                }
            }
            case 5 -> {
                for (int ly = minLy; ly <= maxLy; ly++) {
                    int idx = (ly << 8) | colXZ;
                    int cell = (idx * 5462) >>> 16;
                    int off = (idx - cell * 12) * 5;
                    int id = (int) ((raw[cell] >>> off) & 31L);
                    colBuf[secBaseIdx + ly] = (id < palSize) ? lut[id] : pal.valueFor(id);
                }
            }
            case 6 -> {
                for (int ly = minLy; ly <= maxLy; ly++) {
                    int idx = (ly << 8) | colXZ;
                    int cell = (idx * 6554) >>> 16;
                    int off = (idx - cell * 10) * 6;
                    int id = (int) ((raw[cell] >>> off) & 63L);
                    colBuf[secBaseIdx + ly] = (id < palSize) ? lut[id] : pal.valueFor(id);
                }
            }
            case 7 -> {
                for (int ly = minLy; ly <= maxLy; ly++) {
                    int idx = (ly << 8) | colXZ;
                    int cell = (idx * 7282) >>> 16;
                    int off = (idx - cell * 9) * 7;
                    int id = (int) ((raw[cell] >>> off) & 127L);
                    colBuf[secBaseIdx + ly] = (id < palSize) ? lut[id] : pal.valueFor(id);
                }
            }
            case 8 -> {
                int longBase = colXZ >>> 3;
                int shift = (colXZ & 7) << 3;
                for (int ly = minLy; ly <= maxLy; ly++) {
                    int id = (int) ((raw[longBase + (ly << 5)] >>> shift) & 255L);
                    colBuf[secBaseIdx + ly] = (id < palSize) ? lut[id] : pal.valueFor(id);
                }
            }
            default -> {
                int valuesPerLong = 64 / bits;
                long mask = (1L << bits) - 1L;
                for (int ly = minLy; ly <= maxLy; ly++) {
                    int idx = (ly << 8) | colXZ;
                    int cell = idx / valuesPerLong;
                    int off = (idx - cell * valuesPerLong) * bits;
                    int id = (int) ((raw[cell] >>> off) & mask);
                    colBuf[secBaseIdx + ly] = (id < palSize) ? lut[id] : pal.valueFor(id);
                }
            }
        }
    }

    @Unique
    private static void chunking$extractColumn(
            SurfaceScratch scratch,
            LevelChunkSection[] sections,
            int secCount,
            int maxFilledSec,
            int minSecY,
            int chunkMinY,
            int fillTopY,
            int lx,
            int lz,
            boolean checkBadlands,
            boolean[] secSkip,
            int[] secActiveMinY,
            int[] secActiveMaxY,
            boolean[] anyBelowNeedsStoneDepth,
            BlockState[] colBuf
    ) {
        if (fillTopY < chunkMinY) {
            return;
        }
        int maxSecIdx = Math.min((fillTopY >> 4) - minSecY, secCount - 1);
        int colXZ = (lz << 4) | lx;
        byte[] secMode = scratch.secMode;
        BlockState[] secUniform = scratch.secUniform;
        long[][] secRaw = scratch.secRaw;
        int[] secBits = scratch.secBits;
        int[] secPalSize = scratch.secPalSize;
        Palette<?>[] secPal = scratch.secPal;
        BlockState[][] secPalLut = scratch.secPalLut;
        for (int sIdx = 0; sIdx <= maxSecIdx; sIdx++) {
            if (!checkBadlands && secSkip != null && sIdx < secSkip.length && secSkip[sIdx]) {
                continue;
            }
            int secBaseIdx = sIdx << 4;
            int secBaseY = chunkMinY + secBaseIdx;
            int minLy = 0;
            int maxLy = (sIdx == maxSecIdx) ? Math.min(fillTopY - secBaseY, 15) : 15;
            if (!checkBadlands && secActiveMinY != null && sIdx < secActiveMinY.length
                    && !anyBelowNeedsStoneDepth[sIdx]) {
                int actMinLy = secActiveMinY[sIdx] - secBaseY;
                int actMaxLy = secActiveMaxY[sIdx] - secBaseY;
                if (actMinLy > minLy) minLy = actMinLy;
                if (actMaxLy < maxLy) maxLy = actMaxLy;
                if (minLy > maxLy) {
                    continue;
                }
            }
            if (!checkBadlands && sIdx <= maxFilledSec) {
                byte mode = secMode[sIdx];
                if (mode == 0) {
                    Arrays.fill(colBuf, secBaseIdx + minLy, secBaseIdx + maxLy + 1, CHUNKING$AIR);
                    continue;
                }
                if (mode == 1) {
                    Arrays.fill(colBuf, secBaseIdx + minLy, secBaseIdx + maxLy + 1, secUniform[sIdx]);
                    continue;
                }
                if (mode == 2) {
                    chunking$extractSectionColumnRaw(
                            colBuf, secBaseIdx, minLy, maxLy, colXZ,
                            secRaw[sIdx], secBits[sIdx], secPalSize[sIdx], secPalLut[sIdx], secPal[sIdx]
                    );
                    continue;
                }
            }
            LevelChunkSection sec = sections[sIdx];
            if (sec.hasOnlyAir()) {
                Arrays.fill(colBuf, secBaseIdx + minLy, secBaseIdx + maxLy + 1, CHUNKING$AIR);
                continue;
            }
            PalettedContainer<BlockState> states = sec.getStates();
            for (int ly = minLy; ly <= maxLy; ly++) {
                colBuf[secBaseIdx + ly] = states.get(lx, ly, lz);
            }
        }
    }

    @Unique
    private static int chunking$findStoneDepthBelowY(
            BlockState[] colBuf,
            int y,
            int chunkMinY,
            BlockState defBlock,
            boolean defIsStone,
            LevelChunkSection[] sections,
            int minSecY,
            int lx,
            int lz,
            boolean[] secSkip,
            int[] secActiveMinY,
            int[] secActiveMaxY,
            SurfaceScratch scratch
    ) {
        byte[] secMode = scratch != null ? scratch.secMode : null;
        BlockState[] secUniform = scratch != null ? scratch.secUniform : null;
        long[][] secRaw = scratch != null ? scratch.secRaw : null;
        int[] secBits = scratch != null ? scratch.secBits : null;
        int[] secPalSize = scratch != null ? scratch.secPalSize : null;
        int[] secStoneMask = scratch != null ? scratch.secStoneMask : null;
        boolean[] secAllSolid = scratch != null ? scratch.secAllSolid : null;
        for (int y2 = y - 1; y2 >= chunkMinY - 1; y2--) {
            if (y2 < chunkMinY) {
                return y2 + 1;
            }
            BlockState s2;
            if (secSkip != null) {
                int s = (y2 >> 4) - minSecY;
                boolean outOfBand = (s >= 0 && s < secSkip.length)
                        && (secSkip[s] || (secActiveMinY != null && (y2 < secActiveMinY[s] || y2 > secActiveMaxY[s])));
                if (outOfBand) {
                    byte mode = secMode[s];
                    if (mode == 0) {
                        return y2 + 1;
                    }
                    if (mode == 1) {
                        s2 = secUniform[s];
                        boolean isSt;
                        if (s2 == defBlock) {
                            isSt = defIsStone;
                        } else if (s2 == CHUNKING$STONE || s2 == CHUNKING$DEEPSLATE
                                || s2 == CHUNKING$NETHERRACK || s2 == CHUNKING$END_STONE) {
                            isSt = true;
                        } else if (s2 == CHUNKING$AIR || s2 == CHUNKING$CAVE_AIR
                                || s2 == CHUNKING$WATER || s2 == CHUNKING$LAVA) {
                            isSt = false;
                        } else {
                            isSt = !s2.isAir() && s2.getFluidState().isEmpty();
                        }
                        if (!isSt) {
                            return y2 + 1;
                        }
                        // Jump to bottom of this uniform stone section
                        y2 = chunkMinY + (s << 4);
                        continue;
                    }
                    if (mode == 2 && secBits[s] == 4) {
                        if (secAllSolid[s]) {
                            y2 = chunkMinY + (s << 4);
                            continue;
                        }
                        int id = (int) ((secRaw[s][((y2 & 15) << 4) | lz] >>> (lx << 2)) & 15L);
                        if (id < secPalSize[s]) {
                            if (((secStoneMask[s] >>> id) & 1) == 0) {
                                return y2 + 1;
                            }
                            continue;
                        }
                    }
                    s2 = sections[s].getStates().get(lx, y2 & 15, lz);
                } else {
                    s2 = colBuf[y2 - chunkMinY];
                }
            } else {
                s2 = colBuf[y2 - chunkMinY];
            }
            boolean isSt;
            if (s2 == defBlock) {
                isSt = defIsStone;
            } else if (s2 == CHUNKING$STONE || s2 == CHUNKING$DEEPSLATE
                    || s2 == CHUNKING$NETHERRACK || s2 == CHUNKING$END_STONE) {
                isSt = true;
            } else if (s2 == CHUNKING$AIR || s2 == CHUNKING$CAVE_AIR
                    || s2 == CHUNKING$WATER || s2 == CHUNKING$LAVA) {
                isSt = false;
            } else {
                isSt = !s2.isAir() && s2.getFluidState().isEmpty();
            }
            if (!isSt) {
                return y2 + 1;
            }
        }
        return DimensionType.WAY_BELOW_MIN_Y;
    }

    @Unique
    private static void chunking$writeSurfaceBlock(
            ChunkAccess protoChunk,
            LevelChunkSection[] sections,
            int minSecY,
            int secCount,
            int lx,
            int y,
            int lz,
            BlockPos.MutableBlockPos columnPos,
            BlockState curState,
            BlockState newState
    ) {
        int secIdx = (y >> 4) - minSecY;
        if (secIdx >= 0 && secIdx < secCount) {
            boolean fastOk = chunking$isFastOpaqueSurface(curState) && chunking$isFastOpaqueSurface(newState);
            if (!fastOk) {
                fastOk = !chunking$isFastAir(curState) && !chunking$isFastAir(newState)
                        && chunking$isFastFluidEmpty(curState) && chunking$isFastFluidEmpty(newState)
                        && Heightmap.Types.MOTION_BLOCKING.isOpaque().test(curState)
                        && Heightmap.Types.MOTION_BLOCKING.isOpaque().test(newState)
                        && !(curState.getBlock() instanceof LeavesBlock)
                        && !(newState.getBlock() instanceof LeavesBlock)
                        && !newState.hasBlockEntity();
            }
            if (fastOk) {
                ((LevelChunkSectionAccess) sections[secIdx])
                        .chunking$setBlockStateUnchecked(lx, y & 15, lz, newState);
                return;
            }
        }
        protoChunk.setBlockState(columnPos.setY(y), newState);
        if (!chunking$isFastFluidEmpty(newState)) {
            protoChunk.markPosForPostProcessing(columnPos);
        }
    }

    @Unique
    @SuppressWarnings("unchecked")
    private static void chunking$replaceStoneSection(LevelChunkSection sec, BlockState target, BlockState defBlock) {
        if (sec.hasOnlyAir()) {
            return;
        }
        PalettedContainer<BlockState> states = sec.getStates();
        if (!target.isAir() && !target.isRandomlyTicking() && target.getFluidState().isEmpty()
                && (Object) states instanceof PalettedContainerAccess<?> rawAcc) {
            PalettedContainerAccess<BlockState> pca = (PalettedContainerAccess<BlockState>) rawAcc;
            PalettedDataAccess<BlockState> da = pca.chunking$dataAccess();
            if (da != null && da.chunking$storage() instanceof SimpleBitStorage sbs && sbs.getBits() == 4) {
                long[] raw = sbs.getRaw();
                Palette<BlockState> pal = da.chunking$palette();
                if (raw != null && raw.length == 256) {
                    int palSize = pal.getSize();
                    int defId = -1;
                    int stoneId = -1;
                    int deepId = -1;
                    for (int i = 0; i < palSize; i++) {
                        BlockState st = pal.valueFor(i);
                        if (st == defBlock) defId = i;
                        if (st == CHUNKING$STONE) stoneId = i;
                        if (st == CHUNKING$DEEPSLATE) deepId = i;
                    }
                    if (defId < 0 && stoneId < 0 && deepId < 0) {
                        return;
                    }
                    int targetId = pal.idFor(target, (net.minecraft.world.level.chunk.PaletteResize<BlockState>) (Object) states);
                    PalettedDataAccess<BlockState> daAfter = pca.chunking$dataAccess();
                    if (daAfter != null && daAfter.chunking$storage() instanceof SimpleBitStorage sbs2
                            && sbs2.getBits() == 4 && sbs2.getRaw() != null && sbs2.getRaw().length == 256) {
                        long[] raw2 = sbs2.getRaw();
                        Palette<BlockState> pal2 = daAfter.chunking$palette();
                        if (daAfter != da) {
                            int ps2 = pal2.getSize();
                            defId = -1; stoneId = -1; deepId = -1; targetId = -1;
                            for (int i = 0; i < ps2; i++) {
                                BlockState st = pal2.valueFor(i);
                                if (st == defBlock) defId = i;
                                if (st == CHUNKING$STONE) stoneId = i;
                                if (st == CHUNKING$DEEPSLATE) deepId = i;
                                if (st == target) targetId = i;
                            }
                        }
                        if (targetId >= 0) {
                            long tNib = targetId;
                            long allTargetWord = tNib * 0x1111111111111111L;
                            boolean allTarget = true;
                            for (int w = 0; w < 256; w++) {
                                long word = raw2[w];
                                long out = word;
                                for (int s = 0; s < 64; s += 4) {
                                    int id = (int) ((word >>> s) & 0xFL);
                                    if (id != targetId && (id == defId || id == stoneId || id == deepId)) {
                                        out = (out & ~(0xFL << s)) | (tNib << s);
                                    }
                                }
                                if (out != word) {
                                    raw2[w] = out;
                                }
                                if (out != allTargetWord) {
                                    allTarget = false;
                                }
                            }
                            if (allTarget) {
                                ((LevelChunkSectionAccess) sec).chunking$tryFillUniformSolid(target);
                            }
                            return;
                        }
                    }
                }
            }
        }
        LevelChunkSectionAccess secAcc = (LevelChunkSectionAccess) sec;
        for (int ly = 0; ly < 16; ly++) {
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    BlockState cur = states.get(lx, ly, lz);
                    if (cur == defBlock || cur == CHUNKING$STONE || cur == CHUNKING$DEEPSLATE) {
                        if (cur != target) {
                            secAcc.chunking$setBlockStateUnchecked(lx, ly, lz, target);
                        }
                    }
                }
            }
        }
    }

    @Unique
    @SuppressWarnings("unchecked")
    private static void chunking$replaceStoneSectionRange(
            LevelChunkSection sec,
            int lyStart,
            int lyEnd,
            BlockState target,
            BlockState defBlock
    ) {
        if (sec.hasOnlyAir() || lyStart > lyEnd) {
            return;
        }
        PalettedContainer<BlockState> states = sec.getStates();
        if (!target.isAir() && !target.isRandomlyTicking() && target.getFluidState().isEmpty()
                && (Object) states instanceof PalettedContainerAccess<?> rawAcc) {
            PalettedContainerAccess<BlockState> pca = (PalettedContainerAccess<BlockState>) rawAcc;
            BlockState uniform = pca.chunking$getSingleUniformValue();
            if (uniform != null) {
                if (uniform != target && (uniform == defBlock || uniform == CHUNKING$STONE || uniform == CHUNKING$DEEPSLATE)) {
                    ((LevelChunkSectionAccess) sec)
                            .chunking$fillUniformSolidCell(0, lyStart, 0, 16, lyEnd - lyStart + 1, target);
                }
                return;
            }
            PalettedDataAccess<BlockState> da = pca.chunking$dataAccess();
            if (da != null && da.chunking$storage() instanceof SimpleBitStorage sbs && sbs.getBits() == 4) {
                long[] raw = sbs.getRaw();
                Palette<BlockState> pal = da.chunking$palette();
                if (raw != null && raw.length == 256) {
                    int palSize = pal.getSize();
                    int defId = -1, stoneId = -1, deepId = -1;
                    for (int i = 0; i < palSize; i++) {
                        BlockState st = pal.valueFor(i);
                        if (st == defBlock) defId = i;
                        if (st == CHUNKING$STONE) stoneId = i;
                        if (st == CHUNKING$DEEPSLATE) deepId = i;
                    }
                    if (defId < 0 && stoneId < 0 && deepId < 0) {
                        return;
                    }
                    int targetId = pal.idFor(target, (net.minecraft.world.level.chunk.PaletteResize<BlockState>) (Object) states);
                    PalettedDataAccess<BlockState> daAfter = pca.chunking$dataAccess();
                    if (daAfter != null && daAfter.chunking$storage() instanceof SimpleBitStorage sbs2
                            && sbs2.getBits() == 4 && sbs2.getRaw() != null && sbs2.getRaw().length == 256) {
                        long[] raw2 = sbs2.getRaw();
                        Palette<BlockState> pal2 = daAfter.chunking$palette();
                        if (daAfter != da) {
                            int ps2 = pal2.getSize();
                            defId = -1; stoneId = -1; deepId = -1; targetId = -1;
                            for (int i = 0; i < ps2; i++) {
                                BlockState st = pal2.valueFor(i);
                                if (st == defBlock) defId = i;
                                if (st == CHUNKING$STONE) stoneId = i;
                                if (st == CHUNKING$DEEPSLATE) deepId = i;
                                if (st == target) targetId = i;
                            }
                        }
                        if (targetId >= 0) {
                            long tNib = targetId;
                            int wStart = lyStart << 4;
                            int wEnd = (lyEnd + 1) << 4;
                            for (int w = wStart; w < wEnd; w++) {
                                long word = raw2[w];
                                long out = word;
                                for (int s = 0; s < 64; s += 4) {
                                    int id = (int) ((word >>> s) & 0xFL);
                                    if (id != targetId && (id == defId || id == stoneId || id == deepId)) {
                                        out = (out & ~(0xFL << s)) | (tNib << s);
                                    }
                                }
                                if (out != word) {
                                    raw2[w] = out;
                                }
                            }
                            return;
                        }
                    }
                }
            }
        }
        LevelChunkSectionAccess secAcc = (LevelChunkSectionAccess) sec;
        for (int ly = lyStart; ly <= lyEnd; ly++) {
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    BlockState cur = states.get(lx, ly, lz);
                    if ((cur == defBlock || cur == CHUNKING$STONE || cur == CHUNKING$DEEPSLATE) && cur != target) {
                        secAcc.chunking$setBlockStateUnchecked(lx, ly, lz, target);
                    }
                }
            }
        }
    }

    @Unique
    private static void chunking$applyColumnSpecialized(
            ChunkAccess protoChunk,
            LevelChunkSection[] sections,
            int minSecY,
            int secCount,
            int chunkMinY,
            int chunkMaxY,
            int genMinY,
            int genMaxY,
            int topY,
            int lx,
            int lz,
            int wx,
            int wz,
            BlockPos.MutableBlockPos columnPos,
            BlockState[] colBuf,
            BlockState defBlock,
            boolean defIsStone,
            MaterialRuleContext ctx,
            MaterialRuleContextAccessor ctxAcc,
            boolean[] secSkip,
            int[] secActiveMinY,
            int[] secActiveMaxY,
            SurfaceScratch scratch,
            FastMaterialRules.SectionSpec[] underSpecs,
            boolean[] anyBelowNeedsStoneDepth,
            boolean anyHasBelowRule
    ) {
        int stoneDepthAbove = 0;
        int waterHeight = Integer.MIN_VALUE;
        int stoneDepthBelowY = Integer.MAX_VALUE;
        int lastSecIdx = Integer.MIN_VALUE;
        boolean skipSec = false;
        FastMaterialRules.SectionSpec activeSpec = null;
        int actMin = Integer.MIN_VALUE;
        int actMax = Integer.MAX_VALUE;
        boolean subBandSkip = false;
        int colDeepAfter = Integer.MAX_VALUE;
        boolean deepThresholdExact = true;
        int colMinSurf = anyHasBelowRule ? ctx.getMinSurfaceLevel() : Integer.MIN_VALUE;

        for (int y = topY; y >= chunkMinY; y--) {
            int sIdx = (y >> 4) - minSecY;
            if (sIdx != lastSecIdx) {
                lastSecIdx = sIdx;
                if (sIdx >= 0 && sIdx < secSkip.length) {
                    if (secSkip[sIdx]) {
                        skipSec = true;
                        y = (y & ~15);
                        stoneDepthAbove = 0;
                        waterHeight = Integer.MIN_VALUE;
                        stoneDepthBelowY = Integer.MAX_VALUE;
                        continue;
                    }
                    activeSpec = underSpecs[sIdx];
                    subBandSkip = !anyBelowNeedsStoneDepth[sIdx];
                    if (subBandSkip) {
                        actMin = secActiveMinY[sIdx];
                        actMax = secActiveMaxY[sIdx];
                        if (y > actMax) {
                            stoneDepthAbove = 0;
                            waterHeight = Integer.MIN_VALUE;
                            stoneDepthBelowY = Integer.MAX_VALUE;
                            y = actMax;
                        }
                        if (y < actMin) {
                            y = (y & ~15);
                            stoneDepthAbove = 0;
                            waterHeight = Integer.MIN_VALUE;
                            stoneDepthBelowY = Integer.MAX_VALUE;
                            continue;
                        }
                    }
                    if (activeSpec != null && activeSpec.deepRule != null) {
                        colDeepAfter = activeSpec.computeFastDeepThreshold(ctx);
                        deepThresholdExact = activeSpec.maxFloorSecRange == 0;
                    } else {
                        colDeepAfter = Integer.MAX_VALUE;
                        deepThresholdExact = true;
                    }
                } else {
                    activeSpec = null;
                    subBandSkip = false;
                    colDeepAfter = Integer.MAX_VALUE;
                    deepThresholdExact = true;
                }
                skipSec = false;
            }
            if (skipSec || activeSpec == null) {
                continue;
            }
            if (subBandSkip && y < actMin) {
                y = (y & ~15);
                stoneDepthAbove = 0;
                waterHeight = Integer.MIN_VALUE;
                stoneDepthBelowY = Integer.MAX_VALUE;
                continue;
            }
            BlockState curState = (y <= chunkMaxY) ? colBuf[y - chunkMinY] : CHUNKING$AIR;
            if (curState == CHUNKING$AIR || curState == CHUNKING$CAVE_AIR) {
                stoneDepthAbove = 0;
                waterHeight = Integer.MIN_VALUE;
                continue;
            }
            if (curState == CHUNKING$WATER || curState == CHUNKING$LAVA) {
                if (waterHeight == Integer.MIN_VALUE) {
                    waterHeight = y + 1;
                }
                continue;
            }
            if (curState != defBlock && curState != CHUNKING$STONE && curState != CHUNKING$DEEPSLATE) {
                if (curState.isAir()) {
                    stoneDepthAbove = 0;
                    waterHeight = Integer.MIN_VALUE;
                    continue;
                }
                if (!curState.getFluidState().isEmpty()) {
                    if (waterHeight == Integer.MIN_VALUE) {
                        waterHeight = y + 1;
                    }
                    continue;
                }
            }

            stoneDepthAbove++;

            RuleEvaluator effRule;
            boolean effNeedStoneDepth;
            if (activeSpec.belowPrelimRule != null && y < colMinSurf) {
                effRule = activeSpec.belowPrelimRule;
                effNeedStoneDepth = activeSpec.belowPrelimHasStoneDepth;
                if (effRule == FastMaterialRules.NOOP && !anyBelowNeedsStoneDepth[sIdx]) {
                    y = (y & ~15);
                    stoneDepthAbove = 0;
                    waterHeight = Integer.MIN_VALUE;
                    stoneDepthBelowY = Integer.MAX_VALUE;
                    continue;
                }
            } else if (activeSpec.deepRule != null && stoneDepthAbove > colDeepAfter) {
                if (!deepThresholdExact) {
                    colDeepAfter = activeSpec.computeDeepThreshold(ctx);
                    deepThresholdExact = true;
                }
                if (stoneDepthAbove > colDeepAfter) {
                    effRule = activeSpec.deepRule;
                    effNeedStoneDepth = activeSpec.deepHasStoneDepth;
                } else {
                    effRule = activeSpec.rule;
                    effNeedStoneDepth = activeSpec.hasStoneDepth;
                }
            } else {
                effRule = activeSpec.rule;
                effNeedStoneDepth = activeSpec.hasStoneDepth;
            }

            if (effRule == FastMaterialRules.NOOP || y < genMinY || y > genMaxY) {
                continue;
            }

            if (effNeedStoneDepth) {
                if (stoneDepthBelowY >= y) {
                    stoneDepthBelowY = chunking$findStoneDepthBelowY(
                            colBuf, y, chunkMinY, defBlock, defIsStone,
                            sections, minSecY, lx, lz, secSkip, secActiveMinY, secActiveMaxY, scratch
                    );
                }
                int stoneDepthBelow = y - stoneDepthBelowY + 1;
                ctxAcc.chunking$updateY(stoneDepthAbove, stoneDepthBelow, waterHeight, y);
            } else {
                ctxAcc.chunking$updateY(stoneDepthAbove, 1, waterHeight, y);
            }

            BlockState newState = effRule.tryApply(wx, y, wz);
            if (newState != null && newState != curState) {
                chunking$writeSurfaceBlock(
                        protoChunk, sections, minSecY, secCount, lx, y, lz, columnPos, curState, newState
                );
            }
        }
    }

    @Unique
    private static void chunking$applyColumn(
            ChunkAccess protoChunk,
            LevelChunkSection[] sections,
            int minSecY,
            int secCount,
            int chunkMinY,
            int chunkMaxY,
            int genMinY,
            int genMaxY,
            int topY,
            int lx,
            int lz,
            int wx,
            int wz,
            BlockPos.MutableBlockPos columnPos,
            BlockState[] colBuf,
            BlockState defBlock,
            boolean defIsStone,
            MaterialRuleContextAccessor ctxAcc,
            RuleEvaluator rule
    ) {
        int stoneDepthAbove = 0;
        int waterHeight = Integer.MIN_VALUE;
        int stoneDepthBelowY = Integer.MAX_VALUE;

        for (int y = topY; y >= chunkMinY; y--) {
            BlockState curState = (y <= chunkMaxY) ? colBuf[y - chunkMinY] : CHUNKING$AIR;
            if (curState == CHUNKING$AIR || curState == CHUNKING$CAVE_AIR) {
                stoneDepthAbove = 0;
                waterHeight = Integer.MIN_VALUE;
                continue;
            }
            if (curState == CHUNKING$WATER || curState == CHUNKING$LAVA) {
                if (waterHeight == Integer.MIN_VALUE) {
                    waterHeight = y + 1;
                }
                continue;
            }
            if (curState != defBlock && curState != CHUNKING$STONE && curState != CHUNKING$DEEPSLATE) {
                if (curState.isAir()) {
                    stoneDepthAbove = 0;
                    waterHeight = Integer.MIN_VALUE;
                    continue;
                }
                if (!curState.getFluidState().isEmpty()) {
                    if (waterHeight == Integer.MIN_VALUE) {
                        waterHeight = y + 1;
                    }
                    continue;
                }
            }

            if (stoneDepthBelowY >= y) {
                stoneDepthBelowY = chunking$findStoneDepthBelowY(
                        colBuf, y, chunkMinY, defBlock, defIsStone,
                        sections, minSecY, lx, lz, null, null, null, null
                );
            }

            stoneDepthAbove++;
            int stoneDepthBelow = y - stoneDepthBelowY + 1;
            ctxAcc.chunking$updateY(stoneDepthAbove, stoneDepthBelow, waterHeight, y);
            if (y < genMinY || y > genMaxY) {
                continue;
            }

            // Vanilla MaterialSystem invokes rule.tryApply on all non-air, non-fluid blocks
            // so keep non-default states
            BlockState newState = rule.tryApply(wx, y, wz);
            if (newState != null && newState != curState) {
                chunking$writeSurfaceBlock(
                        protoChunk, sections, minSecY, secCount, lx, y, lz, columnPos, curState, newState
                );
            }
        }
    }

    @Unique
    @SuppressWarnings("unchecked")
    private static Set<Holder<Biome>> chunking$collectSectionBiomes(
            LevelChunkSection[] sections,
            int sIdx,
            int secCount,
            Set<Holder<Biome>> fallback
    ) {
        int sLo = Math.max(0, sIdx - 1);
        int sHi = Math.min(secCount - 1, sIdx + 1);
        Holder<Biome> first = null;
        boolean allUniformSame = true;
        for (int s = sLo; s <= sHi; s++) {
            Object biomes = sections[s].getBiomes();
            if (!(biomes instanceof PalettedContainerAccess<?> pca)) {
                return fallback;
            }
            Holder<Biome> single = ((PalettedContainerAccess<Holder<Biome>>) pca).chunking$getSingleUniformValue();
            if (single == null) {
                allUniformSame = false;
                break;
            }
            if (first == null) {
                first = single;
            } else if (first != single) {
                allUniformSame = false;
                break;
            }
        }
        if (allUniformSame && first != null) {
            return Collections.singleton(first);
        }
        Set<Holder<Biome>> out = Collections.newSetFromMap(new IdentityHashMap<>(8));
        for (int s = sLo; s <= sHi; s++) {
            Object biomes = sections[s].getBiomes();
            if (!(biomes instanceof PalettedContainerAccess<?> pca)) {
                return fallback;
            }
            PalettedDataAccess<Holder<Biome>> da = ((PalettedContainerAccess<Holder<Biome>>) pca).chunking$dataAccess();
            if (da == null) {
                return fallback;
            }
            Palette<Holder<Biome>> pal = da.chunking$palette();
            int ps = pal.getSize();
            if (ps <= 0) {
                return fallback;
            }
            for (int i = 0; i < ps; i++) {
                Holder<Biome> b = pal.valueFor(i);
                if (b != null) {
                    out.add(b);
                }
            }
        }
        return out.isEmpty() ? fallback : out;
    }

    @Inject(method = "buildSurface", at = @At("HEAD"), cancellable = true)
    private void chunking$fastBuildSurface(
            RandomState randomState,
            BiomeManager biomeManager,
            WorldGenerationContext generationContext,
            ChunkAccess protoChunk,
            NoiseChunk noiseChunk,
            MaterialRule materialRule,
            Set<Holder<Biome>> possibleBiomes,
            CallbackInfo ci
    ) {
        if (!ModConfig.FAST_SURFACE_RULES) {
            return;
        }
        SurfaceScratch scratch = CHUNKING$SCRATCH.get();
        BlockPos.MutableBlockPos columnPos = scratch.columnPos;
        ChunkPos chunkPos = protoChunk.getPos();
        int minBlockX = chunkPos.getMinBlockX();
        int minBlockZ = chunkPos.getMinBlockZ();
        LevelHeightAccessor heightAccessor = protoChunk.getHeightAccessorForGeneration();
        int genMinY = heightAccessor.getMinY();
        int genMaxY = heightAccessor.getMaxY();

        int chunkMinY = protoChunk.getMinY();
        int chunkHeight = protoChunk.getHeight();
        int chunkMaxY = chunkMinY + chunkHeight - 1;
        int minSecY = protoChunk.getMinSectionY();
        LevelChunkSection[] sections = protoChunk.getSections();
        int secCount = sections.length;

        int highestSecIdx = protoChunk.getHighestFilledSectionIndex();
        int highestY = protoChunk.getSectionYFromSectionIndex(highestSecIdx) * 16 + 15;
        DensityVolume noiseVol = noiseChunk.volume();
        DensityVolume expectedVol = new DensityVolume(
                noiseVol.sizeX(),
                Math.max(highestY - noiseVol.minBlockY() + 1, 1),
                noiseVol.sizeZ(),
                noiseVol.minBlockX(),
                noiseVol.minBlockY(),
                noiseVol.minBlockZ()
        );

        // check possibleBiomes once per chunk for soleBiome, badlands & frozen
        Holder<Biome> soleBiome = (possibleBiomes != null && possibleBiomes.size() == 1)
                ? possibleBiomes.iterator().next()
                : null;
        boolean checkBadlands = true;
        boolean checkFrozenOcean = true;
        if (possibleBiomes != null) {
            checkBadlands = false;
            checkFrozenOcean = false;
            for (Holder<Biome> b : possibleBiomes) {
                if (!checkBadlands && b.is(Biomes.ERODED_BADLANDS)) {
                    checkBadlands = true;
                }
                if (!checkFrozenOcean && (b.is(Biomes.FROZEN_OCEAN) || b.is(Biomes.DEEP_FROZEN_OCEAN))) {
                    checkFrozenOcean = true;
                }
                if (checkBadlands && checkFrozenOcean) {
                    break;
                }
            }
        }
        boolean needTopBiome = checkBadlands || checkFrozenOcean;

        SurfaceNoiseCache noiseCache = scratch.noiseCache;
        FastBiomeLookup biomeLookup = scratch.biomeLookup;
        noiseCache.begin(this, minBlockX >> 4, minBlockZ >> 4);
        if ((Object) this.surfaceNoise instanceof NoiseStackAccess sa) {
            DensityVolume surfVol = new DensityVolume(16, 1, 16, minBlockX, 0, minBlockZ);
            if (sa.chunking$writeToVolume(scratch.surfNoiseBuf, surfVol, 1.0D, 1.0D, 1.0F)) {
                float[] sVals = ((DensityBufferAccessor) scratch.surfNoiseBuf).chunking$values();
                double[] dst = noiseCache.primaryVals;
                for (int i = 0; i < 256; i++) {
                    dst[i] = sVals[i];
                }
                noiseCache.computedMask[0] = -1L;
                noiseCache.computedMask[1] = -1L;
                noiseCache.computedMask[2] = -1L;
                noiseCache.computedMask[3] = -1L;
            }
        }
        biomeLookup.reset(biomeManager, soleBiome);
        com.chunking.engine.worldgen.surface.OreSlabPool.beginChunk();

        int specResetCount = 0;
        try {
            MaterialRuleContext ctx = MaterialRuleContextAccessor.chunking$create(
                    (MaterialSystem) (Object) this,
                    randomState,
                    expectedVol,
                    noiseChunk.cachingSamplers(),
                    biomeLookup,
                    generationContext,
                    possibleBiomes
            );
            MaterialRuleContextAccessor ctxAcc = (MaterialRuleContextAccessor) (Object) ctx;

            BlockColumn fallbackColumn = null;
            if (needTopBiome) {
                scratch.fallbackColumn.reset(protoChunk, columnPos, genMinY, genMaxY);
                fallbackColumn = scratch.fallbackColumn;
            }

            BlockState[] colBuf = scratch.ensureCol(chunkHeight);
            BlockPos.MutableBlockPos biomePos = scratch.biomePos;
            BlockState defBlock = this.defaultBlock;
            boolean defIsStone = this.chunking$stoneDefaultBlock;

            // grab section storage & palette LUTs once per chunk (disjoint columns)
            scratch.ensureSections(secCount);
            int maxFilledSec = Math.min(highestSecIdx, secCount - 1);
            if (!checkBadlands) {
                chunking$prepareSections(scratch, sections, maxFilledSec);
            }

            // get min chunk-wide min preliminary surface level for underground
            int chunkMinPrelim = Integer.MIN_VALUE;
            boolean[] secSkip = null;
            int[] secActiveMinY = null;
            int[] secActiveMaxY = null;
            FastMaterialRules.SectionSpec[] underSpecs = null;
            boolean[] anyBelowNeedsStoneDepth = null;
            boolean anyHasBelowRule = false;
            RuleEvaluator fallbackRule = null;
            if (!checkBadlands && maxFilledSec >= 0) {
                DensityVolume prelimVol = ctxAcc.chunking$preliminarySurfaceVolume();
                DensityBuffer prelimBuf = ctxAcc.chunking$preliminarySurfaceBuffer();
                if (prelimBuf == null) {
                    prelimBuf = scratch.ensurePrelimBuf(prelimVol.size());
                    ctxAcc.chunking$densitySamplers()
                            .get(ctxAcc.chunking$system().preliminarySurfaceFunction())
                            .sampleVolume(prelimBuf, prelimVol);
                    ctxAcc.chunking$setPreliminarySurfaceBuffer(prelimBuf);
                }
                float[] prelimVals = ((DensityBufferAccessor) prelimBuf).chunking$values();
                float minP = Float.POSITIVE_INFINITY;
                for (int i = 0, len = prelimBuf.size(); i < len; i++) {
                    if (prelimVals[i] < minP) minP = prelimVals[i];
                }
                if (Float.isFinite(minP)) {
                    chunkMinPrelim = Mth.floor(minP) - 16;
                }
                specResetCount = maxFilledSec + 1;
                secSkip = scratch.secSkip;
                secActiveMinY = scratch.secActiveMinY;
                secActiveMaxY = scratch.secActiveMaxY;
                underSpecs = scratch.underSpecs;
                anyBelowNeedsStoneDepth = scratch.anyBelowNeedsStoneDepth;
                Arrays.fill(secSkip, 0, specResetCount, false);
                Arrays.fill(anyBelowNeedsStoneDepth, 0, specResetCount, false);
                Map<OreVeinRule, RuleEvaluator> sharedOre = new IdentityHashMap<>(4);
                boolean protoBackedBiomes = ((Object) biomeManager instanceof BiomeManagerAccess bma)
                        && bma.chunking$isBackedBy(protoChunk);
                byte[] secMode = scratch.secMode;
                BlockState[] secUniform = scratch.secUniform;
                for (int sIdx = 0; sIdx <= maxFilledSec; sIdx++) {
                    int secBaseY = chunkMinY + (sIdx << 4);
                    int secMinY = Math.max(genMinY, secBaseY);
                    int secMaxY = Math.min(genMaxY, secBaseY + 15);
                    secActiveMinY[sIdx] = secMinY;
                    secActiveMaxY[sIdx] = secMaxY;
                    if (secMinY > secMaxY) {
                        secSkip[sIdx] = true;
                        continue;
                    }
                    if (secMode[sIdx] == 0) {
                        secSkip[sIdx] = true;
                        continue;
                    }
                    boolean strictlyBelow = secMaxY < chunkMinPrelim;
                    Set<Holder<Biome>> secBiomes = protoBackedBiomes
                            ? chunking$collectSectionBiomes(sections, sIdx, secCount, possibleBiomes)
                            : possibleBiomes;
                    boolean fullSec = (secMinY == secBaseY && secMaxY == secBaseY + 15);
                    Holder<Biome> singleSecBiome = (fullSec && secBiomes != null && secBiomes.size() == 1)
                            ? secBiomes.iterator().next()
                            : null;
                    FastMaterialRules.SectionSpec spec = null;
                    if (strictlyBelow && singleSecBiome != null) {
                        Object cached = FastMaterialRules.lookupConstSectionBlock(materialRule, singleSecBiome, secMinY, true);
                        if (cached instanceof BlockState cachedBlock) {
                            spec = FastMaterialRules.constSectionSpec(cachedBlock);
                        }
                    }
                    if (spec == null) {
                        spec = FastMaterialRules.specializeForSection(
                                materialRule, ctx, secMinY, secMaxY, strictlyBelow, sharedOre, secBiomes
                        );
                        if (strictlyBelow && singleSecBiome != null) {
                            BlockState rec = (spec.constBlock != null && !spec.hasStoneDepth) ? spec.constBlock : null;
                            FastMaterialRules.recordConstSectionBlock(materialRule, singleSecBiome, secMinY, true, rec);
                        }
                    }
                    if (strictlyBelow) {
                        if (spec.rule == FastMaterialRules.NOOP && !spec.hasStoneDepth) {
                            secSkip[sIdx] = true;
                            underSpecs[sIdx] = spec;
                            continue;
                        }
                        if (spec.constBlock == null
                                && ((secMode[sIdx] == 1 && secUniform[sIdx] == defBlock)
                                        || (secMode[sIdx] == 2 && secMaxY <= 55))) {
                            // Probe OreVeinRule slabs on underground stone/deepslate sections for
                            spec = FastMaterialRules.pruneEmptyOre(spec, secMinY, secMaxY);
                            if (spec.rule == FastMaterialRules.NOOP && !spec.hasStoneDepth) {
                                secSkip[sIdx] = true;
                                underSpecs[sIdx] = spec;
                                continue;
                            }
                        }
                        if (spec.constBlock != null && !spec.hasStoneDepth && defIsStone
                                && chunking$isFastOpaqueSurface(spec.constBlock)) {
                            BlockState target = spec.constBlock;
                            byte mode = secMode[sIdx];
                            if (mode == 1 && secUniform[sIdx] == defBlock) {
                                LevelChunkSectionAccess secAcc = (LevelChunkSectionAccess) sections[sIdx];
                                if (!secAcc.chunking$tryFillUniformSolid(target)) {
                                    secAcc.chunking$fillUniformSolidCell(0, 0, 0, 16, 16, target);
                                }
                                secSkip[sIdx] = true;
                                underSpecs[sIdx] = spec;
                                continue;
                            } else if (mode == 2 && secMinY == secBaseY && secMaxY == secBaseY + 15) {
                                chunking$replaceStoneSection(sections[sIdx], target, defBlock);
                                secSkip[sIdx] = true;
                                underSpecs[sIdx] = spec;
                                continue;
                            }
                        }
                        // Split VerticalGradient sections (bedrock / deepslate) into bulk sub-bands
                        if (!spec.hasStoneDepth && spec.constBlock == null && spec.hasSingleVerticalGradient()) {
                            int activeMin = secMinY;
                            int activeMax = secMaxY;
                            boolean mutated = false;
                            int upperStart = Math.max(secMinY, spec.vgFalseY);
                            if (upperStart <= secMaxY && upperStart > secMinY) {
                                FastMaterialRules.SectionSpec upperSpec = FastMaterialRules.pruneEmptyOre(
                                        FastMaterialRules.specializeForSection(materialRule, ctx, upperStart, secMaxY, true, sharedOre, secBiomes),
                                        upperStart, secMaxY
                                );
                                if (!upperSpec.hasStoneDepth) {
                                    if (upperSpec.rule == FastMaterialRules.NOOP) {
                                        activeMax = upperStart - 1;
                                    } else if (upperSpec.constBlock != null && defIsStone
                                            && chunking$isFastOpaqueSurface(upperSpec.constBlock)) {
                                        chunking$replaceStoneSectionRange(
                                                sections[sIdx], upperStart - secBaseY, secMaxY - secBaseY,
                                                upperSpec.constBlock, defBlock
                                        );
                                        mutated = true;
                                        activeMax = upperStart - 1;
                                    }
                                }
                            }
                            int lowerEnd = Math.min(secMaxY, spec.vgTrueY);
                            if (lowerEnd >= secMinY && lowerEnd < activeMax) {
                                FastMaterialRules.SectionSpec lowerSpec = FastMaterialRules.pruneEmptyOre(
                                        FastMaterialRules.specializeForSection(materialRule, ctx, secMinY, lowerEnd, true, sharedOre, secBiomes),
                                        secMinY, lowerEnd
                                );
                                if (!lowerSpec.hasStoneDepth) {
                                    if (lowerSpec.rule == FastMaterialRules.NOOP) {
                                        activeMin = lowerEnd + 1;
                                    } else if (lowerSpec.constBlock != null && defIsStone
                                            && chunking$isFastOpaqueSurface(lowerSpec.constBlock)) {
                                        chunking$replaceStoneSectionRange(
                                                sections[sIdx], secMinY - secBaseY, lowerEnd - secBaseY,
                                                lowerSpec.constBlock, defBlock
                                        );
                                        mutated = true;
                                        activeMin = lowerEnd + 1;
                                    }
                                }
                            }
                            if (mutated) {
                                chunking$refreshPreparedSection(scratch, sections[sIdx], sIdx);
                            }
                            if (activeMin > activeMax) {
                                secSkip[sIdx] = true;
                                underSpecs[sIdx] = spec;
                                continue;
                            }
                            if (activeMin > secMinY || activeMax < secMaxY) {
                                spec = FastMaterialRules.pruneEmptyOre(spec, activeMin, activeMax);
                                secActiveMinY[sIdx] = activeMin;
                                secActiveMaxY[sIdx] = activeMax;
                            }
                        }
                    } else if (spec.rule == FastMaterialRules.NOOP && !spec.hasStoneDepth) {
                        secSkip[sIdx] = true;
                    }
                    if (spec.belowPrelimRule != null) {
                        anyHasBelowRule = true;
                    }
                    underSpecs[sIdx] = spec;
                }
                boolean seenStoneDepthBelow = false;
                for (int sIdx = 0; sIdx <= maxFilledSec; sIdx++) {
                    anyBelowNeedsStoneDepth[sIdx] = seenStoneDepthBelow;
                    if (!secSkip[sIdx] && underSpecs[sIdx] != null && underSpecs[sIdx].hasStoneDepth) {
                        seenStoneDepthBelow = true;
                    }
                }
            } else {
                fallbackRule = materialRule.compile(ctx);
            }

            // lz outer / lx inner reads bits==4 SimpleBitStorage words sequentially in L1 cache
            for (int lz = 0; lz < 16; lz++) {
                int wz = minBlockZ + lz;
                columnPos.setZ(wz);
                for (int lx = 0; lx < 16; lx++) {
                    int wx = minBlockX + lx;
                    columnPos.setX(wx);

                    int initTopY = protoChunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, lx, lz) + 1;
                    Holder<Biome> topBiome = null;
                    int topY = initTopY;
                    if (needTopBiome) {
                        topBiome = biomeLookup.apply(biomePos.set(wx, initTopY, wz));
                        if (checkBadlands && topBiome.is(Biomes.ERODED_BADLANDS)) {
                            this.erodedBadlandsExtension(fallbackColumn, wx, wz, initTopY, protoChunk);
                            topY = protoChunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, lx, lz) + 1;
                        }
                    }

                    int gradX = getSurfaceGradientX(protoChunk, lx, lz);
                    int gradZ = getSurfaceGradientZ(protoChunk, lx, lz);
                    ctxAcc.chunking$updateXZ(wx, wz, gradX, gradZ);

                    chunking$extractColumn(
                            scratch, sections, secCount, maxFilledSec, minSecY, chunkMinY,
                            Math.min(topY, chunkMaxY), lx, lz, checkBadlands, secSkip,
                            secActiveMinY, secActiveMaxY, anyBelowNeedsStoneDepth, colBuf
                    );
                    if (secSkip != null) {
                        chunking$applyColumnSpecialized(
                                protoChunk, sections, minSecY, secCount, chunkMinY, chunkMaxY,
                                genMinY, genMaxY, topY, lx, lz, wx, wz, columnPos, colBuf,
                                defBlock, defIsStone, ctx, ctxAcc, secSkip, secActiveMinY, secActiveMaxY,
                                scratch, underSpecs, anyBelowNeedsStoneDepth, anyHasBelowRule
                        );
                    } else {
                        chunking$applyColumn(
                                protoChunk, sections, minSecY, secCount, chunkMinY, chunkMaxY,
                                genMinY, genMaxY, topY, lx, lz, wx, wz, columnPos, colBuf,
                                defBlock, defIsStone, ctxAcc, fallbackRule
                        );
                    }

                    if (checkFrozenOcean && topBiome != null
                            && (topBiome.is(Biomes.FROZEN_OCEAN) || topBiome.is(Biomes.DEEP_FROZEN_OCEAN))) {
                        this.frozenOceanExtension(
                                ctx.getMinSurfaceLevel(),
                                topBiome.value(),
                                fallbackColumn,
                                biomePos,
                                wx,
                                wz,
                                initTopY
                        );
                    }
                }
            }
        } finally {
            if (specResetCount > 0) {
                scratch.clearSectionSpecs(specResetCount);
            }
            scratch.fallbackColumn.clear();
            noiseCache.end();
            biomeLookup.clear();
            com.chunking.engine.worldgen.surface.OreSlabPool.endChunk();
        }
        ci.cancel();
    }
}
