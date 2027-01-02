package com.chunking.engine.worldgen.mixin.noise;

import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import com.chunking.engine.worldgen.mixin.accessor.random.XoroshiroPositionalAccessor;
import com.chunking.engine.worldgen.noise.Aquifer263Access;
import com.chunking.engine.worldgen.random.XoroshiroAccess;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.QuartPos;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.apache.commons.lang3.mutable.MutableDouble;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// zero-CIR @Overwrite computeSubstance split into C2-friendly hot/cold
// 12-center cell cache, and zero-alloc RNG
@Mixin(targets = "net.minecraft.world.level.levelgen.Aquifer$NoiseBasedAquifer")
public abstract class NoiseBasedAquiferMixin implements Aquifer263Access {
    @Unique
    private static final BlockState CHUNKING$LAVA_STATE = Blocks.LAVA.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$WATER_STATE = Blocks.WATER.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$AIR_STATE = Blocks.AIR.defaultBlockState();

    @Shadow
    @Final
    private PositionalRandomFactory positionalRandomFactory;

    @Shadow
    @Final
    private Aquifer.FluidStatus[] aquiferCache;

    @Shadow
    @Final
    private long[] aquiferLocationCache;

    @Shadow
    @Final
    private Aquifer.FluidPicker globalFluidPicker;

    @Shadow
    private boolean shouldScheduleFluidUpdate;

    @Shadow
    @Final
    private int skipSamplingAboveY;

    @Shadow
    @Final
    private int minGridX;

    @Shadow
    @Final
    private int minGridY;

    @Shadow
    @Final
    private int minGridZ;

    @Shadow
    @Final
    private int gridSizeX;

    @Shadow
    @Final
    private int gridSizeZ;

    @Shadow
    @Final
    private DensitySampler.Bound surfaceLevel;

    @Shadow
    @Final
    private Long2IntMap surfaceLevelCache;

    @Shadow
    @Final
    private static double FLOWING_UPDATE_SIMULARITY;

    @Shadow
    private Aquifer.FluidStatus getAquiferStatus(int idx) {
        throw new AssertionError();
    }

    @Shadow
    private double calculatePressure(
            int x,
            int y,
            int z,
            MutableDouble barrierNoiseValue,
            Aquifer.FluidStatus first,
            Aquifer.FluidStatus second
    ) {
        throw new AssertionError();
    }

    @Shadow
    private static double similarity(int d1, int d2) {
        throw new AssertionError();
    }

    @Unique
    private int[] chunking$slotGx;
    @Unique
    private int[] chunking$slotGy;
    @Unique
    private int[] chunking$slotGz;
    @Unique
    private int[] chunking$slotLastX;
    @Unique
    private int[] chunking$slotLastZ;
    @Unique
    private int[][] chunking$slotCx;
    @Unique
    private int[][] chunking$slotCy;
    @Unique
    private int[][] chunking$slotCz;
    @Unique
    private int[][] chunking$slotCIdx;
    @Unique
    private int[][] chunking$slotDxz2;
    @Unique
    private Aquifer.FluidStatus[] chunking$slotUniform;
    @Unique
    private byte[] chunking$slotUniformState; // 0=incomplete, 1=uniform, 2=mixed
    @Unique
    private MutableDouble chunking$barrierMd;
    @Unique
    private XoroshiroRandomSource chunking$aqRng;

    @Unique
    private int[] chunking$surfGrid;
    @Unique
    private int chunking$surfMinQX;
    @Unique
    private int chunking$surfMinQZ;
    @Unique
    private int chunking$surfSizeX;
    @Unique
    private int chunking$surfSizeZ;
    @Unique
    private boolean chunking$isVanillaPicker;
    @Unique
    private Aquifer.FluidStatus chunking$aboveLavaFluid;
    @Unique
    private Aquifer.FluidStatus chunking$lavaFluid;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void chunking$initAquiferCache(CallbackInfo ci) {
        int[] sGx = new int[8];
        int[] sGy = new int[8];
        int[] sGz = new int[8];
        int[] sLX = new int[8];
        int[] sLZ = new int[8];
        java.util.Arrays.fill(sGx, Integer.MIN_VALUE);
        java.util.Arrays.fill(sGy, Integer.MIN_VALUE);
        java.util.Arrays.fill(sGz, Integer.MIN_VALUE);
        java.util.Arrays.fill(sLX, Integer.MIN_VALUE);
        java.util.Arrays.fill(sLZ, Integer.MIN_VALUE);
        this.chunking$slotGx = sGx;
        this.chunking$slotGy = sGy;
        this.chunking$slotGz = sGz;
        this.chunking$slotLastX = sLX;
        this.chunking$slotLastZ = sLZ;
        this.chunking$slotCx = new int[8][12];
        this.chunking$slotCy = new int[8][12];
        this.chunking$slotCz = new int[8][12];
        this.chunking$slotCIdx = new int[8][12];
        this.chunking$slotDxz2 = new int[8][12];
        this.chunking$slotUniform = new Aquifer.FluidStatus[8];
        this.chunking$slotUniformState = new byte[8];
        this.chunking$barrierMd = new MutableDouble(Double.NaN);
        boolean isVanilla = this.globalFluidPicker.getClass().getName().startsWith("net.minecraft.");
        this.chunking$isVanillaPicker = isVanilla;
        if (isVanilla && !SharedConstants.DEBUG_DISABLE_FLUID_GENERATION) {
            Aquifer.FluidStatus aboveLava = this.globalFluidPicker.computeFluid(0, 64, 0);
            Aquifer.FluidStatus lava = this.globalFluidPicker.computeFluid(0, -60, 0);
            if (this.globalFluidPicker.computeFluid(0, -55, 0).equals(lava)
                    && this.globalFluidPicker.computeFluid(0, -54, 0).equals(aboveLava)) {
                this.chunking$aboveLavaFluid = aboveLava;
                this.chunking$lavaFluid = lava;
            }
        }
    }

    @Override
    public int chunking$skipSamplingAboveY() {
        return this.skipSamplingAboveY;
    }

    @Override
    public boolean chunking$isGlobalFluidAirRange(int bx, int minY, int maxY, int bz) {
        if (!this.globalFluidPicker.getClass().getName().startsWith("net.minecraft.")) {
            return false;
        }
        return this.globalFluidPicker.computeFluid(bx, minY, bz).at(minY).isAir()
                && this.globalFluidPicker.computeFluid(bx, maxY, bz).at(maxY).isAir();
    }

    @Override
    public BlockState chunking$computeSubstanceFast(int x, int y, int z, double density) {
        return this.computeSubstance(x, y, z, density);
    }

    @Override
    public int chunking$getSectionMaxFluidY(int x0, int y0, int z0, int sizeXZ, int sizeY) {
        if (SharedConstants.DEBUG_DISABLE_FLUID_GENERATION
                || !this.chunking$isVanillaPicker
                || this.chunking$aboveLavaFluid == null
                || y0 <= -54) {
            return Integer.MAX_VALUE;
        }
        int x1 = x0 + sizeXZ - 1;
        int z1 = z0 + sizeXZ - 1;
        int endY = y0 + sizeY - 1;
        if (y0 > this.skipSamplingAboveY) {
            return this.chunking$aboveLavaFluid.fluidType().isAir()
                    ? Integer.MIN_VALUE
                    : this.chunking$aboveLavaFluid.fluidLevel();
        }
        int gxLo = (x0 - 5) >> 4;
        int gxHi = ((x1 - 5) >> 4) + 1;
        int gyLo = Math.floorDiv(y0 + 1, 12) - 1;
        int gyHi = Math.floorDiv(Math.min(endY, this.skipSamplingAboveY) + 1, 12) + 1;
        int gzLo = (z0 - 5) >> 4;
        int gzHi = ((z1 - 5) >> 4) + 1;
        int gridSizeY = this.aquiferLocationCache.length / (this.gridSizeX * this.gridSizeZ);
        if (gxLo < this.minGridX || gxHi >= this.minGridX + this.gridSizeX
                || gyLo < this.minGridY || gyHi >= this.minGridY + gridSizeY
                || gzLo < this.minGridZ || gzHi >= this.minGridZ + this.gridSizeZ) {
            return Integer.MAX_VALUE;
        }
        int maxLevel = Integer.MIN_VALUE;
        if (endY > this.skipSamplingAboveY && !this.chunking$aboveLavaFluid.fluidType().isAir()) {
            maxLevel = this.chunking$aboveLavaFluid.fluidLevel();
        }
        int minGX = this.minGridX;
        int minGY = this.minGridY;
        int minGZ = this.minGridZ;
        int gsx = this.gridSizeX;
        int gsz = this.gridSizeZ;
        long[] locCache = this.aquiferLocationCache;
        Aquifer.FluidStatus[] cache = this.aquiferCache;
        PositionalRandomFactory rngFactory = this.positionalRandomFactory;
        for (int gy = gyLo; gy <= gyHi; gy++) {
            int yBase = (gy - minGY) * gsz;
            for (int gz = gzLo; gz <= gzHi; gz++) {
                int zBase = (yBase + (gz - minGZ)) * gsx;
                for (int gx = gxLo; gx <= gxHi; gx++) {
                    int idx = zBase + (gx - minGX);
                    Aquifer.FluidStatus st = cache[idx];
                    if (st == null) {
                        if (locCache[idx] == Long.MAX_VALUE) {
                            RandomSource rng = chunking$fastPositionalAt(rngFactory, gx, gy, gz);
                            locCache[idx] = BlockPos.asLong(
                                    (gx << 4) + rng.nextInt(10),
                                    gy * 12 + rng.nextInt(9),
                                    (gz << 4) + rng.nextInt(10)
                            );
                        }
                        st = this.getAquiferStatus(idx);
                    }
                    if (st.fluidLevel() > maxLevel) {
                        maxLevel = st.fluidLevel();
                    }
                }
            }
        }
        return maxLevel == Integer.MIN_VALUE
                ? Integer.MIN_VALUE
                : (maxLevel > Integer.MAX_VALUE - 6 ? Integer.MAX_VALUE : maxLevel + 6);
    }

    @Override
    public BlockState chunking$getUniformBoxFluid(int x0, int y0, int z0, int cw, int ch) {
        if (SharedConstants.DEBUG_DISABLE_FLUID_GENERATION
                || !this.globalFluidPicker.getClass().getName().startsWith("net.minecraft.")) {
            return null;
        }
        int x1 = x0 + cw - 1;
        int endY = y0 + ch - 1;
        int z1 = z0 + cw - 1;
        if (endY <= -55) {
            BlockState s0 = this.globalFluidPicker.computeFluid(x0, y0, z0).at(y0);
            if (s0 == CHUNKING$LAVA_STATE
                    && this.globalFluidPicker.computeFluid(x1, endY, z1).at(endY) == CHUNKING$LAVA_STATE) {
                return CHUNKING$LAVA_STATE;
            }
            return null;
        }
        if (y0 > this.skipSamplingAboveY) {
            BlockState low = this.globalFluidPicker.computeFluid(x0, y0, z0).at(y0);
            BlockState high = this.globalFluidPicker.computeFluid(x1, endY, z1).at(endY);
            return low == high ? low : null;
        }
        if (endY > this.skipSamplingAboveY) {
            return null;
        }
        int gxLo = (x0 - 5) >> 4;
        int gxHi = ((x1 - 5) >> 4) + 1;
        int gyLo = Math.floorDiv(y0 + 1, 12) - 1;
        int gyHi = Math.floorDiv(endY + 1, 12) + 1;
        int gzLo = (z0 - 5) >> 4;
        int gzHi = ((z1 - 5) >> 4) + 1;

        int gridSizeY = this.aquiferLocationCache.length / (this.gridSizeX * this.gridSizeZ);
        if (gxLo < this.minGridX || gxHi >= this.minGridX + this.gridSizeX
                || gyLo < this.minGridY || gyHi >= this.minGridY + gridSizeY
                || gzLo < this.minGridZ || gzHi >= this.minGridZ + this.gridSizeZ) {
            return null;
        }

        Aquifer.FluidStatus first = null;
        BlockState atLow = null;
        int minGX = this.minGridX;
        int minGY = this.minGridY;
        int minGZ = this.minGridZ;
        int gsX = this.gridSizeX;
        int gsZ = this.gridSizeZ;
        long[] locCache = this.aquiferLocationCache;
        Aquifer.FluidStatus[] aqCache = this.aquiferCache;
        PositionalRandomFactory rngFactory = this.positionalRandomFactory;

        // Read-only pre-pass: bail no computeFluid calls if cached centers
        for (int cyG = gyHi; cyG >= gyLo; cyG--) {
            int ryZ = (cyG - minGY) * gsZ;
            for (int czG = gzLo; czG <= gzHi; czG++) {
                int base = (ryZ + (czG - minGZ)) * gsX;
                for (int cxG = gxLo; cxG <= gxHi; cxG++) {
                    Aquifer.FluidStatus st = aqCache[base + (cxG - minGX)];
                    if (st == null) {
                        continue;
                    }
                    if (first == null) {
                        first = st;
                        atLow = st.at(y0);
                        if (atLow != st.at(endY)) {
                            return null;
                        }
                        if (atLow == CHUNKING$WATER_STATE
                                && this.globalFluidPicker.computeFluid(x0, y0 - 1, z0).at(y0 - 1) == CHUNKING$LAVA_STATE) {
                            return null;
                        }
                    } else if (!first.equals(st)) {
                        return null;
                    }
                }
            }
        }

        // Top-down compute pass for uncached centers
        for (int cyG = gyHi; cyG >= gyLo; cyG--) {
            int ryZ = (cyG - minGY) * gsZ;
            for (int czG = gzLo; czG <= gzHi; czG++) {
                int base = (ryZ + (czG - minGZ)) * gsX;
                for (int cxG = gxLo; cxG <= gxHi; cxG++) {
                    int idx = base + (cxG - minGX);
                    if (aqCache[idx] != null) {
                        continue;
                    }
                    if (locCache[idx] == Long.MAX_VALUE) {
                        RandomSource rng = chunking$fastPositionalAt(rngFactory, cxG, cyG, czG);
                        locCache[idx] = BlockPos.asLong(
                                (cxG << 4) + rng.nextInt(10),
                                cyG * 12 + rng.nextInt(9),
                                (czG << 4) + rng.nextInt(10)
                        );
                    }
                    Aquifer.FluidStatus st = this.getAquiferStatus(idx);
                    if (first == null) {
                        first = st;
                        atLow = st.at(y0);
                        if (atLow != st.at(endY)) {
                            return null;
                        }
                        if (atLow == CHUNKING$WATER_STATE
                                && this.globalFluidPicker.computeFluid(x0, y0 - 1, z0).at(y0 - 1) == CHUNKING$LAVA_STATE) {
                            return null;
                        }
                    } else if (!first.equals(st)) {
                        return null;
                    }
                }
            }
        }
        return first == null ? null : atLow;
    }

    @Override
    public boolean chunking$shouldScheduleFluidUpdateFast() {
        return this.shouldScheduleFluidUpdate;
    }

    @Unique
    private RandomSource chunking$fastPositionalAt(PositionalRandomFactory factory, int gx, int gy, int gz) {
        if (factory instanceof XoroshiroPositionalAccessor xoro) {
            XoroshiroRandomSource rng = this.chunking$aqRng;
            if (rng == null) {
                rng = new XoroshiroRandomSource(0L, 0L);
                this.chunking$aqRng = rng;
            }
            long lo = Mth.getSeed(gx, gy, gz) ^ xoro.chunking$getSeedLo();
            long hi = xoro.chunking$getSeedHi();
            ((XoroshiroAccess) rng).chunking$reset128(lo, hi);
            return rng;
        }
        return factory.at(gx, gy, gz);
    }

    /**
     * @author Chunking
     * @reason Populate flat quart-aligned int[] surface-level grid instead of hashing every cell into Long2IntMap.
     */
    @Overwrite
    private int maxSurfaceLevel(int minX, int minZ, int maxX, int maxZ) {
        int minQX = QuartPos.fromBlock(minX);
        int maxQX = QuartPos.fromBlock(maxX);
        int minQZ = QuartPos.fromBlock(minZ);
        int maxQZ = QuartPos.fromBlock(maxZ);
        int sx = maxQX - minQX + 1;
        int sz = maxQZ - minQZ + 1;
        DensityVolume vol = new DensityVolume(
                sx, 1, sz,
                QuartPos.toBlock(minQX), 0, QuartPos.toBlock(minQZ),
                4, 1, 4
        );
        int[] grid = new int[sx * sz];
        int maxVal = Integer.MIN_VALUE;
        try (ScopedDensityBuffer buf = this.surfaceLevel.sampleVolume(vol)) {
            float[] vals = ((DensityBufferAccessor) buf).chunking$values();
            int len = sx * sz;
            for (int i = 0; i < len; i++) {
                int v = Mth.floor(vals[i]);
                grid[i] = v;
                if (v > maxVal) {
                    maxVal = v;
                }
            }
        }
        this.chunking$surfGrid = grid;
        this.chunking$surfMinQX = minQX;
        this.chunking$surfMinQZ = minQZ;
        this.chunking$surfSizeX = sx;
        this.chunking$surfSizeZ = sz;
        return maxVal;
    }

    /**
     * @author Chunking
     * @reason O(1) flat int[] lookup for surfaceLevel with Long2IntMap fallback only for out-of-grid queries.
     */
    @Overwrite
    private int surfaceLevel(int x, int z) {
        int qx = QuartPos.fromBlock(x);
        int qz = QuartPos.fromBlock(z);
        int[] grid = this.chunking$surfGrid;
        if (grid != null) {
            int dx = qx - this.chunking$surfMinQX;
            int dz = qz - this.chunking$surfMinQZ;
            if (dx >= 0 && dx < this.chunking$surfSizeX && dz >= 0 && dz < this.chunking$surfSizeZ) {
                return grid[dx * this.chunking$surfSizeZ + dz];
            }
        }
        int bx = QuartPos.toBlock(qx);
        int bz = QuartPos.toBlock(qz);
        long key = ChunkPos.pack(bx, bz);
        int cached = this.surfaceLevelCache.getOrDefault(key, Integer.MIN_VALUE);
        if (cached != Integer.MIN_VALUE) {
            return cached;
        }
        int val = Mth.floor(this.surfaceLevel.sampleValue(bx, 0, bz));
        this.surfaceLevelCache.put(key, val);
        return val;
    }

    @Unique
    private void chunking$populateAquiferSlot(int slot, int gx, int gy, int gz) {
        this.chunking$slotGx[slot] = gx;
        this.chunking$slotGy[slot] = gy;
        this.chunking$slotGz[slot] = gz;
        this.chunking$slotLastX[slot] = Integer.MIN_VALUE;
        this.chunking$slotLastZ[slot] = Integer.MIN_VALUE;
        int[] cxArr = this.chunking$slotCx[slot];
        int[] cyArr = this.chunking$slotCy[slot];
        int[] czArr = this.chunking$slotCz[slot];
        int[] cIdxArr = this.chunking$slotCIdx[slot];
        long[] locCache = this.aquiferLocationCache;
        Aquifer.FluidStatus[] aqCache = this.aquiferCache;
        int minGX = this.minGridX;
        int minGY = this.minGridY;
        int minGZ = this.minGridZ;
        int gsX = this.gridSizeX;
        int gsZ = this.gridSizeZ;
        PositionalRandomFactory rngFactory = this.positionalRandomFactory;
        Aquifer.FluidStatus first = null;
        boolean allPopulated = true;
        boolean mixed = false;
        int k = 0;
        for (int ox = 0; ox <= 1; ox++) {
            int cxG = gx + ox;
            int rx = cxG - minGX;
            for (int oy = -1; oy <= 1; oy++) {
                int cyG = gy + oy;
                int ryZ = (cyG - minGY) * gsZ;
                for (int oz = 0; oz <= 1; oz++) {
                    int czG = gz + oz;
                    int idx = (ryZ + (czG - minGZ)) * gsX + rx;
                    long packed = locCache[idx];
                    if (packed == Long.MAX_VALUE) {
                        RandomSource rng = chunking$fastPositionalAt(rngFactory, cxG, cyG, czG);
                        packed = BlockPos.asLong(
                                (cxG << 4) + rng.nextInt(10),
                                cyG * 12 + rng.nextInt(9),
                                (czG << 4) + rng.nextInt(10)
                        );
                        locCache[idx] = packed;
                    }
                    cIdxArr[k] = idx;
                    cxArr[k] = BlockPos.getX(packed);
                    cyArr[k] = BlockPos.getY(packed);
                    czArr[k] = BlockPos.getZ(packed);
                    Aquifer.FluidStatus st = aqCache[idx];
                    if (st == null) {
                        allPopulated = false;
                    } else if (!mixed) {
                        if (first == null) {
                            first = st;
                        } else if (!first.equals(st)) {
                            mixed = true;
                        }
                    }
                    k++;
                }
            }
        }
        if (mixed) {
            this.chunking$slotUniformState[slot] = 2;
            this.chunking$slotUniform[slot] = null;
        } else if (allPopulated && first != null) {
            this.chunking$slotUniformState[slot] = 1;
            this.chunking$slotUniform[slot] = first;
        } else {
            this.chunking$slotUniformState[slot] = 0;
            this.chunking$slotUniform[slot] = null;
        }
    }

    @Unique
    private void chunking$recheckSlotUniform(int slot) {
        int[] cIdxArr = this.chunking$slotCIdx[slot];
        Aquifer.FluidStatus[] aqCache = this.aquiferCache;
        Aquifer.FluidStatus first = null;
        boolean allPopulated = true;
        for (int k = 0; k < 12; k++) {
            Aquifer.FluidStatus st = aqCache[cIdxArr[k]];
            if (st == null) {
                allPopulated = false;
            } else if (first == null) {
                first = st;
            } else if (!first.equals(st)) {
                this.chunking$slotUniformState[slot] = 2;
                this.chunking$slotUniform[slot] = null;
                return;
            }
        }
        if (allPopulated && first != null) {
            this.chunking$slotUniformState[slot] = 1;
            this.chunking$slotUniform[slot] = first;
        }
    }

    @Unique
    private BlockState chunking$computeBarrierSubstance(
            int x,
            int y,
            int z,
            double density,
            Aquifer.FluidStatus s1,
            BlockState fluidAtY,
            BlockState outState,
            double sim12,
            int d1,
            int d2,
            int d3,
            int i2,
            int i3,
            int k1,
            int k2,
            int k3,
            int[] cyArr,
            int[] dxz2Arr,
            int[] cIdxArr
    ) {
        if ((fluidAtY == CHUNKING$WATER_STATE || fluidAtY.is(Blocks.WATER))
                && this.globalFluidPicker.computeFluid(x, y - 1, z).at(y - 1) == CHUNKING$LAVA_STATE) {
            this.shouldScheduleFluidUpdate = true;
            return outState;
        }

        MutableDouble md = this.chunking$barrierMd;
        md.setValue(Double.NaN);
        Aquifer.FluidStatus s2 = this.getAquiferStatus(i2);
        double p12 = sim12 * this.calculatePressure(x, y, z, md, s1, s2);
        if (density + p12 > 0.0D) {
            this.shouldScheduleFluidUpdate = false;
            return net.minecraft.world.level.levelgen.NoiseColumn.SOLID;
        }

        Aquifer.FluidStatus s3 = this.getAquiferStatus(i3);
        double sim13 = similarity(d1, d3);
        if (sim13 > 0.0D) {
            double p13 = sim12 * sim13 * this.calculatePressure(x, y, z, md, s1, s3);
            if (density + p13 > 0.0D) {
                this.shouldScheduleFluidUpdate = false;
                return net.minecraft.world.level.levelgen.NoiseColumn.SOLID;
            }
        }

        double sim23 = similarity(d2, d3);
        if (sim23 > 0.0D) {
            double p23 = sim12 * sim23 * this.calculatePressure(x, y, z, md, s2, s3);
            if (density + p23 > 0.0D) {
                this.shouldScheduleFluidUpdate = false;
                return net.minecraft.world.level.levelgen.NoiseColumn.SOLID;
            }
        }

        if (!s1.equals(s2)
                || (sim23 >= FLOWING_UPDATE_SIMULARITY && !s2.equals(s3))
                || (sim13 >= FLOWING_UPDATE_SIMULARITY && !s1.equals(s3))) {
            this.shouldScheduleFluidUpdate = true;
        } else {
            boolean needUpdate = false;
            if (sim13 >= FLOWING_UPDATE_SIMULARITY) {
                int d4 = Integer.MAX_VALUE;
                int i4 = 0;
                for (int k = 0; k < 12; k++) {
                    if (k == k1 || k == k2 || k == k3) continue;
                    int dy = cyArr[k] - y;
                    int dist = dxz2Arr[k] + dy * dy;
                    if (d4 >= dist) {
                        d4 = dist;
                        i4 = cIdxArr[k];
                    }
                }
                needUpdate = similarity(d1, d4) >= FLOWING_UPDATE_SIMULARITY
                        && !s1.equals(this.getAquiferStatus(i4));
            }
            this.shouldScheduleFluidUpdate = needUpdate;
        }
        return outState;
    }

    /**
     * @author Chunking
     * @reason Zero-CIR @Overwrite with 8-slot aquifer cell cache, uniform-cell fast path, and constant-bound 12-center loop.
     */
    @Overwrite
    public BlockState computeSubstance(int x, int y, int z, double density) {
        if (density > 0.0D) {
            this.shouldScheduleFluidUpdate = false;
            return net.minecraft.world.level.levelgen.NoiseColumn.SOLID;
        }
        Aquifer.FluidStatus globalFluid;
        if (this.chunking$isVanillaPicker && this.chunking$aboveLavaFluid != null) {
            globalFluid = (y < -54) ? this.chunking$lavaFluid : this.chunking$aboveLavaFluid;
        } else {
            globalFluid = this.globalFluidPicker.computeFluid(x, y, z);
        }
        if (y > this.skipSamplingAboveY) {
            this.shouldScheduleFluidUpdate = false;
            return globalFluid.at(y);
        }
        BlockState globalState = globalFluid.at(y);
        if (globalState == CHUNKING$LAVA_STATE || globalState.is(Blocks.LAVA)) {
            this.shouldScheduleFluidUpdate = false;
            return SharedConstants.DEBUG_DISABLE_FLUID_GENERATION
                    ? CHUNKING$AIR_STATE
                    : CHUNKING$LAVA_STATE;
        }

        int gx = (x - 5) >> 4;
        int gy = Math.floorDiv(y + 1, 12);
        int gz = (z - 5) >> 4;

        int slot = ((gx & 1) << 2) | ((gz & 1) << 1) | (gy & 1);
        if (this.chunking$slotGx[slot] != gx || this.chunking$slotGy[slot] != gy || this.chunking$slotGz[slot] != gz) {
            this.chunking$populateAquiferSlot(slot, gx, gy, gz);
        }

        // All 12 neighbor centers share one FluidStatus -> no barrier pressure
        if (this.chunking$slotUniformState[slot] == 1 && y > -53
                && this.chunking$isVanillaPicker && this.chunking$aboveLavaFluid != null) {
            this.shouldScheduleFluidUpdate = false;
            BlockState fluidAtY = this.chunking$slotUniform[slot].at(y);
            return SharedConstants.DEBUG_DISABLE_FLUID_GENERATION ? CHUNKING$AIR_STATE : fluidAtY;
        }

        int[] dxz2Arr = this.chunking$slotDxz2[slot];
        if (x != this.chunking$slotLastX[slot] || z != this.chunking$slotLastZ[slot]) {
            this.chunking$slotLastX[slot] = x;
            this.chunking$slotLastZ[slot] = z;
            int[] cxArr = this.chunking$slotCx[slot];
            int[] czArr = this.chunking$slotCz[slot];
            for (int k = 0; k < 12; k++) {
                int dx = cxArr[k] - x;
                int dz = czArr[k] - z;
                dxz2Arr[k] = dx * dx + dz * dz;
            }
        }

        int[] cyArr = this.chunking$slotCy[slot];
        int[] cIdxArr = this.chunking$slotCIdx[slot];
        int d1 = Integer.MAX_VALUE;
        int d2 = Integer.MAX_VALUE;
        int d3 = Integer.MAX_VALUE;
        int i1 = 0;
        int i2 = 0;
        int i3 = 0;
        int k1 = -1, k2 = -1, k3 = -1;

        for (int k = 0; k < 12; k++) {
            int dy = cyArr[k] - y;
            int dist = dxz2Arr[k] + dy * dy;
            if (d1 >= dist) {
                i3 = i2; i2 = i1; i1 = cIdxArr[k];
                k3 = k2; k2 = k1; k1 = k;
                d3 = d2; d2 = d1; d1 = dist;
            } else if (d2 >= dist) {
                i3 = i2; i2 = cIdxArr[k];
                k3 = k2; k2 = k;
                d3 = d2; d2 = dist;
            } else if (d3 >= dist) {
                i3 = cIdxArr[k];
                k3 = k;
                d3 = dist;
            }
        }

        Aquifer.FluidStatus s1 = this.aquiferCache[i1];
        if (s1 == null) {
            s1 = this.getAquiferStatus(i1);
            if (this.chunking$slotUniformState[slot] == 0) {
                this.chunking$recheckSlotUniform(slot);
            }
        }
        double sim12 = similarity(d1, d2);
        BlockState fluidAtY = s1.at(y);
        BlockState outState = SharedConstants.DEBUG_DISABLE_FLUID_GENERATION
                ? CHUNKING$AIR_STATE
                : fluidAtY;

        if (sim12 <= 0.0D) {
            if (sim12 >= FLOWING_UPDATE_SIMULARITY) {
                Aquifer.FluidStatus s2 = this.aquiferCache[i2];
                if (s2 == null) {
                    s2 = this.getAquiferStatus(i2);
                    if (this.chunking$slotUniformState[slot] == 0) {
                        this.chunking$recheckSlotUniform(slot);
                    }
                }
                this.shouldScheduleFluidUpdate = !s1.equals(s2);
            } else {
                this.shouldScheduleFluidUpdate = false;
            }
            return outState;
        }

        return this.chunking$computeBarrierSubstance(
                x, y, z, density, s1, fluidAtY, outState, sim12, d1, d2, d3, i2, i3, k1, k2, k3,
                cyArr, dxz2Arr, cIdxArr
        );
    }
}
