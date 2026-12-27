package com.chunking.engine;

import com.chunking.engine.tests.ClientAndConfigTests;
import com.chunking.engine.tests.CompatAndSafetyTests;
import com.chunking.engine.tests.CpuTopologyTests;
import com.chunking.engine.tests.IoTests;
import com.chunking.engine.tests.ScalingConcurrencyTests;
import com.chunking.engine.tests.SchedulerTests;
import com.chunking.engine.tests.SimdNoiseTests;
import com.chunking.engine.tests.WorldgenParityTests;
import com.chunking.engine.noise.NoiseMath;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;

/**
 * Thin orchestrator for the Chunking headless verification and scaling concurrency suites.
 * Invoked by {@code gradle chunkingRegressionTest}.
 */
public final class EngineTests {
    private EngineTests() {}

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        System.out.println("=================================================================");
        System.out.println("CHUNKING 1.0.0 VERIFICATION SUITE (Java 25 + SIMD)");
        System.out.println("SIMD Lanes: " + NoiseMath.LANES + " (scalar/C2-vectorized)");
        System.out.println("=================================================================");

        SimdNoiseTests.testSimdNoiseParityAndThroughput();
        SchedulerTests.testSpatialFeatureLockConcurrency();
        SchedulerTests.testHighSpeedVelocityConeAndGapBridge();
        SchedulerTests.testTickBudgetAndZeroJitterGuards();
        IoTests.testFastSectionNbtEncoderParity();
        WorldgenParityTests.testFlatRTreeSurfaceRulesAndEnduranceHelpers();
        WorldgenParityTests.testTurboWorldgenHelpersParity();
        IoTests.testRegionIoAndSectionDecodeParity();
        IoTests.testSavedTickNbtAndBitPackHelpers();
        CompatAndSafetyTests.testAllDimensionCompatibilityHelpers();
        CompatAndSafetyTests.testWorldgenModCompatibility();
        CompatAndSafetyTests.testThreadingAndSafetyHardening();
        WorldgenParityTests.testOreVeinAndBaseHeightParityGuards();
        ClientAndConfigTests.testRenderDistanceAndFogUnlock();
        SchedulerTests.testLightingEngineAndMultiDimTrackerOptimizations();
        SchedulerTests.testHighCoreServerScaling();
        CompatAndSafetyTests.testBugFixesAndCompatGuards();
        CompatAndSafetyTests.homogenousDataLayerSnapshotPreservesImmutability();
        CompatAndSafetyTests.soaringIslandSkyLightParity();
        CompatAndSafetyTests.wave9ClientSmoothnessAndLightDeadline();
        CompatAndSafetyTests.wave11SplineInterningAndJitGeneralFallback();
        CompatAndSafetyTests.v36Wave2SplitColumnParity();
        CompatAndSafetyTests.v36Wave3BoundFlatSplineAndBlueprintParity();
        CompatAndSafetyTests.v36Wave4SurfaceRouterAndStructureTests();
        CompatAndSafetyTests.testV37ElasticGovernorAndHeadroom();
        CompatAndSafetyTests.testV38CpsArchitecture();
        WorldgenParityTests.testModdedWorldgenAndSpatialStructures();
        ClientAndConfigTests.testCarversAndConfigReload();
        ClientAndConfigTests.testBaseHeightCacheAndModIcon();
        ScalingConcurrencyTests.runAll();
        CpuTopologyTests.runAll();
        com.chunking.engine.tests.V51AuditRegressionTests.runAll();
        com.chunking.engine.tests.V51PrimeRegressionTests.runAll();

        System.out.println("ALL 21 CHUNKING VERIFICATION SUITES + 16T SCALING CONCURRENCY + CPU TOPOLOGY PASSED SUCCESSFULLY.");
    }
}
