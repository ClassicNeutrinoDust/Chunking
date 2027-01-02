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

// OS thread priority and CPU-set hints via FFM
public final class ThreadHints {
    private static final int THREAD_POWER_THROTTLING = 3;
    private static final int THREAD_POWER_THROTTLING_CURRENT_VERSION = 1;
    private static final int THREAD_POWER_THROTTLING_EXECUTION_SPEED = 0x1;
    private static final int THREAD_PRIORITY_LOWEST = -2;
    private static final int THREAD_PRIORITY_BELOW_NORMAL = -1;
    private static final int THREAD_PRIORITY_NORMAL = 0;
    private static final int THREAD_PRIORITY_ABOVE_NORMAL = 1;
    private static final String CLIENT_WORKER_PRIORITY_MODE =
            System.getProperty("chunking.client_worker_priority", "below_normal").trim().toLowerCase(Locale.ROOT);
    private static final int CLIENT_WINDOWS_PRIORITY = resolveClientWindowsPriority();
    private static final int CLIENT_JAVA_PRIORITY = resolveClientJavaPriority();

    private static int resolveClientWindowsPriority() {
        if ("normal".equals(CLIENT_WORKER_PRIORITY_MODE)) {
            return THREAD_PRIORITY_NORMAL;
        }
        if ("lowest".equals(CLIENT_WORKER_PRIORITY_MODE)) {
            return THREAD_PRIORITY_LOWEST;
        }
        return THREAD_PRIORITY_BELOW_NORMAL;
    }

    private static int resolveClientJavaPriority() {
        if ("normal".equals(CLIENT_WORKER_PRIORITY_MODE)) {
            return Thread.NORM_PRIORITY;
        }
        if ("lowest".equals(CLIENT_WORKER_PRIORITY_MODE)) {
            return Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 3);
        }
        return Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1);
    }

    public static int clientWorkerJavaPriority() {
        return CLIENT_JAVA_PRIORITY;
    }

    private static final int QOS_CLASS_USER_INITIATED = 0x19;
    private static final int QOS_CLASS_DEFAULT = 0x15;
    private static final int QOS_CLASS_UTILITY = 0x11;

    private static final String MODE_P_THEN_ANY = "p_then_any";
    private static final String MODE_P_THEN_E = "p_then_e";
    private static final String MODE_P_ALL = "p_all";
    private static final String MODE_HINT_ONLY = "hint_only";

    private static final String CLIENT_MODE_HYBRID_SPLIT = "hybrid_split";
    private static final String CLIENT_MODE_HYBRID_ECORE = "hybrid_ecore";
    private static final String CLIENT_MODE_ECO_QOS = "eco_qos";
    private static final String CLIENT_MODE_HYBRID_RESERVE = "hybrid_reserve";
    private static final String CLIENT_MODE_E_CORES = "e_cores";
    private static final String CLIENT_MODE_UNPINNED = "unpinned";
    private static final int CLIENT_P_WORKERS_OVERRIDE = Integer.getInteger("chunking.client_p_workers", -1);
    private static final boolean CLIENT_PIN_MAIN = Boolean.parseBoolean(System.getProperty("chunking.client_pin_main", "false"));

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

    public static void preferHighPerformanceCurrentThread() {
        setPowerThrottlingState(0);
    }

    public static void boostClientRenderThread() {
        preferHighPerformanceCurrentThread();
        try {
            Thread cur = Thread.currentThread();
            int targetPrio = Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 1);
            if (cur.getPriority() != targetPrio) {
                cur.setPriority(targetPrio);
            }
        } catch (Throwable ignored) {
        }
        if (WINDOWS_PRIORITY_AVAILABLE) {
            setWindowsThreadPriority(THREAD_PRIORITY_ABOVE_NORMAL);
        }
        if (MACOS_QOS_AVAILABLE) {
            setMacOsQos(QOS_CLASS_USER_INITIATED);
        }
        preferPCoreCurrentThread();
    }

    public static void enableEcoQosCurrentThread() {
        try {
            Thread.currentThread().setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
        } catch (Throwable ignored) {
        }
        setPowerThrottlingState(THREAD_POWER_THROTTLING_EXECUTION_SPEED);
    }

    // keep EcoQoS off or Win11 stalls 20-120ms; leave QoS default so background workers don't contend on P-cores with OpenGL
    public static void enableClientBackgroundEcoQos() {
        try {
            Thread.currentThread().setPriority(CLIENT_JAVA_PRIORITY);
        } catch (Throwable ignored) {
        }
        if (WINDOWS_PRIORITY_AVAILABLE) {
            setWindowsThreadPriority(CLIENT_WINDOWS_PRIORITY);
        }
        if (MACOS_QOS_AVAILABLE && CLIENT_WINDOWS_PRIORITY < THREAD_PRIORITY_NORMAL) {
            setMacOsQos(QOS_CLASS_UTILITY);
        }
    }

    private static String resolvePCoreMode() {
        // clients default hint_only for best all-around Win11 FPS/CPS;
        // opt in via -Dchunking.p_core_mode=p_then_any to activate hybrid_split / hybrid_ecore
        String fallback = ModConfig.isClientEnvironment() ? MODE_HINT_ONLY : MODE_P_THEN_ANY;
        String raw = System.getProperty("chunking.p_core_mode", fallback);
        if (raw == null) {
            return fallback;
        }
        String mode = raw.trim().toLowerCase(Locale.ROOT);
        if (MODE_P_ALL.equals(mode) || MODE_P_THEN_ANY.equals(mode) || MODE_P_THEN_E.equals(mode) || MODE_HINT_ONLY.equals(mode)) {
            return mode;
        }
        return fallback;
    }

    private static String resolveClientWorkerAffinity() {
        String raw = System.getProperty("chunking.client_worker_affinity", CLIENT_MODE_HYBRID_SPLIT);
        if (raw == null) {
            return CLIENT_MODE_HYBRID_SPLIT;
        }
        String mode = raw.trim().toLowerCase(Locale.ROOT);
        if (CLIENT_MODE_HYBRID_SPLIT.equals(mode)
                || CLIENT_MODE_HYBRID_RESERVE.equals(mode)
                || CLIENT_MODE_HYBRID_ECORE.equals(mode)
                || CLIENT_MODE_ECO_QOS.equals(mode)
                || CLIENT_MODE_E_CORES.equals(mode)
                || CLIENT_MODE_UNPINNED.equals(mode)
                || MODE_P_THEN_ANY.equals(mode)) {
            return mode;
        }
        return CLIENT_MODE_HYBRID_SPLIT;
    }

    private static int resolveClientPWorkers(int totalWorkers, CpuTopology topology) {
        if (CLIENT_P_WORKERS_OVERRIDE >= 0) {
            return Math.min(totalWorkers, CLIENT_P_WORKERS_OVERRIDE);
        }
        if (totalWorkers <= 2) {
            return totalWorkers;
        }
        if (topology.pCoreCount() >= 6) {
            return Math.min(2, Math.max(1, totalWorkers / 3));
        }
        if (topology.pCoreCount() >= 4) {
            return 1;
        }
        return 0;
    }

    public enum ServerAffinityAction {
        NONE,
        P_PRIMARIES,
        P_ALL,
        E_CORES,
        PHYSICAL_CORES,
        UNPIN
    }

    public static ServerAffinityAction resolveServerWorkerAffinityAction(
            boolean hybrid,
            boolean hasSmt,
            int pCores,
            int eCores,
            int topologyLogical,
            int availableCpus,
            String pCoreMode,
            int workerSlotIndex,
            int totalWorkers
    ) {
        if (MODE_HINT_ONLY.equals(pCoreMode) || pCores <= 0) {
            return ServerAffinityAction.NONE;
        }
        // don't fight Docker/cgroup/VM cpuset limits
        if (availableCpus > 0 && topologyLogical > 0 && availableCpus < topologyLogical) {
            return ServerAffinityAction.NONE;
        }
        if (hybrid && eCores > 0) {
            if (MODE_P_THEN_E.equals(pCoreMode)) {
                if (workerSlotIndex >= 0 && workerSlotIndex < pCores) {
                    return ServerAffinityAction.P_PRIMARIES;
                }
                if (workerSlotIndex < pCores + eCores) {
                    return ServerAffinityAction.E_CORES;
                }
                return ServerAffinityAction.UNPIN;
            }
            if (MODE_P_ALL.equals(pCoreMode)) {
                int pLogical = hasSmt ? pCores * 2 : pCores;
                return (workerSlotIndex >= 0 && workerSlotIndex < pLogical)
                        ? ServerAffinityAction.P_ALL
                        : ServerAffinityAction.UNPIN;
            }
            if (totalWorkers > pCores + eCores) {
                return ServerAffinityAction.UNPIN;
            }
            if (totalWorkers >= pCores && pCores >= 2) {
                return (workerSlotIndex >= 0 && workerSlotIndex < pCores - 1)
                        ? ServerAffinityAction.P_PRIMARIES
                        : ServerAffinityAction.PHYSICAL_CORES;
            }
            return ServerAffinityAction.P_PRIMARIES;
        }
        if (!hasSmt || pCores < 4) {
            return ServerAffinityAction.NONE;
        }
        if (MODE_P_ALL.equals(pCoreMode)) {
            return ServerAffinityAction.NONE;
        }
        if (totalWorkers < pCores) {
            return ServerAffinityAction.P_PRIMARIES;
        }
        return ServerAffinityAction.UNPIN;
    }

    public static void applyWorkerCoreAffinity(int workerSlotIndex, int totalWorkers) {
        if (ModConfig.isClientEnvironment() && CLIENT_MODE_ECO_QOS.equals(CLIENT_WORKER_AFFINITY)) {
            enableClientBackgroundEcoQos();
            return;
        }
        if (ModConfig.isClientEnvironment()) {
            enableClientBackgroundEcoQos();
        } else {
            preferHighPerformanceCurrentThread();
        }
        CpuTopology topology = CpuTopology.get();
        if (!ModConfig.PREFER_P_CORES || !topology.isAvailable() || MODE_HINT_ONLY.equals(P_CORE_MODE)) {
            return;
        }
        if (ModConfig.isClientEnvironment() && topology.isHybrid() && topology.eCoreCount() > 0) {
            if (CLIENT_MODE_HYBRID_SPLIT.equals(CLIENT_WORKER_AFFINITY)) {
                if (topology.eCoreCount() >= 4) {
                    int pWorkers = resolveClientPWorkers(totalWorkers, topology);
                    if (workerSlotIndex >= 0 && workerSlotIndex < pWorkers) {
                        int[] pPrimary = topology.pCorePrimaryIds();
                        int reservedP = pPrimary.length >= 6 ? 2 : (pPrimary.length >= 4 ? 1 : 0);
                        int[] sparePPrim;
                        if (pPrimary.length > reservedP) {
                            int spareCount = pPrimary.length - reservedP;
                            sparePPrim = new int[spareCount];
                            System.arraycopy(pPrimary, reservedP, sparePPrim, 0, spareCount);
                        } else {
                            sparePPrim = pPrimary;
                        }
                        selectCpuIds(sparePPrim, QOS_CLASS_USER_INITIATED);
                    } else {
                        selectCpuIds(topology.eCoreIds(), QOS_CLASS_UTILITY);
                    }
                } else {
                    clearCpuSelection(topology.allIds());
                }
                return;
            }
            if (CLIENT_MODE_HYBRID_ECORE.equals(CLIENT_WORKER_AFFINITY)) {
                if (topology.eCoreCount() >= 4 && workerSlotIndex < topology.eCoreCount()) {
                    selectCpuIds(topology.eCoreIds(), QOS_CLASS_UTILITY);
                } else if (topology.eCoreCount() >= 4) {
                    int[] pPrimary = topology.pCorePrimaryIds();
                    int[] eIds = topology.eCoreIds();
                    int reservedP = Math.min(2, pPrimary.length);
                    int spillP = Math.max(0, pPrimary.length - reservedP);
                    int[] merged = new int[eIds.length + spillP];
                    System.arraycopy(eIds, 0, merged, 0, eIds.length);
                    if (spillP > 0) {
                        System.arraycopy(pPrimary, reservedP, merged, eIds.length, spillP);
                    }
                    selectCpuIds(merged, QOS_CLASS_UTILITY);
                } else {
                    clearCpuSelection(topology.allIds());
                }
                return;
            }
            if (CLIENT_MODE_E_CORES.equals(CLIENT_WORKER_AFFINITY)) {
                selectCpuIds(topology.eCoreIds(), QOS_CLASS_UTILITY);
                return;
            }
            if (CLIENT_MODE_UNPINNED.equals(CLIENT_WORKER_AFFINITY)) {
                clearCpuSelection(topology.allIds());
                return;
            }
            if (CLIENT_MODE_HYBRID_RESERVE.equals(CLIENT_WORKER_AFFINITY)) {
                // save 1-2 P-cores for main thread; workers get rest
                int[] pPrimary = topology.pCorePrimaryIds();
                int[] pSmt = topology.pCoreSmtIds();
                int[] eIds = topology.eCoreIds();
                int reservedP = pPrimary.length >= 4 ? 2 : (pPrimary.length >= 2 ? 1 : 0);
                int sparePPrimCount = Math.max(0, pPrimary.length - reservedP);
                int reservedSmt = Math.min(reservedP, pSmt.length);
                int sparePSmtCount = Math.max(0, pSmt.length - reservedSmt);
                int physicalPoolCount = sparePPrimCount + eIds.length;
                if (workerSlotIndex >= 0 && workerSlotIndex < sparePPrimCount) {
                    int[] sparePPrim = new int[sparePPrimCount];
                    System.arraycopy(pPrimary, reservedP, sparePPrim, 0, sparePPrimCount);
                    selectCpuIds(sparePPrim, QOS_CLASS_USER_INITIATED);
                } else if (workerSlotIndex >= 0 && workerSlotIndex < physicalPoolCount) {
                    selectCpuIds(eIds, QOS_CLASS_UTILITY);
                } else if (workerSlotIndex >= 0 && workerSlotIndex < physicalPoolCount + sparePSmtCount) {
                    int[] sparePAll = new int[sparePPrimCount + sparePSmtCount];
                    System.arraycopy(pPrimary, reservedP, sparePAll, 0, sparePPrimCount);
                    System.arraycopy(pSmt, reservedSmt, sparePAll, sparePPrimCount, sparePSmtCount);
                    selectCpuIds(sparePAll, QOS_CLASS_USER_INITIATED);
                } else {
                    clearCpuSelection(topology.allIds());
                }
                return;
            }
        }
        if (!ModConfig.isClientEnvironment()) {
            boolean hasSmt = topology.pCoreLogicalCount() > topology.pCoreCount();
            int availableCpus = Runtime.getRuntime().availableProcessors();
            ServerAffinityAction action = resolveServerWorkerAffinityAction(
                    topology.isHybrid(),
                    hasSmt,
                    topology.pCoreCount(),
                    topology.eCoreCount(),
                    topology.logicalCount(),
                    availableCpus,
                    P_CORE_MODE,
                    workerSlotIndex,
                    totalWorkers
            );
            switch (action) {
                case P_PRIMARIES -> selectCpuIds(topology.pCorePrimaryIds(), QOS_CLASS_USER_INITIATED);
                case P_ALL -> selectCpuIds(topology.pCoreAllIds(), QOS_CLASS_USER_INITIATED);
                case E_CORES -> selectCpuIds(topology.eCoreIds(), QOS_CLASS_USER_INITIATED);
                case PHYSICAL_CORES -> selectCpuIds(topology.physicalCoreIds(), QOS_CLASS_USER_INITIATED);
                case UNPIN -> clearCpuSelection(topology.allIds());
                case NONE -> {}
            }
            return;
        }
        if ((MODE_P_THEN_E.equals(P_CORE_MODE)
                || (MODE_P_THEN_ANY.equals(P_CORE_MODE) && !ModConfig.isClientEnvironment()))
                && topology.isHybrid()
                && topology.eCoreCount() > 0) {
            if (!ModConfig.isClientEnvironment()
                    && MODE_P_THEN_ANY.equals(P_CORE_MODE)
                    && totalWorkers > topology.pCoreCount() + topology.eCoreCount()) {
                clearCpuSelection(topology.allIds());
                return;
            }
            if (!ModConfig.isClientEnvironment()
                    && MODE_P_THEN_ANY.equals(P_CORE_MODE)
                    && totalWorkers >= topology.pCoreCount()
                    && topology.pCoreCount() >= 4) {
                if (workerSlotIndex >= 0 && workerSlotIndex < topology.pCoreCount() - 1) {
                    selectCpuIds(topology.pCorePrimaryIds(), QOS_CLASS_USER_INITIATED);
                } else {
                    selectCpuIds(topology.physicalCoreIds(), QOS_CLASS_USER_INITIATED);
                }
                return;
            }
            if (workerSlotIndex >= 0 && workerSlotIndex < topology.pCoreCount()) {
                selectCpuIds(topology.pCorePrimaryIds(), QOS_CLASS_USER_INITIATED);
            } else if (workerSlotIndex < topology.pCoreCount() + topology.eCoreCount()) {
                selectCpuIds(topology.eCoreIds(), QOS_CLASS_USER_INITIATED);
            } else {
                clearCpuSelection(topology.allIds());
            }
            return;
        }
        int pSlotLimit = MODE_P_ALL.equals(P_CORE_MODE) ? topology.pCoreLogicalCount() : topology.pCoreCount();
        if (workerSlotIndex >= 0 && workerSlotIndex < pSlotLimit) {
            selectCpuIds(topology.pCoreAllIds(), QOS_CLASS_USER_INITIATED);
        } else {
            clearCpuSelection(topology.allIds());
        }
    }

    // pin main thread to reserved P-cores
    public static void preferPCoreCurrentThread() {
        preferHighPerformanceCurrentThread();
        if (ModConfig.isClientEnvironment()
                && ((CLIENT_MODE_HYBRID_SPLIT.equals(CLIENT_WORKER_AFFINITY) && !CLIENT_PIN_MAIN)
                || CLIENT_MODE_ECO_QOS.equals(CLIENT_WORKER_AFFINITY)
                || CLIENT_MODE_UNPINNED.equals(CLIENT_WORKER_AFFINITY))) {
            return;
        }
        CpuTopology topology = CpuTopology.get();
        if (!ModConfig.isClientEnvironment()
                && topology.logicalCount() > 0
                && Runtime.getRuntime().availableProcessors() < topology.logicalCount()) {
            return;
        }
        if (ModConfig.PREFER_P_CORES && topology.isHybrid() && !MODE_HINT_ONLY.equals(P_CORE_MODE)) {
            int[] pPrimary = topology.pCorePrimaryIds();
            int[] pSmt = topology.pCoreSmtIds();
            int[] pIds;
            if (pPrimary.length >= 4) {
                // skip CPU 0 + sibling (OS interrupts)
                int primKeep = pPrimary.length - 1;
                int smtStart = (pSmt.length == pPrimary.length) ? 1 : 0;
                int smtKeep = Math.max(0, pSmt.length - smtStart);
                pIds = new int[primKeep + smtKeep];
                System.arraycopy(pPrimary, 1, pIds, 0, primKeep);
                if (smtKeep > 0) {
                    System.arraycopy(pSmt, smtStart, pIds, primKeep, smtKeep);
                }
            } else if (ModConfig.isClientEnvironment() && CLIENT_MODE_HYBRID_RESERVE.equals(CLIENT_WORKER_AFFINITY)) {
                int reservedP = pPrimary.length >= 2 ? 1 : 0;
                if (reservedP > 0) {
                    int[] reserved = new int[reservedP];
                    System.arraycopy(pPrimary, 0, reserved, 0, reservedP);
                    pIds = reserved;
                } else {
                    pIds = topology.pCoreAllIds();
                }
            } else if (ModConfig.isClientEnvironment() && CLIENT_MODE_HYBRID_ECORE.equals(CLIENT_WORKER_AFFINITY)) {
                pIds = pPrimary;
            } else {
                pIds = topology.pCoreAllIds();
            }
            selectCpuIds(pIds.length > 0 ? pIds : topology.pCoreAllIds(), QOS_CLASS_USER_INITIATED);
        }
    }

    public static void preferBackgroundECoreCurrentThread() {
        if (!ModConfig.isClientEnvironment()) {
            preferHighPerformanceCurrentThread();
            if (MODE_HINT_ONLY.equals(P_CORE_MODE)) {
                return;
            }
            CpuTopology topology = CpuTopology.get();
            if (topology.logicalCount() > 0
                    && Runtime.getRuntime().availableProcessors() < topology.logicalCount()) {
                return;
            }
            if (ModConfig.PREFER_P_CORES && topology.eCoreCount() > 0) {
                int eMargin = Math.max(2, topology.eCoreCount() / 3);
                if (ModConfig.WORLDGEN_WORKERS >= topology.pCoreCount() + topology.eCoreCount() - eMargin) {
                    clearCpuSelection(topology.allIds());
                    return;
                }
                selectCpuIds(topology.eCoreIds(), QOS_CLASS_UTILITY);
            }
            return;
        }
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
            // THREAD_POWER_THROTTLING_STATE layout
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
