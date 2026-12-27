package com.chunking.engine.tests;

import com.chunking.engine.benchmark.ChunkyBench;
import com.chunking.engine.io.SectionReader;
import com.chunking.engine.io.SectionWriter;
import com.chunking.engine.io.RegionMask;
import com.chunking.engine.scheduler.FrameGuard;
import com.chunking.engine.scheduler.AreaLock;
import com.chunking.engine.scheduler.TickBudget;
import com.chunking.engine.worldgen.biome.FlatBiomeTree;
import com.chunking.engine.chunk.FastHeightmap;
import com.chunking.engine.worldgen.surface.access.SurfaceConditionAccess;
import com.chunking.engine.worldgen.surface.FastSurface;
import com.mojang.serialization.Codec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.IdMapper;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.SurfaceRules;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static com.chunking.engine.tests.TestAssertions.assertTrue;

/**
 * FlatBiomeTree, surface rules, turbo worldgen, ore vein, and modded structure tests (suites 6, 7, 13, 18).
 */
public final class WorldgenParityTests {
    private WorldgenParityTests() {}

    public static void runAll() throws Exception {
        testFlatRTreeSurfaceRulesAndEnduranceHelpers();
        testTurboWorldgenHelpersParity();
        testOreVeinAndBaseHeightParityGuards();
        testModdedWorldgenAndSpatialStructures();
    }
    public static void testFlatRTreeSurfaceRulesAndEnduranceHelpers() throws Exception {
        HolderLookup.Provider registries = VanillaRegistries.createLookup();
        HolderGetter<MultiNoiseBiomeSourceParameterList> presetGetter =
                registries.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST);
        Climate.ParameterList<Holder<Biome>> overworldParams =
                presetGetter.getOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD).value().parameters();

        Field indexField = Climate.ParameterList.class.getDeclaredField("index");
        indexField.setAccessible(true);
        Object rtree = indexField.get(overworldParams);
        Field rootField = rtree.getClass().getDeclaredField("root");
        rootField.setAccessible(true);
        Object rootNode = rootField.get(rtree);
        Field lastResultField = rtree.getClass().getDeclaredField("lastResult");
        lastResultField.setAccessible(true);
        ThreadLocal<?> rtreeLastResult = (ThreadLocal<?>) lastResultField.get(rtree);

        FlatBiomeTree flat = FlatBiomeTree.buildFromRawRoot(rootNode);
        assertTrue(flat != null, "FlatBiomeTree.buildFromRawRoot returned null");

        SplittableRandom rng = new SplittableRandom(0x5A17_0911L);
        long[] extremes = {-12000L, -10000L, -5000L, 0L, 5000L, 10000L, 12000L};
        for (int i = 0; i < 2000; i++) {
            long t = i < 100 ? extremes[i % extremes.length] : rng.nextLong(-12000L, 12001L);
            long h = i < 100 ? extremes[(i * 3) % extremes.length] : rng.nextLong(-12000L, 12001L);
            long c = i < 100 ? extremes[(i * 5) % extremes.length] : rng.nextLong(-12000L, 12001L);
            long e = i < 100 ? extremes[(i * 7) % extremes.length] : rng.nextLong(-12000L, 12001L);
            long d = i < 100 ? extremes[(i * 2) % extremes.length] : rng.nextLong(-12000L, 12001L);
            long w = i < 100 ? extremes[(i * 4) % extremes.length] : rng.nextLong(-12000L, 12001L);
            rtreeLastResult.remove();
            Object fastBiome = flat.searchFlatRaw(t, h, c, e, d, w);
            Object vanillaBiome = overworldParams.findValue(new Climate.TargetPoint(t, h, c, e, d, w));
            if (fastBiome != vanillaBiome) {
                throw new AssertionError("FlatRTree mismatch at query " + i + ": fast=" + fastBiome + " vanilla=" + vanillaBiome);
            }
        }

        // SurfaceRules LambdaMetafactory singletons, folding, and FlatSequenceRule truncation
        Object alwaysFalse = FastSurface.alwaysFalse();
        Object alwaysTrue = FastSurface.alwaysTrue();
        assertTrue(alwaysFalse != null && alwaysTrue != null, "LambdaMetafactory SurfaceRules$Condition singletons must be non-null");
        Class<?> condCls = Class.forName("net.minecraft.world.level.levelgen.SurfaceRules$Condition");
        Method testMethod = condCls.getMethod("test");
        testMethod.setAccessible(true);
        assertTrue(!((Boolean) testMethod.invoke(alwaysFalse)), "alwaysFalse.test() must be false");
        assertTrue(((Boolean) testMethod.invoke(alwaysTrue)), "alwaysTrue.test() must be true");
        assertTrue(FastSurface.foldNotCondition(alwaysFalse) == alwaysTrue, "not(false) must fold to alwaysTrue");
        assertTrue(FastSurface.foldNotCondition(alwaysTrue) == alwaysFalse, "not(true) must fold to alwaysFalse");
        assertTrue(FastSurface.canBuildNotCondition() && FastSurface.canBuildTestRule(),
                "SurfaceRules constructors (NotCondition / TestRule) must be resolved");
        Object notFalse = FastSurface.newNotCondition(alwaysFalse);
        assertTrue(((Boolean) testMethod.invoke(notFalse)), "NotCondition(alwaysFalse).test() must be true");
        Object stoneRule = FastSurface.evalRuleSource(SurfaceRules.state(Blocks.STONE.defaultBlockState()), null);
        Object builtTestRule = FastSurface.newTestRule(alwaysTrue, stoneRule);
        assertTrue(FastSurface.tryApplyRule(builtTestRule, 0, 64, 0) == Blocks.STONE.defaultBlockState(),
                "TestRule(alwaysTrue, STONE) must apply STONE");
        Object flatSeq = FastSurface.buildFlattenedSequence(
                List.of(
                        FastSurface.dummyNilRuleSource(),
                        FastSurface.dummyUnmatchedRuleSource(),
                        SurfaceRules.state(Blocks.STONE.defaultBlockState()),
                        SurfaceRules.state(Blocks.DIRT.defaultBlockState())
                ),
                null
        );
        assertTrue(flatSeq instanceof FastSurface.FlatSequenceRule fseq && fseq.ruleCount() == 2,
                "FlatSequenceRule must drop NEVER_MATCH_RULE and truncate unreachable rules after unconditional StateRule");
        assertTrue(((FastSurface.FlatSequenceRule) flatSeq).tryApply(3, 64, 5) == Blocks.STONE.defaultBlockState(),
                "FlatSequenceRule.tryApply must return STONE");

        // SpiralCursor exact parity vs buildSquareSpiral across center (100, -50), R=12
        List<ChunkPos> expectedSpiral = ChunkyBench.buildSquareSpiral(100, -50, 12);
        ChunkyBench.SpiralCursor cursor = new ChunkyBench.SpiralCursor(100, -50, 12);
        assertTrue(cursor.totalCount() == expectedSpiral.size(), "SpiralCursor count mismatch");
        for (int i = 0; i < expectedSpiral.size(); i++) {
            assertTrue(cursor.hasNext(), "SpiralCursor ended early at " + i);
            ChunkPos got = cursor.nextChunkPos();
            if (!got.equals(expectedSpiral.get(i))) {
                throw new AssertionError("SpiralCursor mismatch at " + i + ": got=" + got + " exp=" + expectedSpiral.get(i));
            }
        }
        assertTrue(!cursor.hasNext(), "SpiralCursor should be exhausted after R=12");

        // RegionMask across positive and negative coordinates
        RegionMask bitSet = new RegionMask(16);
        int[] coords = {-1000, -33, -32, -31, -1, 0, 1, 31, 32, 33, 1000};
        for (int x : coords) {
            for (int z : coords) {
                assertTrue(!bitSet.contains(x, z), "BitSet must start clear at " + x + "," + z);
                bitSet.add(x, z);
                assertTrue(bitSet.contains(x, z), "BitSet must contain added coords " + x + "," + z);
            }
        }
        assertTrue(!bitSet.contains(-999, 1000), "BitSet must not alias neighboring chunks");
        bitSet.clear();
        assertTrue(!bitSet.contains(1000, 1000), "BitSet clear must reset all regions");

        System.out.println("[PASS] 6. Flat RTree (2000 queries), SurfaceRules Folding, SpiralCursor (625) & RegionBitSet Parity=OK");
    }

    public static void testTurboWorldgenHelpersParity() {
        HolderLookup.Provider registries = VanillaRegistries.createLookup();
        HolderLookup.RegistryLookup<Biome> biomeLookup = registries.lookupOrThrow(Registries.BIOME);
        IdMapper<Holder<Biome>> biomeIdMap = new IdMapper<>();
        biomeLookup.listElements().forEach(biomeIdMap::add);

        Strategy<BlockState> blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        Strategy<Holder<Biome>> biomeStrategy = Strategy.createForBiomes(biomeIdMap);
        Holder<Biome> plainsBiome = biomeLookup.getOrThrow(Biomes.PLAINS);
        net.minecraft.world.level.chunk.PalettedContainerFactory containerFactory =
                new net.minecraft.world.level.chunk.PalettedContainerFactory(
                        blockStrategy, Blocks.AIR.defaultBlockState(), null, biomeStrategy, plainsBiome, null);

        net.minecraft.world.level.LevelHeightAccessor heightAccessor = net.minecraft.world.level.LevelHeightAccessor.create(-64, 384);
        var chunkA = new net.minecraft.world.level.chunk.ProtoChunk(
                new ChunkPos(17, -9), net.minecraft.world.level.chunk.UpgradeData.EMPTY, heightAccessor, containerFactory, null);
        var chunkB = new net.minecraft.world.level.chunk.ProtoChunk(
                new ChunkPos(17, -9), net.minecraft.world.level.chunk.UpgradeData.EMPTY, heightAccessor, containerFactory, null);

        // Verify completely empty chunk parity first
        var hmTypes = java.util.EnumSet.of(
                net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE_WG,
                net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG,
                net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING,
                net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES
        );
        net.minecraft.world.level.levelgen.Heightmap.primeHeightmaps(chunkA, hmTypes);
        FastHeightmap.primeHeightmaps(chunkB, hmTypes);
        for (var t : hmTypes) {
            long[] exp = chunkA.getOrCreateHeightmapUnprimed(t).getRawData();
            long[] got = chunkB.getOrCreateHeightmapUnprimed(t).getRawData();
            if (!java.util.Arrays.equals(exp, got)) {
                throw new AssertionError("Empty-chunk Heightmap parity mismatch for " + t);
            }
        }

        // Populate realistic multi-section terrain: base stone, water columns, cave air, floating leaves, and untouched middle empty sections
        var cPopA = new net.minecraft.world.level.chunk.ProtoChunk(
                new ChunkPos(21, -3), net.minecraft.world.level.chunk.UpgradeData.EMPTY, heightAccessor, containerFactory, null);
        var cPopB = new net.minecraft.world.level.chunk.ProtoChunk(
                new ChunkPos(21, -3), net.minecraft.world.level.chunk.UpgradeData.EMPTY, heightAccessor, containerFactory, null);
        net.minecraft.core.BlockPos.MutableBlockPos mp = new net.minecraft.core.BlockPos.MutableBlockPos();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();
        BlockState leaves = Blocks.OAK_LEAVES.defaultBlockState();
        BlockState caveAir = Blocks.CAVE_AIR.defaultBlockState();
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int baseH = 58 + ((x * 3 + z * 5) & 7);
                for (int y = -16; y <= baseH; y++) {
                    BlockState s = (y >= baseH - 2 && ((x + z) & 3) == 0) ? caveAir : stone;
                    cPopA.getSection(cPopA.getSectionIndex(y)).setBlockState(x, y & 15, z, s, false);
                    cPopB.getSection(cPopB.getSectionIndex(y)).setBlockState(x, y & 15, z, s, false);
                }
                if ((x & 1) == 0 && (z & 1) == 0) {
                    for (int y = baseH + 1; y <= 65; y++) {
                        cPopA.getSection(cPopA.getSectionIndex(y)).setBlockState(x, y & 15, z, water, false);
                        cPopB.getSection(cPopB.getSectionIndex(y)).setBlockState(x, y & 15, z, water, false);
                    }
                }
                if (x == 5 && z == 7) {
                    int ly = 210;
                    cPopA.getSection(cPopA.getSectionIndex(ly)).setBlockState(x, ly & 15, z, leaves, false);
                    cPopB.getSection(cPopB.getSectionIndex(ly)).setBlockState(x, ly & 15, z, leaves, false);
                }
            }
        }
        // Leave column (15, 15) as CAVE_AIR-only around y=200 to verify mixed CAVE_AIR sections match vanilla
        cPopA.getSection(cPopA.getSectionIndex(200)).setBlockState(15, 200 & 15, 15, caveAir, false);
        cPopB.getSection(cPopB.getSectionIndex(200)).setBlockState(15, 200 & 15, 15, caveAir, false);

        net.minecraft.world.level.levelgen.Heightmap.primeHeightmaps(cPopA, hmTypes);
        FastHeightmap.primeHeightmaps(cPopB, hmTypes);
        for (var t : hmTypes) {
            long[] exp = cPopA.getOrCreateHeightmapUnprimed(t).getRawData();
            long[] got = cPopB.getOrCreateHeightmapUnprimed(t).getRawData();
            if (!java.util.Arrays.equals(exp, got)) {
                throw new AssertionError("Populated-chunk Heightmap parity mismatch for " + t);
            }
        }

        // Verify FastTestRule, FastAnd2Rule, and unpacked FlatSequenceRule evaluation
        final boolean[] condFlags = new boolean[]{false, true};
        SurfaceConditionAccess cond0 = () -> condFlags[0];
        SurfaceConditionAccess cond1 = () -> condFlags[1];
        Object dirtRule = FastSurface.evalRuleSource(
                SurfaceRules.state(Blocks.DIRT.defaultBlockState()), null);
        Object grassRule = FastSurface.evalRuleSource(
                SurfaceRules.state(Blocks.GRASS_BLOCK.defaultBlockState()), null);
        Object nestedTest = FastSurface.newTestRule(
                cond0,
                FastSurface.newTestRule(cond1, grassRule)
        );
        assertTrue(nestedTest instanceof FastSurface.FastAnd2Rule,
                "Nested FastTestRule should collapse into FastAnd2Rule");
        Object singleTest = FastSurface.newTestRule(cond1, dirtRule);
        assertTrue(singleTest instanceof FastSurface.FastTestRule,
                "Single condition TestRule should produce FastTestRule");

        assertTrue(FastSurface.tryApplyRule(nestedTest, 0, 64, 0) == null,
                "FastAnd2Rule must return null when first condition is false");
        condFlags[0] = true;
        assertTrue(FastSurface.tryApplyRule(nestedTest, 0, 64, 0) == Blocks.GRASS_BLOCK.defaultBlockState(),
                "FastAnd2Rule must apply GRASS_BLOCK when both conditions are true");
        condFlags[0] = false;

        Object unpackedSeq = FastSurface.buildFlattenedSequence(
                List.of(
                        FastSurface.constRuleSource(nestedTest),
                        FastSurface.constRuleSource(singleTest)
                ),
                null
        );
        assertTrue(unpackedSeq instanceof FastSurface.FlatSequenceRule fseq && fseq.ruleCount() == 2,
                "FlatSequenceRule must retain both fast test rules");
        var fs = (FastSurface.FlatSequenceRule) unpackedSeq;
        assertTrue(fs.tryApply(1, 64, 1) == Blocks.DIRT.defaultBlockState(),
                "FlatSequenceRule fallback when cond0=false, cond1=true must return DIRT");
        condFlags[0] = true;
        assertTrue(fs.tryApply(1, 64, 1) == Blocks.GRASS_BLOCK.defaultBlockState(),
                "FlatSequenceRule when cond0=true, cond1=true must return GRASS_BLOCK");
        condFlags[1] = false;
        assertTrue(fs.tryApply(1, 64, 1) == null,
                "FlatSequenceRule when cond1=false must return null");

        testSurfaceSystemBuildSurfaceParity();

        System.out.println("[PASS] 7. Turbo Worldgen Helpers: Heightmap Empty/Mixed Section Parity & Flat Surface FastTest/FastAnd2 Rules=OK");
    }

    /**
     * Strict bit-exact SurfaceSystem.buildSurface parity test comparing FAST_SURFACE_RULES=false vs true
     * on two identical Overworld ProtoChunks (all 16x384x16 blocks + WORLD_SURFACE_WG/OCEAN_FLOOR_WG heightmaps).
     */
    public static void testSurfaceSystemBuildSurfaceParity() {
        boolean savedFastSurface = com.chunking.engine.base.config.ModConfig.FAST_SURFACE_RULES;
        try {
            long seed = 0x5A17_0911L;
            HolderLookup.Provider registries = VanillaRegistries.createLookup();
            HolderLookup.RegistryLookup<Biome> biomeLookup = registries.lookupOrThrow(Registries.BIOME);
            IdMapper<Holder<Biome>> biomeIdMap = new IdMapper<>();
            biomeLookup.listElements().forEach(biomeIdMap::add);

            Strategy<BlockState> blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
            Strategy<Holder<Biome>> biomeStrategy = Strategy.createForBiomes(biomeIdMap);
            Holder<Biome> plainsBiome = biomeLookup.getOrThrow(Biomes.PLAINS);
            var containerFactory = new net.minecraft.world.level.chunk.PalettedContainerFactory(
                    blockStrategy, Blocks.AIR.defaultBlockState(), null, biomeStrategy, plainsBiome, null);

            HolderGetter<MultiNoiseBiomeSourceParameterList> presetGetter =
                    registries.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST);
            var overworldBiomes = net.minecraft.world.level.biome.MultiNoiseBiomeSource.createFromPreset(
                    presetGetter.getOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD));
            HolderGetter<net.minecraft.world.level.levelgen.NoiseGeneratorSettings> noiseSettingsGetter =
                    registries.lookupOrThrow(Registries.NOISE_SETTINGS);
            Holder<net.minecraft.world.level.levelgen.NoiseGeneratorSettings> overworldSettings =
                    noiseSettingsGetter.getOrThrow(net.minecraft.world.level.levelgen.NoiseGeneratorSettings.OVERWORLD);
            var generator = new net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator(overworldBiomes, overworldSettings);

            var heightAccessor = net.minecraft.world.level.LevelHeightAccessor.create(-64, 384);
            var surfaceCtx = new net.minecraft.world.level.levelgen.WorldGenerationContext(generator, heightAccessor);
            long obfuscatedSeed = net.minecraft.world.level.biome.BiomeManager.obfuscateSeed(seed);
            var structures = new net.minecraft.world.level.StructureManager(
                    null, new net.minecraft.world.level.levelgen.WorldOptions(seed, false, false), null) {
                @Override
                public List<net.minecraft.world.level.levelgen.structure.StructureStart> startsForStructure(
                        ChunkPos pos,
                        java.util.function.Predicate<net.minecraft.world.level.levelgen.structure.Structure> predicate
                ) {
                    return List.of();
                }

                @Override
                public boolean shouldGenerateStructures() {
                    return false;
                }
            };
            var rs = net.minecraft.world.level.levelgen.RandomState.create(
                    registries, net.minecraft.world.level.levelgen.NoiseGeneratorSettings.OVERWORLD, seed);

            ChunkPos pos = new ChunkPos(7, -11);
            var chunkA = new net.minecraft.world.level.chunk.ProtoChunk(
                    pos, net.minecraft.world.level.chunk.UpgradeData.EMPTY, heightAccessor, containerFactory, null);
            generator.createBiomes(rs, net.minecraft.world.level.levelgen.blending.Blender.empty(), structures, chunkA).join();
            chunkA.setPersistedStatus(net.minecraft.world.level.chunk.status.ChunkStatus.BIOMES);
            generator.fillFromNoise(net.minecraft.world.level.levelgen.blending.Blender.empty(), rs, structures, chunkA).join();
            chunkA.setPersistedStatus(net.minecraft.world.level.chunk.status.ChunkStatus.NOISE);

            // Clone sections + biomes + heightmaps into an identical ProtoChunk B.
            var chunkB = new net.minecraft.world.level.chunk.ProtoChunk(
                    pos, net.minecraft.world.level.chunk.UpgradeData.EMPTY, heightAccessor, containerFactory, null);
            var secsA = chunkA.getSections();
            var secsB = chunkB.getSections();
            for (int s = 0; s < secsA.length; s++) {
                var srcSec = secsA[s];
                var dstSec = secsB[s];
                if (!srcSec.hasOnlyAir()) {
                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 16; z++) {
                            for (int x = 0; x < 16; x++) {
                                BlockState state = srcSec.getBlockState(x, y, z);
                                if (!state.isAir()) {
                                    dstSec.setBlockState(x, y, z, state, false);
                                }
                            }
                        }
                    }
                }
                @SuppressWarnings("unchecked")
                PalettedContainer<Holder<Biome>> dstBiomes =
                        (PalettedContainer<Holder<Biome>>) dstSec.getBiomes();
                for (int qy = 0; qy < 4; qy++) {
                    for (int qz = 0; qz < 4; qz++) {
                        for (int qx = 0; qx < 4; qx++) {
                            dstBiomes.getAndSetUnchecked(qx, qy, qz, srcSec.getNoiseBiome(qx, qy, qz));
                        }
                    }
                }
            }
            var hmTypes = java.util.EnumSet.of(
                    net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE_WG,
                    net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG
            );
            net.minecraft.world.level.levelgen.Heightmap.primeHeightmaps(chunkB, hmTypes);
            chunkB.setPersistedStatus(net.minecraft.world.level.chunk.status.ChunkStatus.NOISE);

            com.chunking.engine.base.config.ModConfig.FAST_SURFACE_RULES = false;
            generator.buildSurface(
                    chunkA, surfaceCtx, rs, structures,
                    new net.minecraft.world.level.biome.BiomeManager(chunkA, obfuscatedSeed),
                    net.minecraft.world.level.levelgen.blending.Blender.empty(), new java.util.HashSet<>());

            com.chunking.engine.base.config.ModConfig.FAST_SURFACE_RULES = true;
            generator.buildSurface(
                    chunkB, surfaceCtx, rs, structures,
                    new net.minecraft.world.level.biome.BiomeManager(chunkB, obfuscatedSeed),
                    net.minecraft.world.level.levelgen.blending.Blender.empty(), new java.util.HashSet<>());

            // Assert 100% block-for-block equality across 16x384x16.
            BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
            for (int y = -64; y < 320; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        mp.set(x, y, z);
                        BlockState a = chunkA.getBlockState(mp);
                        BlockState b = chunkB.getBlockState(mp);
                        if (a != b) {
                            throw new AssertionError("SurfaceSystem.buildSurface parity mismatch at ("
                                    + x + "," + y + "," + z + "): baseline=" + a + " fast=" + b);
                        }
                    }
                }
            }

            // Assert exact heightmap parity (WORLD_SURFACE_WG, OCEAN_FLOOR_WG).
            for (var type : hmTypes) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int ha = chunkA.getHeight(type, x, z);
                        int hb = chunkB.getHeight(type, x, z);
                        if (ha != hb) {
                            throw new AssertionError("Heightmap parity mismatch for " + type
                                    + " at (" + x + "," + z + "): baseline=" + ha + " fast=" + hb);
                        }
                    }
                }
            }
        } finally {
            com.chunking.engine.base.config.ModConfig.FAST_SURFACE_RULES = savedFastSurface;
        }
    }

    public static void testOreVeinAndBaseHeightParityGuards() throws Exception {
        java.nio.file.Path mixinPath = java.nio.file.Path.of(
                "src", "main", "java", "com", "chunking", "engine", "noise", "mixin", "NoiseChunkMixin.java");
        String src = java.nio.file.Files.readString(mixinPath);
        assertTrue(!src.contains("x0 = x1 - this.cellWidth"),
                "OreVeinifier corner fill must NOT shift x0 by -cellWidth");
        assertTrue(src.contains("int x0 = this.cellStartBlockX;\n            int x1 = x0 + this.cellWidth;")
                        || src.contains("int x0 = this.cellStartBlockX;\r\n            int x1 = x0 + this.cellWidth;"),
                "OreVeinifier corner fill must pass [cellStartBlockX, cellStartBlockX + cellWidth]");
        assertTrue(src.contains("java.util.Arrays.fill(fullVals, 1.0D);"),
                "cls > 0 must always populate fullVals with 1.0D for iterateNoiseColumn / getBaseHeight parity");
        assertTrue(src.contains("this.chunking$initRouter, this.cellCountXZ <= 1,"),
                "forColumn (cellCountXZ == 1) must route to isolated COLUMN_INTERP_ROLE_CACHE");
        String jitSupportSrc = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src", "main", "java", "com", "chunking", "engine", "noise", "JitSupport.java"));
        assertTrue(jitSupportSrc.contains("columnMode ? COLUMN_INTERP_ROLE_CACHE : INTERP_ROLE_CACHE"),
                "forColumn (cellCountXZ == 1) must not poison INTERP_ROLE_CACHE for full chunks");

        // Wave 3: FastStructureDataFix parity + mixin registration + zero non-static @Unique inline initializers
        String wgMixinsJson = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src", "main", "resources", "mixins", "chunking.worldgen.mixins.json"));
        assertTrue(wgMixinsJson.contains("\"structure.TemplateSourceMixin\""),
                "TemplateSourceMixin must be registered in chunking.worldgen.mixins.json");
        assertTrue(wgMixinsJson.contains("\"feature.CaveWorldCarverMixin\""),
                "CaveWorldCarverMixin must be registered in chunking.worldgen.mixins.json");
        assertTrue(wgMixinsJson.contains("\"accessor.random.Xoroshiro128PlusPlusAccessor\""),
                "Xoroshiro128PlusPlusAccessor must be registered in chunking.worldgen.mixins.json");
        assertTrue(wgMixinsJson.contains("\"random.XoroshiroRandomSourceMixin\""),
                "XoroshiroRandomSourceMixin must be registered in chunking.worldgen.mixins.json");
        String noiseMixinsJson = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src", "main", "resources", "mixins", "chunking.noise.mixins.json"));
        assertTrue(noiseMixinsJson.contains("\"DensitySplineCoordinateMixin\""),
                "DensitySplineCoordinateMixin must be registered in chunking.noise.mixins.json");
        String chunkMixinsJson = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src", "main", "resources", "mixins", "chunking.chunk.mixins.json"));
        assertTrue(chunkMixinsJson.contains("\"block.VineBlockMixin\""),
                "VineBlockMixin must be registered in chunking.chunk.mixins.json");

        String[] wave3Mixins = {
                "src/main/java/com/chunking/engine/worldgen/mixin/feature/WorldCarverMixin.java",
                "src/main/java/com/chunking/engine/noise/mixin/NoiseInterpolatorMixin.java",
                "src/main/java/com/chunking/engine/noise/mixin/DensityRecursiveVisitorMixin.java",
                "src/main/java/com/chunking/engine/chunk/mixin/CarvingMaskMixin.java",
                "src/main/java/com/chunking/engine/worldgen/mixin/feature/OreFeatureMixin.java",
                "src/main/java/com/chunking/engine/chunk/mixin/block/VineBlockMixin.java",
                "src/main/java/com/chunking/engine/worldgen/mixin/feature/CaveWorldCarverMixin.java",
                "src/main/java/com/chunking/engine/worldgen/mixin/random/XoroshiroRandomSourceMixin.java",
                "src/main/java/com/chunking/engine/noise/mixin/DensitySplineCoordinateMixin.java",
                "src/main/java/com/chunking/engine/noise/mixin/CubicSplineMultipointMixin.java",
                "src/main/java/com/chunking/engine/noise/mixin/NoiseBasedAquiferMixin.java",
                "src/main/java/com/chunking/engine/noise/mixin/BeardifierMixin.java",
                "src/main/java/com/chunking/engine/noise/mixin/NoiseChunkMixin.java"
        };
        java.util.regex.Pattern nonStaticUniqueInit =
                java.util.regex.Pattern.compile("@Unique\\s+(?:private|protected|public)\\s+(?!static\\b)[^;=(]+=");
        for (String rel : wave3Mixins) {
            String ms = java.nio.file.Files.readString(java.nio.file.Path.of(rel));
            assertTrue(!nonStaticUniqueInit.matcher(ms).find(),
                    "Non-static @Unique inline initializer forbidden by JEP 513 in " + rel);
        }

        // Synthetic FastStructureDataFix V2 parity test: blocks + entities + palette cache + 0-DFU bypass
        com.chunking.engine.worldgen.structure.FastStructureDataFix.clearPaletteCacheForTest();
        java.util.function.UnaryOperator<net.minecraft.nbt.CompoundTag> fakeUpdater = t -> {
            net.minecraft.nbt.ListTag blks = t.getListOrEmpty("blocks");
            for (int i = 0; i < blks.size(); i++) {
                net.minecraft.nbt.CompoundTag b = (net.minecraft.nbt.CompoundTag) blks.get(i);
                if (b.contains("nbt")) {
                    net.minecraft.nbt.CompoundTag be = b.getCompoundOrEmpty("nbt");
                    be.putBoolean("upgraded", true);
                    b.put("nbt", be);
                }
            }
            net.minecraft.nbt.ListTag ents = t.getListOrEmpty("entities");
            for (int i = 0; i < ents.size(); i++) {
                net.minecraft.nbt.CompoundTag e = (net.minecraft.nbt.CompoundTag) ents.get(i);
                if (e.contains("nbt")) {
                    net.minecraft.nbt.CompoundTag en = e.getCompoundOrEmpty("nbt");
                    en.putBoolean("ent_upgraded", true);
                    e.put("nbt", en);
                }
            }
            net.minecraft.nbt.ListTag pal = t.getListOrEmpty("palette");
            for (int i = 0; i < pal.size(); i++) {
                net.minecraft.nbt.CompoundTag p = (net.minecraft.nbt.CompoundTag) pal.get(i);
                if ("minecraft:grass".equals(p.getStringOr("Name", ""))) {
                    p.putString("Name", "minecraft:short_grass");
                }
            }
            t.putInt("DataVersion", 4903);
            return t;
        };

        // 1) First structure: 200 blocks (0 NBT), 20 palette entries, 5 entities (0 NBT) -> caches all 20 palette entries
        net.minecraft.nbt.CompoundTag s1 = new net.minecraft.nbt.CompoundTag();
        s1.putInt("DataVersion", 3465);
        net.minecraft.nbt.ListTag s1Blocks = new net.minecraft.nbt.ListTag();
        for (int i = 0; i < 200; i++) {
            net.minecraft.nbt.CompoundTag b = new net.minecraft.nbt.CompoundTag();
            b.putInt("state", i % 20);
            s1Blocks.add(b);
        }
        s1.put("blocks", s1Blocks);
        net.minecraft.nbt.ListTag s1Ents = new net.minecraft.nbt.ListTag();
        for (int i = 0; i < 5; i++) {
            net.minecraft.nbt.CompoundTag e = new net.minecraft.nbt.CompoundTag();
            e.putInt("id", i);
            s1Ents.add(e);
        }
        s1.put("entities", s1Ents);
        net.minecraft.nbt.ListTag s1Pal = new net.minecraft.nbt.ListTag();
        for (int i = 0; i < 20; i++) {
            net.minecraft.nbt.CompoundTag p = new net.minecraft.nbt.CompoundTag();
            p.putString("Name", i == 3 ? "minecraft:grass" : "minecraft:stone_" + i);
            s1Pal.add(p);
        }
        net.minecraft.nbt.ListTag s1BlocksOrig = s1Blocks.copy();
        net.minecraft.nbt.ListTag s1EntsOrig = s1Ents.copy();
        net.minecraft.nbt.ListTag s1PalOrig = s1Pal.copy();
        s1.put("palette", s1Pal);
        net.minecraft.nbt.CompoundTag s1Ref = fakeUpdater.apply(s1.copy());
        int[] s1PalSeen = new int[1];
        net.minecraft.nbt.CompoundTag s1Fast = com.chunking.engine.worldgen.structure.FastStructureDataFix.updateStructureTag(
                s1, 3465, 4903, t -> {
                    s1PalSeen[0] = t.getListOrEmpty("palette").size();
                    return fakeUpdater.apply(t);
                });
        assertTrue(s1PalSeen[0] == 20, "First structure must send 20 palette entries to DFU");
        s1Fast.putInt("DataVersion", 4903);
        assertTrue(s1Fast.equals(s1Ref), "First structure output must match vanilla updater exactly");

        // 2) Second structure: same palette + 0 NBT blocks/entities -> 0-DFU bypass!
        net.minecraft.nbt.CompoundTag s2 = new net.minecraft.nbt.CompoundTag();
        s2.putInt("DataVersion", 3465);
        s2.put("blocks", s1BlocksOrig.copy());
        s2.put("entities", s1EntsOrig.copy());
        s2.put("palette", s1PalOrig.copy());
        net.minecraft.nbt.CompoundTag s2Ref = fakeUpdater.apply(s2.copy());
        int[] s2Calls = new int[1];
        net.minecraft.nbt.CompoundTag s2Fast = com.chunking.engine.worldgen.structure.FastStructureDataFix.updateStructureTag(
                s2, 3465, 4903, t -> {
                    s2Calls[0]++;
                    return fakeUpdater.apply(t);
                });
        assertTrue(s2Calls[0] == 0, "Fully cached structure with 0 NBT blocks/entities must bypass DFU (calls=0)");
        s2Fast.putInt("DataVersion", 4903);
        assertTrue(s2Fast.equals(s2Ref), "0-DFU bypass output must match vanilla updater exactly");

        // 3) Third structure: mixed cached/uncached palette + 3 NBT blocks + 1 NBT entity
        net.minecraft.nbt.CompoundTag s3 = new net.minecraft.nbt.CompoundTag();
        s3.putInt("DataVersion", 3465);
        net.minecraft.nbt.ListTag s3Blocks = s1BlocksOrig.copy();
        for (int idx : new int[]{3, 42, 199}) {
            net.minecraft.nbt.CompoundTag be = new net.minecraft.nbt.CompoundTag();
            be.putString("id", "minecraft:chest");
            ((net.minecraft.nbt.CompoundTag) s3Blocks.get(idx)).put("nbt", be);
        }
        s3.put("blocks", s3Blocks);
        net.minecraft.nbt.ListTag s3Ents = s1EntsOrig.copy();
        net.minecraft.nbt.CompoundTag entNbt = new net.minecraft.nbt.CompoundTag();
        entNbt.putString("id", "minecraft:villager");
        ((net.minecraft.nbt.CompoundTag) s3Ents.get(2)).put("nbt", entNbt);
        s3.put("entities", s3Ents);
        net.minecraft.nbt.ListTag s3Pal = s1PalOrig.copy();
        net.minecraft.nbt.CompoundTag newPal = new net.minecraft.nbt.CompoundTag();
        newPal.putString("Name", "minecraft:new_uncached_block");
        s3Pal.add(newPal);
        s3.put("palette", s3Pal);
        net.minecraft.nbt.CompoundTag s3Ref = fakeUpdater.apply(s3.copy());
        int[] s3Seen = new int[3];
        net.minecraft.nbt.CompoundTag s3Fast = com.chunking.engine.worldgen.structure.FastStructureDataFix.updateStructureTag(
                s3, 3465, 4903, t -> {
                    s3Seen[0] = t.getListOrEmpty("blocks").size();
                    s3Seen[1] = t.getListOrEmpty("entities").size();
                    s3Seen[2] = t.getListOrEmpty("palette").size();
                    return fakeUpdater.apply(t);
                });
        assertTrue(s3Seen[0] == 1 && s3Seen[1] == 1 && s3Seen[2] == 1,
                "Mixed structure with 3 identical chests should only send (1 unique block, 1 entity, 1 palette), got ("
                        + s3Seen[0] + "," + s3Seen[1] + "," + s3Seen[2] + ")");
        assertTrue(s3Fast.equals(s3Ref), "Mixed structure output must match vanilla updater exactly");

        // Fallback test when updater changes block list length
        net.minecraft.nbt.CompoundTag fbTag = s3.copy();
        fbTag.putInt("DataVersion", 3465);
        int[] calls = new int[1];
        net.minecraft.nbt.CompoundTag fbOut = com.chunking.engine.worldgen.structure.FastStructureDataFix.updateStructureTag(
                fbTag, 3465, 4903, t -> {
                    calls[0]++;
                    if (calls[0] == 1) {
                        net.minecraft.nbt.ListTag blks = t.getListOrEmpty("blocks");
                        blks.remove(0);
                        t.put("blocks", blks);
                    }
                    return t;
                });
        assertTrue(calls[0] == 2, "FastStructureDataFix must fall back to full update on size mismatch");
        assertTrue(fbOut.getListOrEmpty("blocks").size() == 200, "Fallback must restore all 200 blocks");

        // 4) Empty palette regression test (trek:monster_room/empty)
        net.minecraft.nbt.CompoundTag emptyPalTag = new net.minecraft.nbt.CompoundTag();
        emptyPalTag.putInt("DataVersion", 3465);
        emptyPalTag.put("palette", new net.minecraft.nbt.ListTag());
        emptyPalTag.put("blocks", new net.minecraft.nbt.ListTag());
        int[] emptyCalls = new int[1];
        net.minecraft.nbt.CompoundTag emptyOut = com.chunking.engine.worldgen.structure.FastStructureDataFix.updateStructureTag(
                emptyPalTag, 3465, 4903, t -> {
                    emptyCalls[0]++;
                    return t;
                });
        assertTrue(emptyCalls[0] == 0 && emptyOut.getListOrEmpty("palette").isEmpty(),
                "Empty palette structure must bypass DFU cleanly without NPE");

        // 5) BlockEntity & Entity NBT caching + in-structure dedup + removal sentinel parity
        com.chunking.engine.worldgen.structure.FastStructureDataFix.clearPaletteCacheForTest();
        java.util.function.UnaryOperator<net.minecraft.nbt.CompoundTag> beUpdater = t -> {
            net.minecraft.nbt.ListTag blks = t.getListOrEmpty("blocks");
            for (int i = 0; i < blks.size(); i++) {
                net.minecraft.nbt.CompoundTag b = (net.minecraft.nbt.CompoundTag) blks.get(i);
                if (b.contains("nbt")) {
                    net.minecraft.nbt.CompoundTag be = b.getCompoundOrEmpty("nbt");
                    if ("minecraft:old_removed_be".equals(be.getStringOr("id", ""))) {
                        b.remove("nbt");
                    } else {
                        be.putBoolean("upgraded", true);
                        b.put("nbt", be);
                    }
                }
            }
            net.minecraft.nbt.ListTag ents = t.getListOrEmpty("entities");
            for (int i = 0; i < ents.size(); i++) {
                net.minecraft.nbt.CompoundTag e = (net.minecraft.nbt.CompoundTag) ents.get(i);
                if (e.contains("nbt")) {
                    net.minecraft.nbt.CompoundTag en = e.getCompoundOrEmpty("nbt");
                    en.putBoolean("ent_upgraded", true);
                    e.put("nbt", en);
                }
            }
            t.putInt("DataVersion", 4903);
            return t;
        };

        net.minecraft.nbt.CompoundTag sA = new net.minecraft.nbt.CompoundTag();
        sA.putInt("DataVersion", 3465);
        net.minecraft.nbt.ListTag aBlocks = new net.minecraft.nbt.ListTag();
        for (int i = 0; i < 20; i++) {
            net.minecraft.nbt.CompoundTag b = new net.minecraft.nbt.CompoundTag();
            b.putInt("state", 0);
            net.minecraft.nbt.CompoundTag be = new net.minecraft.nbt.CompoundTag();
            be.putString("id", "minecraft:chest");
            b.put("nbt", be);
            aBlocks.add(b);
        }
        for (int i = 0; i < 2; i++) {
            net.minecraft.nbt.CompoundTag b = new net.minecraft.nbt.CompoundTag();
            b.putInt("state", 1);
            net.minecraft.nbt.CompoundTag be = new net.minecraft.nbt.CompoundTag();
            be.putString("id", "minecraft:old_removed_be");
            b.put("nbt", be);
            aBlocks.add(b);
        }
        sA.put("blocks", aBlocks);
        net.minecraft.nbt.ListTag aEnts = new net.minecraft.nbt.ListTag();
        for (int i = 0; i < 3; i++) {
            net.minecraft.nbt.CompoundTag e = new net.minecraft.nbt.CompoundTag();
            net.minecraft.nbt.CompoundTag en = new net.minecraft.nbt.CompoundTag();
            en.putString("id", "minecraft:villager");
            e.put("nbt", en);
            aEnts.add(e);
        }
        sA.put("entities", aEnts);
        net.minecraft.nbt.CompoundTag sB = sA.copy();
        net.minecraft.nbt.CompoundTag sARef = beUpdater.apply(sA.copy());
        int[] sASeen = new int[2];
        net.minecraft.nbt.CompoundTag sAFast = com.chunking.engine.worldgen.structure.FastStructureDataFix.updateStructureTag(
                sA, 3465, 4903, t -> {
                    sASeen[0] = t.getListOrEmpty("blocks").size();
                    sASeen[1] = t.getListOrEmpty("entities").size();
                    return beUpdater.apply(t);
                });
        assertTrue(sASeen[0] == 2 && sASeen[1] == 1,
                "In-structure dedup should only send (2 unique blocks, 1 unique entity), got ("
                        + sASeen[0] + "," + sASeen[1] + ")");
        assertTrue(sAFast.equals(sARef), "Structure A dedup output must match vanilla updater exactly");

        net.minecraft.nbt.CompoundTag sBRef = beUpdater.apply(sB.copy());
        int[] sBCalls = new int[1];
        net.minecraft.nbt.CompoundTag sBFast = com.chunking.engine.worldgen.structure.FastStructureDataFix.updateStructureTag(
                sB, 3465, 4903, t -> {
                    sBCalls[0]++;
                    return beUpdater.apply(t);
                });
        assertTrue(sBCalls[0] == 0, "Structure B must hit 0-DFU bypass across cached BEs/entities");
        sBFast.putInt("DataVersion", 4903);
        assertTrue(sBFast.equals(sBRef), "Structure B cached output (including removed NBT sentinel) must match vanilla exactly");

        // 6) Wave 6 XoroshiroRandomSource seed upgrade & positional factory parity
        long[] testSeeds = {0L, 1L, -1L, 114862964781274189L, Long.MIN_VALUE, Long.MAX_VALUE};
        for (long seed : testSeeds) {
            var expected = net.minecraft.world.level.levelgen.RandomSupport.upgradeSeedTo128bit(seed);
            long unmixedLo = seed ^ net.minecraft.world.level.levelgen.RandomSupport.SILVER_RATIO_64;
            long unmixedHi = unmixedLo + net.minecraft.world.level.levelgen.RandomSupport.GOLDEN_RATIO_64;
            long gotLo = net.minecraft.world.level.levelgen.RandomSupport.mixStafford13(unmixedLo);
            long gotHi = net.minecraft.world.level.levelgen.RandomSupport.mixStafford13(unmixedHi);
            assertTrue(gotLo == expected.seedLo() && gotHi == expected.seedHi(),
                    "Xoroshiro setSeed 128-bit upgrade mismatch for seed=" + seed);
        }
        var baseFactory = new net.minecraft.world.level.levelgen.XoroshiroRandomSource(12345L).forkPositional();
        int[][] posSamples = {{0, 0, 0}, {13, -5, 29}, {-1024, 64, 512}, {6250, -3, 6220}};
        for (int[] p : posSamples) {
            var rVanilla = baseFactory.at(p[0], p[1], p[2]);
            var rZero = new net.minecraft.world.level.levelgen.XoroshiroRandomSource(
                    net.minecraft.util.Mth.getSeed(p[0], p[1], p[2]) ^
                            net.minecraft.world.level.levelgen.RandomSupport.upgradeSeedTo128bit(12345L).seedLo(),
                    net.minecraft.world.level.levelgen.RandomSupport.upgradeSeedTo128bit(12345L).seedHi());
            // Verify positional seed derivation matches exact RandomSupport sequence
            var expectedPos = new net.minecraft.world.level.levelgen.XoroshiroRandomSource(
                    net.minecraft.world.level.levelgen.RandomSupport.upgradeSeedTo128bit(12345L));
            var rCheck = expectedPos.forkPositional().at(p[0], p[1], p[2]);
            assertTrue(rVanilla.nextLong() == rCheck.nextLong()
                    && rVanilla.nextInt(10) == rCheck.nextInt(10)
                    && Double.doubleToRawLongBits(rVanilla.nextGaussian()) == Double.doubleToRawLongBits(rCheck.nextGaussian()),
                    "Xoroshiro positional parity mismatch at (" + p[0] + "," + p[1] + "," + p[2] + ")");
            // If Chunking mixins are active in the test JVM, also verify XoroshiroAccess.reset128 directly
            if (rZero instanceof com.chunking.engine.worldgen.random.XoroshiroAccess xa) {
                var rRef = baseFactory.at(p[0], p[1], p[2]);
                var up = net.minecraft.world.level.levelgen.RandomSupport.upgradeSeedTo128bit(12345L);
                xa.chunking$reset128(net.minecraft.util.Mth.getSeed(p[0], p[1], p[2]) ^ up.seedLo(), up.seedHi());
                assertTrue(rZero.nextLong() == rRef.nextLong()
                        && rZero.nextInt(10) == rRef.nextInt(10)
                        && Double.doubleToRawLongBits(rZero.nextGaussian()) == Double.doubleToRawLongBits(rRef.nextGaussian()),
                        "XoroshiroAccess.reset128 mismatch at (" + p[0] + "," + p[1] + "," + p[2] + ")");
                rZero.setSeed(seedForResetCheck(p[0], p[1], p[2]));
                var rSetRef = new net.minecraft.world.level.levelgen.XoroshiroRandomSource(seedForResetCheck(p[0], p[1], p[2]));
                assertTrue(rZero.nextLong() == rSetRef.nextLong()
                        && rZero.nextInt(10) == rSetRef.nextInt(10),
                        "XoroshiroRandomSource.setSeed overwrite mismatch");
            }
        }
        // Verify CubicSplineMultipointMixin & DensitySplineCoordinateMixin identity preservation
        var dfConst = net.minecraft.world.level.levelgen.DensityFunctions.constant(0.5D);
        var coord = new net.minecraft.world.level.levelgen.DensityFunctions.Spline.Coordinate(dfConst);
        var coordMapped = coord.mapChildren(df -> df);
        assertTrue(coordMapped.function() == dfConst, "Spline.Coordinate.mapChildren must preserve child identity");
        var leafSpline = net.minecraft.util.CubicSpline.builder(coord)
                .addPoint(0.0F, 1.0F, 0.0F)
                .addPoint(1.0F, 2.0F, 0.0F)
                .build();
        var mappedLeaf = leafSpline.mapCoordinates(c -> c);
        assertTrue(mappedLeaf.minValue() == leafSpline.minValue() && mappedLeaf.maxValue() == leafSpline.maxValue(),
                "CubicSpline.mapCoordinates identity bounds mismatch");
        if (com.chunking.engine.base.config.ModConfig.SIMD_NOISE
                && leafSpline instanceof net.minecraft.util.CubicSpline.Multipoint<?>) {
            // Confirm mixin source contains lazy array allocation & oldVals reuse
            String csSrc = java.nio.file.Files.readString(java.nio.file.Path.of(
                    "src/main/java/com/chunking/engine/noise/mixin/CubicSplineMultipointMixin.java"));
            assertTrue(csSrc.contains("CubicSpline<I>[] arr = null;") && csSrc.contains("? oldVals :"),
                    "CubicSplineMultipointMixin must lazily allocate child array and reuse oldVals on leaves");
        }

        System.out.println("[PASS] 13. OreVeinifier & BaseHeight Parity Guards: x0/x1 bounds + cls>0 fullVals + forColumn isolation + Wave 5 FastStructureDataFix V3 + Wave 6 Xoroshiro/Spline=OK");
    }

    private static long seedForResetCheck(int x, int y, int z) {
        return ((long) x * 341873128712L) ^ ((long) y * 132897987541L) ^ ((long) z * 42317861L);
    }

    public static void testModdedWorldgenAndSpatialStructures() throws Exception {
        // 1. BoxTree parity vs brute-force AABB overlap (250 boxes + straddlers)
        {
            var octree = new com.chunking.engine.worldgen.structure.BoxTree(-128.0D, -64.0D, -128.0D, 128.0D, 128.0D, 128.0D);
            List<net.minecraft.world.phys.AABB> ref = new ArrayList<>();
            SplittableRandom rng = new SplittableRandom(0x26_0C73L);
            // Include straddler boxes crossing all 3 midplanes
            net.minecraft.world.phys.AABB straddler = new net.minecraft.world.phys.AABB(-10, -10, -10, 10, 40, 10);
            octree.add(straddler);
            ref.add(straddler);
            for (int i = 0; i < 240; i++) {
                double x0 = rng.nextInt(-120, 110);
                double y0 = rng.nextInt(-60, 110);
                double z0 = rng.nextInt(-120, 110);
                net.minecraft.world.phys.AABB box = new net.minecraft.world.phys.AABB(
                        x0, y0, z0, x0 + rng.nextInt(2, 14), y0 + rng.nextInt(2, 14), z0 + rng.nextInt(2, 14));
                octree.add(box);
                ref.add(box);
            }
            assertTrue(octree.size() == ref.size(), "BoxOctree size mismatch");
            assertTrue(octree.withinBoundsXZ(-128.0D, 128.0D, -128.0D, 128.0D), "withinBoundsXZ boundary");
            assertTrue(!octree.withinBoundsXZ(-129.0D, 10.0D, 0.0D, 10.0D), "withinBoundsXZ out-of-bounds");
            for (int q = 0; q < 500; q++) {
                double x0 = rng.nextInt(-135, 130);
                double y0 = rng.nextInt(-70, 130);
                double z0 = rng.nextInt(-135, 130);
                net.minecraft.world.phys.AABB query = new net.minecraft.world.phys.AABB(
                        x0, y0, z0, x0 + rng.nextInt(1, 16), y0 + rng.nextInt(1, 16), z0 + rng.nextInt(1, 16));
                boolean expectedHit = false;
                for (net.minecraft.world.phys.AABB b : ref) {
                    if (query.minX < b.maxX && query.maxX > b.minX
                            && query.minY < b.maxY && query.maxY > b.minY
                            && query.minZ < b.maxZ && query.maxZ > b.minZ) {
                        expectedHit = true;
                        break;
                    }
                }
                boolean actualHit = octree.intersects(query);
                assertTrue(actualHit == expectedHit, "BoxOctree intersects mismatch at q=" + q);
                boolean expectedCanPlace = query.minX >= -128.0D && query.maxX <= 128.0D
                        && query.minY >= -64.0D && query.maxY <= 128.0D
                        && query.minZ >= -128.0D && query.maxZ <= 128.0D
                        && !expectedHit;
                assertTrue(octree.canPlace(query) == expectedCanPlace, "BoxOctree canPlace mismatch at q=" + q);
            }
        }

        // 2. TemplateGrid exact inverseTransformBounds + multi-cell order parity
        {
            List<net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo> blocks =
                    new ArrayList<>();
            BlockState stone = Blocks.STONE.defaultBlockState();
            BlockState oak = Blocks.OAK_PLANKS.defaultBlockState();
            for (int x = 0; x < 24; x++) {
                for (int z = 0; z < 24; z++) {
                    for (int y = 0; y < 3; y++) {
                        if (((x + y + z) & 1) == 0) {
                            blocks.add(new net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo(
                                    new BlockPos(x, y, z), (y == 0 ? stone : oak), null));
                        }
                    }
                }
            }
            var spatial = com.chunking.engine.worldgen.structure.TemplateGrid.build(blocks);
            assertTrue(spatial != null, "SpatialStructurePalette build returned null for >= 64 blocks");

            BlockPos origin = new BlockPos(100, 64, -200);
            BlockPos pivot = new BlockPos(7, 0, 11);
            var mirrors = net.minecraft.world.level.block.Mirror.values();
            var rotations = net.minecraft.world.level.block.Rotation.values();
            var worldBoxes = new net.minecraft.world.level.levelgen.structure.BoundingBox[]{
                    new net.minecraft.world.level.levelgen.structure.BoundingBox(96, 64, -208, 111, 66, -193),
                    new net.minecraft.world.level.levelgen.structure.BoundingBox(108, 65, -202, 123, 66, -187),
                    new net.minecraft.world.level.levelgen.structure.BoundingBox(80, 64, -220, 99, 66, -201),
                    new net.minecraft.world.level.levelgen.structure.BoundingBox(500, 64, 500, 515, 70, 515)
            };
            for (var mirror : mirrors) {
                for (var rot : rotations) {
                    for (var wb : worldBoxes) {
                        var settings = new net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings()
                                .setMirror(mirror)
                                .setRotation(rot)
                                .setRotationPivot(pivot)
                                .setBoundingBox(wb);
                        var got = spatial.query(origin, settings);
                        List<net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo> exp =
                                new ArrayList<>();
                        for (var info : blocks) {
                            BlockPos wp = net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate
                                    .calculateRelativePosition(settings, info.pos()).offset(origin);
                            if (wb.isInside(wp)) {
                                exp.add(info);
                            }
                        }
                        assertTrue(got.size() == exp.size(),
                                "SpatialStructurePalette count mismatch (" + mirror + "," + rot + "): " + got.size() + " vs " + exp.size());
                        for (int i = 0; i < exp.size(); i++) {
                            assertTrue(got.get(i) == exp.get(i),
                                    "SpatialStructurePalette order/identity mismatch at " + i + " (" + mirror + "," + rot + ")");
                        }
                    }
                }
            }
        }

        // 3. Self-verifying mod DF interval bounds + 2-level classifyRange
        {
            DensityFunction validDf = new ValidModDf(-3.0D, -0.5D);
            var estValid = com.chunking.engine.noise.CellSkipper.compile(
                    null, List.of(), List.of(), validDf, true, null, 4);
            assertTrue(estValid != null, "Valid finite mod DF must compile interval estimator");
            assertTrue(!com.chunking.engine.noise.CellSkipper.isModDensityFunctionQuarantined(ValidModDf.class),
                    "ValidModDf must not be quarantined");
            assertTrue(estValid.classifyCell(0, 64, 0, 8) == -1,
                    "Valid negative mod DF must classify cell as -1");
            assertTrue(estValid.classifyRange(0, 64, 79, 0) == -1,
                    "Valid negative mod DF must classify 16-block range as -1");

            DensityFunction lyingDf = new LyingModDf();
            var estLying = com.chunking.engine.noise.CellSkipper.compile(
                    null, List.of(), List.of(), lyingDf, true, null, 4);
            assertTrue(com.chunking.engine.noise.CellSkipper.isModDensityFunctionQuarantined(LyingModDf.class),
                    "Static probe must quarantine LyingModDf whose compute() violates [minValue, maxValue]");
            if (estLying != null) {
                assertTrue(estLying.classifyCell(0, 64, 0, 8) == 0,
                        "Quarantined LyingModDf must never skip cells");
            }

            DensityFunction liveLyingDf = new LiveLyingModDf();
            var estLive = com.chunking.engine.noise.CellSkipper.compile(
                    null, List.of(), List.of(), liveLyingDf, true, null, 4);
            assertTrue(estLive != null && estLive.hasUnverifiedModBounds(),
                    "LiveLyingModDf must start unverified before live cell probing");
            assertTrue(estLive.classifyCell(0, 64, 0, 8) == -1, "LiveLyingModDf initially predicts -1");
            boolean verifiedOk = estLive.verifyCellValues(-1, new double[]{-1.0D, 0.25D});
            assertTrue(!verifiedOk, "verifyCellValues must detect sign violation on +0.25");
            assertTrue(com.chunking.engine.noise.CellSkipper.isModDensityFunctionQuarantined(LiveLyingModDf.class),
                    "LiveLyingModDf must be quarantined after live sign violation");
            assertTrue(estLive.classifyCell(0, 64, 0, 8) == 0,
                    "LiveLyingModDf must immediately stop skipping after quarantine");
        }

        // 4. LargeFlatSequenceRule (>64 rules) + universal SurfaceRules.Condition support
        {
            List<SurfaceRules.RuleSource> rules70 = new ArrayList<>(70);
            for (int i = 0; i < 68; i++) {
                rules70.add(FastSurface.dummyUnmatchedRuleSource());
            }
            rules70.add(SurfaceRules.state(Blocks.STONE.defaultBlockState()));
            Object largeSeq = FastSurface.buildFlattenedSequence(rules70, null);
            assertTrue(largeSeq instanceof FastSurface.FlatSequenceRule lfs && lfs.ruleCount() == 69,
                    "Sequence with >64 active rules must compile to FlatSequenceRule");
            assertTrue(FastSurface.tryApplyRule(largeSeq, 1, 64, 1) == Blocks.STONE.defaultBlockState(),
                    "LargeFlatSequenceRule must apply trailing STONE rule");

            // Direct non-LazyCondition implementation of SurfaceRules$Condition compiled into FastTestRule
            Class<?> condIface = Class.forName("net.minecraft.world.level.levelgen.SurfaceRules$Condition");
            boolean[] flag = {false};
            Object rawCond = java.lang.reflect.Proxy.newProxyInstance(
                    condIface.getClassLoader(),
                    new Class<?>[]{condIface},
                    (proxy, method, args) -> "test".equals(method.getName()) ? Boolean.valueOf(flag[0]) : null
            );
            Object stoneRule = FastSurface.evalRuleSource(SurfaceRules.state(Blocks.STONE.defaultBlockState()), null);
            Object compiledRaw = FastSurface.newTestRule(rawCond, stoneRule);
            assertTrue(FastSurface.tryApplyRule(compiledRaw, 0, 64, 0) == null,
                    "Raw modded Condition=false must return null");
            flag[0] = true;
            assertTrue(FastSurface.tryApplyRule(compiledRaw, 0, 64, 0) == Blocks.STONE.defaultBlockState(),
                    "Raw modded Condition=true must return STONE");
        }

        // 5. VoxelShape direct full-block flag parity
        {
            assertTrue(Block.isShapeFullBlock(net.minecraft.world.phys.shapes.Shapes.block()), "Shapes.block() must be full");
            assertTrue(!Block.isShapeFullBlock(net.minecraft.world.phys.shapes.Shapes.empty()), "Shapes.empty() must not be full");
            var fullCustom = net.minecraft.world.phys.shapes.Shapes.box(0.0D, 0.0D, 0.0D, 1.0D, 1.0D, 1.0D);
            var slabShape = net.minecraft.world.phys.shapes.Shapes.box(0.0D, 0.0D, 0.0D, 1.0D, 0.5D, 1.0D);
            assertTrue(Block.isShapeFullBlock(fullCustom) && Block.isShapeFullBlock(fullCustom),
                    "Custom full VoxelShape must evaluate true consistently");
            assertTrue(!Block.isShapeFullBlock(slabShape) && !Block.isShapeFullBlock(slabShape),
                    "Slab VoxelShape must evaluate false consistently");
        }

        // 6. Arbitrary-radius chromatic lock (r=2, r=3 color disjointness + concurrent r=2 stress test)
        {
            for (int r = 1; r <= 3; r++) {
                int period = 2 * r + 1;
                for (int cx = -6; cx <= 6; cx++) {
                    for (int cz = -6; cz <= 6; cz++) {
                        int c0 = AreaLock.chromaticColor(cx, cz, r);
                        assertTrue(c0 >= 0 && c0 < period * period, "Chromatic color out of range for r=" + r);
                        for (int dx = -2 * r; dx <= 2 * r; dx++) {
                            for (int dz = -2 * r; dz <= 2 * r; dz++) {
                                if (dx == 0 && dz == 0) continue;
                                int c1 = AreaLock.chromaticColor(cx + dx, cz + dz, r);
                                assertTrue(c0 != c1, "Same chromatic color within colliding distance for r=" + r);
                            }
                        }
                    }
                }
            }
            AreaLock r2Lock = new AreaLock();
            ConcurrentHashMap<Long, int[]> active = new ConcurrentHashMap<>();
            AtomicInteger r2Violations = new AtomicInteger();
            List<CompletableFuture<Integer>> r2Futures = new ArrayList<>(300);
            try (ExecutorService pool = Executors.newFixedThreadPool(12)) {
                for (int i = 0; i < 300; i++) {
                    int cx = (i * 3) % 14;
                    int cz = (i * 5) % 14;
                    long id = i;
                    r2Futures.add(r2Lock.executeAsync(cx, cz, 2, () -> {
                        for (int[] other : active.values()) {
                            if (Math.max(Math.abs(cx - other[0]), Math.abs(cz - other[1])) <= 4) {
                                r2Violations.incrementAndGet();
                            }
                        }
                        active.put(id, new int[]{cx, cz});
                        try {
                            Thread.onSpinWait();
                        } finally {
                            active.remove(id);
                        }
                        return 1;
                    }, pool));
                }
                CompletableFuture.allOf(r2Futures.toArray(CompletableFuture[]::new)).join();
            }
            assertTrue(r2Violations.get() == 0, "Spatial r=2 exclusion violated: " + r2Violations.get());
            assertTrue(r2Lock.activeOwnedChunkCells() == 0 && r2Lock.pendingCount() == 0, "Leaked r=2 spatial lock state");
        }

        // 7. LoadPacer + WorkerPool priority + Governor alloc thresholds
        {
            FrameGuard.get().stop();
            TickBudget.resetSession();
            com.chunking.engine.scheduler.LoadPacer.resetForTest();
            assertTrue(com.chunking.engine.scheduler.LoadPacer.computeTickBudgetNs(
                    false, 45.0D, true, FrameGuard.Level.SEVERE) == Long.MAX_VALUE,
                    "Headless mode must completely bypass promotion budget");
            assertTrue(com.chunking.engine.scheduler.LoadPacer.computeTickBudgetNs(
                    true, 12.0D, false, FrameGuard.Level.CALM) == com.chunking.engine.scheduler.LoadPacer.CALM_BUDGET_NS,
                    "Live calm budget mismatch");
            assertTrue(com.chunking.engine.scheduler.LoadPacer.computeTickBudgetNs(
                    true, 30.0D, true, FrameGuard.Level.MILD) == com.chunking.engine.scheduler.LoadPacer.MILD_BUDGET_NS,
                    "Live mild budget mismatch");
            assertTrue(com.chunking.engine.scheduler.LoadPacer.computeTickBudgetNs(
                    true, 45.0D, true, FrameGuard.Level.SEVERE) == com.chunking.engine.scheduler.LoadPacer.SEVERE_BUDGET_NS,
                    "Live severe budget mismatch");
            assertTrue(!com.chunking.engine.scheduler.LoadPacer.shouldPace("minecraft:overworld", 100, 100),
                    "Headless mode must bypass shouldPace");

            java.util.concurrent.Executor fakeExec = Runnable::run;
            List<Integer> order = new ArrayList<>();
            var f1 = com.chunking.engine.scheduler.LoadPacer.enqueue(
                    "minecraft:overworld", 10, 10, () -> { order.add(1); return 1; }, fakeExec);
            var f2 = com.chunking.engine.scheduler.LoadPacer.enqueue(
                    "minecraft:overworld", 11, 11, () -> { order.add(2); return 2; }, fakeExec);
            assertTrue(com.chunking.engine.scheduler.LoadPacer.pendingCount() == 2, "Expected 2 pending promotions");
            int drained = com.chunking.engine.scheduler.LoadPacer.drainBudgeted(fakeExec, 0L, false);
            assertTrue(drained == 1 && com.chunking.engine.scheduler.LoadPacer.pendingCount() == 1,
                    "Zero-ns live budget must drain exactly 1 promotion for forward progress");
            com.chunking.engine.scheduler.LoadPacer.flushAll();
            assertTrue(f1.join() == 1 && f2.join() == 2 && com.chunking.engine.scheduler.LoadPacer.pendingCount() == 0,
                    "flushAll must complete all remaining promotions");
            com.chunking.engine.scheduler.LoadPacer.resetForTest();

            assertTrue(com.chunking.engine.scheduler.WorkerPool.workerThreadPriority(false) == Thread.NORM_PRIORITY,
                    "Dedicated server worker priority must be NORM_PRIORITY");
            assertTrue(com.chunking.engine.scheduler.WorkerPool.workerThreadPriority(true) == Thread.NORM_PRIORITY,
                    "Client worker priority must default to NORM_PRIORITY (normal, EcoQoS off) to avoid Windows TTSP priority inversion");
            assertTrue(FrameGuard.computeAllocMildThresholdMbPerSec(4096L) >= 256.0D,
                    "Alloc mild threshold must scale cleanly with heap");
            FrameGuard.get().recordAllocationRateMbPerSec(9999.0D);
            assertTrue(!FrameGuard.get().isAllocationPressured(),
                    "Headless governor must ignore allocation-rate spikes");
        }

        // 8. GlobalPalette (>256 unique BlockStates) NBT encode + decode parity
        {
            Strategy<BlockState> blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
            BlockState air = Blocks.AIR.defaultBlockState();
            Codec<PalettedContainer<BlockState>> blockCodec = PalettedContainer.codecRW(BlockState.CODEC, blockStrategy, air);
            List<BlockState> many = new ArrayList<>(320);
            for (BlockState s : Block.BLOCK_STATE_REGISTRY) {
                many.add(s);
                if (many.size() >= 300) {
                    break;
                }
            }
            assertTrue(many.size() >= 270, "Expected >= 270 distinct vanilla BlockStates for GlobalPalette test");
            PalettedContainer<BlockState> globalPc = new PalettedContainer<>(air, blockStrategy);
            for (int i = 0; i < 4096; i++) {
                globalPc.getAndSetUnchecked(i & 15, (i >> 8) & 15, (i >> 4) & 15, many.get(i % many.size()));
            }
            CompoundTag encoded = SectionWriter.encodeBlockStates(globalPc);
            assertTrue(encoded != null, "FastSectionNbtEncoder must handle >256-entry GlobalPalette directly");
            PalettedContainer<BlockState> decodedFast = SectionReader.decodeBlockStates(encoded, blockStrategy);
            assertTrue(decodedFast != null, "FastSectionNbtDecoder must decode >256-entry GlobalPalette directly");
            PalettedContainer<BlockState> decodedVanilla = blockCodec.parse(NbtOps.INSTANCE, encoded).getOrThrow();
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState exp = globalPc.get(x, y, z);
                        assertTrue(decodedFast.get(x, y, z) == exp && decodedVanilla.get(x, y, z) == exp,
                                "GlobalPalette encode/decode parity mismatch at (" + x + "," + y + "," + z + ")");
                    }
                }
            }
        }

        System.out.println("[PASS] 18. Modded Worldgen & Locks: BoxOctree + SpatialPalette + ModDFBounds + LargeFlatSeq + VoxelFlag + R2ChromaticLock + FullPromoPacer + GlobalPaletteNBT=OK");
    }

    private static final class ValidModDf implements DensityFunction.SimpleFunction {
        private final double lo;
        private final double hi;

        ValidModDf(double lo, double hi) {
            this.lo = lo;
            this.hi = hi;
        }

        @Override
        public double compute(FunctionContext ctx) {
            return (lo + hi) * 0.5D;
        }

        @Override
        public double minValue() {
            return lo;
        }

        @Override
        public double maxValue() {
            return hi;
        }

        @Override
        public net.minecraft.util.KeyDispatchDataCodec<? extends DensityFunction> codec() {
            return null;
        }
    }

    private static final class LyingModDf implements DensityFunction.SimpleFunction {
        @Override
        public double compute(FunctionContext ctx) {
            return 5.0D;
        }

        @Override
        public double minValue() {
            return -2.0D;
        }

        @Override
        public double maxValue() {
            return -0.5D;
        }

        @Override
        public net.minecraft.util.KeyDispatchDataCodec<? extends DensityFunction> codec() {
            return null;
        }
    }

    private static final class LiveLyingModDf implements DensityFunction.SimpleFunction {
        @Override
        public double compute(FunctionContext ctx) {
            return -1.0D;
        }

        @Override
        public double minValue() {
            return -2.0D;
        }

        @Override
        public double maxValue() {
            return -0.5D;
        }

        @Override
        public net.minecraft.util.KeyDispatchDataCodec<? extends DensityFunction> codec() {
            return null;
        }
    }
}
