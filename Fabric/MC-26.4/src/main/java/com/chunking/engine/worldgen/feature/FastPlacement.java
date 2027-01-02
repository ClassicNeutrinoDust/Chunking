package com.chunking.engine.worldgen.feature;

import com.chunking.engine.base.compat.ModCompat;
import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.chunk.access.PalettedContainerAccess;
import com.chunking.engine.worldgen.mixin.accessor.feature.CountOnEveryLayerAccessor;
import com.chunking.engine.worldgen.mixin.accessor.feature.EnvironmentScanPlacementAccessor;
import com.chunking.engine.worldgen.mixin.accessor.feature.HeightRangePlacementAccessor;
import com.chunking.engine.worldgen.mixin.accessor.feature.HeightmapPlacementAccessor;
import com.chunking.engine.worldgen.mixin.accessor.feature.PlacementFilterAccessor;
import com.chunking.engine.worldgen.mixin.accessor.feature.RepeatingPlacementAccessor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.placement.BiomeFilter;
import net.minecraft.world.level.levelgen.placement.FeaturePlacer;
import net.minecraft.world.level.levelgen.placement.InSquarePlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementFilter;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

// section scanner and zero-stream placement fast path (MC 26.3)
public final class FastPlacement {
    public static final class SingleBiomeGuard {
        public boolean active;
        public int minSafeX;
        public int maxSafeX;
        public int minSafeZ;
        public int maxSafeZ;
        public PlacedFeature topFeature;
    }

    public static final ThreadLocal<SingleBiomeGuard> SINGLE_BIOME_GUARD =
            ThreadLocal.withInitial(SingleBiomeGuard::new);

    private static final int POOL_DEPTH = 16;

    private static final ThreadLocal<BlockPos.MutableBlockPos[]> MUTABLE_POOL =
            ThreadLocal.withInitial(() -> {
                BlockPos.MutableBlockPos[] arr = new BlockPos.MutableBlockPos[POOL_DEPTH];
                for (int i = 0; i < POOL_DEPTH; i++) {
                    arr[i] = new BlockPos.MutableBlockPos();
                }
                return arr;
            });

    private static final class CoordBuf {
        int[] data = new int[192];
        int len;

        void push(int x, int y, int z) {
            int l = this.len;
            if (l + 3 > this.data.length) {
                this.data = Arrays.copyOf(this.data, this.data.length << 1);
            }
            this.data[l] = x;
            this.data[l + 1] = y;
            this.data[l + 2] = z;
            this.len = l + 3;
        }
    }

    private static final ThreadLocal<CoordBuf> COORD_BUF = ThreadLocal.withInitial(CoordBuf::new);

    private FastPlacement() {}

    private static BlockPos.MutableBlockPos mutablePos(
            BlockPos.MutableBlockPos[] pool, int depth, int x, int y, int z
    ) {
        BlockPos.MutableBlockPos m = (depth < POOL_DEPTH)
                ? pool[depth]
                : new BlockPos.MutableBlockPos();
        m.set(x, y, z);
        return m;
    }

    private static boolean allModifiersSupported(List<PlacementModifier> mods) {
        for (int i = 0, n = mods.size(); i < n; i++) {
            PlacementModifier mod = mods.get(i);
            if (mod instanceof PlacementFilter) {
                continue;
            }
            if (!ModCompat.isVanillaClass(mod.getClass())) {
                return false;
            }
            if (mod instanceof RepeatingPlacementAccessor
                    || mod instanceof InSquarePlacement
                    || mod instanceof HeightRangePlacementAccessor
                    || mod instanceof HeightmapPlacementAccessor
                    || mod instanceof CountOnEveryLayerAccessor
                    || mod instanceof EnvironmentScanPlacementAccessor) {
                continue;
            }
            return false;
        }
        return true;
    }

    public static void placeWithBiomeCheckFast(
            FeaturePlacer placer,
            WorldGenLevel level,
            ChunkGenerator generator,
            PlacedFeature feature,
            RandomSource random,
            BlockPos origin
    ) {
        if (!ModConfig.PARALLEL_STATUS_TASKS) {
            placer.placeWithBiomeCheck(feature, random, origin);
            return;
        }
        List<PlacementModifier> mods = feature.placement();
        Object rawFeat = feature.feature().value();
        if (mods == null || !(rawFeat instanceof Feature feat) || !allModifiersSupported(mods)) {
            placer.placeWithBiomeCheck(feature, random, origin);
            return;
        }
        PlacementContext ctx = new PlacementContext(level, generator, Optional.of(feature));
        applyPlacement(
                mods, 0, ctx, level, generator, feature, random,
                origin.getX(), origin.getY(), origin.getZ(), feat, MUTABLE_POOL.get()
        );
    }

    private static boolean applyPlacement(
            List<PlacementModifier> mods,
            int idx,
            PlacementContext ctx,
            WorldGenLevel level,
            ChunkGenerator generator,
            PlacedFeature topFeature,
            RandomSource random,
            int px,
            int py,
            int pz,
            Feature feat,
            BlockPos.MutableBlockPos[] mutablePool
    ) {
        if (idx >= mods.size()) {
            SingleBiomeGuard guard = SINGLE_BIOME_GUARD.get();
            boolean prevActive = guard.active;
            if (prevActive) {
                guard.active = false;
            }
            try {
                return feat.place(level, generator, random, new BlockPos(px, py, pz));
            } finally {
                if (prevActive) {
                    guard.active = true;
                }
            }
        }
        PlacementModifier mod = mods.get(idx);
        int nextIdx = idx + 1;
        boolean isVanilla = ModCompat.isVanillaClass(mod.getClass());
        // modded filters bypass stream allocation via PlacementFilterAccessor
        if (mod instanceof PlacementFilter filter) {
            if (mod.getClass() == BiomeFilter.class) {
                SingleBiomeGuard g = SINGLE_BIOME_GUARD.get();
                if (g.active
                        && px >= g.minSafeX && px <= g.maxSafeX
                        && pz >= g.minSafeZ && pz <= g.maxSafeZ
                        && topFeature == g.topFeature) {
                    return applyPlacement(mods, nextIdx, ctx, level, generator, topFeature, random, px, py, pz, feat, mutablePool);
                }
            }
            BlockPos filterPos = isVanilla
                    ? mutablePos(mutablePool, idx, px, py, pz)
                    : new BlockPos(px, py, pz);
            return ((PlacementFilterAccessor) filter).chunking$shouldPlace(ctx, random, filterPos)
                    && applyPlacement(mods, nextIdx, ctx, level, generator, topFeature, random, px, py, pz, feat, mutablePool);
        }
        if (mod instanceof RepeatingPlacementAccessor rep && isVanilla) {
            BlockPos repPos = isVanilla
                    ? mutablePos(mutablePool, idx, px, py, pz)
                    : new BlockPos(px, py, pz);
            int count = rep.chunking$count(random, repPos);
            boolean placed = false;
            for (int i = 0; i < count; i++) {
                if (applyPlacement(mods, nextIdx, ctx, level, generator, topFeature, random, px, py, pz, feat, mutablePool)) {
                    placed = true;
                }
            }
            return placed;
        }
        if (isVanilla) {
            if (mod instanceof InSquarePlacement) {
                int nx = random.nextInt(16) + px;
                int nz = random.nextInt(16) + pz;
                return applyPlacement(mods, nextIdx, ctx, level, generator, topFeature, random, nx, py, nz, feat, mutablePool);
            }
            if (mod instanceof HeightRangePlacementAccessor hr) {
                int y = hr.chunking$getHeight().sample(random, ctx.verticalAnchorContext());
                return applyPlacement(mods, nextIdx, ctx, level, generator, topFeature, random, px, y, pz, feat, mutablePool);
            }
            if (mod instanceof HeightmapPlacementAccessor hm) {
                int y = level.getHeight(hm.chunking$getHeightmap(), px, pz);
                if (y > ctx.getMinY()) {
                    return applyPlacement(mods, nextIdx, ctx, level, generator, topFeature, random, px, y, pz, feat, mutablePool);
                }
                return false;
            }
            if (mod instanceof CountOnEveryLayerAccessor cel) {
                IntProvider countProvider = cel.chunking$getCount();
                CoordBuf buf = COORD_BUF.get();
                int base = buf.len;
                int layer = 0;
                boolean foundAny;
                try {
                    do {
                        foundAny = false;
                        for (int i = 0; i < countProvider.sample(random); i++) {
                            int x = random.nextInt(16) + px;
                            int z = random.nextInt(16) + pz;
                            int maxY = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
                            int groundY = findOnGroundYFast(ctx, x, maxY, z, layer);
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
                        if (applyPlacement(mods, nextIdx, ctx, level, generator, topFeature, random, d[off], d[off + 1], d[off + 2], feat, mutablePool)) {
                            placed = true;
                        }
                    }
                    return placed;
                } finally {
                    buf.len = base;
                }
            }
            if (mod instanceof EnvironmentScanPlacementAccessor env) {
                BlockPos.MutableBlockPos m = mutablePos(mutablePool, idx, px, py, pz);
                BlockPredicate allowed = env.chunking$getAllowedSearchCondition();
                if (!allowed.test(level, m)) {
                    return false;
                }
                BlockPredicate target = env.chunking$getTargetCondition();
                Direction dir = env.chunking$getDirectionOfSearch();
                int maxSteps = env.chunking$getMaxSteps();
                for (int i = 0; i < maxSteps; i++) {
                    if (target.test(level, m)) {
                        return applyPlacement(mods, nextIdx, ctx, level, generator, topFeature, random, m.getX(), m.getY(), m.getZ(), feat, mutablePool);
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
                    return applyPlacement(mods, nextIdx, ctx, level, generator, topFeature, random, m.getX(), m.getY(), m.getZ(), feat, mutablePool);
                }
                return false;
            }
        }
        return false;
    }

    public static boolean isEmpty(BlockState state) {
        return state.isAir() || state.is(Blocks.WATER) || state.is(Blocks.LAVA);
    }

    public static int findOnGroundYFast(PlacementContext ctx, int x, int maxY, int z, int layer) {
        int minY = ctx.getMinY();
        if (maxY < minY + 1) {
            return Integer.MAX_VALUE;
        }
        ChunkAccess chunk = ctx.level().getChunk(SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(z));
        return findOnGroundYFromSections(chunk.getSections(), chunk.getMinY(), minY, x & 15, z & 15, maxY, layer);
    }

    public static int findOnGroundYFromSections(
            LevelChunkSection[] sections,
            int chunkMinY,
            int minY,
            int lx,
            int lz,
            int maxY,
            int layer
    ) {
        if (maxY < minY + 1 || sections.length == 0) {
            return Integer.MAX_VALUE;
        }
        int secCount = sections.length;
        int chunkMaxY = chunkMinY + (secCount << 4) - 1;

        boolean aboveEmpty;
        if (maxY > chunkMaxY || maxY < chunkMinY) {
            aboveEmpty = true;
        } else {
            LevelChunkSection topSec = sections[(maxY - chunkMinY) >> 4];
            aboveEmpty = topSec == null || topSec.hasOnlyAir() || isEmpty(topSec.getStates().get(lx, maxY & 15, lz));
        }

        int belowStartY = Math.min(maxY - 1, chunkMaxY);
        if (belowStartY < minY) {
            return Integer.MAX_VALUE;
        }
        int minSecIdx = Math.max(0, (minY - chunkMinY) >> 4);
        int startSecIdx = (belowStartY - chunkMinY) >> 4;
        int found = 0;

        for (int secIdx = startSecIdx; secIdx >= minSecIdx; secIdx--) {
            LevelChunkSection sec = sections[secIdx];
            if (sec == null || sec.hasOnlyAir()) {
                aboveEmpty = true;
                continue;
            }
            int secMinY = chunkMinY + (secIdx << 4);
            int topLy = (secIdx == startSecIdx) ? (belowStartY - secMinY) : 15;
            int botLy = (secIdx == minSecIdx) ? Math.max(0, minY - secMinY) : 0;
            PalettedContainer<BlockState> states = sec.getStates();
            if ((Object) states instanceof PalettedContainerAccess<?> rawAcc) {
                @SuppressWarnings("unchecked")
                BlockState uniform = ((PalettedContainerAccess<BlockState>) rawAcc).chunking$getSingleUniformValue();
                if (uniform != null) {
                    if (isEmpty(uniform)) {
                        aboveEmpty = true;
                        continue;
                    }
                    if (aboveEmpty && !uniform.is(Blocks.BEDROCK)) {
                        if (found == layer) {
                            return secMinY + topLy + 1;
                        }
                        found++;
                    }
                    aboveEmpty = false;
                    continue;
                }
            }
            for (int ly = topLy; ly >= botLy; ly--) {
                BlockState below = states.get(lx, ly, lz);
                boolean belowEmpty = isEmpty(below);
                if (!belowEmpty && aboveEmpty && !below.is(Blocks.BEDROCK)) {
                    if (found == layer) {
                        return secMinY + ly + 1;
                    }
                    found++;
                }
                aboveEmpty = belowEmpty;
            }
        }
        return Integer.MAX_VALUE;
    }
}
