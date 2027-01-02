package com.chunking.engine.worldgen.mixin.feature;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderSet;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.util.Util;
import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BuddingAmethystBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.GeodeBlockSettings;
import net.minecraft.world.level.levelgen.GeodeCrackSettings;
import net.minecraft.world.level.levelgen.GeodeLayerSettings;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.GeodeFeature;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

// cache Geode noise, clamp bounds, early-out (MC 26.3)
@Mixin(GeodeFeature.class)
public abstract class GeodeFeatureMixin implements Feature {
    @Unique
    private static final double CHUNKING$MAX_NORMAL_NOISE_ABS = 1.67D;

    @Unique
    private static final class CachedNoise {
        final long seed;
        final Noise noise;

        CachedNoise(long seed, Noise noise) {
            this.seed = seed;
            this.noise = noise;
        }
    }

    @Unique
    private static volatile CachedNoise CHUNKING$NOISE_0;

    @Unique
    private static volatile CachedNoise CHUNKING$NOISE_1;

    @Shadow
    @Final
    private GeodeBlockSettings blockSettings;

    @Shadow
    @Final
    private GeodeLayerSettings layerSettings;

    @Shadow
    @Final
    private GeodeCrackSettings crackSettings;

    @Shadow
    @Final
    private double usePotentialPlacementsChance;

    @Shadow
    @Final
    private double useAlternateLayer0Chance;

    @Shadow
    @Final
    private boolean placementsRequireLayer0Alternate;

    @Shadow
    @Final
    private IntProvider outerWallDistance;

    @Shadow
    @Final
    private IntProvider distributionPoints;

    @Shadow
    @Final
    private IntProvider pointOffset;

    @Shadow
    @Final
    private int minGenOffset;

    @Shadow
    @Final
    private int maxGenOffset;

    @Shadow
    @Final
    private double noiseMultiplier;

    @Shadow
    @Final
    private int invalidBlocksThreshold;

    @Shadow
    @Final
    private static NormalNoise NOISE_PARAMETERS;

    @Shadow
    @Final
    private static Direction[] DIRECTIONS;

    @Unique
    private static Noise chunking$getOrCreateNoise(long seed) {
        CachedNoise c0 = CHUNKING$NOISE_0;
        if (c0 != null && c0.seed == seed) {
            return c0.noise;
        }
        CachedNoise c1 = CHUNKING$NOISE_1;
        if (c1 != null && c1.seed == seed) {
            return c1.noise;
        }
        Noise created = NOISE_PARAMETERS.create(new WorldgenRandom(new LegacyRandomSource(seed)));
        CachedNoise entry = new CachedNoise(seed, created);
        CHUNKING$NOISE_1 = c0;
        CHUNKING$NOISE_0 = entry;
        return created;
    }

    /**
     * @author Chunking
     * @reason Cache seed-dependent Noise, clamp scan bounds, and early-out before noise evaluation.
     */
    @Overwrite
    public boolean place(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin) {
        int minOffset = this.minGenOffset;
        int maxOffset = this.maxGenOffset;

        int dpCount = this.distributionPoints.sample(random);
        Noise normalNoise = chunking$getOrCreateNoise(level.getSeed());

        double outerWallFactor = (double) dpCount / (double) this.outerWallDistance.maxInclusive();
        GeodeLayerSettings layers = this.layerSettings;
        GeodeBlockSettings blocks = this.blockSettings;
        GeodeCrackSettings cracks = this.crackSettings;
        double fillingThreshold = 1.0D / Math.sqrt(layers.filling);
        double innerThreshold = 1.0D / Math.sqrt(layers.innerLayer + outerWallFactor);
        double middleThreshold = 1.0D / Math.sqrt(layers.middleLayer + outerWallFactor);
        double outerThreshold = 1.0D / Math.sqrt(layers.outerLayer + outerWallFactor);
        double crackThreshold = 1.0D / Math.sqrt(
                cracks.baseCrackSize + random.nextDouble() / 2.0D + (dpCount > 3 ? outerWallFactor : 0.0D));
        boolean generateCrack = (double) random.nextFloat() < cracks.generateCrackChance;

        int[] dpX = new int[dpCount];
        int[] dpY = new int[dpCount];
        int[] dpZ = new int[dpCount];
        int[] dpOff = new int[dpCount];
        BlockPos.MutableBlockPos mutPos = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos adjPos = new BlockPos.MutableBlockPos();

        int originX = origin.getX();
        int originY = origin.getY();
        int originZ = origin.getZ();
        HolderSet<Block> invalidBlocks = blocks.invalidBlocks();
        int invalidCount = 0;

        int minDpX = Integer.MAX_VALUE;
        int maxDpX = Integer.MIN_VALUE;
        int minDpY = Integer.MAX_VALUE;
        int maxDpY = Integer.MIN_VALUE;
        int minDpZ = Integer.MAX_VALUE;
        int maxDpZ = Integer.MIN_VALUE;
        int minDpOff = Integer.MAX_VALUE;

        for (int i = 0; i < dpCount; i++) {
            int px = originX + this.outerWallDistance.sample(random);
            int py = originY + this.outerWallDistance.sample(random);
            int pz = originZ + this.outerWallDistance.sample(random);
            mutPos.set(px, py, pz);
            BlockState state = level.getBlockState(mutPos);
            if (state.isAir() || state.is(invalidBlocks)) {
                invalidCount++;
                if (invalidCount > this.invalidBlocksThreshold) {
                    return false;
                }
            }
            dpX[i] = px;
            dpY[i] = py;
            dpZ[i] = pz;
            int off = this.pointOffset.sample(random);
            dpOff[i] = off;
            if (px < minDpX) minDpX = px;
            if (px > maxDpX) maxDpX = px;
            if (py < minDpY) minDpY = py;
            if (py > maxDpY) maxDpY = py;
            if (pz < minDpZ) minDpZ = pz;
            if (pz > maxDpZ) maxDpZ = pz;
            if (off < minDpOff) minDpOff = off;
        }

        int[] cpX = null;
        int[] cpY = null;
        int[] cpZ = null;
        if (generateCrack) {
            cpX = new int[3];
            cpY = new int[3];
            cpZ = new int[3];
            int dirIdx = random.nextInt(4);
            int crackSpan = dpCount * 2 + 1;
            int ox = (dirIdx == 0 || dirIdx == 2) ? originX + crackSpan : originX;
            int oz = (dirIdx == 1 || dirIdx == 2) ? originZ + crackSpan : originZ;
            cpX[0] = ox; cpY[0] = originY + 7; cpZ[0] = oz;
            cpX[1] = ox; cpY[1] = originY + 5; cpZ[1] = oz;
            cpX[2] = ox; cpY[2] = originY + 1; cpZ[2] = oz;
        }

        List<BlockPos> potentialCrystalPlacements = new ArrayList<>();
        HolderSet<Block> cannotReplace = blocks.cannotReplace();
        Predicate<BlockState> canReplace = state -> !state.is(cannotReplace);
        double noiseMult = this.noiseMultiplier;
        int crackPointOffset = cracks.crackPointOffset;

        int minX = originX + minOffset;
        int maxX = originX + maxOffset;
        int minY = originY + minOffset;
        int maxY = originY + maxOffset;
        int minZ = originZ + minOffset;
        int maxZ = originZ + maxOffset;

        double maxNoiseContribution = (double) dpCount * CHUNKING$MAX_NORMAL_NOISE_ABS * Math.abs(noiseMult);
        double minNeededOuterInvSqrt = outerThreshold - maxNoiseContribution;
        if (dpCount > 0 && minDpOff >= 0 && minNeededOuterInvSqrt > 0.0D) {
            int maxReach = Mth.ceil((double) dpCount / minNeededOuterInvSqrt) + 1;
            minX = Math.max(minX, minDpX - maxReach);
            maxX = Math.min(maxX, maxDpX + maxReach);
            minY = Math.max(minY, minDpY - maxReach);
            maxY = Math.min(maxY, maxDpY + maxReach);
            minZ = Math.max(minZ, minDpZ - maxReach);
            maxZ = Math.min(maxZ, maxDpZ + maxReach);
        }

        for (int bz = minZ; bz <= maxZ; bz++) {
            for (int by = minY; by <= maxY; by++) {
                for (int bx = minX; bx <= maxX; bx++) {
                    double invSqrtSum = 0.0D;
                    for (int i = 0; i < dpCount; i++) {
                        double dx = bx - dpX[i];
                        double dy = by - dpY[i];
                        double dz = bz - dpZ[i];
                        invSqrtSum += Mth.invSqrt(dx * dx + dy * dy + dz * dz + (double) dpOff[i]);
                    }
                    if (invSqrtSum < minNeededOuterInvSqrt) {
                        continue;
                    }

                    double noiseVal = noiseMult == 0.0D
                            ? 0.0D
                            : (double) normalNoise.get(bx, by, bz) * noiseMult;
                    double distSum = invSqrtSum + (double) dpCount * noiseVal;
                    if (distSum < outerThreshold) {
                        continue;
                    }

                    double crackSum = 0.0D;
                    if (generateCrack && distSum < fillingThreshold) {
                        for (int i = 0; i < 3; i++) {
                            double dx = bx - cpX[i];
                            double dy = by - cpY[i];
                            double dz = bz - cpZ[i];
                            crackSum += Mth.invSqrt(dx * dx + dy * dy + dz * dz + (double) crackPointOffset) + noiseVal;
                        }
                    }

                    mutPos.set(bx, by, bz);
                    if (generateCrack && distSum < fillingThreshold && crackSum >= crackThreshold) {
                        this.safeSetBlock(level, mutPos, Blocks.AIR.defaultBlockState(), canReplace);
                        for (Direction dir : DIRECTIONS) {
                            adjPos.set(bx + dir.getStepX(), by + dir.getStepY(), bz + dir.getStepZ());
                            FluidState fluid = level.getFluidState(adjPos);
                            if (!fluid.isEmpty()) {
                                level.scheduleTick(adjPos.immutable(), fluid.getType(), 0);
                            }
                        }
                    } else if (distSum >= fillingThreshold) {
                        this.safeSetBlock(level, mutPos, blocks.fillingProvider().value().getState(level, random, mutPos), canReplace);
                    } else if (distSum >= innerThreshold) {
                        boolean useAlternate = (double) random.nextFloat() < this.useAlternateLayer0Chance;
                        if (useAlternate) {
                            this.safeSetBlock(level, mutPos, blocks.alternateInnerLayerProvider().value().getState(level, random, mutPos), canReplace);
                        } else {
                            this.safeSetBlock(level, mutPos, blocks.innerLayerProvider().value().getState(level, random, mutPos), canReplace);
                        }
                        if ((!this.placementsRequireLayer0Alternate || useAlternate)
                                && (double) random.nextFloat() < this.usePotentialPlacementsChance) {
                            potentialCrystalPlacements.add(mutPos.immutable());
                        }
                    } else if (distSum >= middleThreshold) {
                        this.safeSetBlock(level, mutPos, blocks.middleLayerProvider().value().getState(level, random, mutPos), canReplace);
                    } else {
                        this.safeSetBlock(level, mutPos, blocks.outerLayerProvider().value().getState(level, random, mutPos), canReplace);
                    }
                }
            }
        }

        List<BlockState> innerPlacements = blocks.innerPlacements();
        for (int i = 0, n = potentialCrystalPlacements.size(); i < n; i++) {
            BlockPos crystalBase = potentialCrystalPlacements.get(i);
            BlockState budState = Util.getRandom(innerPlacements, random);
            for (Direction dir : DIRECTIONS) {
                if (budState.hasProperty(BlockStateProperties.FACING)) {
                    budState = budState.setValue(BlockStateProperties.FACING, dir);
                }
                adjPos.set(
                        crystalBase.getX() + dir.getStepX(),
                        crystalBase.getY() + dir.getStepY(),
                        crystalBase.getZ() + dir.getStepZ());
                BlockState adjState = level.getBlockState(adjPos);
                if (budState.hasProperty(BlockStateProperties.WATERLOGGED)) {
                    budState = budState.setValue(BlockStateProperties.WATERLOGGED, adjState.getFluidState().isSource());
                }
                if (BuddingAmethystBlock.canClusterGrowAtState(adjState)) {
                    this.safeSetBlock(level, adjPos.immutable(), budState, canReplace);
                    break;
                }
            }
        }

        return true;
    }
}
