package com.chunking.engine.worldgen.mixin.feature;

import com.chunking.engine.base.config.ModConfig;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.carver.CarverConfiguration;
import net.minecraft.world.level.levelgen.carver.CarvingContext;
import net.minecraft.world.level.levelgen.carver.WorldCarver;
import net.minecraft.world.level.material.FluidState;
import org.apache.commons.lang3.mutable.MutableBoolean;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.Function;

// Exits WorldCarver.carveEllipsoid before per-call allocations when an ellipsoid misses the chunk
// bounds, reuses thread-local MutableBoolean and DensityFunction.FunctionContext instances during
// carving, while leaving intersecting ellipsoids on the vanilla carveBlock path so mod carver hooks
// (e.g. StreamsReflowing river corridor guards) always run.
@Mixin(WorldCarver.class)
public abstract class WorldCarverMixin<C extends CarverConfiguration> {
    @Shadow
    @Final
    protected static FluidState LAVA;

    @Unique
    private static final ThreadLocal<MutableBoolean> CHUNKING$REACHED_SURFACE =
            ThreadLocal.withInitial(MutableBoolean::new);

    @Unique
    private static final class MutableCarveCtx implements DensityFunction.FunctionContext {
        int x;
        int y;
        int z;

        @Override
        public int blockX() {
            return this.x;
        }

        @Override
        public int blockY() {
            return this.y;
        }

        @Override
        public int blockZ() {
            return this.z;
        }
    }

    @Unique
    private static final ThreadLocal<MutableCarveCtx> CHUNKING$CARVE_CTX =
            ThreadLocal.withInitial(MutableCarveCtx::new);

    @Redirect(
            method = "carveEllipsoid",
            at = @At(
                    value = "NEW",
                    target = "(Z)Lorg/apache/commons/lang3/mutable/MutableBoolean;"
            ),
            require = 0
    )
    private MutableBoolean chunking$reuseReachedSurface(boolean value) {
        MutableBoolean mb = CHUNKING$REACHED_SURFACE.get();
        mb.setValue(value);
        return mb;
    }

    @Shadow
    private static boolean isDebugEnabled(CarverConfiguration config) {
        throw new AssertionError();
    }

    @Shadow
    private static BlockState getDebugState(CarverConfiguration config, BlockState state) {
        throw new AssertionError();
    }

    /**
     * @author Chunking
     * @reason Eliminate CallbackInfoReturnable and SinglePointContext allocations in WorldCarver.getCarveState.
     */
    @Overwrite
    private BlockState getCarveState(
            CarvingContext context,
            C config,
            BlockPos pos,
            Aquifer aquifer
    ) {
        int y = pos.getY();
        if (y <= config.lavaLevel.resolveY(context)) {
            return LAVA.createLegacyBlock();
        }
        BlockState state;
        if (ModConfig.SIMD_NOISE) {
            MutableCarveCtx ctx = CHUNKING$CARVE_CTX.get();
            ctx.x = pos.getX();
            ctx.y = y;
            ctx.z = pos.getZ();
            state = aquifer.computeSubstance(ctx, 0.0D);
        } else {
            state = aquifer.computeSubstance(new DensityFunction.SinglePointContext(pos.getX(), y, pos.getZ()), 0.0D);
        }
        if (state == null) {
            return isDebugEnabled(config) ? config.debugSettings.getBarrierState() : null;
        }
        return isDebugEnabled(config) ? getDebugState(config, state) : state;
    }

    @WrapMethod(method = "carveEllipsoid")
    private boolean chunking$earlyExitOutsideChunk(
            CarvingContext context,
            C config,
            ChunkAccess chunk,
            Function<BlockPos, Holder<Biome>> biomeGetter,
            Aquifer aquifer,
            double x,
            double y,
            double z,
            double horizontalRadius,
            double verticalRadius,
            CarvingMask carvingMask,
            WorldCarver.CarveSkipChecker skipChecker,
            Operation<Boolean> original
    ) {
        if (!ModConfig.SIMD_NOISE) {
            return original.call(context, config, chunk, biomeGetter, aquifer, x, y, z, horizontalRadius, verticalRadius, carvingMask, skipChecker);
        }
        ChunkPos chunkPos = chunk.getPos();
        double maxDist = 16.0D + horizontalRadius * 2.0D;
        if (Math.abs(x - chunkPos.getMiddleBlockX()) > maxDist
                || Math.abs(z - chunkPos.getMiddleBlockZ()) > maxDist) {
            return false;
        }
        int minBlockX = chunkPos.getMinBlockX();
        int minBlockZ = chunkPos.getMinBlockZ();
        int minX = Math.max(Mth.floor(x - horizontalRadius) - minBlockX - 1, 0);
        int maxX = Math.min(Mth.floor(x + horizontalRadius) - minBlockX, 15);
        int minZ = Math.max(Mth.floor(z - horizontalRadius) - minBlockZ - 1, 0);
        int maxZ = Math.min(Mth.floor(z + horizontalRadius) - minBlockZ, 15);
        int minGenY = context.getMinGenY();
        int minY = Math.max(Mth.floor(y - verticalRadius) - 1, minGenY + 1);
        int topPad = chunk.isUpgrading() ? 0 : 7;
        int maxY = Math.min(Mth.floor(y + verticalRadius) + 1, minGenY + context.getGenDepth() - 1 - topPad);
        if (minX > maxX || minZ > maxZ || maxY <= minY) {
            return false;
        }
        return original.call(context, config, chunk, biomeGetter, aquifer, x, y, z, horizontalRadius, verticalRadius, carvingMask, skipChecker);
    }
}
