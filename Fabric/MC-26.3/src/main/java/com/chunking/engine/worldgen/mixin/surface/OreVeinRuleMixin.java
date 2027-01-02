package com.chunking.engine.worldgen.mixin.surface;

import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import com.chunking.engine.worldgen.mixin.accessor.random.XoroshiroPositionalAccessor;
import com.chunking.engine.worldgen.mixin.accessor.surface.MaterialRuleContextAccessor;
import com.chunking.engine.worldgen.random.XoroshiroAccess;
import com.chunking.engine.worldgen.surface.FastMaterialRules;
import com.chunking.engine.worldgen.surface.OreVeinRuleAccess;
import net.minecraft.SharedConstants;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.rule.OreVeinRule;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.Arrays;

// lazy 16-block Y-slab OreVeinRule
// cache per-column offset for top-down Y iteration, and skip empty slabs
@Mixin(OreVeinRule.class)
public abstract class OreVeinRuleMixin {
    @Shadow
    @Final
    private BlockState oreBlock;

    @Shadow
    @Final
    private BlockState rawOreBlock;

    @Shadow
    @Final
    private BlockState fillerBlock;

    @Shadow
    @Final
    private float rawOreChance;

    @Shadow
    @Final
    private DensityFunction density;

    @Shadow
    @Final
    private DensityFunction richness;

    @Shadow
    @Final
    private DensityFunction fillerGap;

    @Unique
    private static final Identifier CHUNKING$ORE_ID = Identifier.withDefaultNamespace("ore");

    @Unique
    private static final float[] CHUNKING$EMPTY_SLAB = new float[0];

    @Unique
    private static final ThreadLocal<DensityBuffer> CHUNKING$SLAB_BUF =
            ThreadLocal.withInitial(() -> DensityBuffer.createUnpooled(4096));

    @Unique
    private static final class FastOreVeinEvaluator implements RuleEvaluator, OreVeinRuleAccess {
        private final BlockState oreBlock;
        private final BlockState rawOreBlock;
        private final BlockState fillerBlock;
        private final BlockState missState;
        private final float rawOreChance;
        private final DensitySampler.Bound densityBound;
        private final DensitySampler.Bound richnessBound;
        private final DensitySampler.Bound fillerGapBound;
        private final PositionalRandomFactory randomFactory;
        private final boolean canBatch;
        private final int minX;
        private final int minY;
        private final int minZ;
        private final int sizeX;
        private final int sizeY;
        private final int sizeZ;

        // Lazily computed 16-block-tall slabs indexed by (y - minY) >>> 4
        private final float[][] densitySlabs;
        private final int[] slabHeights;
        private int lastSlabIdx = -1;
        private float[] lastSlab;
        private int lastSlabH;
        private int lastX = Integer.MIN_VALUE;
        private int lastZ = Integer.MIN_VALUE;
        private int lastColBase;
        private XoroshiroRandomSource reusedRng;

        FastOreVeinEvaluator(
                BlockState oreBlock,
                BlockState rawOreBlock,
                BlockState fillerBlock,
                BlockState missState,
                float rawOreChance,
                DensitySampler.Bound densityBound,
                DensitySampler.Bound richnessBound,
                DensitySampler.Bound fillerGapBound,
                PositionalRandomFactory randomFactory,
                DensityVolume expectedVolume
        ) {
            this.oreBlock = oreBlock;
            this.rawOreBlock = rawOreBlock;
            this.fillerBlock = fillerBlock;
            this.missState = missState;
            this.rawOreChance = rawOreChance;
            this.densityBound = densityBound;
            this.richnessBound = richnessBound;
            this.fillerGapBound = fillerGapBound;
            this.randomFactory = randomFactory;
            this.minX = expectedVolume.minBlockX();
            this.minY = expectedVolume.minBlockY();
            this.minZ = expectedVolume.minBlockZ();
            this.sizeX = expectedVolume.sizeX();
            this.sizeY = expectedVolume.sizeY();
            this.sizeZ = expectedVolume.sizeZ();
            this.canBatch = expectedVolume.size() > 1
                    && expectedVolume.stepBlockX() == 1
                    && expectedVolume.stepBlockY() == 1
                    && expectedVolume.stepBlockZ() == 1;
            if (this.canBatch) {
                int numSlabs = (this.sizeY + 15) >>> 4;
                this.densitySlabs = new float[numSlabs][];
                this.slabHeights = new int[numSlabs];
            } else {
                this.densitySlabs = null;
                this.slabHeights = null;
            }
        }

        private float[] loadSlab(int slabIdx) {
            float[] slab = this.densitySlabs[slabIdx];
            int slabH;
            if (slab == null) {
                int slabStartDy = slabIdx << 4;
                slabH = Math.min(16, this.sizeY - slabStartDy);
                this.slabHeights[slabIdx] = slabH;
                DensityVolume slabVol = new DensityVolume(
                        this.sizeX, slabH, this.sizeZ,
                        this.minX, this.minY + slabStartDy, this.minZ
                );
                int volSize = slabVol.size();
                DensityBuffer buf = (volSize == 4096)
                        ? CHUNKING$SLAB_BUF.get()
                        : DensityBuffer.createUnpooled(volSize);
                this.densityBound.sampleVolume(buf, slabVol);
                float[] vals = ((DensityBufferAccessor) buf).chunking$values();
                boolean anyPos = false;
                for (int i = 0; i < volSize; i++) {
                    if (vals[i] > 0.0F) {
                        anyPos = true;
                        break;
                    }
                }
                slab = anyPos
                        ? ((volSize == 4096) ? com.chunking.engine.worldgen.surface.OreSlabPool.copySlab(vals, volSize) : vals)
                        : CHUNKING$EMPTY_SLAB;
                this.densitySlabs[slabIdx] = slab;
            } else {
                slabH = this.slabHeights[slabIdx];
            }
            this.lastSlabIdx = slabIdx;
            this.lastSlab = slab;
            this.lastSlabH = slabH;
            this.lastX = Integer.MIN_VALUE;
            return slab;
        }

        private float sampleDensitySlow(int x, int y, int z) {
            if (!this.canBatch) {
                return this.densityBound.sampleValue(x, y, z);
            }
            int dy = y - this.minY;
            int dx = x - this.minX;
            int dz = z - this.minZ;
            if ((dx | dy | dz) < 0 || dx >= this.sizeX || dy >= this.sizeY || dz >= this.sizeZ) {
                return this.densityBound.sampleValue(x, y, z);
            }
            int slabIdx = dy >>> 4;
            float[] slab = (slabIdx == this.lastSlabIdx) ? this.lastSlab : loadSlab(slabIdx);
            if (slab == CHUNKING$EMPTY_SLAB) {
                return 0.0F;
            }
            int colBase = (dz * this.sizeX + dx) * this.lastSlabH;
            this.lastX = x;
            this.lastZ = z;
            this.lastColBase = colBase;
            return slab[colBase + (dy & 15)];
        }

        private RandomSource fastRandomAt(int x, int y, int z) {
            if (this.randomFactory instanceof XoroshiroPositionalAccessor xoro) {
                XoroshiroRandomSource rng = this.reusedRng;
                if (rng == null) {
                    rng = new XoroshiroRandomSource(0L, 0L);
                    this.reusedRng = rng;
                }
                long lo = Mth.getSeed(x, y, z) ^ xoro.chunking$getSeedLo();
                long hi = xoro.chunking$getSeedHi();
                ((XoroshiroAccess) rng).chunking$reset128(lo, hi);
                return rng;
            }
            return this.randomFactory.at(x, y, z);
        }

        private BlockState applyHit(int x, int y, int z, float d) {
            RandomSource rng = fastRandomAt(x, y, z);
            if (rng.nextFloat() > d) {
                return this.missState;
            }
            float r = this.richnessBound.sampleValue(x, y, z);
            if (rng.nextFloat() < r && this.fillerGapBound.sampleValue(x, y, z) < 0.0F) {
                return rng.nextFloat() < this.rawOreChance ? this.rawOreBlock : this.oreBlock;
            }
            return this.fillerBlock;
        }

        @Override
        public boolean chunking$isSlabEmptyAtY(int y) {
            if (!this.canBatch) {
                return false;
            }
            int dy = y - this.minY;
            if (dy < 0 || dy >= this.sizeY) {
                return false;
            }
            int slabIdx = dy >>> 4;
            float[] slab = (slabIdx == this.lastSlabIdx) ? this.lastSlab : loadSlab(slabIdx);
            return slab == CHUNKING$EMPTY_SLAB;
        }

        @Override
        public BlockState tryApply(int x, int y, int z) {
            int dy = y - this.minY;
            if (dy >= 0 && dy < this.sizeY) {
                int slabIdx = dy >>> 4;
                if (slabIdx == this.lastSlabIdx) {
                    float[] slab = this.lastSlab;
                    if (slab == CHUNKING$EMPTY_SLAB) {
                        return this.missState;
                    }
                    if (x == this.lastX && z == this.lastZ) {
                        float d = slab[this.lastColBase + (dy & 15)];
                        return d <= 0.0F ? this.missState : applyHit(x, y, z, d);
                    }
                }
            }
            float d = sampleDensitySlow(x, y, z);
            return d <= 0.0F ? this.missState : applyHit(x, y, z, d);
        }
    }

    /**
     * @author Chunking
     * @reason Lazily evaluate density in 16-block Y slabs, sample richness only on hits, and skip volume buffer on 1-block queries.
     */
    @Overwrite
    public RuleEvaluator compile(MaterialRuleContext context) {
        if (SharedConstants.DEBUG_DISABLE_ORE_VEINS) {
            return FastMaterialRules.NOOP;
        }
        MaterialRuleContextAccessor acc = (MaterialRuleContextAccessor) (Object) context;
        DensitySamplerSet samplers = acc.chunking$densitySamplers();
        DensityVolume expectedVol = acc.chunking$expectedVolume();
        BlockState missState = SharedConstants.DEBUG_ORE_VEINS ? Blocks.AIR.defaultBlockState() : null;
        BlockState fillState = SharedConstants.DEBUG_ORE_VEINS ? Blocks.OAK_BUTTON.defaultBlockState() : this.fillerBlock;
        return new FastOreVeinEvaluator(
                this.oreBlock,
                this.rawOreBlock,
                fillState,
                missState,
                this.rawOreChance,
                samplers.get(this.density),
                samplers.get(this.richness),
                samplers.get(this.fillerGap),
                context.getOrCreateRandomFactory(CHUNKING$ORE_ID),
                expectedVol
        );
    }
}
