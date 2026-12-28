package com.chunking.engine.base.core;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

// CPU topology via FFM (Win/mac) or sysfs (Linux)
public final class CpuTopology {
    public enum CoreTier {
        P_CORE,
        E_CORE,
        SMT_OVERFLOW
    }

    private static final int CPU_SET_INFORMATION_TYPE = 0;
    private static final int MIN_CPU_SET_RECORD_SIZE = 19;

    private static final CpuTopology INSTANCE = detect();

    private final boolean available;
    private final int pCoreCount;
    private final int eCoreCount;
    private final int logicalCount;
    private final int[] pCorePrimaryIds;
    private final int[] pCoreSmtIds;
    private final int[] pCoreAllIds;
    private final int[] eCoreIds;
    private final int[] physicalCoreIds;
    private final int[] allIds;
    private final String summaryText;

    private CpuTopology(
            boolean available,
            int pCoreCount,
            int eCoreCount,
            int logicalCount,
            int[] pCorePrimaryIds,
            int[] pCoreSmtIds,
            int[] pCoreAllIds,
            int[] eCoreIds,
            int[] allIds
    ) {
        this.available = available;
        this.pCoreCount = pCoreCount;
        this.eCoreCount = eCoreCount;
        this.logicalCount = logicalCount;
        this.pCorePrimaryIds = pCorePrimaryIds;
        this.pCoreSmtIds = pCoreSmtIds;
        this.pCoreAllIds = pCoreAllIds;
        this.eCoreIds = eCoreIds;
        int[] phys = new int[pCorePrimaryIds.length + eCoreIds.length];
        System.arraycopy(pCorePrimaryIds, 0, phys, 0, pCorePrimaryIds.length);
        System.arraycopy(eCoreIds, 0, phys, pCorePrimaryIds.length, eCoreIds.length);
        this.physicalCoreIds = phys;
        this.allIds = allIds;
        this.summaryText = buildSummary(available, pCoreCount, eCoreCount, logicalCount);
    }

    public static CpuTopology get() {
        return INSTANCE;
    }

    public boolean isAvailable() {
        return available;
    }

    public boolean isHybrid() {
        return pCoreCount > 0 && eCoreCount > 0;
    }

    public int pCoreCount() {
        return pCoreCount;
    }

    public int eCoreCount() {
        return eCoreCount;
    }

    public int logicalCount() {
        return logicalCount;
    }

    public int[] pCorePrimaryIds() {
        return pCorePrimaryIds.length == 0 ? pCorePrimaryIds : pCorePrimaryIds.clone();
    }

    public int[] pCoreAllIds() {
        return pCoreAllIds.length == 0 ? pCoreAllIds : pCoreAllIds.clone();
    }

    public int pCoreLogicalCount() {
        return pCoreAllIds.length;
    }

    public int[] eCoreIds() {
        return eCoreIds.length == 0 ? eCoreIds : eCoreIds.clone();
    }

    public int[] physicalCoreIds() {
        return physicalCoreIds.length == 0 ? physicalCoreIds : physicalCoreIds.clone();
    }

    public int[] allIds() {
        return allIds.length == 0 ? allIds : allIds.clone();
    }

    int[] pCoreSmtIds() {
        return pCoreSmtIds.length == 0 ? pCoreSmtIds : pCoreSmtIds.clone();
    }

    public CoreTier tierForWorkerSlot(int workerSlotIndex) {
        if (workerSlotIndex >= 0 && workerSlotIndex < pCoreCount) {
            return CoreTier.P_CORE;
        }
        if (eCoreCount > 0 && workerSlotIndex >= pCoreCount && workerSlotIndex < pCoreCount + eCoreCount) {
            return CoreTier.E_CORE;
        }
        return CoreTier.SMT_OVERFLOW;
    }

    public String summary() {
        return summaryText;
    }

    @Override
    public String toString() {
        return "CpuTopology[" + summaryText + "]";
    }

    private static String buildSummary(boolean available, int pCores, int eCores, int logical) {
        if (!available) {
            return logical + "T (generic)";
        }
        if (eCores > 0) {
            return pCores + "P+" + eCores + "E (" + logical + "T)";
        }
        return pCores + "P (" + logical + "T)";
    }

    private static CpuTopology fallback() {
        int logical = Math.max(1, Runtime.getRuntime().availableProcessors());
        int[] empty = new int[0];
        return new CpuTopology(false, 0, 0, logical, empty, empty, empty, empty, empty);
    }

    private static CpuTopology detect() {
        try {
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            CpuTopology result = null;
            if (os.startsWith("windows")) {
                result = detectWindows();
            } else if (os.startsWith("linux")) {
                result = detectLinux();
            } else if (os.contains("mac") || os.contains("darwin")) {
                result = detectMacOs();
            }
            return result != null ? result : fallback();
        } catch (Throwable ignored) {
            return fallback();
        }
    }

    private record CpuEntry(int id, int group, int coreIndex, int logicalIndex, int efficiencyOrCapacity) {}

    private static CpuTopology partitionEntries(List<CpuEntry> entries, boolean forceHybridOffWhenUniform) {
        if (entries.isEmpty()) {
            return null;
        }
        entries.sort(Comparator
                .comparingInt(CpuEntry::group)
                .thenComparingInt(CpuEntry::coreIndex)
                .thenComparingInt(CpuEntry::logicalIndex));

        int maxEff = Integer.MIN_VALUE;
        int minEff = Integer.MAX_VALUE;
        for (CpuEntry e : entries) {
            if (e.efficiencyOrCapacity() > maxEff) {
                maxEff = e.efficiencyOrCapacity();
            }
            if (e.efficiencyOrCapacity() < minEff) {
                minEff = e.efficiencyOrCapacity();
            }
        }
        boolean uniform = forceHybridOffWhenUniform && minEff == maxEff;

        List<Integer> pPrimary = new ArrayList<>();
        List<Integer> pSmt = new ArrayList<>();
        List<Integer> pAll = new ArrayList<>();
        List<Integer> eCores = new ArrayList<>();
        int[] all = new int[entries.size()];
        Set<Long> seenPCoreKeys = new HashSet<>();

        int i = 0;
        for (CpuEntry e : entries) {
            all[i++] = e.id();
            if (uniform || e.efficiencyOrCapacity() == maxEff) {
                pAll.add(e.id());
                long coreKey = (((long) e.group()) << 32) | (e.coreIndex() & 0xFFFFFFFFL);
                if (seenPCoreKeys.add(coreKey)) {
                    pPrimary.add(e.id());
                } else {
                    pSmt.add(e.id());
                }
            } else {
                eCores.add(e.id());
            }
        }

        if (pPrimary.isEmpty()) {
            return null;
        }
        return new CpuTopology(
                true,
                pPrimary.size(),
                eCores.size(),
                entries.size(),
                toIntArray(pPrimary),
                toIntArray(pSmt),
                toIntArray(pAll),
                toIntArray(eCores),
                all
        );
    }

    private static int[] toIntArray(List<Integer> list) {
        if (list.isEmpty()) {
            return new int[0];
        }
        int[] out = new int[list.size()];
        for (int i = 0; i < list.size(); i++) {
            out[i] = list.get(i);
        }
        return out;
    }

    private static CpuTopology detectWindows() {
        try {
            SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
            Linker linker = Linker.nativeLinker();
            MemorySegment symGetProc = kernel32.find("GetCurrentProcess").orElse(null);
            MemorySegment symGetCpuSets = kernel32.find("GetSystemCpuSetInformation").orElse(null);
            if (symGetProc == null || symGetCpuSets == null) {
                return null;
            }
            MethodHandle getCurrentProcess = linker.downcallHandle(
                    symGetProc,
                    FunctionDescriptor.of(ValueLayout.ADDRESS)
            );
            MethodHandle getSystemCpuSetInformation = linker.downcallHandle(
                    symGetCpuSets,
                    FunctionDescriptor.of(
                            ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT
                    )
            );

            try (Arena arena = Arena.ofConfined()) {
                MemorySegment hProc = (MemorySegment) getCurrentProcess.invokeExact();
                MemorySegment retLenSeg = arena.allocate(ValueLayout.JAVA_INT);
                retLenSeg.set(ValueLayout.JAVA_INT, 0L, 0);

                // size probe - returns 0 with buffer-too-small
                int ignored = (int) getSystemCpuSetInformation.invokeExact(
                        MemorySegment.NULL,
                        0,
                        retLenSeg,
                        hProc,
                        0
                );
                int retLen = retLenSeg.get(ValueLayout.JAVA_INT, 0L);
                if (retLen <= 0 || retLen > 16 * 1024 * 1024) {
                    return null;
                }

                MemorySegment buffer = arena.allocate(retLen, 8L);
                retLenSeg.set(ValueLayout.JAVA_INT, 0L, 0);
                int ok = (int) getSystemCpuSetInformation.invokeExact(
                        buffer,
                        retLen,
                        retLenSeg,
                        hProc,
                        0
                );
                if (ok == 0) {
                    return null;
                }
                int written = retLenSeg.get(ValueLayout.JAVA_INT, 0L);
                int limit = Math.min(retLen, written > 0 ? written : retLen);

                List<CpuEntry> entries = new ArrayList<>();
                long offset = 0L;
                while (offset + 8L <= limit) {
                    int size = buffer.get(ValueLayout.JAVA_INT, offset);
                    if (size <= 0 || offset + size > limit) {
                        break;
                    }
                    int type = buffer.get(ValueLayout.JAVA_INT, offset + 4L);
                    if (type == CPU_SET_INFORMATION_TYPE && size >= MIN_CPU_SET_RECORD_SIZE) {
                        int id = buffer.get(ValueLayout.JAVA_INT, offset + 8L);
                        int group = Short.toUnsignedInt(buffer.get(ValueLayout.JAVA_SHORT, offset + 12L));
                        int logicalIdx = Byte.toUnsignedInt(buffer.get(ValueLayout.JAVA_BYTE, offset + 14L));
                        int coreIdx = Byte.toUnsignedInt(buffer.get(ValueLayout.JAVA_BYTE, offset + 15L));
                        int effClass = Byte.toUnsignedInt(buffer.get(ValueLayout.JAVA_BYTE, offset + 18L));
                        entries.add(new CpuEntry(id, group, coreIdx, logicalIdx, effClass));
                    }
                    offset += size;
                }

                return partitionEntries(entries, true);
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static CpuTopology detectLinux() {
        try {
            Path pmuCore = Path.of("/sys/devices/cpu_core/cpus");
            Path pmuAtom = Path.of("/sys/devices/cpu_atom/cpus");
            if (Files.isReadable(pmuCore) && Files.isReadable(pmuAtom)) {
                List<Integer> coreCpus = parseCpuList(Files.readString(pmuCore, StandardCharsets.UTF_8));
                List<Integer> atomCpus = parseCpuList(Files.readString(pmuAtom, StandardCharsets.UTF_8));
                if (!coreCpus.isEmpty() || !atomCpus.isEmpty()) {
                    List<CpuEntry> entries = new ArrayList<>(coreCpus.size() + atomCpus.size());
                    for (int cpu : coreCpus) {
                        int[] topo = readLinuxTopologyIds(cpu);
                        entries.add(new CpuEntry(cpu, topo[0], topo[1], cpu, 1));
                    }
                    for (int cpu : atomCpus) {
                        int[] topo = readLinuxTopologyIds(cpu);
                        entries.add(new CpuEntry(cpu, topo[0], topo[1], cpu, 0));
                    }
                    return partitionEntries(entries, false);
                }
            }

            Path cpuRoot = Path.of("/sys/devices/system/cpu");
            if (!Files.isDirectory(cpuRoot)) {
                return null;
            }
            List<Integer> cpuIds = new ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(cpuRoot, "cpu[0-9]*")) {
                for (Path p : stream) {
                    String name = p.getFileName().toString();
                    if (name.length() > 3) {
                        String suffix = name.substring(3);
                        try {
                            cpuIds.add(Integer.parseInt(suffix));
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            }
            if (cpuIds.isEmpty()) {
                return null;
            }

            List<CpuEntry> entries = new ArrayList<>(cpuIds.size());
            for (int cpu : cpuIds) {
                int[] topo = readLinuxTopologyIds(cpu);
                int capacity = readLinuxCapacityOrMaxFreq(cpu);
                entries.add(new CpuEntry(cpu, topo[0], topo[1], cpu, capacity));
            }
            return partitionEntries(entries, true);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int[] readLinuxTopologyIds(int cpu) {
        Path base = Path.of("/sys/devices/system/cpu/cpu" + cpu + "/topology");
        int pkgId = readFirstInt(base.resolve("physical_package_id"), 0);
        int coreId = readFirstInt(base.resolve("core_id"), cpu);
        return new int[]{pkgId, coreId};
    }

    private static int readLinuxCapacityOrMaxFreq(int cpu) {
        Path cpuDir = Path.of("/sys/devices/system/cpu/cpu" + cpu);
        int cap = readFirstInt(cpuDir.resolve("cpu_capacity"), -1);
        if (cap > 0) {
            return cap;
        }
        int freq = readFirstInt(cpuDir.resolve("cpufreq/cpuinfo_max_freq"), -1);
        if (freq > 0) {
            return freq;
        }
        return 1000;
    }

    private static int readFirstInt(Path path, int defaultValue) {
        try {
            if (!Files.isReadable(path)) {
                return defaultValue;
            }
            String text = Files.readString(path, StandardCharsets.UTF_8).trim();
            if (text.isEmpty()) {
                return defaultValue;
            }
            return Integer.parseInt(text);
        } catch (Throwable ignored) {
            return defaultValue;
        }
    }

    private static List<Integer> parseCpuList(String raw) {
        List<Integer> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return out;
        }
        String[] parts = trimmed.split(",");
        for (String part : parts) {
            String token = part.trim();
            if (token.isEmpty()) {
                continue;
            }
            int dash = token.indexOf('-');
            if (dash > 0 && dash < token.length() - 1) {
                int start = Integer.parseInt(token.substring(0, dash).trim());
                int end = Integer.parseInt(token.substring(dash + 1).trim());
                if (end >= start && (end - start) < 4096) {
                    for (int c = start; c <= end; c++) {
                        out.add(c);
                    }
                }
            } else {
                out.add(Integer.parseInt(token));
            }
        }
        return out;
    }

    private static CpuTopology detectMacOs() {
        try {
            Linker linker = Linker.nativeLinker();
            SymbolLookup lookup = linker.defaultLookup();
            MemorySegment symSysctl = lookup.find("sysctlbyname").orElse(null);
            if (symSysctl == null) {
                SymbolLookup libSystem = SymbolLookup.libraryLookup("libSystem.B.dylib", Arena.global());
                symSysctl = libSystem.find("sysctlbyname").orElse(null);
            }
            if (symSysctl == null) {
                return null;
            }
            MethodHandle sysctlbyname = linker.downcallHandle(
                    symSysctl,
                    FunctionDescriptor.of(
                            ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS,
                            ValueLayout.JAVA_LONG
                    )
            );

            try (Arena arena = Arena.ofConfined()) {
                int pCores = querySysctlInt(sysctlbyname, arena, "hw.perflevel0.physicalcpu");
                int eCores = querySysctlInt(sysctlbyname, arena, "hw.perflevel1.physicalcpu");
                int logical = querySysctlInt(sysctlbyname, arena, "hw.logicalcpu");
                if (logical <= 0) {
                    logical = Math.max(1, Runtime.getRuntime().availableProcessors());
                }
                if (pCores <= 0) {
                    return null;
                }
                if (eCores < 0) {
                    eCores = 0;
                }
                int[] empty = new int[0];
                return new CpuTopology(true, pCores, eCores, logical, empty, empty, empty, empty, empty);
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int querySysctlInt(MethodHandle sysctlbyname, Arena arena, String name) {
        try {
            MemorySegment nameSeg = arena.allocateFrom(name);
            MemorySegment valSeg = arena.allocate(ValueLayout.JAVA_INT);
            MemorySegment lenSeg = arena.allocate(ValueLayout.JAVA_LONG);
            valSeg.set(ValueLayout.JAVA_INT, 0L, 0);
            lenSeg.set(ValueLayout.JAVA_LONG, 0L, 4L);
            int rc = (int) sysctlbyname.invokeExact(
                    nameSeg,
                    valSeg,
                    lenSeg,
                    MemorySegment.NULL,
                    0L
            );
            if (rc != 0) {
                return -1;
            }
            return valSeg.get(ValueLayout.JAVA_INT, 0L);
        } catch (Throwable ignored) {
            return -1;
        }
    }
}
