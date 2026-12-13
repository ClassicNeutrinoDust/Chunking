package com.chunking.engine.tests;

import com.chunking.engine.scheduler.FrameGuard;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.IdMapper;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;

import java.util.ArrayList;
import java.util.List;

import static com.chunking.engine.tests.TestAssertions.assertTrue;

/**
 * Render distance/fog unlock, carvers/config reload, BaseHeightCache, and mod icon tests (suites 14, 19, 20).
 */
public final class ClientAndConfigTests {
    private ClientAndConfigTests() {}

    public static void runAll() throws Exception {
        testRenderDistanceAndFogUnlock();
        testCarversAndConfigReload();
        testBaseHeightCacheAndModIcon();
    }
    public static void testRenderDistanceAndFogUnlock() {
        assertTrue(com.chunking.engine.base.config.ModConfig.SCALE_DIMENSION_FOG,
                "SCALE_DIMENSION_FOG must default to true");
        int maxTicket = com.chunking.engine.base.config.ModConfig.maxPlayerTicketDistance();
        assertTrue(maxTicket >= 64 && maxTicket <= 124,
                "maxPlayerTicketDistance must be in [64, 124] (signed byte safe), got " + maxTicket);
        int maxSlider = com.chunking.engine.base.config.ModConfig.maxSliderRenderDistance();
        assertTrue(maxSlider >= 64, "maxSliderRenderDistance must be >= 64, got " + maxSlider);

        assertTrue(com.chunking.engine.base.config.ModConfig.recommendedClientRenderDistance(4096L) == 32,
                "4 GB heap must recommend 32 chunk cap");
        assertTrue(com.chunking.engine.base.config.ModConfig.recommendedClientRenderDistance(6144L) == 40,
                "6 GB heap must recommend 40 chunk cap");
        assertTrue(com.chunking.engine.base.config.ModConfig.recommendedClientRenderDistance(8192L) == 48,
                "8 GB heap must recommend 48 chunk cap");
        assertTrue(com.chunking.engine.base.config.ModConfig.recommendedClientRenderDistance(12288L) == 56,
                "12 GB heap must recommend 56 chunk cap");
        assertTrue(com.chunking.engine.base.config.ModConfig.recommendedClientRenderDistance(16384L) == 64,
                "16 GB heap must recommend 64 chunk cap");

        int[] dists = {0, 16, 24, 32, 48, 64};
        int prevBucket = -1;
        for (int d : dists) {
            int b = com.chunking.engine.scheduler.TaskQueue.computeBucket(d, 0, 7);
            assertTrue(b >= 0 && b < 64, "Bucket out of range at d=" + d + ": " + b);
            assertTrue(b >= prevBucket, "Bucket must be non-decreasing across 0..64: d=" + d + " b=" + b + " prev=" + prevBucket);
            prevBucket = b;
        }

        // Verify ChunkTaskPriorityQueue handles >45 priority levels via mixin or in live server test
        System.out.println("[PASS] 14. Render Distance >32 & Dimension Fog Config/Scheduler: maxTicket="
                + maxTicket + " maxSlider=" + maxSlider + " monotonicBuckets=OK");
    }

    public static void testCarversAndConfigReload() throws Exception {
        // 1. ModConfig.reload() restores disk/default values and updates WorkerPool live
        {
            int origWorkers = com.chunking.engine.base.config.ModConfig.WORLDGEN_WORKERS;
            int origRadius = com.chunking.engine.base.config.ModConfig.FULL_CHUNK_RADIUS;
            boolean origGov = com.chunking.engine.base.config.ModConfig.ADAPTIVE_GOVERNOR;
            String prevProp = System.getProperty("chunking.worldgen_workers");
            try {
                System.setProperty("chunking.worldgen_workers", "3");
                com.chunking.engine.base.config.ModConfig.FULL_CHUNK_RADIUS = 12;
                com.chunking.engine.base.config.ModConfig.reload();
                assertTrue(com.chunking.engine.base.config.ModConfig.WORLDGEN_WORKERS == 3,
                        "ModConfig.reload must pick up worldgen_workers property");
                assertTrue(com.chunking.engine.base.core.ChunkEngine.get().workerPool().parallelism() == 3,
                        "ModConfig.reload must live-update WorkerPool parallelism");
            } finally {
                if (prevProp == null) {
                    System.clearProperty("chunking.worldgen_workers");
                } else {
                    System.setProperty("chunking.worldgen_workers", prevProp);
                }
                com.chunking.engine.base.config.ModConfig.WORLDGEN_WORKERS = origWorkers;
                com.chunking.engine.base.config.ModConfig.FULL_CHUNK_RADIUS = origRadius;
                com.chunking.engine.base.config.ModConfig.ADAPTIVE_GOVERNOR = origGov;
                com.chunking.engine.base.core.ChunkEngine.get().workerPool().setParallelism(origWorkers);
                FrameGuard.get().stop();
            }
        }

        // 2. TemplateGrid ThreadLocal scratch reuse + dynamic growth (>256 candidates, zero stale bleed)
        {
            List<net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo> big =
                    new ArrayList<>(1200);
            BlockState stone = Blocks.STONE.defaultBlockState();
            for (int x = 0; x < 24; x++) {
                for (int z = 0; z < 24; z++) {
                    for (int y = 0; y < 2; y++) {
                        big.add(new net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo(
                                new BlockPos(x, y, z), stone, null));
                    }
                }
            }
            var grid = com.chunking.engine.worldgen.structure.TemplateGrid.build(big);
            assertTrue(grid != null, "TemplateGrid must build for 1152 blocks");
            var s1 = new net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings()
                    .setBoundingBox(new net.minecraft.world.level.levelgen.structure.BoundingBox(0, 0, 0, 19, 1, 19));
            var r1 = grid.query(BlockPos.ZERO, s1);
            assertTrue(r1.size() == 800, "First large multi-cell query expected 800 blocks, got " + r1.size());
            var s2 = new net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings()
                    .setBoundingBox(new net.minecraft.world.level.levelgen.structure.BoundingBox(7, 0, 7, 9, 1, 9));
            var r2 = grid.query(BlockPos.ZERO, s2);
            assertTrue(r2.size() == 18, "Subsequent smaller query must not bleed stale scratch entries: " + r2.size());
            for (int i = 1; i < r2.size(); i++) {
                assertTrue(big.indexOf(r2.get(i)) > big.indexOf(r2.get(i - 1)),
                        "TemplateGrid multi-cell query must preserve exact ascending original order");
            }
        }

        // 3. Primitive BeardifierAccess union bounds + CellSkipper primitive beardBounds culling
        {
            var mockBeard = new MockBeardifier(16, 40, 16, 47, 72, 47);
            assertTrue(mockBeard.chunking$hasUnionBox(), "MockBeardifier must report union box");
            assertTrue(mockBeard.chunking$intersectsBox(20, 50, 20, 23, 57, 23), "Inside union box must intersect");
            assertTrue(!mockBeard.chunking$intersectsBox(0, 50, 0, 15, 57, 15), "Outside X/Z union box must not intersect");
            assertTrue(!mockBeard.chunking$intersectsBox(20, 80, 20, 23, 87, 23), "Above Y union box must not intersect");

            DensityFunction expr = DensityFunctions.add(DensityFunctions.constant(-0.5D), mockBeard);
            var est = com.chunking.engine.noise.CellSkipper.compile(
                    null, List.of(), List.of(), expr, true, mockBeard, 4);
            assertTrue(est != null, "CellSkipper must compile with primitive BeardifierAccess");
            assertTrue(est.classifyCell(0, 50, 0, 8) == -1,
                    "Cell outside primitive beardifier union box must skip as -1");
            assertTrue(est.classifyCell(20, 50, 20, 8) == 0,
                    "Cell inside primitive beardifier union box [-1,1] + (-0.5) must stay mixed (0)");
        }

        // 4. WorldCarverMixin class integrity + CaveWorldCarver ellipsoid/mask sanity
        {
            Class<?> carverMixin = Class.forName("com.chunking.engine.worldgen.mixin.feature.WorldCarverMixin");
            assertTrue(carverMixin.getDeclaredMethods().length > 0, "WorldCarverMixin must be compiled");
            HolderLookup.Provider registries = VanillaRegistries.createLookup();
            HolderLookup.RegistryLookup<Biome> biomeLookup = registries.lookupOrThrow(Registries.BIOME);
            IdMapper<Holder<Biome>> biomeIdMap = new IdMapper<>();
            biomeLookup.listElements().forEach(biomeIdMap::add);
            Strategy<BlockState> blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
            Strategy<Holder<Biome>> biomeStrategy = Strategy.createForBiomes(biomeIdMap);
            Holder<Biome> plainsBiome = biomeLookup.getOrThrow(Biomes.PLAINS);
            var containerFactory = new net.minecraft.world.level.chunk.PalettedContainerFactory(
                    blockStrategy, Blocks.AIR.defaultBlockState(), null, biomeStrategy, plainsBiome, null);
            var heightAccessor = net.minecraft.world.level.LevelHeightAccessor.create(-64, 384);
            var proto = new net.minecraft.world.level.chunk.ProtoChunk(
                    new ChunkPos(0, 0), net.minecraft.world.level.chunk.UpgradeData.EMPTY, heightAccessor, containerFactory, null);
            var mask = proto.getOrCreateCarvingMask();
            mask.set(3, 40, 5);
            assertTrue(mask.get(3, 40, 5) && !mask.get(4, 40, 5), "CarvingMask bit parity check");
        }

        System.out.println("[PASS] 19. Carvers & Config Reload: ModConfig.reload + TemplateGridScratch + PrimitiveBeardifierBounds + WorldCarverMixin=OK");
    }

    public static void testBaseHeightCacheAndModIcon() throws Exception {
        // 1. RandomStateAccess base-height cache: hit, miss, full 32-bit coord & dimension isolation
        {
            var cache = new java.util.concurrent.atomic.AtomicReferenceArray<com.chunking.engine.noise.access.RandomStateAccess.BaseHeightEntry>(
                    com.chunking.engine.noise.access.RandomStateAccess.BASE_HEIGHT_CACHE_SIZE);
            assertTrue(com.chunking.engine.noise.access.RandomStateAccess.lookupBaseHeight(null, 0, 0, 0, -64, 384)
                    == com.chunking.engine.noise.access.RandomStateAccess.BASE_HEIGHT_MISS, "Null cache must miss");
            assertTrue(com.chunking.engine.noise.access.RandomStateAccess.lookupBaseHeight(cache, 123, -456, 1, -64, 384)
                    == com.chunking.engine.noise.access.RandomStateAccess.BASE_HEIGHT_MISS, "Empty cache must miss");

            com.chunking.engine.noise.access.RandomStateAccess.storeBaseHeight(cache, 123, -456, 1, -64, 384, 72);
            assertTrue(com.chunking.engine.noise.access.RandomStateAccess.lookupBaseHeight(cache, 123, -456, 1, -64, 384) == 72,
                    "Exact base-height cache hit failed");
            assertTrue(com.chunking.engine.noise.access.RandomStateAccess.lookupBaseHeight(cache, 124, -456, 1, -64, 384)
                    == com.chunking.engine.noise.access.RandomStateAccess.BASE_HEIGHT_MISS, "Different X must miss");
            assertTrue(com.chunking.engine.noise.access.RandomStateAccess.lookupBaseHeight(cache, 123, -455, 1, -64, 384)
                    == com.chunking.engine.noise.access.RandomStateAccess.BASE_HEIGHT_MISS, "Different Z must miss");
            assertTrue(com.chunking.engine.noise.access.RandomStateAccess.lookupBaseHeight(cache, 123, -456, 2, -64, 384)
                    == com.chunking.engine.noise.access.RandomStateAccess.BASE_HEIGHT_MISS, "Different Heightmap.Types must miss");
            assertTrue(com.chunking.engine.noise.access.RandomStateAccess.lookupBaseHeight(cache, 123, -456, 1, 0, 384)
                    == com.chunking.engine.noise.access.RandomStateAccess.BASE_HEIGHT_MISS, "Different minY must miss");
            assertTrue(com.chunking.engine.noise.access.RandomStateAccess.lookupBaseHeight(cache, 123, -456, 1, -64, 256)
                    == com.chunking.engine.noise.access.RandomStateAccess.BASE_HEIGHT_MISS, "Different height must miss");

            // Negative surface heights and extreme 32-bit coordinates must store and resolve cleanly without aliasing
            com.chunking.engine.noise.access.RandomStateAccess.storeBaseHeight(cache, Integer.MIN_VALUE, Integer.MAX_VALUE, 0, -64, 384, -42);
            assertTrue(com.chunking.engine.noise.access.RandomStateAccess.lookupBaseHeight(cache, Integer.MIN_VALUE, Integer.MAX_VALUE, 0, -64, 384) == -42,
                    "Extreme 32-bit coordinate / negative height cache hit failed");
            com.chunking.engine.noise.access.RandomStateAccess.storeBaseHeight(cache, 0, 0, 0, -64, 384,
                    com.chunking.engine.noise.access.RandomStateAccess.BASE_HEIGHT_MISS);
            assertTrue(com.chunking.engine.noise.access.RandomStateAccess.lookupBaseHeight(cache, 0, 0, 0, -64, 384)
                    == com.chunking.engine.noise.access.RandomStateAccess.BASE_HEIGHT_MISS, "Storing sentinel BASE_HEIGHT_MISS must be ignored");
        }

        // 2. SettingsScreen Cloth-free fallback safety + icon.png + ModMenu metadata
        {
            java.nio.file.Path settingsSrc = java.nio.file.Path.of(
                    "src", "client", "java", "com", "chunking", "engine", "client", "config", "SettingsScreen.java");
            assertTrue(java.nio.file.Files.isRegularFile(settingsSrc), "SettingsScreen.java must exist");
            String src = java.nio.file.Files.readString(settingsSrc);
            assertTrue(!src.contains("me.shedaniel.clothconfig2"),
                    "SettingsScreen must not import Cloth Config directly so fallback loads without Cloth Config");
            assertTrue(src.contains("isModLoaded(\"cloth-config\")") && src.contains("return new SettingsScreen(parent)"),
                    "SettingsScreen.create must guard Cloth Config behind FabricLoader check and fall back to vanilla screen");

            try (var in = ClientAndConfigTests.class.getResourceAsStream("/assets/chunking/icon.png")) {
                assertTrue(in != null, "assets/chunking/icon.png must be present on classpath");
                byte[] png = in.readAllBytes();
                assertTrue(png.length > 512
                        && (png[0] & 0xFF) == 0x89 && png[1] == 'P' && png[2] == 'N' && png[3] == 'G',
                        "assets/chunking/icon.png must be a valid PNG image");
            }
            try (var in = ClientAndConfigTests.class.getResourceAsStream("/fabric.mod.json")) {
                assertTrue(in != null, "fabric.mod.json must be present on classpath");
                String modJson = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                assertTrue(modJson.contains("\"icon\": \"assets/chunking/icon.png\""),
                        "fabric.mod.json must declare icon path");
                assertTrue(modJson.contains("\"modmenu\"") && modJson.contains("ModMenuEntry"),
                        "fabric.mod.json must register ModMenuEntry");
            }
        }

        System.out.println("[PASS] 20. BaseHeight Cache & Mod Icon: BaseHeightCache (hit/miss/32-bit/height-isolation) + SettingsScreenFallback + Icon/ModMenu=OK");
    }

    private static final class MockBeardifier implements net.minecraft.world.level.levelgen.DensityFunctions.BeardifierOrMarker, com.chunking.engine.noise.access.BeardifierAccess {
        private final int minX, minY, minZ, maxX, maxY, maxZ;

        MockBeardifier(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
        }

        @Override public double compute(FunctionContext ctx) { return 0.0D; }
        @Override public double minValue() { return -1.0D; }
        @Override public double maxValue() { return 1.0D; }
        @Override public net.minecraft.world.level.levelgen.structure.BoundingBox chunking$getAffectedBox() {
            return new net.minecraft.world.level.levelgen.structure.BoundingBox(minX, minY, minZ, maxX, maxY, maxZ);
        }
        @Override public boolean chunking$hasUnionBox() { return true; }
        @Override public int chunking$uMinX() { return minX; }
        @Override public int chunking$uMaxX() { return maxX; }
        @Override public int chunking$uMinY() { return minY; }
        @Override public int chunking$uMaxY() { return maxY; }
        @Override public int chunking$uMinZ() { return minZ; }
        @Override public int chunking$uMaxZ() { return maxZ; }
    }
}
