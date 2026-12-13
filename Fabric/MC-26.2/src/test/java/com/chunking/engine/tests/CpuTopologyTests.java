package com.chunking.engine.tests;

import com.chunking.engine.base.core.CpuTopology;
import com.chunking.engine.base.core.ThreadHints;

import static com.chunking.engine.tests.TestAssertions.assertTrue;

/**
 * Verifies hybrid CPU topology detection and safe no-op/affinity hints (suite 22).
 */
public final class CpuTopologyTests {
    private CpuTopologyTests() {}

    public static void runAll() {
        CpuTopology topology = CpuTopology.get();
        assertTrue(topology != null, "CpuTopology.get() must not return null");

        int pCores = topology.pCoreCount();
        int eCores = topology.eCoreCount();
        int logical = topology.logicalCount();

        assertTrue(pCores >= 1, "CpuTopology pCoreCount must be >= 1, got " + pCores);
        assertTrue(topology.pCoreLogicalCount() >= pCores,
                "CpuTopology pCoreLogicalCount (" + topology.pCoreLogicalCount() + ") must be >= pCoreCount (" + pCores + ")");
        assertTrue(topology.pCoreAllIds().length == topology.pCoreLogicalCount(),
                "CpuTopology pCoreAllIds().length (" + topology.pCoreAllIds().length + ") must equal pCoreLogicalCount (" + topology.pCoreLogicalCount() + ")");
        assertTrue(logical >= pCores, "CpuTopology logicalCount (" + logical + ") must be >= pCoreCount (" + pCores + ")");
        assertTrue(topology.tierForWorkerSlot(0) == CpuTopology.CoreTier.P_CORE,
                "slot 0 must map to P_CORE");
        assertTrue(topology.tierForWorkerSlot(pCores - 1) == CpuTopology.CoreTier.P_CORE,
                "slot pCoreCount-1 must map to P_CORE");

        if (eCores > 0) {
            assertTrue(topology.tierForWorkerSlot(pCores) == CpuTopology.CoreTier.E_CORE,
                    "slot pCoreCount must map to E_CORE on hybrid CPU");
            assertTrue(topology.tierForWorkerSlot(pCores + eCores) == CpuTopology.CoreTier.SMT_OVERFLOW,
                    "slot pCoreCount+eCoreCount must map to SMT_OVERFLOW on hybrid CPU");
        } else {
            assertTrue(topology.tierForWorkerSlot(pCores) == CpuTopology.CoreTier.SMT_OVERFLOW,
                    "slot pCoreCount must map to SMT_OVERFLOW on homogeneous CPU");
        }

        // Verify affinity hint entry points execute safely without throwing.
        ThreadHints.applyWorkerCoreAffinity(0, 8);
        ThreadHints.preferPCoreCurrentThread();
        ThreadHints.preferBackgroundECoreCurrentThread();

        System.out.println("[PASS] 22. CPU Topology & Core Affinity: " + topology.summary()
                + " (available=" + topology.isAvailable()
                + ", hybrid=" + topology.isHybrid()
                + ", p=" + pCores + ", e=" + eCores + ", logical=" + logical + ")=OK");
    }
}
