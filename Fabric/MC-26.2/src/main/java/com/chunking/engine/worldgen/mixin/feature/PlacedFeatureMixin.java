package com.chunking.engine.worldgen.mixin.feature;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.worldgen.mixin.accessor.feature.CountOnEveryLayerAccessor;
import com.chunking.engine.worldgen.mixin.accessor.feature.EnvironmentScanPlacementAccessor;
import com.chunking.engine.worldgen.mixin.accessor.feature.HeightRangePlacementAccessor;
import com.chunking.engine.worldgen.mixin.accessor.feature.HeightmapPlacementAccessor;
import com.chunking.engine.worldgen.mixin.accessor.feature.PlacementFilterAccessor;
import com.chunking.engine.worldgen.mixin.accessor.feature.RandomOffsetPlacementAccessor;
import com.chunking.engine.worldgen.mixin.accessor.feature.RepeatingPlacementAccessor;
import com.chunking.engine.base.compat.ModCompat;
import com.chunking.engine.chunk.access.PalettedContainerAccess;
import com.chunking.engine.chunk.access.PalettedDataAccess;
import com.chunking.engine.worldgen.feature.FastPlacement;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.Vec3i;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.RandomSource;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.blockpredicates.AllOfPredicate;
import net.minecraft.world.level.levelgen.blockpredicates.AnyOfPredicate;
import net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate;
import net.minecraft.world.level.levelgen.blockpredicates.CombiningPredicate;
import net.minecraft.world.level.levelgen.blockpredicates.MatchingBlockTagPredicate;
import net.minecraft.world.level.levelgen.blockpredicates.MatchingBlocksPredicate;
import net.minecraft.world.level.levelgen.blockpredicates.MatchingFluidsPredicate;
import net.minecraft.world.level.levelgen.blockpredicates.NotPredicate;
import net.minecraft.world.level.levelgen.blockpredicates.StateTestingPredicate;
import net.minecraft.world.level.levelgen.blockpredicates.TrueBlockPredicate;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.FeatureCountTracker;
import net.minecraft.world.level.levelgen.placement.BiomeFilter;
import net.minecraft.world.level.levelgen.placement.InSquarePlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementFilter;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import org.apache.commons.lang3.mutable.MutableBoolean;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.Iterator;
import java.util.List;
import java.util.stream.Stream;

// Eliminates Stream.of(pos).flatMap(...) + IntStream.range + MutableBoolean + Spliterators allocations
// (~700+ MB/5s) in PlacedFeature.placeWithContext across PlacementFilter, InSquarePlacement,
// HeightRangePlacement, HeightmapPlacement, and RepeatingPlacement while preserving exact vanilla
// traversal order.
@Mixin(PlacedFeature.class)
public abstract class PlacedFeatureMixin {
    @Shadow
    @Final
    private Holder<ConfiguredFeature<?, ?>> feature;

    @Shadow
    @Final
    private List<PlacementModifier> placement;

    /**
     * @author Chunking
     * @reason Zero-stream placement evaluation with direct fast paths for InSquare/HeightRange/Heightmap/Repeating/Filter modifiers.
     */
    @Overwrite
    private boolean placeWithContext(PlacementContext context, RandomSource random, BlockPos pos) {
        if (!ModConfig.PARALLEL_STATUS_TASKS) {
            Stream<BlockPos> stream = Stream.of(pos);
            for (PlacementModifier modifier : this.placement) {
                stream = stream.flatMap(p -> modifier.getPositions(context, random, p));
            }
            ConfiguredFeature<?, ?> configured = this.feature.value();
            MutableBoolean placed = new MutableBoolean();
            stream.forEach(p -> {
                if (configured.place(context.getLevel(), context.generator(), random, p)) {
                    placed.setTrue();
                    if (SharedConstants.DEBUG_FEATURE_COUNT) {
                        FeatureCountTracker.featurePlaced(context.getLevel().getLevel(), configured, context.topFeature());
                    }
                }
            });
            return placed.isTrue();
        }
        return chunking$applyPlacement(
                this.placement, 0, context, random, pos.getX(), pos.getY(), pos.getZ(), this.feature.value(),
                CHUNKING$MUTABLE_POOL.get());
    }

    @Unique
    private static final int CHUNKING$POOL_DEPTH = 16;

    @Unique
    private static final ThreadLocal<BlockPos.MutableBlockPos[]> CHUNKING$MUTABLE_POOL =
            ThreadLocal.withInitial(() -> {
                BlockPos.MutableBlockPos[] arr = new BlockPos.MutableBlockPos[CHUNKING$POOL_DEPTH];
                for (int i = 0; i < CHUNKING$POOL_DEPTH; i++) {
                    arr[i] = new BlockPos.MutableBlockPos();
                }
                return arr;
            });

    @Unique
    private static BlockPos.MutableBlockPos chunking$mutablePos(
            BlockPos.MutableBlockPos[] pool, int depth, int x, int y, int z
    ) {
        BlockPos.MutableBlockPos m = (depth < CHUNKING$POOL_DEPTH)
                ? pool[depth]
                : new BlockPos.MutableBlockPos();
        m.set(x, y, z);
        return m;
    }

    @Unique
    private static final class CoordBuf {
        int[] data = new int[192];
        int len;

        void push(int x, int y, int z) {
            int l = this.len;
            if (l + 3 > this.data.length) {
                this.data = java.util.Arrays.copyOf(this.data, this.data.length << 1);
            }
            this.data[l] = x;
            this.data[l + 1] = y;
            this.data[l + 2] = z;
            this.len = l + 3;
        }
    }

    @Unique
    private static final ThreadLocal<CoordBuf> CHUNKING$COORD_BUF = ThreadLocal.withInitial(CoordBuf::new);

    @Unique
    private static final ClassValue<Boolean> CHUNKING$SAFE_REPEATING = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod(
                        "getPositions",
                        PlacementContext.class,
                        RandomSource.class,
                        BlockPos.class
                ).getDeclaringClass() == net.minecraft.world.level.levelgen.placement.RepeatingPlacement.class;
            } catch (Throwable ignored) {
                return false;
            }
        }
    };

    @Unique
    private static final java.lang.reflect.Field CHUNKING$STP_OFFSET = chunking$findField(StateTestingPredicate.class, "offset");
    @Unique
    private static final java.lang.reflect.Field CHUNKING$NOT_INNER = chunking$findField(NotPredicate.class, "predicate");
    @Unique
    private static final java.lang.reflect.Field CHUNKING$COMB_LIST = chunking$findField(CombiningPredicate.class, "predicates");

    @Unique
    private static java.lang.reflect.Field chunking$findField(Class<?> owner, String name) {
        try {
            java.lang.reflect.Field f = owner.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Unique
    @SuppressWarnings("unchecked")
    private static boolean chunking$isLocalOnlyPredicate(BlockPredicate pred) {
        if (pred == null) {
            return false;
        }
        Class<?> cls = pred.getClass();
        if (cls == TrueBlockPredicate.class) {
            return true;
        }
        if (cls == MatchingBlocksPredicate.class
                || cls == MatchingBlockTagPredicate.class
                || cls == MatchingFluidsPredicate.class) {
            if (CHUNKING$STP_OFFSET == null) {
                return false;
            }
            try {
                return Vec3i.ZERO.equals(CHUNKING$STP_OFFSET.get(pred));
            } catch (Throwable ignored) {
                return false;
            }
        }
        if (cls == NotPredicate.class) {
            if (CHUNKING$NOT_INNER == null) {
                return false;
            }
            try {
                return chunking$isLocalOnlyPredicate((BlockPredicate) CHUNKING$NOT_INNER.get(pred));
            } catch (Throwable ignored) {
                return false;
            }
        }
        if (cls == AllOfPredicate.class || cls == AnyOfPredicate.class) {
            if (CHUNKING$COMB_LIST == null) {
                return false;
            }
            try {
                List<BlockPredicate> list = (List<BlockPredicate>) CHUNKING$COMB_LIST.get(pred);
                for (int i = 0, n = list.size(); i < n; i++) {
                    if (!chunking$isLocalOnlyPredicate(list.get(i))) {
                        return false;
                    }
                }
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
        return false;
    }

    @Unique
    @SuppressWarnings("unchecked")
    private static boolean chunking$isUniformSection(LevelChunkSection section) {
        PalettedContainer<?> states = section.getStates();
        if ((Object) states instanceof PalettedContainerAccess<?> rawAcc) {
            PalettedDataAccess<?> data = rawAcc.chunking$dataAccess();
            return data != null && data.chunking$storage() instanceof ZeroBitStorage;
        }
        return false;
    }

    @Unique
    private static boolean chunking$applyPlacement(
            List<PlacementModifier> mods,
            int idx,
            PlacementContext ctx,
            RandomSource random,
            int px,
            int py,
            int pz,
            ConfiguredFeature<?, ?> feat,
            BlockPos.MutableBlockPos[] mutablePool
    ) {
        if (idx >= mods.size()) {
            FastPlacement.SingleBiomeGuard guard = FastPlacement.SINGLE_BIOME_GUARD.get();
            boolean prevActive = guard.active;
            if (prevActive) {
                guard.active = false;
            }
            try {
                if (feat.place(ctx.getLevel(), ctx.generator(), random, new BlockPos(px, py, pz))) {
                    if (SharedConstants.DEBUG_FEATURE_COUNT) {
                        FeatureCountTracker.featurePlaced(ctx.getLevel().getLevel(), feat, ctx.topFeature());
                    }
                    return true;
                }
                return false;
            } finally {
                if (prevActive) {
                    guard.active = true;
                }
            }
        }
        PlacementModifier mod = mods.get(idx);
        int nextIdx = idx + 1;
        boolean isVanilla = ModCompat.isVanillaClass(mod.getClass());
        // PlacementFilter.getPositions is final, so modded filters can bypass Stream allocation safely.
        if (mod instanceof PlacementFilter filter) {
            if (mod.getClass() == BiomeFilter.class) {
                FastPlacement.SingleBiomeGuard g = FastPlacement.SINGLE_BIOME_GUARD.get();
                if (g.active
                        && px >= g.minSafeX && px <= g.maxSafeX
                        && pz >= g.minSafeZ && pz <= g.maxSafeZ
                        && ctx.topFeature().orElse(null) == g.topFeature) {
                    return chunking$applyPlacement(mods, nextIdx, ctx, random, px, py, pz, feat, mutablePool);
                }
            }
            BlockPos filterPos = isVanilla
                    ? chunking$mutablePos(mutablePool, idx, px, py, pz)
                    : new BlockPos(px, py, pz);
            return ((PlacementFilterAccessor) filter).chunking$shouldPlace(ctx, random, filterPos)
                    && chunking$applyPlacement(mods, nextIdx, ctx, random, px, py, pz, feat, mutablePool);
        }
        if (mod instanceof RepeatingPlacementAccessor rep
                && (isVanilla || CHUNKING$SAFE_REPEATING.get(mod.getClass()))) {
            BlockPos repPos = isVanilla
                    ? chunking$mutablePos(mutablePool, idx, px, py, pz)
                    : new BlockPos(px, py, pz);
            int count = rep.chunking$count(random, repPos);
            boolean placed = false;
            for (int i = 0; i < count; i++) {
                if (chunking$applyPlacement(mods, nextIdx, ctx, random, px, py, pz, feat, mutablePool)) {
                    placed = true;
                }
            }
            return placed;
        }
        if (isVanilla) {
        if (mod instanceof InSquarePlacement) {
            int nx = random.nextInt(16) + px;
            int nz = random.nextInt(16) + pz;
            return chunking$applyPlacement(mods, nextIdx, ctx, random, nx, py, nz, feat, mutablePool);
        }
        if (mod instanceof HeightRangePlacementAccessor hr) {
            int y = hr.chunking$getHeight().sample(random, ctx);
            return chunking$applyPlacement(mods, nextIdx, ctx, random, px, y, pz, feat, mutablePool);
        }
        if (mod instanceof HeightmapPlacementAccessor hm) {
            int y = ctx.getHeight(hm.chunking$getHeightmap(), px, pz);
            if (y > ctx.getMinY()) {
                return chunking$applyPlacement(mods, nextIdx, ctx, random, px, y, pz, feat, mutablePool);
            }
            return false;
        }
        if (mod instanceof RandomOffsetPlacementAccessor ro) {
            IntProvider xz = ro.chunking$getXzSpread();
            int nx = px + xz.sample(random);
            int ny = py + ro.chunking$getYSpread().sample(random);
            int nz = pz + xz.sample(random);
            return chunking$applyPlacement(mods, nextIdx, ctx, random, nx, ny, nz, feat, mutablePool);
        }
        if (mod instanceof CountOnEveryLayerAccessor cel) {
            IntProvider countProvider = cel.chunking$getCount();
            CoordBuf buf = CHUNKING$COORD_BUF.get();
            int base = buf.len;
            int layer = 0;
            boolean foundAny;
            try {
                do {
                    foundAny = false;
                    for (int i = 0; i < countProvider.sample(random); i++) {
                        int x = random.nextInt(16) + px;
                        int z = random.nextInt(16) + pz;
                        int maxY = ctx.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
                        int groundY = FastPlacement.findOnGroundYFast(ctx, x, maxY, z, layer);
                        if (groundY != Integer.MAX_VALUE) {
                            buf.push(x, groundY, z);
                            foundAny = true;
                        }
                    }
                    layer++;
                } while (foundAny);
                int end = buf.len;
                boolean placed = false;
                for (int off = base; off < end; off += 3) {
                    int[] d = buf.data;
                    if (chunking$applyPlacement(mods, nextIdx, ctx, random, d[off], d[off + 1], d[off + 2], feat, mutablePool)) {
                        placed = true;
                    }
                }
                return placed;
            } finally {
                buf.len = base;
            }
        }
        if (mod instanceof EnvironmentScanPlacementAccessor env) {
            BlockPos.MutableBlockPos m = chunking$mutablePos(mutablePool, idx, px, py, pz);
            WorldGenLevel level = ctx.getLevel();
            BlockPredicate allowed = env.chunking$getAllowedSearchCondition();
            if (!allowed.test(level, m)) {
                return false;
            }
            BlockPredicate target = env.chunking$getTargetCondition();
            Direction dir = env.chunking$getDirectionOfSearch();
            int maxSteps = env.chunking$getMaxSteps();
            if ((dir == Direction.UP || dir == Direction.DOWN)
                    && level instanceof WorldGenRegion
                    && chunking$isLocalOnlyPredicate(allowed)
                    && chunking$isLocalOnlyPredicate(target)) {
                ChunkAccess chunk = level.getChunk(px >> 4, pz >> 4);
                int minSectionY = chunk.getMinSectionY();
                LevelChunkSection[] sections = chunk.getSections();
                int cachedSecIdx = Integer.MIN_VALUE;
                boolean cachedUniform = false;
                boolean goingUp = dir == Direction.UP;
                int i = 0;
                while (i < maxSteps) {
                    if (target.test(level, m)) {
                        return chunking$applyPlacement(mods, nextIdx, ctx, random, m.getX(), m.getY(), m.getZ(), feat, mutablePool);
                    }
                    int curY = m.getY();
                    int secIdx = (curY >> 4) - minSectionY;
                    if (secIdx != cachedSecIdx) {
                        cachedSecIdx = secIdx;
                        cachedUniform = secIdx >= 0 && secIdx < sections.length
                                && chunking$isUniformSection(sections[secIdx]);
                    }
                    if (cachedUniform) {
                        // Uniform section with allowed(curY)==true && target(curY)==false: skip to section edge or maxSteps.
                        int rem = maxSteps - i - 1;
                        if (goingUp) {
                            int secMaxY = ((secIdx + minSectionY) << 4) + 15;
                            int endY = Math.min(secMaxY, curY + rem);
                            int nextY = endY + 1;
                            i += (endY - curY) + 1;
                            if (level.isOutsideBuildHeight(nextY)) {
                                return false;
                            }
                            m.setY(nextY);
                            if (nextY > secMaxY && !allowed.test(level, m)) {
                                break;
                            }
                        } else {
                            int secMinY = (secIdx + minSectionY) << 4;
                            int endY = Math.max(secMinY, curY - rem);
                            int nextY = endY - 1;
                            i += (curY - endY) + 1;
                            if (level.isOutsideBuildHeight(nextY)) {
                                return false;
                            }
                            m.setY(nextY);
                            if (nextY < secMinY && !allowed.test(level, m)) {
                                break;
                            }
                        }
                        continue;
                    }
                    int nextY = goingUp ? curY + 1 : curY - 1;
                    i++;
                    if (level.isOutsideBuildHeight(nextY)) {
                        return false;
                    }
                    m.setY(nextY);
                    if (!allowed.test(level, m)) {
                        break;
                    }
                }
                if (target.test(level, m)) {
                    return chunking$applyPlacement(mods, nextIdx, ctx, random, m.getX(), m.getY(), m.getZ(), feat, mutablePool);
                }
                return false;
            }
            for (int i = 0; i < maxSteps; i++) {
                if (target.test(level, m)) {
                    return chunking$applyPlacement(mods, nextIdx, ctx, random, m.getX(), m.getY(), m.getZ(), feat, mutablePool);
                }
                m.move(dir);
                if (level.isOutsideBuildHeight(m.getY())) {
                    return false;
                }
                if (!allowed.test(level, m)) {
                    break;
                }
            }
            if (target.test(level, m)) {
                return chunking$applyPlacement(mods, nextIdx, ctx, random, m.getX(), m.getY(), m.getZ(), feat, mutablePool);
            }
            return false;
        }
        }
        boolean placed = false;
        try (Stream<BlockPos> stream = mod.getPositions(ctx, random, new BlockPos(px, py, pz))) {
            Iterator<BlockPos> it = stream.iterator();
            while (it.hasNext()) {
                BlockPos p = it.next();
                if (chunking$applyPlacement(mods, nextIdx, ctx, random, p.getX(), p.getY(), p.getZ(), feat, mutablePool)) {
                    placed = true;
                }
            }
        }
        return placed;
    }
}
