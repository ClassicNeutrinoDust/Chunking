package com.chunking.engine.chunk.net;

import net.minecraft.world.level.chunk.LevelChunkSection;

// Per-thread handoff state for zero-copy singleplayer chunk packet transfer.
public final class LocalChunkTransfer {
    public static final byte[] EMPTY_BUFFER = new byte[0];

    private static final ThreadLocal<Boolean> BUILDING_LOCAL = new ThreadLocal<>();
    private static final ThreadLocal<LevelChunkSection[]> INCOMING_SECTIONS = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> SKIP_SECTION_READ = new ThreadLocal<>();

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

    public static LevelChunkSection[] consumeIncomingSections() {
        LevelChunkSection[] sections = INCOMING_SECTIONS.get();
        if (sections != null) {
            INCOMING_SECTIONS.remove();
        }
        return sections;
    }

    public static void clearIncomingSections() {
        INCOMING_SECTIONS.remove();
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
}
