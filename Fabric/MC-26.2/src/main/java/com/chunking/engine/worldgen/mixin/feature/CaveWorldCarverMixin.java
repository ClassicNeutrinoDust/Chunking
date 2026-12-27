package com.chunking.engine.worldgen.mixin.feature;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.carver.CarvingContext;
import net.minecraft.world.level.levelgen.carver.CaveCarverConfiguration;
import net.minecraft.world.level.levelgen.carver.CaveWorldCarver;
import net.minecraft.world.level.levelgen.carver.WorldCarver;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.function.Function;

// Reuses a thread-local CarveSkipChecker across caves in CaveWorldCarver.carve to eliminate
// per-cave capturing lambda allocations while keeping RNG calls and geometry bit-exact.
@Mixin(CaveWorldCarver.class)
public abstract class CaveWorldCarverMixin {
    @Unique
    private static final class MutableSkipChecker implements WorldCarver.CarveSkipChecker {
        double floorLevel;

        @Override
        public boolean shouldSkip(CarvingContext context, double relX, double relY, double relZ, int y) {
            return relY <= this.floorLevel || relX * relX + relY * relY + relZ * relZ >= 1.0D;
        }
    }

    @Unique
    private static final ThreadLocal<MutableSkipChecker> CHUNKING$SKIP_CHECKER_TL =
            ThreadLocal.withInitial(MutableSkipChecker::new);

    @Shadow
    protected abstract int getCaveBound();

    @Shadow
    protected abstract float getThickness(RandomSource random);

    @Shadow
    protected abstract double getYScale();

    @Shadow
    protected abstract void createRoom(
            CarvingContext context,
            CaveCarverConfiguration config,
            ChunkAccess chunk,
            Function<BlockPos, Holder<Biome>> biomeGetter,
            Aquifer aquifer,
            double x,
            double y,
            double z,
            float thickness,
            double yScale,
            CarvingMask carvingMask,
            WorldCarver.CarveSkipChecker skipChecker
    );

    @Shadow
    protected abstract void createTunnel(
            CarvingContext context,
            CaveCarverConfiguration config,
            ChunkAccess chunk,
            Function<BlockPos, Holder<Biome>> biomeGetter,
            long tunnelSeed,
            Aquifer aquifer,
            double x,
            double y,
            double z,
            double horizontalRadiusMultiplier,
            double verticalRadiusMultiplier,
            float thickness,
            float horizontalRotation,
            float verticalRotation,
            int step,
            int dist,
            double yScale,
            CarvingMask carvingMask,
            WorldCarver.CarveSkipChecker skipChecker
    );

    /**
     * @author Chunking
     * @reason Reuse thread-local CarveSkipChecker instead of allocating a capturing lambda per cave.
     */
    @Overwrite
    public boolean carve(
            CarvingContext context,
            CaveCarverConfiguration config,
            ChunkAccess chunk,
            Function<BlockPos, Holder<Biome>> biomeGetter,
            RandomSource random,
            Aquifer aquifer,
            ChunkPos chunkPos,
            CarvingMask carvingMask
    ) {
        int range = SectionPos.sectionToBlockCoord(((WorldCarver<?>) (Object) this).getRange() * 2 - 1);
        int caveCount = random.nextInt(random.nextInt(random.nextInt(this.getCaveBound()) + 1) + 1);
        MutableSkipChecker skipChecker = CHUNKING$SKIP_CHECKER_TL.get();

        for (int i = 0; i < caveCount; i++) {
            double x = chunkPos.getBlockX(random.nextInt(16));
            double y = config.y.sample(random, context);
            double z = chunkPos.getBlockZ(random.nextInt(16));
            double horizontalRadius = config.horizontalRadiusMultiplier.sample(random);
            double verticalRadius = config.verticalRadiusMultiplier.sample(random);
            skipChecker.floorLevel = config.floorLevel.sample(random);

            int tunnelCount = 1;
            if (random.nextInt(4) == 0) {
                double roomYScale = config.yScale.sample(random);
                float roomThickness = 1.0F + random.nextFloat() * 6.0F;
                this.createRoom(
                        context, config, chunk, biomeGetter, aquifer,
                        x, y, z, roomThickness, roomYScale, carvingMask, skipChecker);
                tunnelCount += random.nextInt(4);
            }

            for (int t = 0; t < tunnelCount; t++) {
                float horizontalRotation = random.nextFloat() * ((float) Math.PI * 2F);
                float verticalRotation = (random.nextFloat() - 0.5F) / 4.0F;
                float thickness = this.getThickness(random);
                int dist = range - random.nextInt(range / 4);
                this.createTunnel(
                        context, config, chunk, biomeGetter, random.nextLong(), aquifer,
                        x, y, z, horizontalRadius, verticalRadius,
                        thickness, horizontalRotation, verticalRotation,
                        0, dist, this.getYScale(), carvingMask, skipChecker);
            }
        }
        return true;
    }
}
