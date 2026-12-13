package com.chunking.engine.base.core;

import com.chunking.engine.base.config.ModConfig;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.Locale;

// Best-effort OS scheduling hints (EcoQoS/P-core/E-core/CPU-set affinity) via Panama FFM.
public final class ThreadHints {
    private static final int THREAD_POWER_THROTTLING = 3;
    private static final int THREAD_POWER_THROTTLING_CURRENT_VERSION = 1;
    private static final int THREAD_POWER_THROTTLING_EXECUTION_SPEED = 0x1;
    private static final int THREAD_PRIORITY_LOWEST = -2;
    private static final int THREAD_PRIORITY_BELOW_NORMAL = -1;

    private static final int QOS_CLASS_USER_INITIATED = 0x19;
    private static final int QOS_CLASS_DEFAULT = 0x15;
    private static final int QOS_CLASS_UTILITY = 0x11;

    private static final String MODE_P_THEN_ANY = "p_then_any";
    private static final String MODE_P_ALL = "p_all";
    private static final String MODE_HINT_ONLY = "hint_only";

    private static final String CLIENT_MODE_ECO_QOS = "eco_qos";
    private static final String CLIENT_MODE_HYBRID_RESERVE = "hybrid_reserve";
    private static final String CLIENT_MODE_E_CORES = "e_cores";
    private static final String CLIENT_MODE_UNPINNED = "unpinned";

    private static final String P_CORE_MODE = resolvePCoreMode();
    private static final String CLIENT_WORKER_AFFINITY = resolveClientWorkerAffinity();

    private static final MethodHandle GET_CURRENT_THREAD;
    private static final MethodHandle SET_THREAD_INFORMATION;
    private static final MethodHandle SET_THREAD_PRIORITY;
    private static final MethodHandle SET_THREAD_SELECTED_CPU_SETS;
    private static final boolean WINDOWS_FFM_AVAILABLE;
    private static final boolean WINDOWS_PRIORITY_AVAILABLE;
    private static final boolean WINDOWS_CPU_SETS_AVAILABLE;

    private static final MethodHandle SCHED_SETAFFINITY;
    private static final boolean LINUX_AFFINITY_AVAILABLE;

    private static final MethodHandle PTHREAD_SET_QOS_CLASS_SELF_NP;
    private static final boolean MACOS_QOS_AVAILABLE;

    static {
        MethodHandle getCur = null;
        MethodHandle setInfo = null;
        MethodHandle setPrio = null;
        MethodHandle setCpuSets = null;
        boolean winOk = false;
        boolean winPrioOk = false;
        boolean winCpuSetsOk = false;

        MethodHandle schedSetAff = null;
        boolean linuxOk = false;

        MethodHandle pthreadSetQos = null;
        boolean macOk = false;

        try {
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            Linker linker = Linker.nativeLinker();
            if (os.startsWith("windows")) {
                SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
                MemorySegment symGet = kernel32.find("GetCurrentThread").orElse(null);
                MemorySegment symSet = kernel32.find("SetThreadInformation").orElse(null);
                MemorySegment symPrio = kernel32.find("SetThreadPriority").orElse(null);
                MemorySegment symCpuSets = kernel32.find("SetThreadSelectedCpuSets").orElse(null);
                if (symGet != null && symSet != null) {
                    getCur = linker.downcallHandle(symGet, FunctionDescriptor.of(ValueLayout.ADDRESS));
                    setInfo = linker.downcallHandle(
                            symSet,
                            FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_INT
                            )
                    );
                    winOk = true;
                }
                if (getCur != null && symPrio != null) {
                    setPrio = linker.downcallHandle(
                            symPrio,
                            FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_INT
                            )
                    );
                    winPrioOk = true;
                }
                if (getCur != null && symCpuSets != null) {
                    setCpuSets = linker.downcallHandle(
                            symCpuSets,
                            FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_INT
                            )
                    );
                    winCpuSetsOk = true;
                }
            } else if (os.startsWith("linux")) {
                SymbolLookup lookup = linker.defaultLookup();
                MemorySegment symAff = lookup.find("sched_setaffinity").orElse(null);
                if (symAff == null) {
                    SymbolLookup libc = SymbolLookup.libraryLookup("libc.so.6", Arena.global());
                    symAff = libc.find("sched_setaffinity").orElse(null);
                }
                if (symAff != null) {
                    schedSetAff = linker.downcallHandle(
                            symAff,
                            FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_LONG,
                                    ValueLayout.ADDRESS
                            )
                    );
                    linuxOk = true;
                }
            } else if (os.contains("mac") || os.contains("darwin")) {
                SymbolLookup lookup = linker.defaultLookup();
                MemorySegment symQos = lookup.find("pthread_set_qos_class_self_np").orElse(null);
                if (symQos == null) {
                    SymbolLookup libSystem = SymbolLookup.libraryLookup("libSystem.B.dylib", Arena.global());
                    symQos = libSystem.find("pthread_set_qos_class_self_np").orElse(null);
                }
                if (symQos != null) {
                    pthreadSetQos = linker.downcallHandle(
                            symQos,
                            FunctionDescriptor.of(
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT,
                                    ValueLayout.JAVA_INT
                            )
                    );
                    macOk = true;
                }
            }
        } catch (Throwable ignored) {
        }

        GET_CURRENT_THREAD = getCur;
        SET_THREAD_INFORMATION = setInfo;
        SET_THREAD_PRIORITY = setPrio;
        SET_THREAD_SELECTED_CPU_SETS = setCpuSets;
        WINDOWS_FFM_AVAILABLE = winOk;
        WINDOWS_PRIORITY_AVAILABLE = winPrioOk;
        WINDOWS_CPU_SETS_AVAILABLE = winCpuSetsOk;

        SCHED_SETAFFINITY = schedSetAff;
        LINUX_AFFINITY_AVAILABLE = linuxOk;

        PTHREAD_SET_QOS_CLASS_SELF_NP = pthreadSetQos;
        MACOS_QOS_AVAILABLE = macOk;
    }

    private ThreadHints() {}

    // Disables OS power-throttling / EcoQoS on the calling thread; safe no-op if unsupported.
    public static void preferHighPerformanceCurrentThread() {
        setPowerThrottlingState(0);
    }

    // Enables Windows 11 EcoQoS (THREAD_POWER_THROTTLING_EXECUTION_SPEED = 1) and lowers Java thread
    // priority to NORM_PRIORITY - 1 so client background worldgen workers steer onto E-cores on hybrid
    // CPUs; safe no-op for OS hint if unsupported.
    public static void enableEcoQosCurrentThread() {
        try {
            Thread.currentThread().setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
        } catch (Throwable ignored) {
        }
        setPowerThrottlingState(THREAD_POWER_THROTTLING_EXECUTION_SPEED);
    }

    // Configures safepoint-safe client background scheduling: Java priority NORM_PRIORITY - 1 (4) and
    // Windows THREAD_PRIORITY_BELOW_NORMAL (-1) with zero hard CPU-set pinning and without Windows 11
    // EcoQoS throttling (which starves runnable JVM threads during safepoints and causes 20-90 ms
    // Time-To-Safepoint priority inversion on the Render and Server threads).
    public static void enableClientBackgroundEcoQos() {
        try {
            Thread.currentThread().setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
        } catch (Throwable ignored) {
        }
        if (WINDOWS_PRIORITY_AVAILABLE) {
            setWindowsThreadPriority(THREAD_PRIORITY_BELOW_NORMAL);
        }
        if (MACOS_QOS_AVAILABLE) {
            setMacOsQos(QOS_CLASS_UTILITY);
        }
    }

    private static String resolvePCoreMode() {
        String raw = System.getProperty("chunking.p_core_mode", MODE_P_THEN_ANY);
        if (raw == null) {
            return MODE_P_THEN_ANY;
        }
        String mode = raw.trim().toLowerCase(Locale.ROOT);
        if (MODE_P_ALL.equals(mode) || MODE_HINT_ONLY.equals(mode)) {
            return mode;
        }
        return MODE_P_THEN_ANY;
    }

    private static String resolveClientWorkerAffinity() {
        String raw = System.getProperty("chunking.client_worker_affinity", CLIENT_MODE_ECO_QOS);
        if (raw == null) {
            return CLIENT_MODE_ECO_QOS;
        }
        String mode = raw.trim().toLowerCase(Locale.ROOT);
        if (CLIENT_MODE_HYBRID_RESERVE.equals(mode)
                || CLIENT_MODE_E_CORES.equals(mode)
                || CLIENT_MODE_UNPINNED.equals(mode)
                || MODE_P_THEN_ANY.equals(mode)) {
            return mode;
        }
        return CLIENT_MODE_ECO_QOS;
    }

    // Applies tier-based CPU core affinity for a worker pool slot using CpuTopology. Modes via
    // -Dchunking.p_core_mode: p_then_any (default): slots 0..pCoreCount-1 select pCoreAllIds (all P-core
    // logical CPUs including HT siblings); overflow clears CPU-set restriction. p_all: slots
    // 0..pCoreLogicalCount-1 select pCoreAllIds; overflow clears CPU-set restriction. hint_only: EcoQoS
    // off only, no CPU-set pinning. On live clients, -Dchunking.client_worker_affinity supports: eco_qos
    // (default), hybrid_reserve, e_cores, unpinned, and p_then_any. Safe no-op (falls back to
    // preferHighPerformanceCurrentThread()) when disabled or unavailable.
    public static void applyWorkerCoreAffinity(int workerSlotIndex, int totalWorkers) {
        if (ModConfig.isClientEnvironment() && CLIENT_MODE_ECO_QOS.equals(CLIENT_WORKER_AFFINITY)) {
            enableClientBackgroundEcoQos();
            return;
        }
        preferHighPerformanceCurrentThread();
        CpuTopology topology = CpuTopology.get();
        if (!ModConfig.PREFER_P_CORES || !topology.isAvailable() || MODE_HINT_ONLY.equals(P_CORE_MODE)) {
            return;
        }
        if (ModConfig.isClientEnvironment() && topology.isHybrid() && topology.eCoreCount() > 0) {
            if (CLIENT_MODE_E_CORES.equals(CLIENT_WORKER_AFFINITY)) {
                selectCpuIds(topology.eCoreIds(), QOS_CLASS_UTILITY);
                return;
            }
            if (CLIENT_MODE_UNPINNED.equals(CLIENT_WORKER_AFFINITY)) {
                clearCpuSelection(topology.allIds());
                return;
            }
            if (CLIENT_MODE_HYBRID_RESERVE.equals(CLIENT_WORKER_AFFINITY)) {
                int reserve = Math.min(4, Math.max(2, topology.pCoreCount() / 2));
                int clientPSlots = Math.max(1, topology.pCoreCount() - reserve);
                if (workerSlotIndex >= 0 && workerSlotIndex < clientPSlots) {
                    selectCpuIds(topology.pCoreAllIds(), QOS_CLASS_USER_INITIATED);
                } else {
                    selectCpuIds(topology.eCoreIds(), QOS_CLASS_UTILITY);
                }
                return;
            }
        }
        int pSlotLimit = MODE_P_ALL.equals(P_CORE_MODE) ? topology.pCoreLogicalCount() : topology.pCoreCount();
        if (workerSlotIndex >= 0 && workerSlotIndex < pSlotLimit) {
            selectCpuIds(topology.pCoreAllIds(), QOS_CLASS_USER_INITIATED);
        } else {
            clearCpuSelection(topology.allIds());
        }
    }

    // Disables EcoQoS and steers the calling thread onto P-core logical CPUs when hybrid topology is
    // available (on live clients in eco_qos mode, disables EcoQoS without hard CPU-set pinning).
    public static void preferPCoreCurrentThread() {
        preferHighPerformanceCurrentThread();
        if (ModConfig.isClientEnvironment() && CLIENT_MODE_ECO_QOS.equals(CLIENT_WORKER_AFFINITY)) {
            return;
        }
        CpuTopology topology = CpuTopology.get();
        if (ModConfig.PREFER_P_CORES && topology.isHybrid() && !MODE_HINT_ONLY.equals(P_CORE_MODE)) {
            selectCpuIds(topology.pCoreAllIds(), QOS_CLASS_USER_INITIATED);
        }
    }

    // Steers background work (e.g. compression/Deflate) onto spare E-cores without EcoQoS throttling.
    // No-op in hint_only mode for clean A/B comparison.
    public static void preferBackgroundECoreCurrentThread() {
        if (MODE_HINT_ONLY.equals(P_CORE_MODE)) {
            return;
        }
        CpuTopology topology = CpuTopology.get();
        if (ModConfig.PREFER_P_CORES && topology.eCoreCount() > 0) {
            selectCpuIds(topology.eCoreIds(), QOS_CLASS_UTILITY);
        }
    }

    private static void selectCpuIds(int[] ids, int macQosClass) {
        if (WINDOWS_CPU_SETS_AVAILABLE) {
            if (ids != null && ids.length > 0) {
                setWindowsSelectedCpuSets(ids);
            }
            return;
        }
        if (LINUX_AFFINITY_AVAILABLE) {
            if (ids != null && ids.length > 0) {
                setLinuxAffinity(ids);
            }
            return;
        }
        if (MACOS_QOS_AVAILABLE) {
            setMacOsQos(macQosClass);
        }
    }

    private static void clearCpuSelection(int[] allIds) {
        if (WINDOWS_CPU_SETS_AVAILABLE) {
            try {
                MemorySegment hThread = (MemorySegment) GET_CURRENT_THREAD.invokeExact();
                int ignored = (int) SET_THREAD_SELECTED_CPU_SETS.invokeExact(
                        hThread,
                        MemorySegment.NULL,
                        0
                );
            } catch (Throwable ignored) {
            }
            return;
        }
        if (LINUX_AFFINITY_AVAILABLE) {
            if (allIds != null && allIds.length > 0) {
                setLinuxAffinity(allIds);
            }
            return;
        }
        if (MACOS_QOS_AVAILABLE) {
            setMacOsQos(QOS_CLASS_DEFAULT);
        }
    }

    private static void setWindowsSelectedCpuSets(int[] cpuSetIds) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment hThread = (MemorySegment) GET_CURRENT_THREAD.invokeExact();
            MemorySegment idsSeg = arena.allocate(ValueLayout.JAVA_INT, cpuSetIds.length);
            for (int i = 0; i < cpuSetIds.length; i++) {
                idsSeg.setAtIndex(ValueLayout.JAVA_INT, i, cpuSetIds[i]);
            }
            int ignored = (int) SET_THREAD_SELECTED_CPU_SETS.invokeExact(
                    hThread,
                    idsSeg,
                    cpuSetIds.length
            );
        } catch (Throwable ignored) {
        }
    }

    private static void setLinuxAffinity(int[] cpuIndices) {
        try (Arena arena = Arena.ofConfined()) {
            int maxCpu = 0;
            for (int cpu : cpuIndices) {
                if (cpu > maxCpu) {
                    maxCpu = cpu;
                }
            }
            int numLongs = Math.max(16, (maxCpu / 64) + 1); // cpu_set_t is >= 128 bytes (16 longs)
            long sizeBytes = (long) numLongs * 8L;
            MemorySegment mask = arena.allocate(sizeBytes, 8L);
            for (int i = 0; i < numLongs; i++) {
                mask.setAtIndex(ValueLayout.JAVA_LONG, i, 0L);
            }
            for (int cpu : cpuIndices) {
                if (cpu >= 0) {
                    int idx = cpu / 64;
                    long bit = 1L << (cpu % 64);
                    long cur = mask.getAtIndex(ValueLayout.JAVA_LONG, idx);
                    mask.setAtIndex(ValueLayout.JAVA_LONG, idx, cur | bit);
                }
            }
            int ignored = (int) SCHED_SETAFFINITY.invokeExact(0, sizeBytes, mask);
        } catch (Throwable ignored) {
        }
    }

    private static void setMacOsQos(int qosClass) {
        try {
            int ignored = (int) PTHREAD_SET_QOS_CLASS_SELF_NP.invokeExact(qosClass, 0);
        } catch (Throwable ignored) {
        }
    }

    private static void setWindowsThreadPriority(int priority) {
        if (!WINDOWS_PRIORITY_AVAILABLE) {
            return;
        }
        try {
            MemorySegment hThread = (MemorySegment) GET_CURRENT_THREAD.invokeExact();
            int ignored = (int) SET_THREAD_PRIORITY.invokeExact(hThread, priority);
        } catch (Throwable ignored) {
        }
    }

    private static void setPowerThrottlingState(int stateMask) {
        if (!WINDOWS_FFM_AVAILABLE) {
            return;
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment hThread = (MemorySegment) GET_CURRENT_THREAD.invokeExact();
            // THREAD_POWER_THROTTLING_STATE { ULONG Version; ULONG ControlMask; ULONG StateMask; } (12 bytes)
            MemorySegment state = arena.allocate(12L, 4L);
            state.set(ValueLayout.JAVA_INT, 0L, THREAD_POWER_THROTTLING_CURRENT_VERSION);
            state.set(ValueLayout.JAVA_INT, 4L, THREAD_POWER_THROTTLING_EXECUTION_SPEED);
            state.set(ValueLayout.JAVA_INT, 8L, stateMask);
            int ignored = (int) SET_THREAD_INFORMATION.invokeExact(
                    hThread,
                    THREAD_POWER_THROTTLING,
                    state,
                    12
            );
        } catch (Throwable ignored) {
        }
    }
}
