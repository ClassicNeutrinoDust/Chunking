package com.chunking.engine.chunk.net;

import com.chunking.engine.chunk.access.PalettedDataAccess;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;

// thread-local singleplayer packet handoff (CoW snapshots)
public final class LocalChunkTransfer {
    public static final byte[] EMPTY_BUFFER = new byte[0];

    private static final int TOKEN_MAGIC = 0x43484B31; // "CHK1"
    private static final int LIGHT_TOKEN_MAGIC = 0x43484C31; // "CHL1"
    private static final int MAX_LIVE_TOKENS = 16384;
    private static final java.util.concurrent.atomic.AtomicLong NEXT_TOKEN =
            new java.util.concurrent.atomic.AtomicLong(1L);
    private static final java.util.concurrent.atomic.AtomicLong NEXT_LIGHT_TOKEN =
            new java.util.concurrent.atomic.AtomicLong(1L);
    private static final java.util.concurrent.ConcurrentHashMap<Long, LocalSectionSnapshot> LOCAL_SNAPSHOTS =
            new java.util.concurrent.ConcurrentHashMap<>(256);
    private static final java.util.concurrent.ConcurrentHashMap<Long, LocalLightSnapshot> LOCAL_LIGHT_SNAPSHOTS =
            new java.util.concurrent.ConcurrentHashMap<>(256);

    public static final class LocalLightSnapshot {
        public final java.util.BitSet skyYMask;
        public final java.util.BitSet blockYMask;
        public final java.util.BitSet emptySkyYMask;
        public final java.util.BitSet emptyBlockYMask;
        public final java.util.List<byte[]> skyUpdates;
        public final java.util.List<byte[]> blockUpdates;

        public LocalLightSnapshot(
                java.util.BitSet skyYMask,
                java.util.BitSet blockYMask,
                java.util.BitSet emptySkyYMask,
                java.util.BitSet emptyBlockYMask,
                java.util.List<byte[]> skyUpdates,
                java.util.List<byte[]> blockUpdates
        ) {
            this.skyYMask = skyYMask;
            this.blockYMask = blockYMask;
            this.emptySkyYMask = emptySkyYMask;
            this.emptyBlockYMask = emptyBlockYMask;
            this.skyUpdates = skyUpdates;
            this.blockUpdates = blockUpdates;
        }
    }

    public static byte[] registerLocalLight(LocalLightSnapshot snap) {
        long token = NEXT_LIGHT_TOKEN.getAndIncrement();
        if (LOCAL_LIGHT_SNAPSHOTS.size() > MAX_LIVE_TOKENS) {
            long cutoff = token - MAX_LIVE_TOKENS;
            LOCAL_LIGHT_SNAPSHOTS.keySet().removeIf(k -> k < cutoff);
        }
        LOCAL_LIGHT_SNAPSHOTS.put(token, snap);
        byte[] buf = new byte[12];
        buf[0] = (byte) (LIGHT_TOKEN_MAGIC >>> 24);
        buf[1] = (byte) (LIGHT_TOKEN_MAGIC >>> 16);
        buf[2] = (byte) (LIGHT_TOKEN_MAGIC >>> 8);
        buf[3] = (byte) LIGHT_TOKEN_MAGIC;
        buf[4] = (byte) (token >>> 56);
        buf[5] = (byte) (token >>> 48);
        buf[6] = (byte) (token >>> 40);
        buf[7] = (byte) (token >>> 32);
        buf[8] = (byte) (token >>> 24);
        buf[9] = (byte) (token >>> 16);
        buf[10] = (byte) (token >>> 8);
        buf[11] = (byte) token;
        return buf;
    }

    public static long decodeLightToken(byte[] buf) {
        if (buf == null || buf.length != 12) {
            return 0L;
        }
        int magic = ((buf[0] & 0xFF) << 24)
                | ((buf[1] & 0xFF) << 16)
                | ((buf[2] & 0xFF) << 8)
                | (buf[3] & 0xFF);
        if (magic != LIGHT_TOKEN_MAGIC) {
            return 0L;
        }
        return ((long) (buf[4] & 0xFF) << 56)
                | ((long) (buf[5] & 0xFF) << 48)
                | ((long) (buf[6] & 0xFF) << 40)
                | ((long) (buf[7] & 0xFF) << 32)
                | ((long) (buf[8] & 0xFF) << 24)
                | ((long) (buf[9] & 0xFF) << 16)
                | ((long) (buf[10] & 0xFF) << 8)
                | ((long) (buf[11] & 0xFF));
    }

    public static LocalLightSnapshot takeLocalLight(long token) {
        return token != 0L ? LOCAL_LIGHT_SNAPSHOTS.remove(token) : null;
    }

    public static byte[] registerLocalSnapshot(LocalSectionSnapshot snap) {
        long token = NEXT_TOKEN.getAndIncrement();
        if (LOCAL_SNAPSHOTS.size() > MAX_LIVE_TOKENS) {
            long cutoff = token - MAX_LIVE_TOKENS;
            LOCAL_SNAPSHOTS.keySet().removeIf(k -> k < cutoff);
        }
        LOCAL_SNAPSHOTS.put(token, snap);
        byte[] buf = new byte[12];
        buf[0] = (byte) (TOKEN_MAGIC >>> 24);
        buf[1] = (byte) (TOKEN_MAGIC >>> 16);
        buf[2] = (byte) (TOKEN_MAGIC >>> 8);
        buf[3] = (byte) TOKEN_MAGIC;
        buf[4] = (byte) (token >>> 56);
        buf[5] = (byte) (token >>> 48);
        buf[6] = (byte) (token >>> 40);
        buf[7] = (byte) (token >>> 32);
        buf[8] = (byte) (token >>> 24);
        buf[9] = (byte) (token >>> 16);
        buf[10] = (byte) (token >>> 8);
        buf[11] = (byte) token;
        return buf;
    }

    public static long decodeToken(byte[] buf) {
        if (buf == null || buf.length != 12) {
            return 0L;
        }
        int magic = ((buf[0] & 0xFF) << 24)
                | ((buf[1] & 0xFF) << 16)
                | ((buf[2] & 0xFF) << 8)
                | (buf[3] & 0xFF);
        if (magic != TOKEN_MAGIC) {
            return 0L;
        }
        return ((long) (buf[4] & 0xFF) << 56)
                | ((long) (buf[5] & 0xFF) << 48)
                | ((long) (buf[6] & 0xFF) << 40)
                | ((long) (buf[7] & 0xFF) << 32)
                | ((long) (buf[8] & 0xFF) << 24)
                | ((long) (buf[9] & 0xFF) << 16)
                | ((long) (buf[10] & 0xFF) << 8)
                | ((long) (buf[11] & 0xFF));
    }

    public static LocalSectionSnapshot peekLocalSnapshot(long token) {
        return token != 0L ? LOCAL_SNAPSHOTS.get(token) : null;
    }

    public static void removeLocalSnapshot(long token) {
        if (token != 0L) {
            LOCAL_SNAPSHOTS.remove(token);
        }
    }

    public static void releaseLocalChunkPacket(net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket pkt) {
        if (pkt == null) {
            return;
        }
        var data = com.chunking.engine.version.McCompat.chunkData(pkt);
        if ((Object) data instanceof com.chunking.engine.chunk.access.net.LocalChunkPacketAccess acc) {
            long token = decodeToken(acc.chunking$rawBuffer());
            if (token != 0L) {
                removeLocalSnapshot(token);
            }
            acc.chunking$clearLocalSections();
        }
        var lightData = com.chunking.engine.version.McCompat.lightData(pkt);
        if (lightData != null) {
            var sky = com.chunking.engine.version.McCompat.skyUpdates(lightData);
            if (sky != null && sky.size() == 1) {
                long lToken = decodeLightToken(sky.get(0));
                if (lToken != 0L) {
                    takeLocalLight(lToken);
                }
            }
        }
    }

    public static void clearAllLocalSnapshots() {
        LOCAL_SNAPSHOTS.clear();
        LOCAL_LIGHT_SNAPSHOTS.clear();
    }

    public static final class LocalSectionSnapshot {
        public final PalettedDataAccess<BlockState>[] blockData;
        public final PalettedDataAccess<Holder<Biome>>[] biomeData;
        public final short[] counts; // 4 per section: nonEmpty, fluid, tickingBlock, tickingFluid
        public final int length;
        public final net.minecraft.core.IdMap<BlockState> blockMap;
        public final net.minecraft.core.IdMap<Holder<Biome>> biomeMap;

        public LocalSectionSnapshot(
                PalettedDataAccess<BlockState>[] blockData,
                PalettedDataAccess<Holder<Biome>>[] biomeData,
                short[] counts,
                net.minecraft.core.IdMap<BlockState> blockMap,
                net.minecraft.core.IdMap<Holder<Biome>> biomeMap
        ) {
            this.blockData = blockData;
            this.biomeData = biomeData;
            this.counts = counts;
            this.length = blockData.length;
            this.blockMap = blockMap;
            this.biomeMap = biomeMap;
        }
    }

    private static final ThreadLocal<Boolean> BUILDING_LOCAL = new ThreadLocal<>();
    private static final ThreadLocal<LevelChunkSection[]> INCOMING_SECTIONS = new ThreadLocal<>();
    private static final ThreadLocal<LocalSectionSnapshot> INCOMING_SNAPSHOT = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> SKIP_SECTION_READ = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> APPLYING_LOCAL_LIGHT = new ThreadLocal<>();

    private LocalChunkTransfer() {}

    public static void setBuildingLocal(boolean building) {
        if (building) {
            BUILDING_LOCAL.set(Boolean.TRUE);
        } else {
            BUILDING_LOCAL.remove();
        }
    }

    public static boolean isBuildingLocal() {
        return Boolean.TRUE.equals(BUILDING_LOCAL.get());
    }

    public static void setIncomingSections(LevelChunkSection[] sections) {
        if (sections != null) {
            INCOMING_SECTIONS.set(sections);
        } else {
            INCOMING_SECTIONS.remove();
        }
    }

    public static void setIncomingSnapshot(LocalSectionSnapshot snap) {
        if (snap != null) {
            INCOMING_SNAPSHOT.set(snap);
        } else {
            INCOMING_SNAPSHOT.remove();
        }
    }

    public static boolean hasIncomingSections() {
        return INCOMING_SNAPSHOT.get() != null || INCOMING_SECTIONS.get() != null;
    }

    public static LevelChunkSection[] consumeIncomingSections() {
        LevelChunkSection[] sections = INCOMING_SECTIONS.get();
        if (sections != null) {
            INCOMING_SECTIONS.remove();
        }
        return sections;
    }

    public static LocalSectionSnapshot consumeIncomingSnapshot() {
        LocalSectionSnapshot snap = INCOMING_SNAPSHOT.get();
        if (snap != null) {
            INCOMING_SNAPSHOT.remove();
        }
        return snap;
    }

    public static void clearIncomingSections() {
        INCOMING_SECTIONS.remove();
        INCOMING_SNAPSHOT.remove();
    }

    public static void setSkipSectionRead(boolean skip) {
        if (skip) {
            SKIP_SECTION_READ.set(Boolean.TRUE);
        } else {
            SKIP_SECTION_READ.remove();
        }
    }

    public static boolean isSkipSectionRead() {
        return Boolean.TRUE.equals(SKIP_SECTION_READ.get());
    }

    public static void setApplyingLocalLight(boolean applying) {
        if (applying) {
            APPLYING_LOCAL_LIGHT.set(Boolean.TRUE);
        } else {
            APPLYING_LOCAL_LIGHT.remove();
        }
    }

    public static boolean isApplyingLocalLight() {
        return Boolean.TRUE.equals(APPLYING_LOCAL_LIGHT.get());
    }
}
