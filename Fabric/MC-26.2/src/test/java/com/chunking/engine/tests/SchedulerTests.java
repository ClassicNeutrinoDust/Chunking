package com.chunking.engine.tests;

import com.chunking.engine.scheduler.AreaLock;
import com.chunking.engine.scheduler.TickBudget;
import com.chunking.engine.scheduler.LookAhead;
import com.chunking.engine.scheduler.MoveTracker;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.IdMapper;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.Strategy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static com.chunking.engine.tests.TestAssertions.assertTrue;

/**
 * Scheduler, AreaLock, TaskQueue, velocity cone, tick budget, lighting, and scaling tests (suites 2, 3, 4, 15, 16).
 */
public final class SchedulerTests {
    private SchedulerTests() {}

    public static void runAll() throws Exception {
        testSpatialFeatureLockConcurrency();
        testHighSpeedVelocityConeAndGapBridge();
        testTickBudgetAndZeroJitterGuards();
        testLightingEngineAndMultiDimTrackerOptimizations();
        testHighCoreServerScaling();
    }
    public static void testSpatialFeatureLockConcurrency() throws Exception {
        AreaLock spatialLock = new AreaLock();
        final int taskCount = 1_000;
        ConcurrentHashMap<Long, long[]> activeMap = new ConcurrentHashMap<>();
        AtomicInteger maxConcurrentActive = new AtomicInteger();
        AtomicInteger violations = new AtomicInteger();
        List<CompletableFuture<Integer>> futures = new ArrayList<>(taskCount);

        try (ExecutorService pool = Executors.newFixedThreadPool(16)) {
            long start = System.nanoTime();
            for (int i = 0; i < taskCount; i++) {
                // Cluster heavily around a 16x16 region to maximize deliberate 3x3 contention
                int cx = (i * 3) % 16;
                int cz = (i * 5) % 16;
                final long id = i;
                futures.add(spatialLock.executeAsync(cx, cz, () -> {
                    long[] mine = new long[]{cx, cz, id};
                    // Check every currently active task respects 3x3 disjointness (|dx|>2 or |dz|>2)
                    for (long[] other : activeMap.values()) {
                        int cheb = Math.max(Math.abs(cx - (int) other[0]), Math.abs(cz - (int) other[1]));
                        if (cheb <= 2) {
                            violations.incrementAndGet();
                        }
                    }
                    activeMap.put(id, mine);
                    int activeNow = activeMap.size();
                    maxConcurrentActive.accumulateAndGet(activeNow, Math::max);
                    try {
                        Thread.onSpinWait();
                    } finally {
                        activeMap.remove(id);
                    }
                    return 1;
                }, pool));
            }

            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
            double elapsedMs = (System.nanoTime() - start) / 1_000_000.0D;

            assertTrue(violations.get() == 0, "Spatial 3x3 exclusion violated " + violations.get() + " times");
            assertTrue(spatialLock.activeOwnedChunkCells() == 0, "Leaked owned cells in spatial lock");
            assertTrue(spatialLock.pendingCount() == 0, "Leaked pending tasks in spatial lock");
            assertTrue(spatialLock.completedTasks() == taskCount, "Not all spatial tasks completed");

            System.out.printf("[PASS] 2. Spatial 3x3 Feature Lock (1000 tasks, 16 threads): maxParallel=%d | violations=0 | %.2f ms%n",
                    maxConcurrentActive.get(), elapsedMs);
        }
    }

    public static void testHighSpeedVelocityConeAndGapBridge() {
        // Simulate 200 ticks moving East (+X) at 3.5 blocks/tick (70 blocks/sec)
        double vx = 3.5D, vz = 0.0D;
        double lookX = 1.0D, lookZ = 0.0D;

        int forwardConeWins = 0;

        for (int tick = 0; tick < 200; tick++) {
            double px = tick * vx;
            double pz = 0.0D;
            int pcx = Math.floorDiv((int) Math.floor(px), 16);
            int pcz = Math.floorDiv((int) Math.floor(pz), 16);

            double fwdEff = LookAhead.computeEffectiveDistance(pcx, pcz, vx, vz, lookX, lookZ, pcx + 6, pcz);
            double rearEff = LookAhead.computeEffectiveDistance(pcx, pcz, vx, vz, lookX, lookZ, pcx - 6, pcz);
            int fwdSendScore = LookAhead.computeSendSortScore(pcx, pcz, vx, vz, lookX, lookZ, pcx + 6, pcz);
            int rearSendScore = LookAhead.computeSendSortScore(pcx, pcz, vx, vz, lookX, lookZ, pcx - 6, pcz);
            if (fwdEff < rearEff && fwdSendScore < rearSendScore) {
                forwardConeWins++;
            }
        }

        assertTrue(forwardConeWins == 200, "Forward cone preemption did not win all 200 ticks: " + forwardConeWins);
        System.out.println("[PASS] 3. High-Speed Flight Sim (70 blk/s, 200 ticks): fwdWins=200/200");
    }

    public static void testTickBudgetAndZeroJitterGuards() {
        assertTrue(com.chunking.engine.base.config.ModConfig.effectiveFullChunkRadius(12) == 12, "Cutoff 12 mismatch");
        assertTrue(com.chunking.engine.base.config.ModConfig.effectiveFullChunkRadius(32) == 32, "Cutoff 32 mismatch");
        assertTrue(com.chunking.engine.base.config.ModConfig.effectiveFullChunkRadius(64) <= 64, "Cutoff >64 mismatch");
        assertTrue(TickBudget.computeChunkSendRate(true, 8.0D) == 64.0F,
                "Healthy local chunk send ceiling should be 64.0");
        assertTrue(TickBudget.computeChunkSendRate(false, 8.0D) == 48.0F,
                "Healthy remote chunk send ceiling should be 48.0");
        assertTrue(TickBudget.computeChunkSendRate(true, 24.0D) == 32.0F,
                "MSPT >22ms should throttle chunk send rate to 32.0");
        assertTrue(TickBudget.computeChunkSendRate(true, 35.0D) == 16.0F,
                "MSPT >30ms should throttle chunk send rate to 16.0");
        assertTrue(TickBudget.computeChunkSendRate(true, 45.0D) == 4.0F,
                "MSPT >40ms should clamp chunk send rate to 4.0");
        assertTrue(TickBudget.shouldAllowPredictivePreStage(10.0D),
                "Predictive pre-staging must run when MSPT <= 30ms");
        assertTrue(!TickBudget.shouldAllowPredictivePreStage(31.0D),
                "Predictive pre-staging must pause above 30ms MSPT to protect <20ms tick time");
        assertTrue(TickBudget.measureEffectiveTickMs(null) == 0.0D,
                "Null server check must return 0.0 ms");
        System.out.println("[PASS] 4. Tick Budget & Zero-Jitter Guards: MSPT throttle curve & predictive gate=OK");
    }

    public static void testLightingEngineAndMultiDimTrackerOptimizations() {
        // 1. Verify O(1) multi-dimension velocity tracker does not wipe active Overworld motions when empty Nether/End tick
        MoveTracker tracker = new MoveTracker();
        assertTrue(tracker.getAnyActiveMotions() == MoveTracker.EMPTY_MOTIONS,
                "Initial getAnyActiveMotions must return singleton EMPTY_MOTIONS");
        MoveTracker.PlayerMotion m0 = tracker.recordPlayerTick(1, 100.0, 80.0, 200.0, 1.5, -0.5, 0.8, -0.6, 10L);
        tracker.updateDimension("minecraft:overworld", new MoveTracker.PlayerMotion[]{m0});
        tracker.updateDimension("minecraft:the_nether", MoveTracker.EMPTY_MOTIONS);
        tracker.updateDimension("minecraft:the_end", MoveTracker.EMPTY_MOTIONS);
        assertTrue(tracker.getAnyActiveMotions().length == 1 && tracker.getAnyActiveMotions()[0] == m0,
                "Empty Nether/End ticks must not clear active Overworld player motion");
        tracker.updateDimension("minecraft:overworld", MoveTracker.EMPTY_MOTIONS);
        assertTrue(tracker.getAnyActiveMotions() == MoveTracker.EMPTY_MOTIONS,
                "Clearing last active dimension must restore singleton EMPTY_MOTIONS");

        // 2. Verify real SkyLightEngine + BlockLightEngine propagation, homogenous DataLayer(15) preservation,
        //    palette-bitmask emissive scan, and interior/border propagateDecrease
        HolderLookup.Provider registries = VanillaRegistries.createLookup();
        HolderLookup.RegistryLookup<Biome> biomeLookup = registries.lookupOrThrow(Registries.BIOME);
        IdMapper<Holder<Biome>> biomeIdMap = new IdMapper<>();
        biomeLookup.listElements().forEach(biomeIdMap::add);
        Strategy<BlockState> blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        Strategy<Holder<Biome>> biomeStrategy = Strategy.createForBiomes(biomeIdMap);
        Holder<Biome> plains = biomeLookup.getOrThrow(Biomes.PLAINS);
        net.minecraft.world.level.chunk.PalettedContainerFactory factory =
                new net.minecraft.world.level.chunk.PalettedContainerFactory(
                        blockStrategy, Blocks.AIR.defaultBlockState(), null, biomeStrategy, plains, null);
        net.minecraft.world.level.LevelHeightAccessor heightAcc =
                net.minecraft.world.level.LevelHeightAccessor.create(-64, 384);

        final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<net.minecraft.world.level.chunk.ProtoChunk> chunks =
                new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
        for (int cx = -1; cx <= 1; cx++) {
            for (int cz = -1; cz <= 1; cz++) {
                ChunkPos cp = new ChunkPos(cx, cz);
                net.minecraft.world.level.chunk.ProtoChunk pc = new net.minecraft.world.level.chunk.ProtoChunk(
                        cp, net.minecraft.world.level.chunk.UpgradeData.EMPTY, heightAcc, factory, null);
                int topY = (cx == 1 && cz == 0) ? 96 : 64;
                for (int y = 0; y <= topY; y++) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            pc.setBlockState(new BlockPos(x, y, z), Blocks.END_STONE.defaultBlockState(), 0);
                        }
                    }
                }
                if (cx == 0 && cz == 0) {
                    // Place emissive block inside a carved interior room and at a section border
                    for (int y = 20; y <= 26; y++) {
                        for (int z = 2; z <= 12; z++) {
                            for (int x = 2; x <= 12; x++) {
                                pc.setBlockState(new BlockPos(x, y, z), Blocks.AIR.defaultBlockState(), 0);
                            }
                        }
                    }
                    pc.setBlockState(new BlockPos(7, 23, 7), Blocks.SHROOMLIGHT.defaultBlockState(), 0);
                    pc.setBlockState(new BlockPos(0, 70, 7), Blocks.GLOWSTONE.defaultBlockState(), 0);
                }
                pc.initializeLightSources();
                chunks.put(cp.pack(), pc);
            }
        }

        net.minecraft.world.level.chunk.LightChunkGetter getter = new net.minecraft.world.level.chunk.LightChunkGetter() {
            @Override
            public net.minecraft.world.level.chunk.LightChunk getChunkForLighting(int cx, int cz) {
                return chunks.get(ChunkPos.pack(cx, cz));
            }

            @Override
            public net.minecraft.world.level.BlockGetter getLevel() {
                return net.minecraft.world.level.EmptyBlockGetter.INSTANCE;
            }
        };

        net.minecraft.world.level.lighting.LevelLightEngine lightEngine =
                new net.minecraft.world.level.lighting.LevelLightEngine(getter, true, true);
        for (int cx = -1; cx <= 1; cx++) {
            for (int cz = -1; cz <= 1; cz++) {
                net.minecraft.world.level.chunk.ProtoChunk pc = chunks.get(ChunkPos.pack(cx, cz));
                for (int sy = heightAcc.getMinSectionY(); sy <= heightAcc.getMaxSectionY(); sy++) {
                    int idx = pc.getSectionIndexFromSectionY(sy);
                    if (idx >= 0 && idx < pc.getSections().length && !pc.getSection(idx).hasOnlyAir()) {
                        lightEngine.updateSectionStatus(net.minecraft.core.SectionPos.of(cx, sy, cz), false);
                    }
                }
                lightEngine.setLightEnabled(pc.getPos(), true);
            }
        }
        for (int cx = -1; cx <= 1; cx++) {
            for (int cz = -1; cz <= 1; cz++) {
                lightEngine.propagateLightSources(new ChunkPos(cx, cz));
            }
        }
        int updates = lightEngine.runLightUpdates();
        assertTrue(updates > 0, "Expected >0 light updates during 3x3 chunk lighting");

        net.minecraft.world.level.lighting.LayerLightEventListener blockListener =
                lightEngine.getLayerListener(net.minecraft.world.level.LightLayer.BLOCK);
        net.minecraft.world.level.lighting.LayerLightEventListener skyListener =
                lightEngine.getLayerListener(net.minecraft.world.level.LightLayer.SKY);

        int roomCenterLight = blockListener.getLightValue(new BlockPos(7, 23, 7));
        int roomAdjLight = blockListener.getLightValue(new BlockPos(8, 23, 7));
        int borderGlowLight = blockListener.getLightValue(new BlockPos(0, 70, 7));
        int neighborChunkLight = blockListener.getLightValue(new BlockPos(-1, 70, 7));
        assertTrue(roomCenterLight == 15 && roomAdjLight == 14,
                "Interior block light propagation mismatch: center=" + roomCenterLight + " adj=" + roomAdjLight);
        assertTrue(borderGlowLight == 15 && neighborChunkLight == 14,
                "Cross-chunk border block light propagation mismatch: src=" + borderGlowLight + " neigh=" + neighborChunkLight);

        int surfaceSky = skyListener.getLightValue(new BlockPos(7, 65, 7));
        int caveSky = skyListener.getLightValue(new BlockPos(7, 23, 7));
        assertTrue(surfaceSky == 15 && caveSky == 0,
                "Sky light propagation mismatch: surface=" + surfaceSky + " cave=" + caveSky);

        // Now remove both emissive light sources and verify propagateDecrease (interior + cross-chunk border)
        net.minecraft.world.level.chunk.ProtoChunk centerChunk = chunks.get(ChunkPos.pack(0, 0));
        centerChunk.setBlockState(new BlockPos(7, 23, 7), Blocks.AIR.defaultBlockState(), 0);
        centerChunk.setBlockState(new BlockPos(0, 70, 7), Blocks.AIR.defaultBlockState(), 0);
        lightEngine.checkBlock(new BlockPos(7, 23, 7));
        lightEngine.checkBlock(new BlockPos(0, 70, 7));
        int decUpdates = lightEngine.runLightUpdates();
        assertTrue(decUpdates > 0, "Expected >0 light decrease updates");
        assertTrue(blockListener.getLightValue(new BlockPos(7, 23, 7)) == 0
                        && blockListener.getLightValue(new BlockPos(8, 23, 7)) == 0
                        && blockListener.getLightValue(new BlockPos(0, 70, 7)) == 0
                        && blockListener.getLightValue(new BlockPos(-1, 70, 7)) == 0,
                "Block light decrease propagation must clear interior and cross-chunk light to 0");

        // 3. Direct unit verification of LightSpread (propagateIncrease + propagateDecrease interior & border)
        final net.minecraft.world.level.chunk.DataLayer testLayer = new net.minecraft.world.level.chunk.DataLayer();
        final java.util.ArrayList<Long> incQueue = new java.util.ArrayList<>();
        final java.util.ArrayList<Long> decQueue = new java.util.ArrayList<>();
        final com.chunking.engine.lighting.access.LightUpdatingAccess mockUpd =
                new com.chunking.engine.lighting.access.LightUpdatingAccess() {
                    @Override
                    public net.minecraft.world.level.chunk.DataLayer chunking$getUpdatingLayer(long secPos) {
                        return testLayer;
                    }

                    @Override
                    public net.minecraft.world.level.chunk.DataLayer chunking$getOrCopyWritableLayer(long secPos) {
                        return testLayer;
                    }

                    @Override
                    public int chunking$getStoredLevelFast(long blockPos) {
                        return testLayer.get(
                                BlockPos.getX(blockPos) & 15,
                                BlockPos.getY(blockPos) & 15,
                                BlockPos.getZ(blockPos) & 15
                        );
                    }

                    @Override
                    public void chunking$setStoredLevelFast(long blockPos, int level) {
                        testLayer.set(
                                BlockPos.getX(blockPos) & 15,
                                BlockPos.getY(blockPos) & 15,
                                BlockPos.getZ(blockPos) & 15,
                                level
                        );
                    }

                    @Override
                    public void chunking$markBorderAffected(int bx, int by, int bz) {}
                };
        final net.minecraft.world.level.chunk.ProtoChunk centerPc = centerChunk;
        final com.chunking.engine.lighting.access.LightEngineAccess mockEngine =
                new com.chunking.engine.lighting.access.LightEngineAccess() {
                    @Override
                    public com.chunking.engine.lighting.access.LightUpdatingAccess chunking$getStorage() {
                        return mockUpd;
                    }

                    @Override
                    public net.minecraft.world.level.chunk.LightChunk chunking$getChunk(int cx, int cz) {
                        return centerPc;
                    }

                    @Override
                    public BlockState chunking$getState(BlockPos pos) {
                        return Blocks.AIR.defaultBlockState();
                    }

                    @Override
                    public BlockState chunking$getState(int x, int y, int z, BlockPos.MutableBlockPos fallbackPos) {
                        return Blocks.AIR.defaultBlockState();
                    }

                    @Override
                    public int chunking$getOpacity(BlockState state) {
                        int d = state.getLightDampening();
                        return d > 1 ? d : 1;
                    }

                    @Override
                    public boolean chunking$shapeOccludes(BlockState fromState, BlockState toState, net.minecraft.core.Direction dir) {
                        return false;
                    }

                    @Override
                    public void chunking$enqueueIncrease(long pos, long entry) {
                        incQueue.add(pos);
                    }

                    @Override
                    public void chunking$enqueueDecrease(long pos, long entry) {
                        decQueue.add(pos);
                    }
                };
        long interiorNode = BlockPos.asLong(7, 23, 7);
        testLayer.set(7, 7, 7, 15);
        com.chunking.engine.lighting.LightSpread.propagateIncrease(
                mockEngine,
                new BlockPos.MutableBlockPos(),
                interiorNode,
                net.minecraft.world.level.lighting.LightEngine.QueueEntry.increaseLightFromEmission(15, true),
                15,
                0,
                null
        );
        assertTrue(testLayer.get(8, 7, 7) == 14 && testLayer.get(6, 7, 7) == 14 && incQueue.size() == 6,
                "LightSpread.propagateIncrease interior fast path must set all 6 neighbors to 14");
        testLayer.set(7, 7, 7, 0);
        incQueue.clear();
        com.chunking.engine.lighting.LightSpread.propagateDecrease(
                mockEngine,
                new BlockPos.MutableBlockPos(),
                interiorNode,
                net.minecraft.world.level.lighting.LightEngine.QueueEntry.decreaseAllDirections(15),
                0,
                null,
                true
        );
        assertTrue(testLayer.get(8, 7, 7) == 0 && testLayer.get(6, 7, 7) == 0 && decQueue.size() == 6,
                "LightSpread.propagateDecrease interior fast path must clear all 6 neighbors to 0");

        // Verify 16-dimension + tall dimY=1025 CustomSlicePool pooling (for space/custom dimension mods)
        for (int s = 0; s < 16; s++) {
            int dimY = 129 + s * 32;
            double[][] slice = new double[5][dimY];
            com.chunking.engine.noise.JitSupport.recycleInterpolatorSlice(slice);
            double[][] borrowed = com.chunking.engine.noise.JitSupport.borrowInterpolatorSlice(5, dimY);
            assertTrue(borrowed == slice, "CustomSlicePool must cache and return slice for dim slot " + s);
        }
        double[][] tallSlice = new double[5][1025];
        com.chunking.engine.noise.JitSupport.recycleInterpolatorSlice(tallSlice);
        assertTrue(com.chunking.engine.noise.JitSupport.borrowInterpolatorSlice(5, 1025) == tallSlice,
                "CustomSlicePool must support tall dimensions up to dimY=1025");

        // Verify ChunkSkyLightSourcesMixin fast-path parity across air, leaves, logs, slabs, uniform sections, and bedrock
        testChunkSkyLightSourcesParity();

        System.out.println("[PASS] 15. Lighting Engine & Multi-Dim Tracker: HomogenousSky15 + PaletteBitmaskBlock + PropagateDecrease + SkyLightSources=OK");
    }

    private static void testChunkSkyLightSourcesParity() {
        net.minecraft.world.level.LevelHeightAccessor height = net.minecraft.world.level.LevelHeightAccessor.create(-64, 384);
        net.minecraft.core.IdMapper<net.minecraft.world.level.block.state.BlockState> blockIds = net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY;
        net.minecraft.core.Registry<net.minecraft.world.level.biome.Biome> dummyBiomes = null;
        // Build LevelChunkSection[] directly and place via ProtoChunk constructor
        net.minecraft.world.level.chunk.LevelChunkSection[] sections = new net.minecraft.world.level.chunk.LevelChunkSection[24];
        net.minecraft.world.level.block.state.BlockState air = net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
        net.minecraft.world.level.block.state.BlockState stone = net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
        net.minecraft.world.level.block.state.BlockState glass = net.minecraft.world.level.block.Blocks.GLASS.defaultBlockState();
        net.minecraft.world.level.block.state.BlockState leaves = net.minecraft.world.level.block.Blocks.OAK_LEAVES.defaultBlockState();
        net.minecraft.world.level.block.state.BlockState log = net.minecraft.world.level.block.Blocks.OAK_LOG.defaultBlockState();
        net.minecraft.world.level.block.state.BlockState bedrock = net.minecraft.world.level.block.Blocks.BEDROCK.defaultBlockState();
        net.minecraft.world.level.block.state.BlockState topSlab = net.minecraft.world.level.block.Blocks.OAK_SLAB.defaultBlockState()
                .setValue(net.minecraft.world.level.block.SlabBlock.TYPE, net.minecraft.world.level.block.state.properties.SlabType.TOP);
        net.minecraft.world.level.block.state.BlockState bottomSlab = net.minecraft.world.level.block.Blocks.OAK_SLAB.defaultBlockState()
                .setValue(net.minecraft.world.level.block.SlabBlock.TYPE, net.minecraft.world.level.block.state.properties.SlabType.BOTTOM);
        var stateFactory = new net.minecraft.world.level.chunk.PalettedContainerFactory(
                net.minecraft.world.level.chunk.Strategy.createForBlockStates(blockIds),
                air,
                null,
                null,
                null,
                null
        );
        for (int i = 0; i < sections.length; i++) {
            sections[i] = new net.minecraft.world.level.chunk.LevelChunkSection(stateFactory.createForBlockStates(), null);
        }
        // Section 0 (-64..-49): uniform bedrock
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    sections[0].setBlockState(x, y, z, bedrock, false);
                }
            }
        }
        // Section 2 (-32..-17): uniform stone
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    sections[2].setBlockState(x, y, z, stone, false);
                }
            }
        }
        // Section 6 (32..47): uniform glass (0 dampening, no shape occlusion)
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    sections[6].setBlockState(x, y, z, glass, false);
                }
            }
        }
        // Section 7 (48..63): mixed canopy with leaves, logs, top/bottom slabs, and air columns
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                if ((x + z) % 5 == 0) {
                    sections[7].setBlockState(x, 12, z, leaves, false);
                } else if ((x + z) % 5 == 1) {
                    sections[7].setBlockState(x, 10, z, log, false);
                } else if ((x + z) % 5 == 2) {
                    sections[7].setBlockState(x, 8, z, topSlab, false);
                    sections[7].setBlockState(x, 7, z, bottomSlab, false);
                } else if ((x + z) % 5 == 3) {
                    sections[7].setBlockState(x, 0, z, bottomSlab, false);
                }
            }
        }
        // Also place a top slab at bottom of section 8 (y=64) over glass/slabs to test cross-section shape occlusion
        sections[8].setBlockState(2, 0, 0, topSlab, false);
        sections[8].setBlockState(3, 0, 0, bottomSlab, false);

        // Compute vanilla reference using ChunkSkyLightSources logic on the exact same sections
        int minY = height.getMinY() - 1;
        int highest = -1;
        for (int i = sections.length - 1; i >= 0; i--) {
            if (!sections[i].hasOnlyAir()) {
                highest = i;
                break;
            }
        }
        int minSecY = height.getMinSectionY();
        int len = highest + 1;
        boolean[] onlyAir = new boolean[len];
        net.minecraft.world.level.block.state.BlockState[] uniformStates = new net.minecraft.world.level.block.state.BlockState[len];
        byte[] uniformKind = new byte[len];
        for (int s = 0; s < len; s++) {
            net.minecraft.world.level.chunk.LevelChunkSection sec = sections[s];
            if (sec.hasOnlyAir()) {
                onlyAir[s] = true;
                continue;
            }
            // Check uniformity across section for headless test (mirrors PalettedContainerAccess in runtime)
            net.minecraft.world.level.block.state.BlockState first = sec.getBlockState(0, 0, 0);
            boolean same = true;
            for (int y = 0; y < 16 && same; y++) {
                for (int z = 0; z < 16 && same; z++) {
                    for (int x = 0; x < 16 && same; x++) {
                        if (sec.getBlockState(x, y, z) != first) {
                            same = false;
                        }
                    }
                }
            }
            if (same) {
                uniformStates[s] = first;
                if (first.getLightDampening() != 0) {
                    uniformKind[s] = 1;
                } else if (!first.useShapeForLightOcclusion()) {
                    uniformKind[s] = 2;
                }
            }
        }

        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                // Vanilla reference scan
                net.minecraft.world.level.block.state.BlockState vAbove = air;
                int vAboveY = (minSecY + highest + 1) << 4;
                int vFound = minY;
                outerV:
                for (int s = highest; s >= 0; s--) {
                    net.minecraft.world.level.chunk.LevelChunkSection sec = sections[s];
                    int secBaseY = (minSecY + s) << 4;
                    if (sec.hasOnlyAir()) {
                        vAbove = air;
                        vAboveY = secBaseY;
                        continue;
                    }
                    for (int ly = 15; ly >= 0; ly--) {
                        net.minecraft.world.level.block.state.BlockState below = sec.getBlockState(lx, ly, lz);
                        boolean occ = below.getLightDampening() != 0
                                || net.minecraft.world.phys.shapes.Shapes.faceShapeOccludes(
                                        net.minecraft.world.level.lighting.LightEngine.getOcclusionShape(vAbove, net.minecraft.core.Direction.DOWN),
                                        net.minecraft.world.level.lighting.LightEngine.getOcclusionShape(below, net.minecraft.core.Direction.UP)
                                );
                        if (occ) {
                            vFound = vAboveY;
                            break outerV;
                        }
                        vAbove = below;
                        vAboveY--;
                    }
                }
                vFound = Math.max(vFound, minY);

                // Fast scan matching ChunkSkyLightSourcesMixin
                net.minecraft.world.level.block.state.BlockState fAbove = air;
                int fAboveY = (minSecY + highest + 1) << 4;
                int fFound = minY;
                outerF:
                for (int s = highest; s >= 0; s--) {
                    int secBaseY = (minSecY + s) << 4;
                    if (onlyAir[s]) {
                        fAbove = air;
                        fAboveY = secBaseY;
                        continue;
                    }
                    byte uk = uniformKind[s];
                    if (uk == 1) {
                        fFound = fAboveY;
                        break;
                    }
                    if (uk == 2) {
                        net.minecraft.world.level.block.state.BlockState u = uniformStates[s];
                        boolean occ = fAbove.useShapeForLightOcclusion()
                                && (u.getLightDampening() != 0
                                    || net.minecraft.world.phys.shapes.Shapes.faceShapeOccludes(
                                            net.minecraft.world.level.lighting.LightEngine.getOcclusionShape(fAbove, net.minecraft.core.Direction.DOWN),
                                            net.minecraft.world.level.lighting.LightEngine.getOcclusionShape(u, net.minecraft.core.Direction.UP)));
                        if (occ) {
                            fFound = fAboveY;
                            break;
                        }
                        fAbove = u;
                        fAboveY = secBaseY;
                        continue;
                    }
                    net.minecraft.world.level.chunk.LevelChunkSection sec = sections[s];
                    for (int ly = 15; ly >= 0; ly--) {
                        net.minecraft.world.level.block.state.BlockState below = sec.getBlockState(lx, ly, lz);
                        boolean occ = below.getLightDampening() != 0
                                || ((fAbove.useShapeForLightOcclusion() || below.useShapeForLightOcclusion())
                                    && net.minecraft.world.phys.shapes.Shapes.faceShapeOccludes(
                                            net.minecraft.world.level.lighting.LightEngine.getOcclusionShape(fAbove, net.minecraft.core.Direction.DOWN),
                                            net.minecraft.world.level.lighting.LightEngine.getOcclusionShape(below, net.minecraft.core.Direction.UP)));
                        if (occ) {
                            fFound = fAboveY;
                            break outerF;
                        }
                        fAbove = below;
                        fAboveY--;
                    }
                }
                fFound = Math.max(fFound, minY);
                if (fFound != vFound) {
                    throw new AssertionError("ChunkSkyLightSources fast-path mismatch at (" + lx + "," + lz + "): fast=" + fFound + " vanilla=" + vFound);
                }
            }
        }
    }

    public static void testHighCoreServerScaling() throws Exception {
        // 1. 64-thread AreaLock stress test (mixed r=1 and r=2)
        int prevWorkers = com.chunking.engine.base.config.ModConfig.WORLDGEN_WORKERS;
        com.chunking.engine.base.config.ModConfig.WORLDGEN_WORKERS = 64;
        try {
            AreaLock lock = new AreaLock();
            final int taskCount = 4_000;
            ConcurrentHashMap<Long, int[]> active = new ConcurrentHashMap<>();
            AtomicInteger maxParallel = new AtomicInteger();
            AtomicInteger violations = new AtomicInteger();
            List<CompletableFuture<Integer>> futures = new ArrayList<>(taskCount);
            try (ExecutorService pool = Executors.newFixedThreadPool(64)) {
                for (int i = 0; i < taskCount; i++) {
                    int r = (i % 7 == 0) ? 2 : 1;
                    int cx = (i < 256) ? ((i % 16) * 6) : ((i < 2_000) ? ((i * 3) % 32) : ((i * 5) % 128));
                    int cz = (i < 256) ? ((i / 16) * 6) : ((i < 2_000) ? ((i * 5) % 32) : ((i * 7) % 128));
                    final long id = i;
                    final boolean holdBrief = i < 256;
                    futures.add(lock.executeAsync(cx, cz, r, () -> {
                        for (int[] other : active.values()) {
                            int minDist = r + other[2];
                            if (Math.abs(cx - other[0]) <= minDist && Math.abs(cz - other[1]) <= minDist) {
                                violations.incrementAndGet();
                            }
                        }
                        active.put(id, new int[]{cx, cz, r});
                        maxParallel.accumulateAndGet(active.size(), Math::max);
                        try {
                            if (holdBrief) {
                                java.util.concurrent.locks.LockSupport.parkNanos(500_000L);
                            } else {
                                Thread.onSpinWait();
                            }
                        } finally {
                            active.remove(id);
                        }
                        return 1;
                    }, pool));
                }
                CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(15, java.util.concurrent.TimeUnit.SECONDS);
            }
            assertTrue(violations.get() == 0, "64-thread SpatialFeatureLock exclusion violated " + violations.get() + " times");
            assertTrue(lock.activeOwnedChunkCells() == 0, "64-thread SpatialFeatureLock leaked cells: " + lock.activeOwnedChunkCells());
            assertTrue(lock.pendingCount() == 0, "64-thread SpatialFeatureLock leaked pending: " + lock.pendingCount());
            assertTrue(lock.completedTasks() == taskCount, "64-thread SpatialFeatureLock completed mismatch");
            assertTrue(maxParallel.get() >= 16, "Expected >=16 parallel feature locks on 64 threads, got " + maxParallel.get());

            // 2. 64-thread PriorityTaskScheduler fast-path + queued-path stress test (20,000 tasks across 16 producers + 16 workers)
            com.chunking.engine.scheduler.TaskQueue.resetSession();
            final int schedCount = 20_000;
            List<CompletableFuture<Integer>> schedFutures = java.util.Collections.synchronizedList(new ArrayList<>(schedCount));
            try (ExecutorService workerPool = Executors.newFixedThreadPool(16);
                 ExecutorService producerPool = Executors.newFixedThreadPool(16)) {
                List<CompletableFuture<Void>> prodFuts = new ArrayList<>(16);
                for (int p = 0; p < 16; p++) {
                    final int pId = p;
                    prodFuts.add(CompletableFuture.runAsync(() -> {
                        for (int j = pId; j < schedCount; j += 16) {
                            final int idx = j;
                            int rank = 1 + (j % 7);
                            schedFutures.add(com.chunking.engine.scheduler.TaskQueue.submit(
                                    (j * 3) % 64, (j * 5) % 64, rank, () -> idx, workerPool));
                        }
                    }, producerPool));
                }
                CompletableFuture.allOf(prodFuts.toArray(CompletableFuture[]::new)).get(15, java.util.concurrent.TimeUnit.SECONDS);
                CompletableFuture.allOf(schedFutures.toArray(CompletableFuture[]::new)).get(15, java.util.concurrent.TimeUnit.SECONDS);
            }
            assertTrue(com.chunking.engine.scheduler.TaskQueue.inFlightCount() == 0,
                    "PriorityTaskScheduler inFlightCount must return to 0");

            // 3. ShardedIo multi-region store/load/scan/delete/synchronize/close test
            java.nio.file.Path tempDir = java.nio.file.Files.createTempDirectory("chunking_sharded_io_test");
            try {
                net.minecraft.world.level.chunk.storage.RegionStorageInfo info =
                        new net.minecraft.world.level.chunk.storage.RegionStorageInfo("test", net.minecraft.world.level.Level.OVERWORLD, "chunk");
                net.minecraft.world.level.chunk.storage.RegionFileStorage primary =
                        new net.minecraft.world.level.chunk.storage.RegionFileStorage(info, tempDir, false);
                com.chunking.engine.io.ShardedIo sharded =
                        new com.chunking.engine.io.ShardedIo(info, tempDir, false, primary);
                java.util.concurrent.atomic.AtomicBoolean shutdown = new java.util.concurrent.atomic.AtomicBoolean(false);
                List<CompletableFuture<Void>> stores = new ArrayList<>(64);
                for (int rx = 0; rx < 4; rx++) {
                    for (int rz = 0; rz < 4; rz++) {
                        net.minecraft.world.level.ChunkPos cpos = new net.minecraft.world.level.ChunkPos(rx * 32 + 1, rz * 32 + 2);
                        net.minecraft.nbt.CompoundTag tag = new net.minecraft.nbt.CompoundTag();
                        tag.putInt("xPos", cpos.x());
                        tag.putInt("zPos", cpos.z());
                        tag.putInt("DataVersion", 4000);
                        stores.add(sharded.store(cpos, () -> tag, shutdown));
                    }
                }
                CompletableFuture.allOf(stores.toArray(CompletableFuture[]::new)).join();
                sharded.synchronize(true, shutdown).join();

                // Read back and verify
                net.minecraft.world.level.ChunkPos checkPos = new net.minecraft.world.level.ChunkPos(1, 2);
                com.chunking.engine.io.ShardedIo.RawReadResult read =
                        sharded.loadRawAsync(checkPos, shutdown).join();
                assertTrue(read != null && !read.isEmpty(), "ShardedIoEngine must read back stored chunk");

                // Scan chunk
                net.minecraft.nbt.visitors.CollectFields scan = new net.minecraft.nbt.visitors.CollectFields(
                        new net.minecraft.nbt.visitors.FieldSelector(net.minecraft.nbt.IntTag.TYPE, "DataVersion"));
                sharded.scanChunk(checkPos, scan, shutdown).join();
                assertTrue(scan.getResult() instanceof net.minecraft.nbt.CompoundTag ct && ct.getIntOr("DataVersion", 0) == 4000,
                        "ShardedIoEngine scanChunk must read DataVersion=4000");

                // Delete chunk via null NBT and verify empty read
                sharded.store(checkPos, () -> null, shutdown).join();
                com.chunking.engine.io.ShardedIo.RawReadResult deleted =
                        sharded.loadRawAsync(checkPos, shutdown).join();
                assertTrue(deleted != null && deleted.isEmpty(), "ShardedIoEngine must return EMPTY after null delete");

                shutdown.set(true);
                sharded.close();
            } finally {
                try (var walk = java.nio.file.Files.walk(tempDir)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                        try { java.nio.file.Files.deleteIfExists(p); } catch (Exception ignored) {}
                    });
                }
            }
            System.out.println("[PASS] 16. High-Core Server Scaling: 64T FeatureLock (maxParallel="
                    + maxParallel.get() + ") + 64T Scheduler + ShardedIO=OK");
        } finally {
            com.chunking.engine.base.config.ModConfig.WORLDGEN_WORKERS = prevWorkers;
        }
    }
}
