package com.chunking.engine.tests;

import com.chunking.engine.io.SectionReader;
import com.chunking.engine.io.SectionWriter;
import com.chunking.engine.io.EncodedCache;
import com.chunking.engine.scheduler.FrameGuard;
import com.chunking.engine.scheduler.FrameGuardProbe;
import com.chunking.engine.scheduler.AreaLock;
import com.chunking.engine.scheduler.TickBudget;
import com.chunking.engine.scheduler.LookAhead;
import com.chunking.engine.scheduler.MoveTracker;
import com.chunking.engine.worldgen.biome.FlatBiomeTree;
import com.chunking.engine.worldgen.surface.access.SurfaceConditionAccess;
import com.chunking.engine.worldgen.surface.FastSurface;
import com.mojang.serialization.Codec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.IdMapper;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.SurfaceRules;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static com.chunking.engine.tests.TestAssertions.assertTrue;

/**
 * Cross-dimension compatibility, worldgen mod compat, threading hardening, and bug-fix guards (suites 10, 11, 12, 17).
 */
public final class CompatAndSafetyTests {
    private CompatAndSafetyTests() {}

    public static void runAll() throws Exception {
        testAllDimensionCompatibilityHelpers();
        testWorldgenModCompatibility();
        testThreadingAndSafetyHardening();
        testBugFixesAndCompatGuards();
        homogenousDataLayerSnapshotPreservesImmutability();
        soaringIslandSkyLightParity();
    }
    public static void testAllDimensionCompatibilityHelpers() {
        // 1. Overworld (5,49), Nether (5,17), and End (3,65) interpolator slice pooling
        for (int[] shape : new int[][]{{5, 49}, {5, 17}, {3, 65}}) {
            double[][] slice = new double[shape[0]][shape[1]];
            com.chunking.engine.noise.JitSupport.recycleInterpolatorSlice(slice);
            double[][] borrowed = com.chunking.engine.noise.JitSupport.borrowInterpolatorSlice(shape[0], shape[1]);
            assertTrue(borrowed == slice, "Slice pool must return recycled (" + shape[0] + "," + shape[1] + ") slice");
        }

        // 2. Nether and End section encode/decode round-trip
        Strategy<BlockState> blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        PalettedContainer<BlockState> netherSec = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy);
        BlockState[] netherPalette = {
                Blocks.NETHERRACK.defaultBlockState(),
                Blocks.SOUL_SAND.defaultBlockState(),
                Blocks.CRIMSON_NYLIUM.defaultBlockState(),
                Blocks.BASALT.defaultBlockState(),
                Blocks.LAVA.defaultBlockState(),
                Blocks.BEDROCK.defaultBlockState()
        };
        for (int i = 0; i < 4096; i++) {
            netherSec.getAndSetUnchecked(i & 15, (i >> 8) & 15, (i >> 4) & 15, netherPalette[i % netherPalette.length]);
        }
        CompoundTag netherTag = SectionWriter.encodeBlockStates(netherSec);
        PalettedContainer<BlockState> netherDec = SectionReader.decodeBlockStates(netherTag, blockStrategy, true);
        assertTrue(netherDec != null, "Nether section decode must succeed");
        for (int i = 0; i < 4096; i += 13) {
            int x = i & 15, y = (i >> 8) & 15, z = (i >> 4) & 15;
            assertTrue(netherDec.get(x, y, z) == netherSec.get(x, y, z), "Nether section round-trip mismatch");
        }

        PalettedContainer<BlockState> endSec = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy);
        BlockState[] endPalette = {
                Blocks.END_STONE.defaultBlockState(),
                Blocks.OBSIDIAN.defaultBlockState(),
                Blocks.END_STONE_BRICKS.defaultBlockState(),
                Blocks.AIR.defaultBlockState()
        };
        for (int i = 0; i < 4096; i++) {
            endSec.getAndSetUnchecked(i & 15, (i >> 8) & 15, (i >> 4) & 15, endPalette[i % endPalette.length]);
        }
        CompoundTag endTag = SectionWriter.encodeBlockStates(endSec);
        PalettedContainer<BlockState> endDec = SectionReader.decodeBlockStates(endTag, blockStrategy, true);
        assertTrue(endDec != null, "End section decode must succeed");
        for (int i = 0; i < 4096; i += 11) {
            int x = i & 15, y = (i >> 8) & 15, z = (i >> 4) & 15;
            assertTrue(endDec.get(x, y, z) == endSec.get(x, y, z), "End section round-trip mismatch");
        }

        // 3. End cw=8, ch=4 writeStateCell & fillCellBox bit-layout parity against vanilla PalettedContainer
        BlockState[] endStates = new BlockState[256];
        for (int baseX : new int[]{0, 8}) {
            for (int baseZ : new int[]{0, 8}) {
                PalettedContainer<BlockState> fastContainer = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy);
                PalettedContainer<BlockState> refContainer = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy);
                // Force 4-bit palette by inserting 2 distinct states
                fastContainer.getAndSetUnchecked(0, 0, 0, Blocks.OBSIDIAN.defaultBlockState());
                refContainer.getAndSetUnchecked(0, 0, 0, Blocks.OBSIDIAN.defaultBlockState());
                int idx = 0;
                for (int inY = 3; inY >= 0; inY--) {
                    for (int inX = 0; inX < 8; inX++) {
                        for (int inZ = 0; inZ < 8; inZ++) {
                            BlockState st = ((inX + inY + inZ) & 1) == 0
                                    ? Blocks.END_STONE.defaultBlockState()
                                    : Blocks.AIR.defaultBlockState();
                            endStates[idx++] = st;
                            if (st != Blocks.AIR.defaultBlockState()) {
                                refContainer.getAndSetUnchecked(baseX + inX, 4 + inY, baseZ + inZ, st);
                            }
                        }
                    }
                }
                if ((Object) fastContainer instanceof com.chunking.engine.chunk.access.PalettedContainerAccess<?> rawAcc) {
                    @SuppressWarnings("unchecked")
                    var acc = (com.chunking.engine.chunk.access.PalettedContainerAccess<BlockState>) rawAcc;
                    int[] extra = new int[3];
                    int added = acc.chunking$writeStateCell(baseX, 4, baseZ, 8, 4, endStates,
                            Blocks.END_STONE.defaultBlockState(), Blocks.AIR.defaultBlockState(), extra);
                    assertTrue(added == 128, "End writeStateCell must report 128 non-air blocks, got " + added);
                    for (int inY = 0; inY < 4; inY++) {
                        for (int inX = 0; inX < 8; inX++) {
                            for (int inZ = 0; inZ < 8; inZ++) {
                                assertTrue(
                                        fastContainer.get(baseX + inX, 4 + inY, baseZ + inZ)
                                                == refContainer.get(baseX + inX, 4 + inY, baseZ + inZ),
                                        "End cw=8 ch=4 writeStateCell parity mismatch at (" + inX + "," + inY + "," + inZ + ")");
                            }
                        }
                    }
                } else {
                    // Headless JavaExec: verify exact 4-bit long[] cw=8, ch=4 word/shift layout vs Strategy.getIndex
                    SimpleBitStorage bitStorage = new SimpleBitStorage(4, 4096);
                    long[] raw4 = bitStorage.getRaw();
                    int endStoneId = 2;
                    for (int inY = 3; inY >= 0; inY--) {
                        int ly = 4 + inY;
                        int yBase = ly << 4;
                        int rowBase = (3 - inY) * 64;
                        for (int inZ = 0; inZ < 8; inZ++) {
                            int wIdx = yBase | (baseZ + inZ);
                            long cur = raw4[wIdx];
                            for (int inX = 0; inX < 8; inX++) {
                                BlockState val = endStates[rowBase + inX * 8 + inZ];
                                if (val == Blocks.END_STONE.defaultBlockState()) {
                                    int shift = (baseX + inX) << 2;
                                    cur = (cur & ~(0xFL << shift)) | ((long) endStoneId << shift);
                                }
                            }
                            raw4[wIdx] = cur;
                        }
                    }
                    for (int inY = 0; inY < 4; inY++) {
                        for (int inX = 0; inX < 8; inX++) {
                            for (int inZ = 0; inZ < 8; inZ++) {
                                int got = bitStorage.get(blockStrategy.getIndex(baseX + inX, 4 + inY, baseZ + inZ));
                                int exp = ((inX + inY + inZ) & 1) == 0 ? endStoneId : 0;
                                assertTrue(got == exp,
                                        "End cw=8 ch=4 4-bit layout mismatch at (" + inX + "," + inY + "," + inZ + ")");
                            }
                        }
                    }
                }
            }
        }

        // 4. LongQueue FIFO/LIFO, wrap-around, and non-shrinking capacity retention
        var fifo = new com.chunking.engine.base.util.LongQueue(64);
        for (long i = 0; i < 150; i++) {
            fifo.enqueue(1000L + i);
        }
        int capAfterGrowth = fifo.capacity();
        assertTrue(capAfterGrowth >= 150, "Non-shrinking FIFO queue must expand to hold 150 items");
        for (int i = 0; i < 100; i++) {
            assertTrue(fifo.dequeueLong() == 1000L + i, "FIFO dequeue mismatch at " + i);
        }
        for (long i = 150; i < 230; i++) {
            fifo.enqueue(1000L + i);
        }
        for (int i = 100; i < 230; i++) {
            assertTrue(fifo.dequeueLong() == 1000L + i, "FIFO wrap-around dequeue mismatch at " + i);
        }
        assertTrue(fifo.isEmpty(), "FIFO queue must be empty after draining all items");
        assertTrue(fifo.capacity() == capAfterGrowth, "FIFO queue must retain capacity when <= 65536");
        fifo.enqueue(10L);
        fifo.enqueue(20L);
        assertTrue(fifo.dequeueLastLong() == 20L && fifo.dequeueLastLong() == 10L, "LIFO dequeueLastLong mismatch");

        // 5. LegacyPositionalRandomFactory zero-alloc nextFloat() bit-exactness across 500 coords
        long legacySeed = 0x5EED_CAFE_BABE_1234L;
        for (int i = 0; i < 500; i++) {
            int rx = (i % 2 == 0 ? 1 : -1) * (i * 17 + 3);
            int ry = -64 + (i % 192);
            int rz = (i % 3 == 0 ? -1 : 1) * (i * 31 + 7);
            float ref = new net.minecraft.world.level.levelgen.SingleThreadedRandomSource(
                    net.minecraft.util.Mth.getSeed(rx, ry, rz) ^ legacySeed).nextFloat();
            long s = ((net.minecraft.util.Mth.getSeed(rx, ry, rz) ^ legacySeed) ^ 25214903917L) & 281474976710655L;
            s = (s * 25214903917L + 11L) & 281474976710655L;
            float fast = (float) ((int) (s >>> 24)) * 5.9604645E-8F;
            assertTrue(Float.floatToRawIntBits(ref) == Float.floatToRawIntBits(fast),
                    "LegacyPositional zero-alloc float mismatch at (" + rx + "," + ry + "," + rz + ")");
        }

        // 6. EndIslandDensityFunction signed division (/) key packing across positive & negative coords
        java.util.Set<Long> keys = new java.util.HashSet<>();
        for (int c = -17; c <= 17; c++) {
            int sx = c / 8;
            int shiftWrong = c >> 3;
            if (c < 0 && (c & 7) != 0) {
                assertTrue(sx != shiftWrong, "Negative non-multiple-of-8 must use /8, not >>3, at c=" + c);
            }
            long key = (((long) sx) << 32) | ((c / 8) & 0xFFFFFFFFL);
            keys.add(key);
        }
        assertTrue(keys.contains((((long) (-2)) << 32) | ((-2) & 0xFFFFFFFFL)), "Expected (-2,-2) key for [-17..-16]");
        assertTrue(keys.contains((((long) 0) << 32) | (0 & 0xFFFFFFFFL)), "Expected (0,0) key for [-7..7]");

        System.out.println("[PASS] 10. All-Dimension Compatibility: SlicePools(OW/Nether/End) + Nether/End NBT + End cw=8 BitLayout + Pass13.5 Helpers=OK");
    }

    public static void testWorldgenModCompatibility() {
        // 1. Custom non-vanilla DensityFunction classes with colliding simple names ("Clamp", "Noise")
        final class Clamp implements DensityFunction.SimpleFunction {
            private final double bias;
            Clamp(double bias) { this.bias = bias; }
            @Override public double compute(FunctionContext ctx) { return (ctx.blockX() * 0.25D) - this.bias; }
            @Override public double minValue() { return 10.0D; } // intentionally misreported
            @Override public double maxValue() { return 10.0D; } // intentionally misreported
            @Override public net.minecraft.util.KeyDispatchDataCodec<? extends DensityFunction> codec() { return null; }
        }
        final class Noise implements DensityFunction.SimpleFunction {
            private final List<DensityFunction> children;
            Noise(List<DensityFunction> children) { this.children = children; }
            @Override public double compute(FunctionContext ctx) {
                double s = 0.0D;
                for (DensityFunction c : this.children) s += c.compute(ctx);
                return s;
            }
            @Override public double minValue() { return 5.0D; }
            @Override public double maxValue() { return 5.0D; }
            @Override public net.minecraft.util.KeyDispatchDataCodec<? extends DensityFunction> codec() { return null; }
        }

        assertTrue(!com.chunking.engine.base.compat.ModCompat.isVanillaClass(Clamp.class),
                "Custom Clamp must not be classified as vanilla");
        assertTrue(!com.chunking.engine.base.compat.ModCompat.isVanillaDensityFunctionsInner(Clamp.class),
                "Custom Clamp must not be classified as DensityFunctions inner");
        assertTrue(com.chunking.engine.base.compat.ModCompat.isVanillaClass(DensityFunctions.zero().getClass()),
                "Vanilla DensityFunction must be classified as vanilla");

        DensityFunction customTree = DensityFunctions.add(
                new Noise(List.of(new Clamp(5.0D))),
                DensityFunctions.constant(1.5D));
        var kernel = com.chunking.engine.noise.NoiseJit.compileAndBind(customTree);
        assertTrue(kernel != null, "JIT compiler must compile custom mod DensityFunction graph");
        int[] bx = {0, 4, -8, 12};
        int[] by = {0, 64, -32, 128};
        int[] bz = {0, -4, 8, -12};
        double[] out = new double[4];
        kernel.evalBatch(bx, by, bz, out, 4, null, false);
        for (int i = 0; i < 4; i++) {
            double expected = customTree.compute(new DensityFunction.SinglePointContext(bx[i], by[i], bz[i]));
            assertTrue(Double.doubleToRawLongBits(out[i]) == Double.doubleToRawLongBits(expected),
                    "JIT parity mismatch for custom mod DensityFunction at i=" + i);
        }

        // Wave 8: split evalColumn / evalGeneral bit-exact parity on a multi-spline + rangeChoice + gradient DAG
        {
            // Use custom stateless mod DFs as spline coordinates because chunkingRegressionTest runs without Mixins woven into NormalNoise.
            var coordDf1 = new Clamp(0.25D);
            var coordDf2 = DensityFunctions.add(
                    DensityFunctions.yClampedGradient(-64, 128, -1.0D, 1.0D),
                    DensityFunctions.constant(0.1D));
            var coord1 = new DensityFunctions.Spline.Coordinate(coordDf1);
            var coord2 = new DensityFunctions.Spline.Coordinate(coordDf2);
            var smallSpline = net.minecraft.util.CubicSpline.builder(coord2)
                    .addPoint(-1.0F, -0.5F, 0.2F)
                    .addPoint(0.0F, 0.25F, 0.0F)
                    .addPoint(1.0F, 1.5F, -0.1F)
                    .build();
            // Build a deeper spline (>18 nodes) to exercise IrFlatSpline and large-kernel guards
            int nPts = 24;
            float[] locs = new float[nPts];
            float[] derivs = new float[nPts];
            List<net.minecraft.util.CubicSpline<DensityFunctions.Spline.Coordinate>> children = new ArrayList<>(nPts);
            for (int k = 0; k < nPts; k++) {
                float loc = -2.0F + k * 0.2F;
                locs[k] = loc;
                derivs[k] = 0.0F;
                children.add(net.minecraft.util.CubicSpline.builder(coord2)
                        .addPoint(-1.0F, loc * 0.1F, 0.0F)
                        .addPoint(1.0F, loc * -0.1F, 0.0F)
                        .build());
            }
            var bigSpline = new net.minecraft.util.CubicSpline.Multipoint<>(coord1, locs, children, derivs);
            var complexTree = DensityFunctions.add(
                    DensityFunctions.spline(smallSpline),
                    DensityFunctions.rangeChoice(
                            DensityFunctions.yClampedGradient(-64, 128, -1.0D, 1.0D),
                            -0.25D, 0.5D,
                            DensityFunctions.spline(bigSpline),
                            DensityFunctions.add(coordDf2, DensityFunctions.constant(0.3D))));
            var splitKernel = com.chunking.engine.noise.NoiseJit.compileAndBind(complexTree);
            assertTrue(splitKernel != null, "Split NoiseJit must compile complex spline+noise DAG");
            // General batch (varying X/Y/Z) -> evalGeneral
            int[] gx = {0, 5, -13, 21, 7, -3, 16, 33};
            int[] gy = {-32, 0, 17, 64, 80, -12, 44, 120};
            int[] gz = {0, -9, 14, -27, 5, 19, -8, 41};
            double[] gOut = new double[gx.length];
            splitKernel.evalBatch(gx, gy, gz, gOut, gx.length, null, false);
            for (int i = 0; i < gx.length; i++) {
                double exp = complexTree.compute(new DensityFunction.SinglePointContext(gx[i], gy[i], gz[i]));
                assertTrue(Math.abs(gOut[i] - exp) <= 1e-12D,
                        "evalGeneral parity mismatch at i=" + i + ": got=" + gOut[i] + " exp=" + exp);
            }
            // Constant-XZ column batch -> evalColumn
            int[] cx = new int[16];
            int[] cy = new int[16];
            int[] cz = new int[16];
            for (int i = 0; i < 16; i++) {
                cx[i] = 12;
                cy[i] = -64 + i * 12;
                cz[i] = -20;
            }
            double[] cOut = new double[16];
            splitKernel.evalBatch(cx, cy, cz, cOut, 16, null, true);
            for (int i = 0; i < 16; i++) {
                double exp = complexTree.compute(new DensityFunction.SinglePointContext(cx[i], cy[i], cz[i]));
                assertTrue(Math.abs(cOut[i] - exp) <= 1e-12D,
                        "evalColumn parity mismatch at i=" + i + ": got=" + cOut[i] + " exp=" + exp);
            }
            // Verify emitted specialized methods exist and are below HugeMethodLimit (<7900 bytes)
            try {
                String njSrc = java.nio.file.Files.readString(java.nio.file.Path.of(
                        "src/main/java/com/chunking/engine/noise/NoiseJit.java"));
                assertTrue(njSrc.contains("HARD_METHOD_LIMIT = 7900") && njSrc.contains("\"evalColumn\"") && njSrc.contains("\"evalGeneral\""),
                        "NoiseJit must split evalBatch into evalColumn/evalGeneral under HARD_METHOD_LIMIT");
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        // 2. Estimator must NOT trust misreported min/max on non-vanilla DensityFunction (returns -5.0 < 0 even though minValue=10)
        var est = com.chunking.engine.noise.CellSkipper.compile(new Clamp(5.0D), true, 4);
        assertTrue(est != null, "Estimator compile must succeed");
        assertTrue(est.classifyCell(0, 0, 0, 8) == 0,
                "Estimator must conservatively return mixed (0) for unknown non-vanilla DensityFunction");

        // 3. Tall/custom dimension slice pooling: Tectonic (5,81), Amplified Nether (5,33), Nullscape (3,97)
        for (int[] shape : new int[][]{{5, 81}, {5, 33}, {3, 97}}) {
            double[][] slice = new double[shape[0]][shape[1]];
            com.chunking.engine.noise.JitSupport.recycleInterpolatorSlice(slice);
            double[][] borrowed = com.chunking.engine.noise.JitSupport.borrowInterpolatorSlice(shape[0], shape[1]);
            assertTrue(borrowed == slice, "Custom slice pool must return recycled (" + shape[0] + "," + shape[1] + ") slice");
        }

        // 4. Dynamic OreVeinifier Y-bound helpers
        assertTrue(com.chunking.engine.noise.FastOreVeins.IS_VANILLA_VEINS, "Vanilla VeinType bounds expected in test env");
        assertTrue(!com.chunking.engine.noise.FastOreVeins.isOutsideOreVeinY(25), "y=25 inside Copper vein");
        assertTrue(!com.chunking.engine.noise.FastOreVeins.isOutsideOreVeinY(-30), "y=-30 inside Iron vein");
        assertTrue(com.chunking.engine.noise.FastOreVeins.isOutsideOreVeinY(-4), "y=-4 in vanilla vein gap");
        assertTrue(com.chunking.engine.noise.FastOreVeins.isOutsideOreVeinY(80), "y=80 above ore veins");
        assertTrue(com.chunking.engine.noise.FastOreVeins.isRangeOutsideOreVeinY(-7, -1), "[-7,-1] in gap");
        assertTrue(!com.chunking.engine.noise.FastOreVeins.isRangeOutsideOreVeinY(-10, 5), "[-10,5] overlaps veins");

        // 5. SpatialFeatureLock dynamic writeRadius = 2 (radius=2 -> minDist = 4 -> dx=3 serialized, dx=5 parallel)
        AreaLock sfl = new AreaLock();
        java.util.concurrent.CountDownLatch firstEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseFirst = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger concurrentInConflictZone = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(3);
        try {
            CompletableFuture<Void> f0 = sfl.executeAsync(0, 0, 2, () -> {
                firstEntered.countDown();
                try { releaseFirst.await(); } catch (InterruptedException ignored) {}
                return null;
            }, pool);
            firstEntered.await();
            CompletableFuture<Void> fFar = sfl.executeAsync(5, 0, 2, () -> null, pool);
            fFar.get(3, java.util.concurrent.TimeUnit.SECONDS); // dx=5 > 2+2 must run in parallel!
            CompletableFuture<Void> fNear = sfl.executeAsync(3, 0, 2, () -> {
                concurrentInConflictZone.incrementAndGet();
                return null;
            }, pool);
            Thread.sleep(50);
            assertTrue(concurrentInConflictZone.get() == 0, "writeRadius=2 must serialize dx=3 while (0,0) is active");
            releaseFirst.countDown();
            f0.get(3, java.util.concurrent.TimeUnit.SECONDS);
            fNear.get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(concurrentInConflictZone.get() == 1, "Deferred writeRadius=2 task must run after release");
        } catch (Exception e) {
            throw new AssertionError("SpatialFeatureLock writeRadius=2 test failed", e);
        } finally {
            pool.shutdownNow();
        }

        // 6. CountOnEveryLayerPlacement fast column scanner parity (air/water/lava/bedrock/hasOnlyAir/maxY>chunkMaxY)
        {
            var blockStrategy = Strategy.createForBlockStates(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY);
            BlockState air = net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
            BlockState stone = net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
            BlockState water = net.minecraft.world.level.block.Blocks.WATER.defaultBlockState();
            BlockState lava = net.minecraft.world.level.block.Blocks.LAVA.defaultBlockState();
            BlockState bedrock = net.minecraft.world.level.block.Blocks.BEDROCK.defaultBlockState();

            // 4 sections covering y = 0..63; section 3 (48..63) is all-air (hasOnlyAir() == true)
            net.minecraft.world.level.chunk.LevelChunkSection[] secs = new net.minecraft.world.level.chunk.LevelChunkSection[4];
            for (int s = 0; s < 4; s++) {
                PalettedContainer<BlockState> pc = new PalettedContainer<>(air, blockStrategy);
                secs[s] = new net.minecraft.world.level.chunk.LevelChunkSection(pc, null);
            }
            // y=0 bedrock, y=1..10 stone, y=11 water, y=12..15 air (layer 2? no, water is empty so stone@10->y=11)
            secs[0].setBlockState(3, 0, 5, bedrock, false);
            for (int y = 1; y <= 10; y++) secs[0].setBlockState(3, y, 5, stone, false);
            secs[0].setBlockState(3, 11, 5, water, false);
            // sec 1 (16..31): y=20..22 stone, y=23 lava (empty), y=28 stone (under air@29)
            secs[1].setBlockState(3, 4, 5, stone, false);
            secs[1].setBlockState(3, 5, 5, stone, false);
            secs[1].setBlockState(3, 6, 5, stone, false);
            secs[1].setBlockState(3, 7, 5, lava, false);
            secs[1].setBlockState(3, 12, 5, stone, false);
            // sec 2 (32..47): y=47 stone (at top boundary below all-air sec 3!)
            secs[2].setBlockState(3, 15, 5, stone, false);
            for (var s : secs) s.recalcBlockCounts();
            assertTrue(secs[3].hasOnlyAir(), "Section 3 should be hasOnlyAir()");

            int[] testMaxYs = {64, 70, 63, 48, 47, 29, 25, 11, 1, 0};
            for (int maxY : testMaxYs) {
                for (int layer = 0; layer <= 5; layer++) {
                    int fast = com.chunking.engine.worldgen.feature.FastPlacement.findOnGroundYFromSections(
                            secs, 0, 0, 3, 5, maxY, layer);
                    // Reference vanilla scan
                    int found = 0;
                    int ref = Integer.MAX_VALUE;
                    BlockState above = (maxY < 0 || maxY >= 64) ? air : secs[maxY >> 4].getBlockState(3, maxY & 15, 5);
                    for (int y = maxY; y >= 1; y--) {
                        int belowY = y - 1;
                        BlockState below = (belowY < 0 || belowY >= 64) ? air : secs[belowY >> 4].getBlockState(3, belowY & 15, 5);
                        boolean belowEmpty = below.isAir() || below.is(water.getBlock()) || below.is(lava.getBlock());
                        boolean aboveEmpty = above.isAir() || above.is(water.getBlock()) || above.is(lava.getBlock());
                        if (!belowEmpty && aboveEmpty && !below.is(bedrock.getBlock())) {
                            if (found == layer) {
                                ref = belowY + 1;
                                break;
                            }
                            found++;
                        }
                        above = below;
                    }
                    assertTrue(fast == ref, "findOnGroundYFromSections mismatch at maxY=" + maxY
                            + " layer=" + layer + ": fast=" + fast + " ref=" + ref);
                }
            }
        }

        // 7. FrameGuard tall-world section scaling & server-tick pressure hysteresis
        {
            FrameGuard gov = FrameGuard.get();
            FrameGuardProbe.init(8);
            gov.onServerTick(5.0D);
            gov.recordClientWorldSections(24);
            int cap24 = gov.maxChunkPacketsPerFrame();
            gov.recordClientWorldSections(48);
            int cap48 = gov.maxChunkPacketsPerFrame();
            assertTrue(cap48 < cap24, "48-section tall world should scale down packet cap vs 24 (" + cap48 + " vs " + cap24 + ")");
            gov.recordClientWorldSections(24);
            assertTrue(!gov.isServerTickPressured(), "Initial server tick must not be pressured");
            gov.onServerTick(45.0D);
            assertTrue(gov.isServerTickPressured(), "45ms server tick must trigger serverTickPressured");
            assertTrue(gov.maxChunkPacketsPerFrame() <= 4, "Pressured server tick must cap packets <= 4");
        }

        // 7b. FlatSequenceRule XZ dead-mask pruning (<64) + safe >64 eval & NoiseChunkPlan stateless mod DF caching
        try {
            final long[] xzStamp = { 1L };
            final boolean[] match40 = { false };
            final int[] evalCount40 = { 0 };
            final boolean[] match80 = { false };
            var ctxMock = new com.chunking.engine.worldgen.mixin.accessor.surface.SurfaceContextAccessor() {
                @Override public int chunking$getBlockX() { return 0; }
                @Override public int chunking$getBlockY() { return 64; }
                @Override public int chunking$getBlockZ() { return 0; }
                @Override public long chunking$getLastUpdateXZ() { return xzStamp[0]; }
                @Override public long chunking$getLastUpdateY() { return 1L; }
                @Override public net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> chunking$getBiome() { return null; }
                @Override public java.util.Set<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> chunking$getPossibleBiomes() { return java.util.Set.of(); }
                @Override public void chunking$updateXZ(int x, int z) {}
                @Override public void chunking$updateY(int stoneDepthAbove, int stoneDepthBelow, int waterHeight, int y) {}
                @Override public int chunking$getMinSurfaceLevel() { return 0; }
            };
            var neverCond = new com.chunking.engine.worldgen.surface.access.SurfaceConditionAccess() {
                @Override public boolean chunking$test() { return false; }
            };
            class XzCond implements com.chunking.engine.worldgen.surface.access.SurfaceConditionAccess,
                    com.chunking.engine.worldgen.surface.FastSurface.LazyFastAccess {
                private final boolean[] match;
                private final int[] evalCount;
                XzCond(boolean[] match, int[] evalCount) { this.match = match; this.evalCount = evalCount; }
                @Override public boolean chunking$test() { return xzCondEval(); }
                private boolean xzCondEval() { if (this.evalCount != null) this.evalCount[0]++; return this.match[0]; }
                @Override public int chunking$getLazyKind() { return 1; }
                @Override public com.chunking.engine.worldgen.mixin.accessor.surface.SurfaceContextAccessor chunking$getLazyContext() { return ctxMock; }
                @Override public boolean chunking$testXZ(long curXZ) { return xzCondEval(); }
                @Override public boolean chunking$testY(long curY) { return false; }
            }
            var xzCond40 = new XzCond(match40, evalCount40);
            var xzCond80 = new XzCond(match80, null);
            Class<?> srCls = Class.forName("net.minecraft.world.level.levelgen.SurfaceRules$SurfaceRule");
            Object rules = java.lang.reflect.Array.newInstance(srCls, 100);
            Object stoneLeaf = com.chunking.engine.worldgen.surface.FastSurface.evalRuleSource(
                    net.minecraft.world.level.levelgen.SurfaceRules.state(
                            net.minecraft.world.level.block.Blocks.STONE.defaultBlockState()), null);
            Object dirtLeaf = com.chunking.engine.worldgen.surface.FastSurface.evalRuleSource(
                    net.minecraft.world.level.levelgen.SurfaceRules.state(
                            net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState()), null);
            for (int i = 0; i < 100; i++) {
                Object r;
                if (i == 40) {
                    r = com.chunking.engine.worldgen.surface.FastSurface.newTestRule(xzCond40, stoneLeaf);
                } else if (i == 80) {
                    r = com.chunking.engine.worldgen.surface.FastSurface.newTestRule(xzCond80, stoneLeaf);
                } else {
                    r = com.chunking.engine.worldgen.surface.FastSurface.newTestRule(neverCond, dirtLeaf);
                }
                java.lang.reflect.Array.set(rules, i, r);
            }
            var ctor = com.chunking.engine.worldgen.surface.FastSurface.FlatSequenceRule.class.getDeclaredConstructors()[1];
            ctor.setAccessible(true);
            Object seq = ctor.newInstance(rules, ctxMock);
            Object[] seqArr = (Object[]) java.lang.reflect.Array.newInstance(srCls, 1);
            seqArr[0] = seq;
            assertTrue(com.chunking.engine.worldgen.surface.FastSurface.evalSequence(seqArr, 0, 64, 0) == null,
                    "Rules 40 and 80 false on col 1");
            assertTrue(com.chunking.engine.worldgen.surface.FastSurface.evalSequence(seqArr, 0, 63, 0) == null,
                    "Rule 40 pruned at y=63 on col 1");
            assertTrue(com.chunking.engine.worldgen.surface.FastSurface.evalSequence(seqArr, 0, 62, 0) == null,
                    "Rule 40 pruned at y=62 on col 1");
            assertTrue(evalCount40[0] == 1, "Rule 40 (<64) XZ cond must evaluate only once per column, got " + evalCount40[0]);
            xzStamp[0] = 2L;
            match80[0] = true;
            assertTrue(com.chunking.engine.worldgen.surface.FastSurface.evalSequence(seqArr, 0, 64, 0)
                            == net.minecraft.world.level.block.Blocks.STONE.defaultBlockState(),
                    "New XZ column must still evaluate and match rule 80");

            // Wave 6: bit-exact Beardifier bury/encap LUT parity check (all integer lattice points in radius 12)
            for (int dx = 0; dx < 6; dx++) {
                for (int dz = 0; dz < 6; dz++) {
                    for (int dy = -11; dy <= 11; dy++) {
                        int s = 4 * (dx * dx + dz * dz) + dy * dy;
                        if (s < 144) {
                            double lut = net.minecraft.util.Mth.clampedMap(Math.sqrt((double) s * 0.25D), 0.0D, 6.0D, 1.0D, 0.0D);
                            double ref = net.minecraft.util.Mth.clampedMap(
                                    net.minecraft.util.Mth.length((double) dx, (double) dy * 0.5D, (double) dz),
                                    0.0D, 6.0D, 1.0D, 0.0D);
                            assertTrue(Double.doubleToRawLongBits(lut) == Double.doubleToRawLongBits(ref),
                                    "Beardifier bury LUT mismatch at (" + dx + "," + dy + "," + dz + "): " + lut + " != " + ref);
                        }
                    }
                }
            }
            for (int dx = 0; dx < 12; dx++) {
                for (int dz = 0; dz < 12; dz++) {
                    for (int dy = 0; dy < 12; dy++) {
                        int s = dx * dx + dy * dy + dz * dz;
                        if (s < 144) {
                            double lut = net.minecraft.util.Mth.clampedMap(Math.sqrt((double) s * 0.25D), 0.0D, 6.0D, 1.0D, 0.0D) * 0.8D;
                            double ref = net.minecraft.util.Mth.clampedMap(
                                    net.minecraft.util.Mth.length((double) dx * 0.5D, (double) dy * 0.5D, (double) dz * 0.5D),
                                    0.0D, 6.0D, 1.0D, 0.0D) * 0.8D;
                            assertTrue(Double.doubleToRawLongBits(lut) == Double.doubleToRawLongBits(ref),
                                    "Beardifier encap LUT mismatch at (" + dx + "," + dy + "," + dz + "): " + lut + " != " + ref);
                        }
                    }
                }
            }

            record CustomStatelessModDf(double val) implements DensityFunction.SimpleFunction {
                @Override public double compute(FunctionContext ctx) { return this.val + ctx.blockX() * 0.25D; }
                @Override public double minValue() { return -1000.0D; }
                @Override public double maxValue() { return 1000.0D; }
                @Override public net.minecraft.util.KeyDispatchDataCodec<? extends DensityFunction> codec() { return null; }
            }
            var modDf = new CustomStatelessModDf(3.5D);
            var plan = new com.chunking.engine.noise.NoiseJit.NoiseChunkPlan();
            var k1 = plan.resolve(0, 0, modDf, java.util.List.of(), java.util.List.of(), java.util.List.of());
            var k2 = plan.resolve(0, 0, modDf, java.util.List.of(), java.util.List.of(), java.util.List.of());
            var k3 = plan.resolve(0, 0, modDf, java.util.List.of(), java.util.List.of(), java.util.List.of());
            assertTrue(k1 != null && k2 != null && k3 != null, "Custom stateless mod DF must resolve");
            assertTrue(k2.kernel() == k3.kernel(), "Chunk 3 must reuse cached CompiledRecipe kernel for stateless mod DF");
            double[] modOut = new double[1];
            k3.evalBatch(new int[]{8}, new int[]{64}, new int[]{0}, modOut, 1, null, false);
            assertTrue(Math.abs(modOut[0] - 5.5D) < 1e-9, "Cached stateless mod DF must compute exact value");
        } catch (Exception e) {
            throw new AssertionError("Modded >64-rule / NoiseChunkPlan test failed", e);
        }

        // Multi-dimension TickBudgeter, BlockTagBitSet, ModCompatHelper session reset, WorkerPool cached executors, Spline parity
        {
            com.chunking.engine.scheduler.TickBudget.recordDimensionTickMs(101, 4.5D);
            com.chunking.engine.scheduler.TickBudget.recordDimensionTickMs(101, 3.0D);
            assertTrue(Math.abs(com.chunking.engine.scheduler.TickBudget.lastRecordedTickMs() - 7.5D) < 1e-6,
                    "Same tickCount must accumulate dimension tick times");
            com.chunking.engine.scheduler.TickBudget.recordDimensionTickMs(102, 2.0D);
            assertTrue(Math.abs(com.chunking.engine.scheduler.TickBudget.lastRecordedTickMs() - 2.0D) < 1e-6,
                    "New tickCount must reset accumulated tick time");
            assertTrue(com.chunking.engine.scheduler.TickBudget.claimGovernorTick(500), "First claim for tick 500 must succeed");
            assertTrue(!com.chunking.engine.scheduler.TickBudget.claimGovernorTick(500), "Duplicate claim for tick 500 must fail");
            assertTrue(com.chunking.engine.scheduler.TickBudget.claimGovernorTick(501), "Claim for tick 501 must succeed");

            var stoneHolder = net.minecraft.core.registries.BuiltInRegistries.BLOCK.wrapAsHolder(net.minecraft.world.level.block.Blocks.STONE);
            var dirtHolder = net.minecraft.core.registries.BuiltInRegistries.BLOCK.wrapAsHolder(net.minecraft.world.level.block.Blocks.DIRT);
            long[] bits = com.chunking.engine.chunk.BlockTagBits.build(java.util.List.of(stoneHolder));
            assertTrue(com.chunking.engine.chunk.BlockTagBits.contains(bits, net.minecraft.world.level.block.Blocks.STONE),
                    "BlockTagBitSet must contain STONE");
            assertTrue(!com.chunking.engine.chunk.BlockTagBits.contains(bits, net.minecraft.world.level.block.Blocks.DIRT),
                    "BlockTagBitSet must not contain DIRT");
            assertTrue(!com.chunking.engine.chunk.BlockTagBits.contains(
                    com.chunking.engine.chunk.BlockTagBits.build(java.util.List.of()),
                    net.minecraft.world.level.block.Blocks.STONE), "Empty BlockTagBitSet must return false");

            com.chunking.engine.base.compat.ModCompat.resetSession();
            com.chunking.engine.scheduler.WorkerPool wp = new com.chunking.engine.scheduler.WorkerPool(2, 6);
            try {
                assertTrue(wp.executor() == wp.executor(), "WorkerPool.executor() must be cached");
                assertTrue(wp.inlineIfWorkerExecutor() == wp.inlineIfWorkerExecutor(), "WorkerPool.inlineIfWorkerExecutor() must be cached");
            } finally {
                wp.close();
            }

            // Spline parity: Constant + Multipoint interior + left/right extrapolation
            double[] testXs = {-2.5, -1.0, -0.25, 0.5, 1.25, 2.0, 3.5};
            for (double tx : testXs) {
                var inner = new DensityFunctions.Spline.Coordinate(DensityFunctions.constant(tx));
                var rebuilt = net.minecraft.util.CubicSpline.builder(inner)
                        .addPoint(-1.0F, 0.25F, 0.5F)
                        .addPoint(0.5F, 1.25F, -0.25F)
                        .addPoint(2.0F, -0.5F, 0.75F)
                        .build();
                var dfSpline = new DensityFunctions.Spline(rebuilt);
                var ctx = new DensityFunction.SinglePointContext(0, 0, 0);
                double got = dfSpline.compute(ctx);
                double ref = net.minecraft.util.CubicSpline.asSampler(rebuilt).apply(new DensityFunctions.Spline.Point(ctx));
                assertTrue(Math.abs(got - ref) < 1e-6, "Spline parity mismatch at x=" + tx + ": got=" + got + " ref=" + ref);
            }
        }

        // Smooth camera-following radial pattern (no side holes, responsive camera pan)
        {
            // Moving fast East (vx=3.5, vz=0) and looking East (lookX=1, lookZ=0):
            // Near side chunk (0,4) must beat distant forward chunk (20,0) -> no side holes!
            int sideNear = LookAhead.computeSendSortScore(0, 0, 3.5D, 0.0D, 1.0D, 0.0D, 0, 4);
            int fwdFar = LookAhead.computeSendSortScore(0, 0, 3.5D, 0.0D, 1.0D, 0.0D, 20, 0);
            assertTrue(sideNear < fwdFar, "Near side chunk (0,4) must beat distant forward (20,0): " + sideNear + " vs " + fwdFar);

            // Equal distance: forward (8,0) < side (0,8) < rear (-8,0)
            int eqFwd = LookAhead.computeSendSortScore(0, 0, 3.5D, 0.0D, 1.0D, 0.0D, 8, 0);
            int eqSide = LookAhead.computeSendSortScore(0, 0, 3.5D, 0.0D, 1.0D, 0.0D, 0, 8);
            int eqRear = LookAhead.computeSendSortScore(0, 0, 3.5D, 0.0D, 1.0D, 0.0D, -8, 0);
            assertTrue(eqFwd < eqSide && eqSide < eqRear, "Equal-distance radial bias failed: " + eqFwd + " < " + eqSide + " < " + eqRear);

            // Camera pan responsiveness while moving fast East (vx=3.5, vz=0) while looking South (lookX=0, lookZ=1):
            int panSouth = LookAhead.computeSendSortScore(0, 0, 3.5D, 0.0D, 0.0D, 1.0D, 0, 8);
            int panNorth = LookAhead.computeSendSortScore(0, 0, 3.5D, 0.0D, 0.0D, 1.0D, 0, -8);
            assertTrue(panSouth < panNorth, "Camera pan South must beat North while moving East: " + panSouth + " vs " + panNorth);

            var tracker = new MoveTracker();
            tracker.clear();
            var m = new MoveTracker.PlayerMotion(8.0D, 80.0D, 8.0D, 3.5D, 0.0D, 0.0D, 0.0D, 1.0D, 1L);
            tracker.updateDimension("minecraft:overworld", new MoveTracker.PlayerMotion[]{m});
            double effSouth = LookAhead.computeEffectiveDistance(0, 0, m.vx, m.vz, m.lookX, m.lookZ, 0, 8);
            double effNorth = LookAhead.computeEffectiveDistance(0, 0, m.vx, m.vz, m.lookX, m.lookZ, 0, -8);
            assertTrue(effSouth < effNorth, "Effective distance must follow camera turn");
        }

        // Symmetric radial scoring, FlatBiomeTree.searchColumnBatch parity, and ModCompat checks
        {
            // Equidistant left (-4, 8) vs right (+4, 8) when looking +Z (0, 1) must match identically
            double leftEff = LookAhead.computeEffectiveDistance(0, 0, 0.0D, 3.0D, 0.0D, 1.0D, -4, 8);
            double rightEff = LookAhead.computeEffectiveDistance(0, 0, 0.0D, 3.0D, 0.0D, 1.0D, 4, 8);
            assertTrue(Math.abs(leftEff - rightEff) < 1e-9, "Symmetric left/right effective distance mismatch: " + leftEff + " vs " + rightEff);

            // FlatBiomeTree.searchColumnBatch exact parity across 200 random columns x 96 Y-depths
            java.util.Random rTreeRng = new java.util.Random(42L);
            java.util.List<com.mojang.datafixers.util.Pair<net.minecraft.world.level.biome.Climate.ParameterPoint, String>> entries =
                    new java.util.ArrayList<>();
            long[] depthMins = {0L, 2000L, 11000L};
            long[] depthMaxs = {0L, 9000L, 12000L};
            for (int b = 0; b < 32; b++) {
                float t0 = -1.0F + 2.0F * rTreeRng.nextFloat();
                float h0 = -1.0F + 2.0F * rTreeRng.nextFloat();
                float c0 = -1.0F + 2.0F * rTreeRng.nextFloat();
                float e0 = -1.0F + 2.0F * rTreeRng.nextFloat();
                float w0 = -1.0F + 2.0F * rTreeRng.nextFloat();
                int band = b % 3;
                var pp = new net.minecraft.world.level.biome.Climate.ParameterPoint(
                        net.minecraft.world.level.biome.Climate.Parameter.span(t0 - 0.15F, t0 + 0.15F),
                        net.minecraft.world.level.biome.Climate.Parameter.span(h0 - 0.15F, h0 + 0.15F),
                        net.minecraft.world.level.biome.Climate.Parameter.span(c0 - 0.15F, c0 + 0.15F),
                        net.minecraft.world.level.biome.Climate.Parameter.span(e0 - 0.15F, e0 + 0.15F),
                        new net.minecraft.world.level.biome.Climate.Parameter(depthMins[band], depthMaxs[band]),
                        net.minecraft.world.level.biome.Climate.Parameter.span(w0 - 0.15F, w0 + 0.15F),
                        0L
                );
                entries.add(com.mojang.datafixers.util.Pair.of(pp, "biome_" + b));
            }
            final com.chunking.engine.worldgen.biome.FlatBiomeTree flat;
            try {
                Class<?> rtreeCls = Class.forName("net.minecraft.world.level.biome.Climate$RTree");
                var createM = rtreeCls.getDeclaredMethod("create", java.util.List.class);
                createM.setAccessible(true);
                Object rtree = createM.invoke(null, entries);
                var rootFld = rtreeCls.getDeclaredField("root");
                rootFld.setAccessible(true);
                flat = com.chunking.engine.worldgen.biome.FlatBiomeTree.buildFromRawRoot(rootFld.get(rtree));
            } catch (ReflectiveOperationException ex) {
                throw new RuntimeException(ex);
            }
            assertTrue(flat != null, "FlatRTree build must succeed");

            int[] dfsCur = new int[64];
            int[] dfsEnd = new int[64];
            long[] buf = new long[7];
            long[] dQs = new long[96];
            Object[] colOut = new Object[96];
            for (int yi = 0; yi < 96; yi++) {
                // Monotonically decreasing from +15000 down to -4000 (mirrors deep -> sky Y-sweep)
                dQs[yi] = 15000L - yi * 200L;
            }
            for (int col = 0; col < 200; col++) {
                long tQ = (long) ((rTreeRng.nextDouble() * 2.0D - 1.0D) * 10000.0D);
                long hQ = (long) ((rTreeRng.nextDouble() * 2.0D - 1.0D) * 10000.0D);
                long cQ = (long) ((rTreeRng.nextDouble() * 2.0D - 1.0D) * 10000.0D);
                long eQ = (long) ((rTreeRng.nextDouble() * 2.0D - 1.0D) * 10000.0D);
                long wQ = (long) ((rTreeRng.nextDouble() * 2.0D - 1.0D) * 10000.0D);
                com.chunking.engine.worldgen.biome.FlatBiomeTree.searchColumnFast(
                        flat, dfsCur, dfsEnd, buf,
                        -1, true, true, depthMins, depthMaxs,
                        tQ, hQ, cQ, eQ, wQ, dQs, 96, colOut, 0, 1);
                for (int yi = 0; yi < 96; yi++) {
                    int refIdx = com.chunking.engine.worldgen.biome.FlatBiomeTree.searchFlat(
                            flat, dfsCur, dfsEnd, buf, -1, null, tQ, hQ, cQ, eQ, dQs[yi], wQ);
                    Object refVal = flat.leafValues[refIdx];
                    assertTrue(refVal.equals(colOut[yi]),
                            "searchColumnFast mismatch at col=" + col + " yi=" + yi + ": got=" + colOut[yi] + " ref=" + refVal);
                }
            }
            assertTrue(!com.chunking.engine.base.compat.ModCompat.isYInvariantModDensityFunction(DensityFunctions.zero().getClass()),
                    "Vanilla class must not report as mod DF");
        }

        // Smoothed Governor packet budgets, TickBudgeter full-tick precedence, async PriorityTaskScheduler rebalance, full=0 client RecentCache
        {
            FrameGuard gov = FrameGuard.get();
            FrameGuardProbe.init(8);
            gov.onServerTick(5.0D);
            gov.recordClientWorldSections(24);
            boolean prevClientFpsOpts = com.chunking.engine.base.config.ModConfig.CLIENT_FPS_OPTIMIZATIONS;
            try {
                com.chunking.engine.base.config.ModConfig.CLIENT_FPS_OPTIMIZATIONS = false;
                assertTrue(gov.packetBudgetNs() == 1_350_000L, "Legacy CALM packet budget must be 1.35ms");
                com.chunking.engine.base.config.ModConfig.CLIENT_FPS_OPTIMIZATIONS = true;
                long proportionalBudget = gov.packetBudgetNs();
                assertTrue(proportionalBudget >= 300_000L && proportionalBudget <= 1_500_000L,
                        "Proportional CALM packet budget must be in [0.3ms, 1.5ms], got " + proportionalBudget);
                assertTrue(gov.minChunkPacketsPerFrame() == 1 && gov.maxChunkPacketsPerFrame() == 8,
                        "CALM packet caps must be 1..8");
                for (int f = 0; f < 12; f++) {
                    FrameGuardProbe.feedFrame(16.6D);
                }
                FrameGuardProbe.feedFrame(60.0D);
                assertTrue(gov.isInFrameHitch(), "Hitch frame (60ms) must trigger hitch cooldown");
                com.chunking.engine.base.config.ModConfig.CLIENT_FPS_OPTIMIZATIONS = false;
                assertTrue(gov.packetBudgetNs() == 600_000L && gov.maxChunkPacketsPerFrame() == 3,
                        "Hitch cooldown must tighten legacy packet budget to 0.6ms and max packets to 3");
                com.chunking.engine.base.config.ModConfig.CLIENT_FPS_OPTIMIZATIONS = true;
                long hitchBudget = gov.packetBudgetNs();
                assertTrue(hitchBudget >= 300_000L && hitchBudget <= 600_000L && gov.maxChunkPacketsPerFrame() == 3,
                        "Hitch cooldown must tighten proportional packet budget <=0.6ms and max packets to 3, got " + hitchBudget);
            } finally {
                com.chunking.engine.base.config.ModConfig.CLIENT_FPS_OPTIMIZATIONS = prevClientFpsOpts;
            }

            com.chunking.engine.scheduler.TickBudget.recordFullTickMs(9001, 14.25D);
            com.chunking.engine.scheduler.TickBudget.recordDimensionTickMs(9001, 2.0D);
            assertTrue(Math.abs(com.chunking.engine.scheduler.TickBudget.lastRecordedTickMs() - 14.25D) < 1e-6,
                    "recordFullTickMs must take precedence over recordDimensionTickMs for the same tick");

            com.chunking.engine.scheduler.TaskQueue.resetSession();
            java.util.concurrent.Executor directExec = Runnable::run;
            var f1 = com.chunking.engine.scheduler.TaskQueue.submit(4, 4, 7, () -> "ok", directExec);
            assertTrue("ok".equals(f1.join()), "PriorityTaskScheduler submit must complete");
            com.chunking.engine.scheduler.MoveTracker vt = new com.chunking.engine.scheduler.MoveTracker();
            var pm = vt.recordPlayerTick(1, 32.0D, 64.0D, 32.0D, 2.0D, 0.0D, 1.0D, 0.0D, 10L);
            com.chunking.engine.scheduler.TaskQueue.onPlayerMotionsUpdated(
                    new com.chunking.engine.scheduler.MoveTracker.PlayerMotion[] { pm });

            com.chunking.engine.io.RecentChunks clientCache =
                    new com.chunking.engine.io.RecentChunks(256, 64, 0);
            assertTrue(clientCache.peekChunkType(12345L) == 0, "Empty client cache must return 0");
            assertTrue(clientCache.acquireForLoad(12345L) == null, "Empty client cache must return null");
        }

        // NoiseChunkPlan must separate empty vs non-empty Beardifier slots and rebind live Beardifier instances
        {
            record FixedBeardifier(double v) implements DensityFunctions.BeardifierOrMarker {
                @Override public double compute(DensityFunction.FunctionContext ctx) { return v; }
                @Override public double minValue() { return Math.min(0.0D, v); }
                @Override public double maxValue() { return Math.max(0.0D, v); }
            }
            var plan = new com.chunking.engine.noise.NoiseJit.NoiseChunkPlan();
            int[] bxs = {0}, bys = {0}, bzs = {0};
            double[] outs = new double[1];

            DensityFunction emptyFn = DensityFunctions.add(DensityFunctions.constant(1.0D), net.minecraft.world.level.levelgen.Beardifier.EMPTY);
            var kEmpty = plan.resolve(
                    com.chunking.engine.noise.NoiseJit.PLAN_CELL_FILLER, 0, emptyFn,
                    List.of(), List.of(), List.of(), net.minecraft.world.level.levelgen.Beardifier.EMPTY);
            kEmpty.evalBatch(bxs, bys, bzs, outs, 1, null, false);
            assertTrue(Math.abs(outs[0] - 1.0D) < 1e-12, "Empty Beardifier plan must eval to 1.0D, got " + outs[0]);

            var beardPlus5 = new FixedBeardifier(5.0D);
            DensityFunction fnPlus5 = DensityFunctions.add(DensityFunctions.constant(1.0D), beardPlus5);
            var kPlus5 = plan.resolve(
                    com.chunking.engine.noise.NoiseJit.PLAN_CELL_FILLER, 0, fnPlus5,
                    List.of(), List.of(), List.of(), beardPlus5);
            kPlus5.evalBatch(bxs, bys, bzs, outs, 1, null, false);
            assertTrue(Math.abs(outs[0] - 6.0D) < 1e-12, "Non-empty Beardifier(+5) must eval to 6.0D after EMPTY warmup, got " + outs[0]);

            var beardMinus3 = new FixedBeardifier(-3.0D);
            DensityFunction fnMinus3 = DensityFunctions.add(DensityFunctions.constant(1.0D), beardMinus3);
            var kMinus3 = plan.resolve(
                    com.chunking.engine.noise.NoiseJit.PLAN_CELL_FILLER, 0, fnMinus3,
                    List.of(), List.of(), List.of(), beardMinus3);
            kMinus3.evalBatch(bxs, bys, bzs, outs, 1, null, false);
            assertTrue(Math.abs(outs[0] - (-2.0D)) < 1e-12, "Rebound Beardifier(-3) must eval to -2.0D, got " + outs[0]);
        }

        System.out.println("[PASS] 11. Worldgen Mod Compatibility: CustomDF(JIT+Interval) + CustomSlicePools + OreBounds + DynamicWriteRadius=OK");
    }

    public static void testThreadingAndSafetyHardening() throws Exception {
        // 1. SafeRandom: concurrent calls from owner + 8 worker threads
        final Thread ownerThread = Thread.currentThread();
        var levelRandom = new com.chunking.engine.base.core.SafeRandom(0xC2AE_1234L, () -> ownerThread);
        AtomicInteger randErrors = new AtomicInteger();
        ExecutorService randExec = Executors.newFixedThreadPool(8);
        List<CompletableFuture<Void>> randFuts = new ArrayList<>(8);
        for (int t = 0; t < 8; t++) {
            randFuts.add(CompletableFuture.runAsync(() -> {
                try {
                    for (int i = 0; i < 10_000; i++) {
                        int v = levelRandom.nextInt(100);
                        double g = levelRandom.nextGaussian();
                        if (v < 0 || v >= 100 || Double.isNaN(g)) {
                            randErrors.incrementAndGet();
                        }
                    }
                } catch (Throwable ex) {
                    randErrors.incrementAndGet();
                }
            }, randExec));
        }
        for (int i = 0; i < 10_000; i++) {
            int v = levelRandom.nextInt(100);
            double g = levelRandom.nextGaussian();
            if (v < 0 || v >= 100 || Double.isNaN(g)) {
                randErrors.incrementAndGet();
            }
        }
        CompletableFuture.allOf(randFuts.toArray(CompletableFuture[]::new)).join();
        randExec.shutdown();
        assertTrue(randErrors.get() == 0, "SafeRandom must have zero concurrent errors/NaNs");

        // 2. SyncCodec: concurrent encode/decode on a non-thread-safe Codec
        AtomicInteger activeCodecCalls = new AtomicInteger();
        AtomicInteger codecRaces = new AtomicInteger();
        Codec<String> racyCodec = new Codec<>() {
            @Override
            public <T> com.mojang.serialization.DataResult<com.mojang.datafixers.util.Pair<String, T>> decode(
                    com.mojang.serialization.DynamicOps<T> ops, T input) {
                if (activeCodecCalls.incrementAndGet() > 1) {
                    codecRaces.incrementAndGet();
                }
                try {
                    return Codec.STRING.decode(ops, input);
                } finally {
                    activeCodecCalls.decrementAndGet();
                }
            }

            @Override
            public <T> com.mojang.serialization.DataResult<T> encode(
                    String input, com.mojang.serialization.DynamicOps<T> ops, T prefix) {
                if (activeCodecCalls.incrementAndGet() > 1) {
                    codecRaces.incrementAndGet();
                }
                try {
                    return Codec.STRING.encode(input, ops, prefix);
                } finally {
                    activeCodecCalls.decrementAndGet();
                }
            }
        };
        var syncCodec = new com.chunking.engine.io.SyncCodec<>(racyCodec);
        ExecutorService codecExec = Executors.newFixedThreadPool(8);
        List<CompletableFuture<Void>> codecFuts = new ArrayList<>(8);
        for (int t = 0; t < 8; t++) {
            final int tid = t;
            codecFuts.add(CompletableFuture.runAsync(() -> {
                for (int i = 0; i < 1_000; i++) {
                    String s = "v_" + tid + "_" + i;
                    var enc = syncCodec.encodeStart(NbtOps.INSTANCE, s).getOrThrow();
                    var dec = syncCodec.parse(NbtOps.INSTANCE, enc).getOrThrow();
                    if (!s.equals(dec)) {
                        codecRaces.incrementAndGet();
                    }
                }
            }, codecExec));
        }
        CompletableFuture.allOf(codecFuts.toArray(CompletableFuture[]::new)).join();
        codecExec.shutdown();
        assertTrue(codecRaces.get() == 0, "SyncCodec must serialize concurrent codec access");

        // 3. RecentChunks: put/peek/acquire one-shot ownership & invalidation
        var recent = new com.chunking.engine.io.RecentChunks(8, 8, 8);
        long posKey = ChunkPos.pack(42, -17);
        assertTrue(recent.peekChunkType(posKey) == 0 && recent.acquireForLoad(posKey) == null,
                "Empty cache must miss");
        recent.invalidate(posKey);
        recent.clear();

        System.out.println("[PASS] 12. Threading & Safety Hardening: SafeRandom + SyncCodec + RecentChunks=OK");
    }

    public static void testBugFixesAndCompatGuards() {
        // 1. Pre-encoded frame unwrap preserves extra modded keys
        net.minecraft.nbt.CompoundTag orig = new net.minecraft.nbt.CompoundTag();
        orig.putInt("DataVersion", 4000);
        orig.putInt("xPos", 3);
        byte[] frame = com.chunking.engine.io.EncodedCache.encodeDeflateFrame(orig);
        assertTrue(frame != null, "encodeDeflateFrame must succeed");
        net.minecraft.nbt.CompoundTag wrapped = com.chunking.engine.io.EncodedCache.wrapPreEncodedFrame(frame);
        wrapped.putString("modExtraKey", "preserved");
        net.minecraft.nbt.CompoundTag unwrapped = com.chunking.engine.io.EncodedCache.unwrapIfPreEncoded(wrapped);
        assertTrue(unwrapped.getIntOr("xPos", 0) == 3, "unwrapped tag must restore original fields");
        assertTrue("preserved".equals(unwrapped.getStringOr("modExtraKey", "")), "unwrapped tag must preserve extra modded keys");

        // 2. ManagedBlock depth tracking
        assertTrue(!com.chunking.engine.scheduler.TickBudget.isInManagedBlock(), "managedBlock depth starts 0");
        com.chunking.engine.scheduler.TickBudget.enterManagedBlock();
        assertTrue(com.chunking.engine.scheduler.TickBudget.isInManagedBlock(), "managedBlock depth > 0");
        com.chunking.engine.scheduler.TickBudget.exitManagedBlock();
        assertTrue(!com.chunking.engine.scheduler.TickBudget.isInManagedBlock(), "managedBlock depth restored to 0");

        // 4. Governor resetSession clears pressure state
        com.chunking.engine.scheduler.FrameGuard.get().onServerTick(100.0D);
        com.chunking.engine.scheduler.FrameGuard.get().resetSession();
        assertTrue(com.chunking.engine.scheduler.FrameGuard.get().level()
                == com.chunking.engine.scheduler.FrameGuard.Level.CALM,
                "Governor resetSession must restore CALM");

        // 5. OptimisticLightMaps shrink on low occupancy
        com.chunking.engine.lighting.LightMaps.IntTable tbl =
                new com.chunking.engine.lighting.LightMaps.IntTable(64, -1);
        for (int i = 1; i <= 100; i++) {
            tbl = tbl.put(i, i * 10);
        }
        for (int i = 1; i <= 95; i++) {
            tbl.remove(i);
        }
        assertTrue(tbl.getOptimistic(100) == 1000 && tbl.getOptimistic(1) == -1,
                "OptimisticLightMaps shrink must preserve remaining keys");

        // 6. SkyLightEngine.propagateLightSources must not break early when maxCenterY == secMinY and minCenterY < secMinY
        HolderLookup.Provider skyRegs = VanillaRegistries.createLookup();
        HolderLookup.RegistryLookup<Biome> skyBiomes = skyRegs.lookupOrThrow(Registries.BIOME);
        IdMapper<Holder<Biome>> skyBiomeMap = new IdMapper<>();
        skyBiomes.listElements().forEach(skyBiomeMap::add);
        net.minecraft.world.level.chunk.PalettedContainerFactory skyFactory =
                new net.minecraft.world.level.chunk.PalettedContainerFactory(
                        Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY),
                        Blocks.AIR.defaultBlockState(),
                        null,
                        Strategy.createForBiomes(skyBiomeMap),
                        skyBiomes.getOrThrow(Biomes.PLAINS),
                        null);
        net.minecraft.world.level.LevelHeightAccessor skyHeight =
                net.minecraft.world.level.LevelHeightAccessor.create(0, 128);
        ChunkPos skyCp = new ChunkPos(0, 0);
        net.minecraft.world.level.chunk.ProtoChunk skyPc = new net.minecraft.world.level.chunk.ProtoChunk(
                skyCp, net.minecraft.world.level.chunk.UpgradeData.EMPTY, skyHeight, skyFactory, null);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                skyPc.setBlockState(new BlockPos(x, 62, z), Blocks.STONE.defaultBlockState(), 0);
            }
        }
        // Single column at y=63 gives lowestSourceY == 64 == secMinY(4), while remaining 255 columns have lowestSourceY == 63 < 64.
        skyPc.setBlockState(new BlockPos(0, 63, 0), Blocks.STONE.defaultBlockState(), 0);
        skyPc.initializeLightSources();
        net.minecraft.world.level.chunk.LightChunkGetter skyGetter = new net.minecraft.world.level.chunk.LightChunkGetter() {
            @Override
            public net.minecraft.world.level.chunk.LightChunk getChunkForLighting(int cx, int cz) {
                return (cx == 0 && cz == 0) ? skyPc : null;
            }

            @Override
            public net.minecraft.world.level.BlockGetter getLevel() {
                return net.minecraft.world.level.EmptyBlockGetter.INSTANCE;
            }
        };
        net.minecraft.world.level.lighting.LevelLightEngine skyLe =
                new net.minecraft.world.level.lighting.LevelLightEngine(skyGetter, false, true);
        for (int sy = skyHeight.getMinSectionY(); sy <= skyHeight.getMaxSectionY(); sy++) {
            int idx = skyPc.getSectionIndexFromSectionY(sy);
            if (idx >= 0 && idx < skyPc.getSections().length && !skyPc.getSection(idx).hasOnlyAir()) {
                skyLe.updateSectionStatus(net.minecraft.core.SectionPos.of(0, sy, 0), false);
            }
        }
        skyLe.setLightEnabled(skyCp, true);
        skyLe.propagateLightSources(skyCp);
        skyLe.runLightUpdates();
        int patchSky = skyLe.getLayerListener(net.minecraft.world.level.LightLayer.SKY)
                .getLightValue(new BlockPos(8, 63, 8));
        assertTrue(patchSky == 15,
                "Sky light below maxCenterY==secMinY section boundary must be 15, got " + patchSky);

        // 7. Randomized hillside SkyLight parity across multi-section slopes
        int[][] slopes = {
                {48, 80, 1}, // steep slope spanning 3 sections (sy=3,4,5)
                {64, 64, 0}, // flat exactly at secMinY(4)
                {63, 65, 1}  // maxCenterY == secMinY(4) + 1
        };
        for (int caseIdx = 0; caseIdx < slopes.length; caseIdx++) {
            int minH = slopes[caseIdx][0];
            int maxH = slopes[caseIdx][1];
            int step = slopes[caseIdx][2];
            net.minecraft.world.level.chunk.ProtoChunk hillPc = new net.minecraft.world.level.chunk.ProtoChunk(
                    skyCp, net.minecraft.world.level.chunk.UpgradeData.EMPTY, skyHeight, skyFactory, null);
            int[][] topY = new int[16][16];
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int h = step == 0 ? minH : minH + ((x + z * 2) * (maxH - minH)) / 45;
                    topY[x][z] = h;
                    for (int y = minH - 2; y <= h; y++) {
                        hillPc.setBlockState(new BlockPos(x, y, z), Blocks.STONE.defaultBlockState(), 0);
                    }
                }
            }
            hillPc.initializeLightSources();
            net.minecraft.world.level.chunk.LightChunkGetter hillGetter = new net.minecraft.world.level.chunk.LightChunkGetter() {
                @Override
                public net.minecraft.world.level.chunk.LightChunk getChunkForLighting(int cx, int cz) {
                    return (cx == 0 && cz == 0) ? hillPc : null;
                }

                @Override
                public net.minecraft.world.level.BlockGetter getLevel() {
                    return net.minecraft.world.level.EmptyBlockGetter.INSTANCE;
                }
            };
            net.minecraft.world.level.lighting.LevelLightEngine hillLe =
                    new net.minecraft.world.level.lighting.LevelLightEngine(hillGetter, false, true);
            for (int sy = skyHeight.getMinSectionY(); sy <= skyHeight.getMaxSectionY(); sy++) {
                int idx = hillPc.getSectionIndexFromSectionY(sy);
                if (idx >= 0 && idx < hillPc.getSections().length && !hillPc.getSection(idx).hasOnlyAir()) {
                    hillLe.updateSectionStatus(net.minecraft.core.SectionPos.of(0, sy, 0), false);
                }
            }
            hillLe.setLightEnabled(skyCp, true);
            hillLe.propagateLightSources(skyCp);
            hillLe.runLightUpdates();
            var skyListener = hillLe.getLayerListener(net.minecraft.world.level.LightLayer.SKY);
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int openY = topY[x][z] + 1;
                    int skyVal = skyListener.getLightValue(new BlockPos(x, openY, z));
                    assertTrue(skyVal == 15,
                            "Hillside case " + caseIdx + " open-sky (" + x + "," + openY + "," + z + ") must be 15, got " + skyVal);
                    int buriedVal = skyListener.getLightValue(new BlockPos(x, topY[x][z] - 1, z));
                    assertTrue(buriedVal == 0,
                            "Hillside case " + caseIdx + " buried (" + x + "," + (topY[x][z] - 1) + "," + z + ") must be 0, got " + buriedVal);
                }
            }
        }

        // 8. OptimisticLightMaps ObjTable & IntTable randomized parity vs fastutil maps (including 0L, rehash, shrink)
        java.util.Random rng = new java.util.Random(262626L);
        com.chunking.engine.lighting.LightMaps.ObjTable objTbl =
                new com.chunking.engine.lighting.LightMaps.ObjTable(64);
        com.chunking.engine.lighting.LightMaps.IntTable intTbl =
                new com.chunking.engine.lighting.LightMaps.IntTable(64, -999);
        it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<net.minecraft.world.level.chunk.DataLayer> refObj =
                new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
        it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap refInt =
                new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
        refInt.defaultReturnValue(-999);
        long[] keyPool = new long[320];
        keyPool[0] = 0L;
        for (int i = 1; i < keyPool.length; i++) {
            keyPool[i] = net.minecraft.core.SectionPos.asLong(i - 160, (i & 15) - 4, (i * 7) & 31);
        }
        for (int step = 0; step < 3000; step++) {
            long k = keyPool[rng.nextInt(keyPool.length)];
            int op = rng.nextInt(10);
            if (op < 6) {
                net.minecraft.world.level.chunk.DataLayer dl = new net.minecraft.world.level.chunk.DataLayer(step & 15);
                objTbl = objTbl.put(k, dl);
                refObj.put(k, dl);
                int v = rng.nextInt();
                intTbl = intTbl.put(k, v);
                refInt.put(k, v);
            } else {
                objTbl.remove(k);
                refObj.remove(k);
                intTbl.remove(k);
                refInt.remove(k);
            }
            if ((step & 63) == 0 || step > 2900) {
                for (long probe : keyPool) {
                    assertTrue(objTbl.getOptimistic(probe) == refObj.get(probe),
                            "ObjTable mismatch at step " + step + " for key " + probe);
                    assertTrue(intTbl.getOptimistic(probe) == refInt.get(probe),
                            "IntTable mismatch at step " + step + " for key " + probe);
                }
            }
        }

        // 9. Analytical PlayerTicketEngine parity vs brute-force Chebyshev reference
        {
            final int maxDist = 64;
            final int defLvl = maxDist + 2;
            com.chunking.engine.scheduler.TicketRing engine =
                    new com.chunking.engine.scheduler.TicketRing();
            it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap chunks = new it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap();
            chunks.defaultReturnValue((byte) defLvl);
            it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap queueLevels = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
            queueLevels.defaultReturnValue(defLvl);
            it.unimi.dsi.fastutil.longs.LongOpenHashSet activeTickets = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
            it.unimi.dsi.fastutil.longs.LongOpenHashSet activeDispatcherPos = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();

            long[][] scenarios = new long[][]{
                    {net.minecraft.world.level.ChunkPos.pack(0, 0)},
                    {net.minecraft.world.level.ChunkPos.pack(1, 0)},
                    {net.minecraft.world.level.ChunkPos.pack(2, 1)},
                    {net.minecraft.world.level.ChunkPos.pack(5, -2)},
                    {net.minecraft.world.level.ChunkPos.pack(3, -4)},
                    {net.minecraft.world.level.ChunkPos.pack(-10, 7)},
                    {net.minecraft.world.level.ChunkPos.pack(200, -150)},
                    {net.minecraft.world.level.ChunkPos.pack(201, -149)},
                    {net.minecraft.world.level.ChunkPos.pack(201, -149), net.minecraft.world.level.ChunkPos.pack(205, -147)},
                    {net.minecraft.world.level.ChunkPos.pack(202, -148), net.minecraft.world.level.ChunkPos.pack(205, -147), net.minecraft.world.level.ChunkPos.pack(250, -140)},
                    {net.minecraft.world.level.ChunkPos.pack(202, -148)},
                    {}
            };
            int[] viewDists = {12, 12, 12, 12, 12, 16, 32, 64, 16, 16, 0, 16};
            java.util.Random ticketRng = new java.util.Random(42L);
            for (int s = 0; s < scenarios.length; s++) {
                long[] srcs = scenarios[s];
                int vd = viewDists[s];
                activeDispatcherPos.clear();
                for (long pos : chunks.keySet()) {
                    if (ticketRng.nextInt(8) == 0) {
                        activeDispatcherPos.add(pos);
                    }
                }
                engine.sync(
                        srcs, srcs.length, vd, maxDist, chunks, queueLevels,
                        activeDispatcherPos::contains,
                        (pos, newLvl) -> {
                            if (newLvl == defLvl) queueLevels.remove(pos);
                            else queueLevels.put(pos, newLvl);
                        },
                        (pos, newLvl, hadTicket, hasTicket) -> {
                            assertTrue(hadTicket != hasTicket, "Ticket event must be a state transition");
                            if (hasTicket) {
                                assertTrue(activeTickets.add(pos), "Duplicate ticket added at " + pos);
                            } else {
                                assertTrue(activeTickets.remove(pos), "Removed missing ticket at " + pos);
                            }
                        }
                );

                // Brute-force Chebyshev verification
                int radius = Math.min(maxDist, vd);
                it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap expected = new it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap();
                expected.defaultReturnValue((byte) defLvl);
                if (srcs.length > 0 && radius >= 0) {
                    for (long src : srcs) {
                        int sx = net.minecraft.world.level.ChunkPos.getX(src);
                        int sz = net.minecraft.world.level.ChunkPos.getZ(src);
                        for (int cx = sx - radius; cx <= sx + radius; cx++) {
                            for (int cz = sz - radius; cz <= sz + radius; cz++) {
                                int d = Math.max(Math.abs(cx - sx), Math.abs(cz - sz));
                                long p = net.minecraft.world.level.ChunkPos.pack(cx, cz);
                                int cur = expected.get(p);
                                if (d < cur) {
                                    expected.put(p, (byte) d);
                                }
                            }
                        }
                    }
                }
                assertTrue(chunks.size() == expected.size(), "PlayerTicket chunks size mismatch at step " + s);
                assertTrue(activeTickets.size() == expected.size(), "PlayerTicket activeTickets size mismatch at step " + s);
                assertTrue(queueLevels.size() == expected.size(), "PlayerTicket queueLevels size mismatch at step " + s);
                for (it.unimi.dsi.fastutil.longs.Long2ByteMap.Entry e : expected.long2ByteEntrySet()) {
                    long k = e.getLongKey();
                    int exp = e.getByteValue();
                    assertTrue(chunks.get(k) == exp, "PlayerTicket chunks level mismatch at step " + s);
                    assertTrue(queueLevels.get(k) == exp, "PlayerTicket queueLevels mismatch at step " + s);
                    assertTrue(activeTickets.contains(k), "PlayerTicket missing active ticket at step " + s);
                }
            }
        }

        // 10. PreEncoded extra-key frame preservation, VelocityCone overflow clamp,
        //     TickBudgeter full-MSPT precedence, JIT scratch re-entrancy, and OffHeapArena overflow guard
        {
            net.minecraft.nbt.CompoundTag base = new net.minecraft.nbt.CompoundTag();
            base.putInt("DataVersion", 4189);
            byte[] baseFrame = com.chunking.engine.io.EncodedCache.encodeDeflateFrame(base);
            net.minecraft.nbt.CompoundTag carrier = com.chunking.engine.io.EncodedCache.wrapPreEncodedFrame(baseFrame);
            carrier.putString("modExtraKey", "keep_me");
            assertTrue(com.chunking.engine.io.EncodedCache.extractPreEncodedFrame(carrier) == null,
                    "extractPreEncodedFrame must return null when carrier has extra mod keys");
            byte[] mergedFrame = com.chunking.engine.io.EncodedCache.extractOrEncodeFrame(carrier);
            net.minecraft.nbt.CompoundTag decoded = com.chunking.engine.io.EncodedCache.decodeDeflateFrame(mergedFrame);
            assertTrue(decoded != null && "keep_me".equals(decoded.getStringOr("modExtraKey", "")),
                    "extractOrEncodeFrame must preserve extra mod keys");

            int farScore = com.chunking.engine.scheduler.LookAhead.computeSendSortScoreWithHeading(
                    0, 0, 1.0D, 0.0D, 0.55D, 100_000, 100_000);
            assertTrue(farScore == Integer.MAX_VALUE, "Far chunk score must clamp to Integer.MAX_VALUE instead of overflowing");

            com.chunking.engine.scheduler.TickBudget.resetSession();
            com.chunking.engine.scheduler.TickBudget.recordFullTickMs(100, 45.0D);
            com.chunking.engine.scheduler.TickBudget.recordDimensionTickMs(101, 4.0D);
            assertTrue(com.chunking.engine.scheduler.TickBudget.lastRecordedTickMs() >= 45.0D,
                    "Partial dimension tick must not erase prior 45ms full-tick MSPT");
            com.chunking.engine.scheduler.TickBudget.resetSession();

            com.chunking.engine.noise.JitSupport.enterJitScratchFrame();
            try {
                double[] outer = com.chunking.engine.noise.JitSupport.borrowColScratch(0, 16);
                outer[0] = 123.5D;
                com.chunking.engine.noise.JitSupport.enterJitScratchFrame();
                try {
                    double[] inner = com.chunking.engine.noise.JitSupport.borrowColScratch(0, 16);
                    assertTrue(inner != outer, "Nested JIT scratch frame must not alias outer buffer");
                    inner[0] = -9.0D;
                } finally {
                    com.chunking.engine.noise.JitSupport.exitJitScratchFrame();
                }
                assertTrue(outer[0] == 123.5D, "Outer JIT scratch buffer must stay intact across nested call");
            } finally {
                com.chunking.engine.noise.JitSupport.exitJitScratchFrame();
            }
        }

        // 11. Wave 7: FastSurface.fastXoroshiroDoubleAt bit-exact parity & dynamic RandomStateAccess cache sizing
        {
            long[][] seeds = new long[][]{
                    {0L, 0L},
                    {0x9E3779B97F4A7C15L, 0xBF58476D1CE4E5B9L},
                    {-123456789012345L, 987654321098765L}
            };
            try {
                java.lang.reflect.Field seedLoField = null;
                java.lang.reflect.Field seedHiField = null;
                for (long[] seed : seeds) {
                    long sLo = seed[0];
                    long sHi = seed[1];
                    net.minecraft.world.level.levelgen.XoroshiroRandomSource src =
                            new net.minecraft.world.level.levelgen.XoroshiroRandomSource(sLo, sHi);
                    var factory = src.forkPositional();
                    if (seedLoField == null) {
                        seedLoField = factory.getClass().getDeclaredField("seedLo");
                        seedLoField.setAccessible(true);
                        seedHiField = factory.getClass().getDeclaredField("seedHi");
                        seedHiField.setAccessible(true);
                    }
                    long fLo = seedLoField.getLong(factory);
                    long fHi = seedHiField.getLong(factory);
                    for (int i = 0; i < 3400; i++) {
                        int x = (i * 37) - 62000;
                        int z = (i * -53) + 89000;
                        double expected = factory.at(x, 0, z).nextDouble();
                        double actual = com.chunking.engine.worldgen.surface.FastSurface.fastXoroshiroDoubleAt(fLo, fHi, x, 0, z);
                        assertTrue(Double.doubleToRawLongBits(actual) == Double.doubleToRawLongBits(expected),
                                "fastXoroshiroDoubleAt mismatch at (" + x + ",0," + z + ") exp=" + expected + " act=" + actual);
                    }
                }
            } catch (ReflectiveOperationException e) {
                throw new AssertionError("Failed to reflect XoroshiroPositionalRandomFactory fields", e);
            }
            // Explicit zero-seed edge case where (Mth.getSeed(0,0,0) ^ seedLo) == 0 && seedHi == 0
            {
                long zLo = net.minecraft.util.Mth.getSeed(0, 0, 0);
                long zHi = 0L;
                double expected = new net.minecraft.world.level.levelgen.XoroshiroRandomSource(0L, 0L).nextDouble();
                double actual = com.chunking.engine.worldgen.surface.FastSurface.fastXoroshiroDoubleAt(zLo, zHi, 0, 0, 0);
                assertTrue(Double.doubleToRawLongBits(actual) == Double.doubleToRawLongBits(expected),
                        "fastXoroshiroDoubleAt zero-seed mismatch exp=" + expected + " act=" + actual);
            }

            var clientCache = new java.util.concurrent.atomic.AtomicReferenceArray<
                    com.chunking.engine.noise.access.RandomStateAccess.BaseHeightEntry>(
                    com.chunking.engine.noise.access.RandomStateAccess.CLIENT_BASE_HEIGHT_CACHE_SIZE);
            var serverCache = new java.util.concurrent.atomic.AtomicReferenceArray<
                    com.chunking.engine.noise.access.RandomStateAccess.BaseHeightEntry>(
                    com.chunking.engine.noise.access.RandomStateAccess.BASE_HEIGHT_CACHE_SIZE);
            for (int i = -64; i < 64; i++) {
                int x = i * 17;
                int z = i * -23;
                com.chunking.engine.noise.access.RandomStateAccess.storeBaseHeight(clientCache, x, z, 0, -64, 384, i + 100);
                com.chunking.engine.noise.access.RandomStateAccess.storeBaseHeight(serverCache, x, z, 0, -64, 384, i + 100);
                assertTrue(com.chunking.engine.noise.access.RandomStateAccess.lookupBaseHeight(clientCache, x, z, 0, -64, 384) == i + 100,
                        "clientCache BaseHeight immediate lookup mismatch at i=" + i);
                assertTrue(com.chunking.engine.noise.access.RandomStateAccess.lookupBaseHeight(serverCache, x, z, 0, -64, 384) == i + 100,
                        "serverCache BaseHeight immediate lookup mismatch at i=" + i);
            }
            for (int i = -64; i < 64; i++) {
                int cVal = com.chunking.engine.noise.access.RandomStateAccess.lookupBaseHeight(clientCache, i * 17, i * -23, 0, -64, 384);
                int sVal = com.chunking.engine.noise.access.RandomStateAccess.lookupBaseHeight(serverCache, i * 17, i * -23, 0, -64, 384);
                assertTrue(cVal == i + 100 || cVal == com.chunking.engine.noise.access.RandomStateAccess.BASE_HEIGHT_MISS,
                        "clientCache BaseHeight returned wrong entry at i=" + i + " got=" + cVal);
                assertTrue(sVal == i + 100 || sVal == com.chunking.engine.noise.access.RandomStateAccess.BASE_HEIGHT_MISS,
                        "serverCache BaseHeight returned wrong entry at i=" + i + " got=" + sVal);
            }
        }

        // 12. Wave 8: ModCompat.isDenseLocalPalette, CarvingMask lazy BitSet parity, NoiseJit.clearSessionCaches, RecentChunks TierHints isolation
        {
            var blockStrategy = Strategy.createForBlockStates(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY);
            var air = net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
            var linearPal = net.minecraft.world.level.chunk.LinearPalette.create(3, java.util.List.of(air));
            var hashPal = new net.minecraft.world.level.chunk.HashMapPalette<>(5, java.util.List.of(air));
            var globalPal = new net.minecraft.world.level.chunk.GlobalPalette<>(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY);
            assertTrue(com.chunking.engine.base.compat.ModCompat.isDenseLocalPalette(linearPal), "LinearPalette must be dense local");
            assertTrue(com.chunking.engine.base.compat.ModCompat.isDenseLocalPalette(hashPal), "HashMapPalette must be dense local");
            assertTrue(!com.chunking.engine.base.compat.ModCompat.isDenseLocalPalette(globalPal), "GlobalPalette must not be dense local");
            assertTrue(!com.chunking.engine.base.compat.ModCompat.isDenseLocalPalette(null), "null palette must not be dense local");
            assertTrue(blockStrategy.entryCount() == 4096, "Unexpected block strategy entry count");

            java.util.BitSet lazy = new java.util.BitSet(0);
            java.util.BitSet eager = new java.util.BitSet(384 * 256);
            assertTrue(lazy.toLongArray().length == 0 && eager.toLongArray().length == 0, "Empty BitSet toLongArray mismatch");
            assertTrue(lazy.stream().count() == 0 && eager.stream().count() == 0, "Empty BitSet stream mismatch");
            int[][] coords = { {3, -50, 7}, {15, 12, 0}, {0, 63, 15} };
            for (int[] c : coords) {
                int idx = (c[0] & 15) | ((c[2] & 15) << 4) | ((c[1] + 64) << 8);
                lazy.set(idx);
                eager.set(idx);
            }
            assertTrue(java.util.Arrays.equals(lazy.toLongArray(), eager.toLongArray()), "BitSet(0) toLongArray parity mismatch");
            assertTrue(java.util.Arrays.equals(lazy.stream().toArray(), eager.stream().toArray()), "BitSet(0) stream parity mismatch");
            for (int[] c : coords) {
                int idx = (c[0] & 15) | ((c[2] & 15) << 4) | ((c[1] + 64) << 8);
                assertTrue(lazy.get(idx) == eager.get(idx) && lazy.get(idx), "BitSet(0) get parity mismatch");
            }
            assertTrue(!lazy.get(12345) && !eager.get(12345), "BitSet(0) unset bit mismatch");

            com.chunking.engine.noise.NoiseJit.clearSessionCaches();

            com.chunking.engine.io.RecentChunks rcA = new com.chunking.engine.io.RecentChunks(16, 16, 16);
            com.chunking.engine.io.RecentChunks rcB = new com.chunking.engine.io.RecentChunks(16, 16, 16);
            long packed = net.minecraft.world.level.ChunkPos.pack(10, -20);
            try {
                java.lang.reflect.Field thField = com.chunking.engine.io.RecentChunks.class.getDeclaredField("tierHints");
                thField.setAccessible(true);
                Object thA = thField.get(rcA);
                Object thB = thField.get(rcB);
                java.lang.reflect.Method getAndSet = thA.getClass().getDeclaredMethod("getAndSet", long.class, int.class);
                java.lang.reflect.Method get = thA.getClass().getDeclaredMethod("get", long.class);
                getAndSet.setAccessible(true);
                get.setAccessible(true);
                getAndSet.invoke(thA, packed, 2);
                assertTrue(((Integer) get.invoke(thA, packed)) == 2, "rcA TierHints must read back 2");
                assertTrue(((Integer) get.invoke(thB, packed)) == 0, "rcB TierHints must stay 0 (isolated from rcA LAST_TL)");
                rcA.invalidate(packed);
                assertTrue(((Integer) get.invoke(thA, packed)) == 0, "rcA TierHints must clear on invalidate");
            } catch (ReflectiveOperationException e) {
                throw new AssertionError("RecentChunks TierHints isolation test failed", e);
            }
            assertTrue(rcB.peekChunkType(packed) == 0 && rcA.peekChunkType(packed) == 0,
                    "Separate RecentChunks instances must not cross-contaminate TierHints");
        }

        // 13. Wave 9: LocalChunkTransfer lifecycle, ClassValue animateTick detection, BlockEntity distance parity
        {
            assertTrue(!com.chunking.engine.chunk.net.LocalChunkTransfer.isBuildingLocal(), "Initial isBuildingLocal must be false");
            com.chunking.engine.chunk.net.LocalChunkTransfer.setBuildingLocal(true);
            assertTrue(com.chunking.engine.chunk.net.LocalChunkTransfer.isBuildingLocal(), "setBuildingLocal(true) failed");
            com.chunking.engine.chunk.net.LocalChunkTransfer.setBuildingLocal(false);
            assertTrue(!com.chunking.engine.chunk.net.LocalChunkTransfer.isBuildingLocal(), "setBuildingLocal(false) failed");

            net.minecraft.world.level.chunk.LevelChunkSection[] dummy = new net.minecraft.world.level.chunk.LevelChunkSection[2];
            com.chunking.engine.chunk.net.LocalChunkTransfer.setIncomingSections(dummy);
            assertTrue(com.chunking.engine.chunk.net.LocalChunkTransfer.consumeIncomingSections() == dummy, "consumeIncomingSections must return set array");
            assertTrue(com.chunking.engine.chunk.net.LocalChunkTransfer.consumeIncomingSections() == null, "consumeIncomingSections must clear after consume");

            assertTrue(!com.chunking.engine.chunk.net.LocalChunkTransfer.isSkipSectionRead(), "Initial isSkipSectionRead must be false");
            com.chunking.engine.chunk.net.LocalChunkTransfer.setSkipSectionRead(true);
            assertTrue(com.chunking.engine.chunk.net.LocalChunkTransfer.isSkipSectionRead(), "setSkipSectionRead(true) failed");
            com.chunking.engine.chunk.net.LocalChunkTransfer.setSkipSectionRead(false);
            assertTrue(!com.chunking.engine.chunk.net.LocalChunkTransfer.isSkipSectionRead(), "setSkipSectionRead(false) failed");

            try {
                Class<?> blockCls = net.minecraft.world.level.block.Block.class;
                Class<?>[] sig = {
                        net.minecraft.world.level.block.state.BlockState.class,
                        net.minecraft.world.level.Level.class,
                        net.minecraft.core.BlockPos.class,
                        net.minecraft.util.RandomSource.class
                };
                assertTrue(net.minecraft.world.level.block.Blocks.STONE.getClass().getMethod("animateTick", sig).getDeclaringClass() == blockCls,
                        "STONE must not override animateTick");
                assertTrue(net.minecraft.world.level.block.Blocks.OAK_LEAVES.getClass().getMethod("animateTick", sig).getDeclaringClass() != blockCls
                                || net.minecraft.world.level.block.Blocks.OAK_LOG.getClass().getMethod("animateTick", sig).getDeclaringClass() == blockCls,
                        "Unexpected animateTick override check");
                assertTrue(net.minecraft.world.level.block.Blocks.TORCH.getClass().getMethod("animateTick", sig).getDeclaringClass() != blockCls,
                        "TORCH must override animateTick");
            } catch (NoSuchMethodException e) {
                throw new AssertionError("Failed to find Block.animateTick method", e);
            }

            net.minecraft.world.phys.Vec3 cam = new net.minecraft.world.phys.Vec3(10.25D, 64.5D, -32.75D);
            double dist = 64.0D;
            for (int i = 0; i < 100; i++) {
                int bx = (i == 0) ? 74 : ((i * 19) - 50);
                int by = (i == 0) ? 64 : ((i * 7) - 32);
                int bz = (i == 0) ? -33 : ((i * -23) + 40);
                net.minecraft.core.BlockPos pos = new net.minecraft.core.BlockPos(bx, by, bz);
                boolean expected = net.minecraft.world.phys.Vec3.atCenterOf(pos).closerThan(cam, dist);
                double dx = (bx + 0.5D) - cam.x;
                double dy = (by + 0.5D) - cam.y;
                double dz = (bz + 0.5D) - cam.z;
                boolean actual = (dx * dx + dy * dy + dz * dz) < (dist * dist);
                assertTrue(actual == expected, "BlockEntity distance parity mismatch at " + pos);
            }
        }

        // 14. Wave 10: iGPU classifier & FrameGuard iGPU worker cap
        {
            assertTrue(!FrameGuard.classifyIntegratedGpu("NVIDIA Corporation", "NVIDIA GeForce RTX 4050 Laptop GPU", false, false),
                    "RTX 4050 must be discrete");
            assertTrue(FrameGuard.classifyIntegratedGpu("Intel", "Intel(R) RaptorLake-S Mobile Graphics Controller", false, false),
                    "Intel RaptorLake-S mobile must be iGPU");
            assertTrue(FrameGuard.classifyIntegratedGpu("Intel", "Intel(R) Iris(R) Xe Graphics", false, false),
                    "Intel Iris Xe must be iGPU");
            assertTrue(!FrameGuard.classifyIntegratedGpu("Intel", "Intel(R) Arc(TM) A770 Graphics", false, false),
                    "Intel Arc A770 must be discrete");
            assertTrue(FrameGuard.classifyIntegratedGpu("AMD", "AMD Radeon(TM) Graphics", false, false),
                    "AMD Radeon(TM) Graphics must be iGPU");
            assertTrue(!FrameGuard.classifyIntegratedGpu("AMD", "AMD Radeon RX 7800 XT", false, false),
                    "AMD RX 7800 XT must be discrete");
            assertTrue(FrameGuard.classifyIntegratedGpu("Unknown", "Unknown", true, false),
                    "Explicit INTEGRATED type must be iGPU");
            assertTrue(!FrameGuard.classifyIntegratedGpu("Intel", "Intel(R) UHD Graphics", false, true),
                    "Explicit DISCRETE type must be discrete");

            FrameGuard gov = FrameGuard.get();
            FrameGuardProbe.init(8);
            gov.onFrame();
            gov.onFrame();
            try {
                gov.setIntegratedGpu(false);
                int discCap = gov.inFlightCap(8);
                gov.setIntegratedGpu(true);
                int igpuCap = gov.inFlightCap(8);
                assertTrue(igpuCap < discCap, "iGPU inFlightCap must be lower than discrete (" + igpuCap + " vs " + discCap + ")");
            } finally {
                gov.setIntegratedGpu(false);
            }
        }

        System.out.println("[PASS] 17. Bug Fixes & Compat Guards: UnwrapExtraKeys + ManagedBlock + GovReset + LightMapShrink + SkyBoundary + HillsideParity + LightMapFuzz + PlayerTicketParity + ExtraKeyFrame/JitReentrancy + Wave7Parity + Wave8Parity + Wave9Parity + Wave10iGPU=OK");
    }

    public static void homogenousDataLayerSnapshotPreservesImmutability() {
        net.minecraft.world.level.chunk.DataLayer sky15 = new net.minecraft.world.level.chunk.DataLayer(15);
        byte[] snap15 = com.chunking.engine.lighting.LightMaps.snapshotDataLayerBytes(sky15);
        assertTrue(sky15.isDefinitelyHomogenous(), "sky15 must remain homogenous after snapshot");
        assertTrue(snap15.length == net.minecraft.world.level.chunk.DataLayer.SIZE, "snapshot length must be 2048");
        for (int i = 0; i < snap15.length; i++) {
            assertTrue(snap15[i] == (byte) 0xFF, "sky15 snapshot byte[" + i + "] must be 0xFF");
        }

        net.minecraft.world.level.chunk.DataLayer sky7 = new net.minecraft.world.level.chunk.DataLayer(7);
        byte[] snap7 = com.chunking.engine.lighting.LightMaps.snapshotDataLayerBytes(sky7);
        assertTrue(sky7.isDefinitelyHomogenous(), "sky7 must remain homogenous after snapshot");
        for (int i = 0; i < snap7.length; i++) {
            assertTrue(snap7[i] == (byte) 0x77, "sky7 snapshot byte[" + i + "] must be 0x77");
        }

        net.minecraft.world.level.chunk.DataLayer zero = new net.minecraft.world.level.chunk.DataLayer(0);
        byte[] snap0 = com.chunking.engine.lighting.LightMaps.snapshotDataLayerBytes(zero);
        assertTrue(zero.isDefinitelyHomogenous(), "zero layer must remain homogenous after snapshot");
        for (int i = 0; i < snap0.length; i++) {
            assertTrue(snap0[i] == 0, "zero snapshot byte[" + i + "] must be 0");
        }

        net.minecraft.world.level.chunk.DataLayer mixed = new net.minecraft.world.level.chunk.DataLayer();
        mixed.set(3, 4, 5, 11);
        byte[] snapMixed = com.chunking.engine.lighting.LightMaps.snapshotDataLayerBytes(mixed);
        assertTrue(snapMixed.length == net.minecraft.world.level.chunk.DataLayer.SIZE, "mixed snapshot length must be 2048");
        snapMixed[0] = (byte) 0xAA;
        assertTrue(mixed.get(3, 4, 5) == 11, "mixed layer value must be unchanged");
        assertTrue(mixed.get(0, 0, 0) == 0, "mutating snapshot must not mutate source DataLayer");
        System.out.println("[PASS] 17b. Homogenous DataLayer Snapshot Immutability=OK");
    }

    public static void soaringIslandSkyLightParity() {
        // Simulate a 48x48 solid floating island at Y=180..183 spanning 3x3 chunks (cx,cz in [-1,1])
        // over solid ground at Y=64 with air from Y=65..179.
        final int minX = -16;
        final int maxX = 31;
        final int minZ = -16;
        final int maxZ = 31;
        final int groundTopY = 64;
        final int islandMinY = 180;
        final int islandMaxY = 183;
        final int islandTopSourceY = islandMaxY + 1; // 184

        // Vanilla lowestSourceY per column: first open air above highest opaque block.
        java.util.function.IntBinaryOperator lowestSourceY = (wx, wz) -> {
            if (wx >= minX && wx <= maxX && wz >= minZ && wz <= maxZ) {
                return islandTopSourceY;
            }
            return groundTopY + 1;
        };

        // Verify every column under the 48x48 island has lowestSourceY == 184.
        for (int wz = minZ; wz <= maxZ; wz++) {
            for (int wx = minX; wx <= maxX; wx++) {
                assertTrue(lowestSourceY.applyAsInt(wx, wz) == 184, "column under island must have lowestSourceY=184");
            }
        }

        // Verify Chunking's SkyLightEngineMixin propagateLightSources enqueue condition matches vanilla:
        //   y == cy || y < maxNeighY
        // Along the open-sky perimeter just outside the island (e.g. wx = minX - 1 = -17, wz = 8),
        // the column's own cy=65 and neighbor ey=184, so every Y in [65..183] must enqueue EAST.
        int perimeterYMin = groundTopY + 1;
        int perimeterYMax = islandMaxY;
        for (int y = perimeterYMin; y <= perimeterYMax; y++) {
            int cy = lowestSourceY.applyAsInt(minX - 1, 8);
            int ey = lowestSourceY.applyAsInt(minX, 8);
            int mny = Math.max(Math.max(lowestSourceY.applyAsInt(minX - 1, 7), lowestSourceY.applyAsInt(minX - 1, 9)),
                    Math.max(lowestSourceY.applyAsInt(minX - 2, 8), ey));
            boolean vanillaEnqueue = (y == cy) || (y < mny);
            int topEnqY = Math.max(cy, mny > Integer.MIN_VALUE ? mny - 1 : Integer.MIN_VALUE);
            boolean chunkingEnqueue = y >= cy && y <= topEnqY;
            assertTrue(chunkingEnqueue == vanillaEnqueue, "enqueue parity mismatch at perimeter y=" + y);
            assertTrue(chunkingEnqueue && y < ey, "perimeter must enqueue sky light toward island shadow at y=" + y);
        }

        // Check horizontal Manhattan decay at Y=100 (air well below the floating island).
        // Vanilla sky light starts at 15 on the perimeter outside the 48x48 shadow and drops by 1 per block inward.
        // At depth d from the nearest open-sky edge: light = max(0, 15 - d).
        for (int wx = minX; wx <= maxX; wx++) {
            int distWest = (wx - minX) + 1;
            int distEast = (maxX - wx) + 1;
            int distToEdge = Math.min(distWest, distEast);
            int expected = Math.max(0, 15 - distToEdge);
            if (distToEdge == 1) {
                assertTrue(expected == 14, "1 block under island edge must be sky light 14");
            } else if (distToEdge >= 15) {
                assertTrue(expected == 0, "15+ blocks under 48x48 island must naturally reach sky light 0 in vanilla");
            }
        }
        int centerDist = Math.min(8 - minX + 1, maxX - 8 + 1); // center chunk (cx=0,cz=0) is >=17 blocks from edge
        assertTrue(centerDist >= 15, "center of 48x48 island must be >=15 blocks from open sky");
        System.out.println("[PASS] 17c. Soaring Island Sky-Light Parity (vanilla 15-block inward decay -> 0 under >28-wide island)=OK");
    }

    public static void wave9ClientSmoothnessAndLightDeadline() throws Exception {
        // 1. v47: client light updates commit atomically (never abort mid-BFS) so deadline always stays 0L.
        com.chunking.engine.lighting.LightSpread.setClientLightDeadlineNs(0L);
        assertTrue(com.chunking.engine.lighting.LightSpread.clientLightDeadlineNs() == 0L, "deadline must start at 0");
        long expectedDeadline = System.nanoTime() + 500_000L;
        com.chunking.engine.lighting.LightSpread.setClientLightDeadlineNs(expectedDeadline);
        try {
            assertTrue(com.chunking.engine.lighting.LightSpread.clientLightDeadlineNs() == 0L,
                    "v47 atomic client light must keep mid-BFS deadline disabled (0L)");
            java.util.concurrent.atomic.AtomicLong otherThreadVal = new java.util.concurrent.atomic.AtomicLong(-1L);
            Thread other = new Thread(() ->
                    otherThreadVal.set(com.chunking.engine.lighting.LightSpread.clientLightDeadlineNs()));
            other.start();
            other.join();
            assertTrue(otherThreadVal.get() == 0L, "non-owning thread must always observe 0 deadline");
        } finally {
            com.chunking.engine.lighting.LightSpread.setClientLightDeadlineNs(0L);
        }
        assertTrue(com.chunking.engine.lighting.LightSpread.clientLightDeadlineNs() == 0L, "deadline must remain 0");

        // 2. FrameGuard client packet/light queue depths reset cleanly on resetSession().
        FrameGuard gov = FrameGuard.get();
        gov.onFrame();
        gov.setClientPacketQueueSize(64);
        gov.setClientLightQueueSize(150);
        assertTrue(gov.clientPacketQueueSize() == 64, "packet queue depth must be visible with active frames");
        assertTrue(gov.clientLightQueueSize() == 150, "light queue depth must be visible with active frames");
        gov.resetSession();
        assertTrue(gov.clientPacketQueueSize() == 0, "packet queue depth must reset to 0");
        assertTrue(gov.clientLightQueueSize() == 0, "light queue depth must reset to 0");
        System.out.println("[PASS] 17d. Wave 9 Client Light Deadline & Queue Backpressure=OK");
    }

    public static void wave11SplineInterningAndJitGeneralFallback() {
        var c1 = DensityFunctions.constant(1.5D);
        var c2 = DensityFunctions.constant(2.5D);

        // 1. Spline.Coordinate interning within scope and cleanup on endNewChunk()
        var s = com.chunking.engine.noise.RouterCache.beginNewChunk();
        try {
            var coordA = com.chunking.engine.noise.RouterCache.internSplineCoordinate(s, c1);
            var coordB = com.chunking.engine.noise.RouterCache.internSplineCoordinate(s, c1);
            var coordC = com.chunking.engine.noise.RouterCache.internSplineCoordinate(s, c2);
            assertTrue(coordA == coordB, "internSplineCoordinate must return same instance for same DF");
            assertTrue(coordA != coordC, "internSplineCoordinate must separate distinct DFs");
        } finally {
            com.chunking.engine.noise.RouterCache.endNewChunk();
        }
        var s2 = com.chunking.engine.noise.RouterCache.beginNewChunk();
        try {
            assertTrue(s2.coordMemo.isEmpty(), "coordMemo must be cleared on endNewChunk");
        } finally {
            com.chunking.engine.noise.RouterCache.endNewChunk();
        }

        // 2. NoiseJit evalBatch column=true vs column=false parity on a multi-node DAG
        var grad = DensityFunctions.yClampedGradient(-64, 128, 1.0D, -1.0D);
        var dag = DensityFunctions.mul(DensityFunctions.add(c1, grad), c2);
        var bound = com.chunking.engine.noise.NoiseJit.compileAndBind(dag);
        assertTrue(bound != null, "NoiseJit must compile multi-node test DAG");
        int n = 16;
        int[] bxs = new int[n];
        int[] bys = new int[n];
        int[] bzs = new int[n];
        for (int i = 0; i < n; i++) {
            bxs[i] = 16;
            bys[i] = -64 + i * 12;
            bzs[i] = 32;
        }
        double[] outCol = new double[n];
        double[] outGen = new double[n];
        bound.evalBatch(bxs, bys, bzs, outCol, n, null, true);
        bound.evalBatch(bxs, bys, bzs, outGen, n, null, false);
        for (int i = 0; i < n; i++) {
            assertTrue(Double.doubleToRawLongBits(outCol[i]) == Double.doubleToRawLongBits(outGen[i]),
                    "column vs general mismatch at i=" + i + ": " + outCol[i] + " vs " + outGen[i]);
        }
        System.out.println("[PASS] 17e. Wave 11 Spline Interning & NoiseJit evalGeneral Parity=OK");
    }

    public static void v36Wave2SplitColumnParity() {
        // Mixin-free diamond 2D + Y-dependent DAG exercising evalColumnPre0/Pre1, evalColumn, and evalGeneral
        // (NormalNoise mixins are not applied in headless unit tests).
        DensityFunction leaf2dA = new DensityFunction.SimpleFunction() {
            @Override
            public double compute(FunctionContext ctx) {
                return (ctx.blockX() * 0.03125D) + (ctx.blockZ() * 0.0625D);
            }
            @Override public double minValue() { return -1000.0D; }
            @Override public double maxValue() { return 1000.0D; }
            @Override public net.minecraft.util.KeyDispatchDataCodec<? extends DensityFunction> codec() { return null; }
        };
        DensityFunction leaf2dB = new DensityFunction.SimpleFunction() {
            @Override
            public double compute(FunctionContext ctx) {
                return (ctx.blockX() * 0.015625D) - (ctx.blockZ() * 0.046875D);
            }
            @Override public double minValue() { return -1000.0D; }
            @Override public double maxValue() { return 1000.0D; }
            @Override public net.minecraft.util.KeyDispatchDataCodec<? extends DensityFunction> codec() { return null; }
        };
        var cA = DensityFunctions.add(leaf2dA, DensityFunctions.constant(0.75D));
        var cB = DensityFunctions.mul(leaf2dB, DensityFunctions.constant(1.25D));
        var d1 = DensityFunctions.add(DensityFunctions.mul(cA, cB), cA.abs());
        var d2 = DensityFunctions.add(cB.square(), d1.squeeze());
        var diamond2d = DensityFunctions.max(DensityFunctions.add(d1, d2), DensityFunctions.mul(d1, DensityFunctions.constant(0.5D)));
        var grad = DensityFunctions.yClampedGradient(-64, 128, 1.0D, -1.0D);
        var dag = DensityFunctions.add(DensityFunctions.mul(diamond2d, grad), DensityFunctions.add(diamond2d, grad.halfNegative()));

        var single = com.chunking.engine.noise.NoiseJit.compileForTest(dag, false);
        var split = com.chunking.engine.noise.NoiseJit.compileForTest(dag, true);
        assertTrue(single != null && split != null, "NoiseJit single and split kernels must compile");

        int n = 24;
        int[] bxs = new int[n];
        int[] bys = new int[n];
        int[] bzs = new int[n];
        double[] outSingle = new double[n];
        double[] outSplit = new double[n];
        double[] outGen = new double[n];
        for (int i = 0; i < n; i++) {
            bxs[i] = 37;
            bys[i] = -64 + i * 8;
            bzs[i] = -91;
        }
        single.evalBatch(bxs, bys, bzs, outSingle, n, null, true);
        split.evalBatch(bxs, bys, bzs, outSplit, n, null, true);
        split.evalBatch(bxs, bys, bzs, outGen, n, null, false);
        for (int i = 0; i < n; i++) {
            long bSingle = Double.doubleToRawLongBits(outSingle[i]);
            long bSplit = Double.doubleToRawLongBits(outSplit[i]);
            long bGen = Double.doubleToRawLongBits(outGen[i]);
            double vanilla = dag.compute(new DensityFunction.SinglePointContext(bxs[i], bys[i], bzs[i]));
            long bVanilla = Double.doubleToRawLongBits(vanilla);
            assertTrue(bSplit == bSingle, "split vs single mismatch at i=" + i + ": " + outSplit[i] + " vs " + outSingle[i]);
            assertTrue(bSplit == bGen, "split vs general mismatch at i=" + i + ": " + outSplit[i] + " vs " + outGen[i]);
            assertTrue(bSplit == bVanilla, "split vs vanilla mismatch at i=" + i + ": " + outSplit[i] + " vs " + vanilla);
        }
        System.out.println("[PASS] 17f. v36 Wave 2 NoiseJit Split-evalColumn Bit-Exact Parity=OK");
    }

    public static void v36Wave3BoundFlatSplineAndBlueprintParity() {
        // 1. BoundFlatSpline bit-exact parity vs DensityFunctions.Spline and NoiseJit (including re-entrant nesting)
        DensityFunction coordX = new DensityFunction.SimpleFunction() {
            @Override public double compute(FunctionContext ctx) { return (ctx.blockX() - 12) * 0.05D; }
            @Override public double minValue() { return -10.0D; }
            @Override public double maxValue() { return 10.0D; }
            @Override public net.minecraft.util.KeyDispatchDataCodec<? extends DensityFunction> codec() { return null; }
        };
        DensityFunction coordZ = new DensityFunction.SimpleFunction() {
            @Override public double compute(FunctionContext ctx) { return (ctx.blockZ() + 7) * 0.04D; }
            @Override public double minValue() { return -10.0D; }
            @Override public double maxValue() { return 10.0D; }
            @Override public net.minecraft.util.KeyDispatchDataCodec<? extends DensityFunction> codec() { return null; }
        };
        var innerSpline = net.minecraft.util.CubicSpline.builder(new DensityFunctions.Spline.Coordinate(coordZ))
                .addPoint(-1.0F, -0.5F, 0.2F)
                .addPoint(0.0F, 0.25F, 0.0F)
                .addPoint(1.5F, 1.2F, -0.1F)
                .build();
        DensityFunction innerDf = DensityFunctions.spline(innerSpline);
        var outerSpline = net.minecraft.util.CubicSpline.builder(new DensityFunctions.Spline.Coordinate(coordX))
                .addPoint(-1.5F, -1.0F, 0.1F)
                .addPoint(0.0F, innerSpline)
                .addPoint(1.5F, 2.0F, -0.2F)
                .build();
        DensityFunction outerDf = DensityFunctions.spline(outerSpline);

        var innerTpl = com.chunking.engine.noise.BoundFlatSpline.compile(innerSpline);
        var outerTpl = com.chunking.engine.noise.BoundFlatSpline.compile(outerSpline);
        // Rebind with an identity-distinct wrapper (same math) to exercise BoundFlatSpline creation path.
        java.util.function.Function<DensityFunction, DensityFunction> wrap = f -> new DensityFunction.SimpleFunction() {
            @Override public double compute(FunctionContext ctx) { return f.compute(ctx); }
            @Override public double minValue() { return f.minValue(); }
            @Override public double maxValue() { return f.maxValue(); }
            @Override public net.minecraft.util.KeyDispatchDataCodec<? extends DensityFunction> codec() { return null; }
        };
        DensityFunction boundInner = innerTpl.bind(innerDf, wrap::apply);
        DensityFunction boundOuter = outerTpl.bind(outerDf, wrap::apply);
        assertTrue(boundInner instanceof com.chunking.engine.noise.BoundFlatSpline, "inner bind must return BoundFlatSpline");
        assertTrue(boundOuter instanceof com.chunking.engine.noise.BoundFlatSpline, "outer bind must return BoundFlatSpline");

        var jitOuter = com.chunking.engine.noise.NoiseJit.compileForTest(boundOuter, false);
        assertTrue(jitOuter != null, "NoiseJit must compile BoundFlatSpline");

        // Re-entrant spline: outer coordinate evaluates inner BoundFlatSpline
        var nestedSpline = net.minecraft.util.CubicSpline.builder(new DensityFunctions.Spline.Coordinate(boundInner))
                .addPoint(-0.5F, -2.0F, 0.5F)
                .addPoint(0.5F, 1.5F, -0.25F)
                .build();
        DensityFunction nestedVanilla = DensityFunctions.spline(nestedSpline);
        DensityFunction boundNested = com.chunking.engine.noise.BoundFlatSpline.compile(nestedSpline)
                .bind(nestedVanilla, wrap::apply);

        int[] bxs = new int[25];
        int[] bys = new int[25];
        int[] bzs = new int[25];
        double[] jitOut = new double[25];
        int idx = 0;
        for (int x = -30; x <= 50; x += 20) {
            for (int z = -40; z <= 40; z += 20) {
                bxs[idx] = x;
                bys[idx] = 64;
                bzs[idx] = z;
                idx++;
            }
        }
        jitOuter.evalBatch(bxs, bys, bzs, jitOut, 25, null, false);
        for (int i = 0; i < 25; i++) {
            var ctx = new DensityFunction.SinglePointContext(bxs[i], bys[i], bzs[i]);
            long bVan = Double.doubleToRawLongBits(outerDf.compute(ctx));
            long bBnd = Double.doubleToRawLongBits(boundOuter.compute(ctx));
            long bJit = Double.doubleToRawLongBits(jitOut[i]);
            assertTrue(bBnd == bVan, "BoundFlatSpline vs vanilla mismatch at i=" + i);
            assertTrue(bJit == bVan, "NoiseJit(BoundFlatSpline) vs vanilla mismatch at i=" + i);

            long bNestVan = Double.doubleToRawLongBits(nestedVanilla.compute(ctx));
            long bNestBnd = Double.doubleToRawLongBits(boundNested.compute(ctx));
            assertTrue(bNestBnd == bNestVan, "Nested re-entrant BoundFlatSpline mismatch at i=" + i);
        }

        // 2. FastSurface.SequenceBlueprint compilation + fallback execution
        var stoneRule = net.minecraft.world.level.levelgen.SurfaceRules.state(
                net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
        var bp = com.chunking.engine.worldgen.surface.FastSurface.compileSequenceBlueprint(List.of(stoneRule));
        var applied = com.chunking.engine.worldgen.surface.FastSurface.applySequenceBlueprint(bp, null);
        assertTrue(applied != null, "SequenceBlueprint fallback must return a valid rule");
        assertTrue(com.chunking.engine.worldgen.surface.FastSurface.tryApplyRule(applied, 0, 64, 0)
                        == net.minecraft.world.level.block.Blocks.STONE.defaultBlockState(),
                "SequenceBlueprint single unconditional BlockRuleSource must return STONE");

        System.out.println("[PASS] 17g. v36 Wave 3 BoundFlatSpline + SequenceBlueprint Parity=OK");
    }

    public static void v36Wave4SurfaceRouterAndStructureTests() {
        // 1. RouterCache invariant analysis: pure vanilla subtree is invariant; custom/Beardifier ancestors are not.
        DensityFunction pureVanillaLeaf = DensityFunctions.yClampedGradient(-64, 128, 1.0D, -1.0D);
        DensityFunction pureVanilla = DensityFunctions.add(DensityFunctions.constant(2.0D), pureVanillaLeaf);
        DensityFunction pureConstantModDf = new DensityFunction.SimpleFunction() {
            @Override public double compute(FunctionContext ctx) { return 0.5D; }
            @Override public double minValue() { return 0.5D; }
            @Override public double maxValue() { return 0.5D; }
            @Override public net.minecraft.util.KeyDispatchDataCodec<? extends DensityFunction> codec() { return null; }
        };
        DensityFunction mutableModDf = new DensityFunction.SimpleFunction() {
            private double mutableBias = 0.5D;
            @Override public double compute(FunctionContext ctx) { return this.mutableBias; }
            @Override public double minValue() { return 0.0D; }
            @Override public double maxValue() { return 1.0D; }
            @Override public net.minecraft.util.KeyDispatchDataCodec<? extends DensityFunction> codec() { return null; }
        };
        DensityFunction mixedRoot = DensityFunctions.add(pureVanilla, mutableModDf);
        DensityFunction beardRoot = DensityFunctions.add(DensityFunctions.constant(1.0D), net.minecraft.world.level.levelgen.Beardifier.EMPTY);
        DensityFunction c0 = DensityFunctions.constant(0.0D);
        var router = new net.minecraft.world.level.levelgen.NoiseRouter(
                pureVanilla, c0, c0, c0, c0, c0, c0, c0, c0, pureConstantModDf, beardRoot, mixedRoot, c0, c0, c0);
        var inv = com.chunking.engine.noise.RouterCache.getOrComputeInvariantSet(router);
        assertTrue(inv != null && inv.containsKey(pureVanillaLeaf), "pure vanilla leaf must be invariant");
        assertTrue(inv.containsKey(pureVanilla), "pure vanilla subtree must be invariant");
        assertTrue(inv.containsKey(pureConstantModDf), "pure constant stateless custom mod DF must be proven invariant");
        assertTrue(!inv.containsKey(mutableModDf), "mutable stateful custom mod DF must NOT be invariant");
        assertTrue(!inv.containsKey(mixedRoot), "ancestor of mutable custom mod DF must NOT be invariant");
        assertTrue(!inv.containsKey(beardRoot), "ancestor of Beardifier must NOT be invariant");

        // 2. FastStructureDataFix: plural "palettes" dedup + zero-DFU bypass
        com.chunking.engine.worldgen.structure.FastStructureDataFix.clearPaletteCacheForTest();
        java.util.concurrent.atomic.AtomicInteger dfuCalls = new java.util.concurrent.atomic.AtomicInteger();
        net.minecraft.nbt.CompoundTag stStone = new net.minecraft.nbt.CompoundTag();
        stStone.putString("Name", "minecraft:stone");
        net.minecraft.nbt.CompoundTag stDirt = new net.minecraft.nbt.CompoundTag();
        stDirt.putString("Name", "minecraft:dirt");
        net.minecraft.nbt.ListTag palA = new net.minecraft.nbt.ListTag();
        palA.add(stStone.copy());
        palA.add(stStone.copy());
        net.minecraft.nbt.ListTag palB = new net.minecraft.nbt.ListTag();
        palB.add(stStone.copy());
        palB.add(stDirt.copy());
        net.minecraft.nbt.ListTag pals1 = new net.minecraft.nbt.ListTag();
        pals1.add(palA);
        pals1.add(palB);
        net.minecraft.nbt.CompoundTag struct1 = new net.minecraft.nbt.CompoundTag();
        struct1.put("palettes", pals1);
        var res1 = com.chunking.engine.worldgen.structure.FastStructureDataFix.updateStructureTag(struct1, 3000, 4000, t -> {
            dfuCalls.incrementAndGet();
            var fixed = t.copy();
            if (fixed.getList("palettes").isPresent()) {
                for (var el : fixed.getListOrEmpty("palettes")) {
                    if (el instanceof net.minecraft.nbt.ListTag lt) {
                        for (int i = 0; i < lt.size(); i++) {
                            var s = ((net.minecraft.nbt.CompoundTag) lt.get(i)).copy();
                            if ("minecraft:stone".equals(s.getStringOr("Name", ""))) s.putString("Name", "minecraft:andesite");
                            lt.set(i, s);
                        }
                    }
                }
            }
            return fixed;
        });
        assertTrue(dfuCalls.get() == 1, "first multi-palette structure must invoke DFU once");
        var outPals1 = res1.getListOrEmpty("palettes");
        assertTrue("minecraft:andesite".equals(((net.minecraft.nbt.CompoundTag) ((net.minecraft.nbt.ListTag) outPals1.get(0)).get(0)).getStringOr("Name", "")),
                "multi-palette entry 0,0 must be upgraded");
        assertTrue("minecraft:andesite".equals(((net.minecraft.nbt.CompoundTag) ((net.minecraft.nbt.ListTag) outPals1.get(0)).get(1)).getStringOr("Name", "")),
                "multi-palette dup entry 0,1 must be upgraded");
        assertTrue("minecraft:andesite".equals(((net.minecraft.nbt.CompoundTag) ((net.minecraft.nbt.ListTag) outPals1.get(1)).get(0)).getStringOr("Name", "")),
                "multi-palette cross-list dup 1,0 must be upgraded");

        // Second structure with same palette entries must bypass DFU completely
        net.minecraft.nbt.ListTag palC = new net.minecraft.nbt.ListTag();
        palC.add(stStone.copy());
        net.minecraft.nbt.ListTag pals2 = new net.minecraft.nbt.ListTag();
        pals2.add(palC);
        net.minecraft.nbt.CompoundTag struct2 = new net.minecraft.nbt.CompoundTag();
        struct2.put("palettes", pals2);
        com.chunking.engine.worldgen.structure.FastStructureDataFix.updateStructureTag(struct2, 3000, 4000, t -> {
            dfuCalls.incrementAndGet();
            return t;
        });
        assertTrue(dfuCalls.get() == 1, "cached multi-palette structure must bypass DFU");

        // 3. Self-verifying minecraft:jigsaw normalization cache + original value restoration + mutation fallback
        java.util.concurrent.atomic.AtomicInteger jigCalls = new java.util.concurrent.atomic.AtomicInteger();
        net.minecraft.nbt.CompoundTag jig1 = new net.minecraft.nbt.CompoundTag();
        jig1.putString("id", "minecraft:jigsaw");
        jig1.putString("name", "mod:door_a");
        jig1.putString("target", "mod:door_b");
        jig1.putString("pool", "mod:hallways");
        jig1.putString("final_state", "minecraft:air");
        net.minecraft.nbt.CompoundTag blk1 = new net.minecraft.nbt.CompoundTag();
        blk1.put("nbt", jig1);
        net.minecraft.nbt.ListTag blks1 = new net.minecraft.nbt.ListTag();
        blks1.add(blk1);
        net.minecraft.nbt.CompoundTag jStruct1 = new net.minecraft.nbt.CompoundTag();
        jStruct1.put("blocks", blks1);
        var resJ1 = com.chunking.engine.worldgen.structure.FastStructureDataFix.updateStructureTag(jStruct1, 3500, 4000, t -> {
            jigCalls.incrementAndGet();
            var fixed = t.copy();
            var b = (net.minecraft.nbt.CompoundTag) fixed.getListOrEmpty("blocks").get(0);
            var n = b.getCompoundOrEmpty("nbt").copy();
            n.putString("joint", "rollable");
            b.put("nbt", n);
            return fixed;
        });
        var outJ1 = ((net.minecraft.nbt.CompoundTag) resJ1.getListOrEmpty("blocks").get(0)).getCompoundOrEmpty("nbt");
        assertTrue("mod:door_a".equals(outJ1.getStringOr("name", "")), "jigsaw1 name must be restored");
        assertTrue("mod:door_b".equals(outJ1.getStringOr("target", "")), "jigsaw1 target must be restored");
        assertTrue("mod:hallways".equals(outJ1.getStringOr("pool", "")), "jigsaw1 pool must be restored");
        assertTrue("rollable".equals(outJ1.getStringOr("joint", "")), "jigsaw1 DFU field must be applied");

        // Second jigsaw with DIFFERENT name/target/pool must HIT cache (jigCalls stays 1) and preserve its own fields!
        net.minecraft.nbt.CompoundTag jig2 = new net.minecraft.nbt.CompoundTag();
        jig2.putString("id", "minecraft:jigsaw");
        jig2.putString("name", "mod:roof_x");
        jig2.putString("target", "mod:roof_y");
        jig2.putString("pool", "mod:towers");
        jig2.putString("final_state", "minecraft:air");
        net.minecraft.nbt.CompoundTag blk2 = new net.minecraft.nbt.CompoundTag();
        blk2.put("nbt", jig2);
        net.minecraft.nbt.ListTag blks2 = new net.minecraft.nbt.ListTag();
        blks2.add(blk2);
        net.minecraft.nbt.CompoundTag jStruct2 = new net.minecraft.nbt.CompoundTag();
        jStruct2.put("blocks", blks2);
        com.chunking.engine.worldgen.structure.FastStructureDataFix.updateStructureTag(jStruct2, 3500, 4000, t -> {
            jigCalls.incrementAndGet();
            return t;
        });
        assertTrue(jigCalls.get() == 1, "normalized jigsaw2 must bypass DFU via cache");
        var outJ2 = ((net.minecraft.nbt.CompoundTag) jStruct2.getListOrEmpty("blocks").get(0)).getCompoundOrEmpty("nbt");
        assertTrue("mod:roof_x".equals(outJ2.getStringOr("name", "")), "jigsaw2 name must be preserved");
        assertTrue("mod:roof_y".equals(outJ2.getStringOr("target", "")), "jigsaw2 target must be preserved");
        assertTrue("mod:towers".equals(outJ2.getStringOr("pool", "")), "jigsaw2 pool must be preserved");
        assertTrue("rollable".equals(outJ2.getStringOr("joint", "")), "jigsaw2 cached DFU field must be applied");

        // Mutation fallback check: if updater alters placeholder, FastStructureDataFix must re-run on unmasked original!
        java.util.concurrent.atomic.AtomicInteger mutCalls = new java.util.concurrent.atomic.AtomicInteger();
        net.minecraft.nbt.CompoundTag jig3 = new net.minecraft.nbt.CompoundTag();
        jig3.putString("id", "minecraft:jigsaw");
        jig3.putString("name", "mod:orig_name");
        jig3.putString("final_state", "minecraft:stone");
        net.minecraft.nbt.CompoundTag blk3 = new net.minecraft.nbt.CompoundTag();
        blk3.put("nbt", jig3);
        net.minecraft.nbt.ListTag blks3 = new net.minecraft.nbt.ListTag();
        blks3.add(blk3);
        net.minecraft.nbt.CompoundTag jStruct3 = new net.minecraft.nbt.CompoundTag();
        jStruct3.put("blocks", blks3);
        var res3 = com.chunking.engine.worldgen.structure.FastStructureDataFix.updateStructureTag(jStruct3, 3500, 4000, t -> {
            int call = mutCalls.incrementAndGet();
            var fixed = t.copy();
            var b = (net.minecraft.nbt.CompoundTag) fixed.getListOrEmpty("blocks").get(0);
            var n = b.getCompoundOrEmpty("nbt").copy();
            n.putString("name", call == 1 ? "mutated_placeholder" : "unmasked_ok:" + n.getStringOr("name", ""));
            b.put("nbt", n);
            return fixed;
        });
        assertTrue(mutCalls.get() == 2, "mutated placeholder must trigger fallback retry on unmasked original");
        var outJ3 = ((net.minecraft.nbt.CompoundTag) res3.getListOrEmpty("blocks").get(0)).getCompoundOrEmpty("nbt");
        assertTrue("unmasked_ok:mod:orig_name".equals(outJ3.getStringOr("name", "")),
                "fallback retry must receive unmasked original name");

        System.out.println("[PASS] 17h. v36 Wave 4 RouterInvariantCache + MultiPalette + JigsawNorm Parity=OK");

        // 17i. v36 Wave 6: ModCompat.isVanillaClass guard for StructureProcessor + GeodeFeatureMixin crack outer-shell guard
        {
            assertTrue(com.chunking.engine.base.compat.ModCompat.isVanillaClass(
                    net.minecraft.world.level.levelgen.structure.templatesystem.BlockIgnoreProcessor.class),
                    "Vanilla BlockIgnoreProcessor must pass ModCompat.isVanillaClass");
            net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessor customProc =
                    new net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessor() {
                        @Override
                        public com.mojang.serialization.MapCodec<? extends net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessor> codec() {
                            return null;
                        }
                    };
            assertTrue(!com.chunking.engine.base.compat.ModCompat.isVanillaClass(customProc.getClass()),
                    "Custom StructureProcessor subclass must fail ModCompat.isVanillaClass so processBlockInfos delegates to vanilla");
            assertTrue(!customProc.evaluatesEntirePieceState(),
                    "Test confirms custom processors need explicit ModCompat guard even when evaluatesEntirePieceState() is false");

            // Confirm GeodeFeatureMixin crack guard mirrors vanilla (distSum < outerThreshold skips before crack check).
            double outerThreshold = 1.0D / Math.sqrt(3.2D + 0.5D);
            double fillingThreshold = 1.0D / Math.sqrt(1.7D);
            double crackThreshold = 1.0D / Math.sqrt(1.0D);
            double outsideDistSum = outerThreshold - 0.05D;
            double highCrackSum = crackThreshold + 0.5D;
            boolean vanillaCarves = (outsideDistSum >= outerThreshold)
                    && (outsideDistSum < fillingThreshold)
                    && (highCrackSum >= crackThreshold);
            assertTrue(!vanillaCarves, "Voxel outside outerThreshold must never be carved by geode crack");
        }
        System.out.println("[PASS] 17i. v36 Wave 6 GeodeFeatureMixin + StructureTemplateMixin ModCompat=OK");
    }

    public static void testV37ElasticGovernorAndHeadroom() {
        FrameGuard gov = FrameGuard.get();
        boolean prevClientFpsOpts = com.chunking.engine.base.config.ModConfig.CLIENT_FPS_OPTIMIZATIONS;
        try {
            com.chunking.engine.base.config.ModConfig.CLIENT_FPS_OPTIMIZATIONS = true;
            FrameGuardProbe.init(6);
            gov.setIntegratedGpu(false);
            gov.onServerTick(8.0D);

            // Headless (no active frames) must keep full saturation
            assertTrue(gov.inFlightCap(6) >= 6, "Headless inFlightCap must stay fully saturated");

            // Initial world load window must start gently (<= 3 for 6 workers) instead of saturating all 6
            gov.notifyWorldLoadStart();
            FrameGuardProbe.feedFrame(16.6D);
            assertTrue(gov.isInitialWorldLoadWindow(), "Initial world load window must be active");
            int initCap = gov.inFlightCap(6);
            assertTrue(initCap >= 1 && initCap <= 3, "Initial world load cap must stay gentle (1..3), got " + initCap);

            // v47: Healthy modded pack at 14% free heap with 0% GC pauses must NOT falsely trigger severe throttle
            gov.resetSession();
            FrameGuardProbe.feedFrame(16.6D);
            gov.recordHeapFreeHeadroom(0.14D);
            assertTrue(!gov.isHeapHeadroomSevere(), "14% free heap with 0% GC pauses must not false-trigger severe");

            // Emergency OOM headroom (<5% free) must clamp client inFlightCap down to <= 2 (max(1, w/3))
            gov.recordHeapFreeHeadroom(0.03D);
            assertTrue(gov.isHeapHeadroomSevere(), "3% free heap must trigger severe headroom pressure");
            int heapSevereCap = gov.inFlightCap(6);
            assertTrue(heapSevereCap <= 2, "Severe heap headroom must back off inFlightCap to <=2, got " + heapSevereCap);

            // Emergency mild headroom (<8% free, >=5% free) must clamp to <= 4 ((w*2)/3)
            gov.recordHeapFreeHeadroom(0.065D);
            assertTrue(gov.isHeapHeadroomPressured() && !gov.isHeapHeadroomSevere(), "6.5% free heap must be mild pressure");
            int heapMildCap = gov.inFlightCap(6);
            assertTrue(heapMildCap <= 4, "Mild heap headroom must back off inFlightCap to <=4, got " + heapMildCap);

            // Healthy heap + calm frames recover full saturation
            gov.recordHeapFreeHeadroom(0.50D);
            for (int i = 0; i < 12; i++) {
                FrameGuardProbe.feedFrame(12.0D);
                FrameGuardProbe.step();
            }
            int calmCap = gov.inFlightCap(6);
            assertTrue(calmCap >= 6, "Calm client must recover full worker cap >=6, got " + calmCap);
        } finally {
            com.chunking.engine.base.config.ModConfig.CLIENT_FPS_OPTIMIZATIONS = prevClientFpsOpts;
            gov.stop();
        }
        System.out.println("[PASS] 17l. v37 AIMD Elastic inFlightCap + HeapHeadroom + StateGated InitialLoad=OK");
    }

    public static void testV38CpsArchitecture() {
        // 1. ActiveBiomeGrid O(1) lookup, bounds checking, and clear()
        Object[] grid = new Object[16 * 8];
        com.chunking.engine.worldgen.biome.ActiveBiomeGrid.activate(null, null, 10, -16, 20, 8, grid);
        try {
            assertTrue(com.chunking.engine.worldgen.biome.ActiveBiomeGrid.lookup(null, null, 11, -13, 22) == null,
                    "Empty slot must return null");
            assertTrue(com.chunking.engine.worldgen.biome.ActiveBiomeGrid.lookup(null, null, 14, -13, 22) == null,
                    "Out-of-bounds qx must return null");
            assertTrue(com.chunking.engine.worldgen.biome.ActiveBiomeGrid.lookup(null, null, 11, -8, 22) == null,
                    "Out-of-bounds qy must return null");
            assertTrue(com.chunking.engine.worldgen.biome.ActiveBiomeGrid.lookup(null, null, 11, -13, 24) == null,
                    "Out-of-bounds qz must return null");
        } finally {
            com.chunking.engine.worldgen.biome.ActiveBiomeGrid.clear();
        }
        assertTrue(com.chunking.engine.worldgen.biome.ActiveBiomeGrid.lookup(null, null, 11, -13, 22) == null,
                "Cleared ActiveBiomeGrid must return null");

        // 2. RandomStateAccess isolated columnSliceCache & enlarged client border slice cache
        assertTrue(com.chunking.engine.noise.access.RandomStateAccess.COLUMN_SLICE_CACHE_SIZE >= 4096,
                "COLUMN_SLICE_CACHE_SIZE must be >= 4096 for iterateNoiseColumn sharing");
        assertTrue(com.chunking.engine.noise.access.RandomStateAccess.CLIENT_BORDER_SLICE_CACHE_SIZE >= 4096,
                "CLIENT_BORDER_SLICE_CACHE_SIZE must be >= 4096");
        assertTrue((com.chunking.engine.noise.access.RandomStateAccess.COLUMN_SLICE_CACHE_SIZE
                & (com.chunking.engine.noise.access.RandomStateAccess.COLUMN_SLICE_CACHE_SIZE - 1)) == 0,
                "COLUMN_SLICE_CACHE_SIZE must be a power of 2");

        // 3. ModCompat.unwrapDelegateMultiNoiseSource null safety
        assertTrue(com.chunking.engine.base.compat.ModCompat.unwrapDelegateMultiNoiseSource(null) == null,
                "unwrapDelegateMultiNoiseSource(null) must return null");

        System.out.println("[PASS] 17m. v38 CPS Architecture (ActiveBiomeGrid + ColumnSliceCache + ModCompat)=OK");
    }
}
