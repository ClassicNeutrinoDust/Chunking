package com.chunking.engine.io;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.base.core.HotPathAudit;
import com.chunking.engine.chunk.access.PalettedContainerAccess;
import com.chunking.engine.chunk.access.PalettedDataAccess;
import com.chunking.engine.base.compat.ModCompat;
import com.chunking.engine.chunk.mixin.accessor.StrategyAccessor;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.shorts.ShortList;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.DefaultedRegistry;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.Configuration;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkType;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.TickPriority;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

// direct NBT->deflate; null falls back to vanilla
public final class DirectChunkEncoder {
    private static final Logger LOGGER = LoggerFactory.getLogger("Chunking");
    private static final int MAX_ID_CACHE = 4096;
    private static final String[] MIXIN_INJECTION_PREFIXES = {
            "handler$",
            "redirect$",
            "wrapOperation$",
            "wrapWithCondition$",
            "modifyArg$",
            "modifyArgs$",
            "modifyVariable$",
            "modifyExpressionValue$",
            "mixinextras$"
    };

    private static final ConcurrentHashMap<ChunkStatus, String> STATUS_ID_CACHE = new ConcurrentHashMap<>(32);
    private static final ConcurrentHashMap<Block, String> BLOCK_ID_CACHE = new ConcurrentHashMap<>(512);
    private static final AtomicInteger BLOCK_ID_CACHE_SIZE = new AtomicInteger();
    private static final ConcurrentHashMap<Fluid, String> FLUID_ID_CACHE = new ConcurrentHashMap<>(32);
    private static final AtomicInteger FLUID_ID_CACHE_SIZE = new AtomicInteger();

    private static final class SectionScratch {
        int[] packBuf = new int[4096];
        final int[] remapBuf = new int[256];
        final Tag[] entryTags = new Tag[256];
        int[] usedOldIds = new int[512];
        long[] packedLongs = new long[1024];
        final Int2IntOpenHashMap globalRemap = createGlobalRemap();

        private static Int2IntOpenHashMap createGlobalRemap() {
            Int2IntOpenHashMap m = new Int2IntOpenHashMap(512);
            m.defaultReturnValue(-1);
            return m;
        }
    }

    private static final ThreadLocal<SectionScratch> SECTION_SCRATCH =
            ThreadLocal.withInitial(SectionScratch::new);

    private static final Class<?> ATTACHMENT_TARGET_IMPL;
    private static final MethodHandle CHUNK_HAS_PERSISTENT_ATTACHMENTS;
    private static final MethodHandle CHUNK_GET_ATTACHMENTS;
    private static final Field[] SERIALIZED_ATTACHMENT_FIELDS;
    private static final boolean CHUNKING$FOREIGN_SERIALIZER_MOD;

    static {
        Class<?> implClass = null;
        MethodHandle hasPersistent = null;
        MethodHandle getAttachments = null;
        try {
            implClass = Class.forName(
                    "net.fabricmc.fabric.impl.attachment.AttachmentTargetImpl",
                    false,
                    DirectChunkEncoder.class.getClassLoader());
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            try {
                hasPersistent = lookup.findVirtual(
                        implClass,
                        "fabric_hasPersistentAttachments",
                        MethodType.methodType(boolean.class));
            } catch (NoSuchMethodException | IllegalAccessException ignored) {
            }
            if (hasPersistent == null) {
                try {
                    getAttachments = lookup.findVirtual(
                            implClass,
                            "fabric_getAttachments",
                            MethodType.methodType(Map.class));
                } catch (NoSuchMethodException | IllegalAccessException ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        ATTACHMENT_TARGET_IMPL = implClass;
        CHUNK_HAS_PERSISTENT_ATTACHMENTS = hasPersistent;
        CHUNK_GET_ATTACHMENTS = getAttachments;

        ArrayList<Field> found = new ArrayList<>(2);
        try {
            for (Field f : SerializableChunkData.class.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                if (f.getName().toLowerCase(Locale.ROOT).contains("attachment")) {
                    f.setAccessible(true);
                    found.add(f);
                }
            }
        } catch (Throwable ignored) {
        }
        SERIALIZED_ATTACHMENT_FIELDS = found.isEmpty() ? new Field[0] : found.toArray(new Field[0]);
        CHUNKING$FOREIGN_SERIALIZER_MOD = detectForeignSerializerMod();
    }

    private static boolean detectForeignSerializerMod() {
        try {
            RecordComponent[] components = SerializableChunkData.class.getRecordComponents();
            Set<String> allowedFields = new HashSet<>();
            if (components != null) {
                for (RecordComponent rc : components) {
                    allowedFields.add(rc.getName());
                }
            }
            for (Field f : SerializableChunkData.class.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                String name = f.getName();
                if (allowedFields.contains(name) || isKnownCompatibleField(name)) {
                    continue;
                }
                LOGGER.info(
                        "DirectChunkEncoder disabled: detected foreign field '{}' on SerializableChunkData",
                        name);
                return true;
            }
        } catch (Throwable t) {
            LOGGER.info("DirectChunkEncoder disabled: failed to inspect SerializableChunkData fields", t);
            return true;
        }
        try {
            for (Method m : SerializableChunkData.class.getDeclaredMethods()) {
                org.spongepowered.asm.mixin.transformer.meta.MixinMerged merged =
                        m.getAnnotation(org.spongepowered.asm.mixin.transformer.meta.MixinMerged.class);
                if (merged != null) {
                    String mixinCls = merged.mixin();
                    if (ModCompat.isInterfaceMixin(SerializableChunkData.class, mixinCls)) {
                        continue;
                    }
                    if (!ModCompat.isMixinBehavioralMethod(m.getName(), "write")) {
                        continue;
                    }
                    if (isForeignSerializerMixin(mixinCls)) {
                        LOGGER.info(
                                "DirectChunkEncoder disabled: detected foreign mixin '{}' (method '{}') on SerializableChunkData",
                                mixinCls,
                                m.getName());
                        return true;
                    }
                } else if (isForeignMixinMethodName(m.getName())) {
                    LOGGER.info(
                            "DirectChunkEncoder disabled: detected foreign mixin method '{}' on SerializableChunkData",
                            m.getName());
                    return true;
                }
            }
        } catch (Throwable t) {
            LOGGER.info("DirectChunkEncoder disabled: failed to inspect SerializableChunkData methods", t);
            return true;
        }
        return false;
    }

    public static boolean isKnownCompatibleField(String fieldName) {
        if (fieldName == null || fieldName.isEmpty()) {
            return false;
        }
        return "fabric_attachments".equals(fieldName)
                || fieldName.toLowerCase(Locale.ROOT).contains("attachment")
                || "scalablelux$blocklight".equals(fieldName)
                || "scalablelux$skylight".equals(fieldName)
                || "scalablelux$actuallyCorrect".equals(fieldName);
    }

    public static boolean isForeignSerializerMixin(String mixinClassName) {
        if (mixinClassName == null || mixinClassName.isEmpty()) {
            return false;
        }
        return !mixinClassName.startsWith("com.chunking.")
                && !mixinClassName.startsWith("net.fabricmc.fabric.mixin.attachment.")
                && !mixinClassName.equals("net.fabricmc.fabric.mixin.registry.sync.SerializableChunkDataMixin")
                && !mixinClassName.equals("ca.spottedleaf.starlight.mixin.common.world.SerializableChunkDataMixin");
    }

    public static boolean isForeignMixinMethodName(String name) {
        if (name.startsWith("chunking$")
                || name.contains("$chunking$")
                || name.startsWith("mixinextras$bridge$")
                || name.toLowerCase(Locale.ROOT).contains("attachment")) {
            return false;
        }
        for (String prefix : MIXIN_INJECTION_PREFIXES) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private DirectChunkEncoder() {}

    public static boolean hasChunkAttachments(ChunkAccess chunk) {
        if (chunk == null || ATTACHMENT_TARGET_IMPL == null || !ATTACHMENT_TARGET_IMPL.isInstance(chunk)) {
            return false;
        }
        try {
            if (CHUNK_HAS_PERSISTENT_ATTACHMENTS != null) {
                return (boolean) CHUNK_HAS_PERSISTENT_ATTACHMENTS.invoke(chunk);
            }
            if (CHUNK_GET_ATTACHMENTS != null) {
                Map<?, ?> map = (Map<?, ?>) CHUNK_GET_ATTACHMENTS.invoke(chunk);
                return map != null && !map.isEmpty();
            }
        } catch (Throwable ignored) {
            return true;
        }
        return false;
    }

    public static boolean hasSerializedAttachments(SerializableChunkData data) {
        if (data == null || SERIALIZED_ATTACHMENT_FIELDS.length == 0) {
            return false;
        }
        for (int i = 0; i < SERIALIZED_ATTACHMENT_FIELDS.length; i++) {
            try {
                Object val = SERIALIZED_ATTACHMENT_FIELDS[i].get(data);
                if (val == null) {
                    continue;
                }
                if (val instanceof Map<?, ?> m) {
                    if (!m.isEmpty()) {
                        return true;
                    }
                } else if (val instanceof Collection<?> c) {
                    if (!c.isEmpty()) {
                        return true;
                    }
                } else if (val instanceof CompoundTag tag) {
                    if (!tag.isEmpty()) {
                        return true;
                    }
                } else {
                    return true;
                }
            } catch (Throwable ignored) {
                return true;
            }
        }
        return false;
    }

    // null = use vanilla write() fallback
    public static byte[] tryEncodeDeflateFrame(SerializableChunkData data) {
        if (CHUNKING$FOREIGN_SERIALIZER_MOD
                || data == null
                || RegionFileVersion.getSelected() != RegionFileVersion.VERSION_DEFLATE) {
            return null;
        }
        if (data.blendingData() != null || data.retroGen() != null) {
            if (HotPathAudit.ENABLED) {
                HotPathAudit.DIRECT_ENCODER_FALLBACKS.increment();
            }
            return null;
        }
        if (hasSerializedAttachments(data)) {
            return null;
        }
        UpgradeData upgradeData = data.upgradeData();
        if (upgradeData != null && !upgradeData.isEmpty()) {
            return null;
        }
        ChunkPos chunkPos = data.chunkPos();
        ChunkStatus chunkStatus = data.chunkStatus();
        if (chunkPos == null
                || chunkStatus == null
                || data.sectionData() == null
                || data.blockEntities() == null
                || data.packedTicks() == null
                || data.postProcessingSections() == null
                || data.heightmaps() == null
                || data.structureData() == null) {
            return null;
        }
        String statusKey = resolveStatusKey(chunkStatus);
        if (statusKey == null) {
            return null;
        }
        int dataVersion = SharedConstants.getCurrentVersion().dataVersion().version();
        byte[] frame = EncodedCache.encodeDirectDeflateFrame(dos -> writeChunkRoot(dos, data, statusKey, dataVersion));
        if (HotPathAudit.ENABLED) {
            if (frame != null) {
                HotPathAudit.DIRECT_ENCODER_HITS.increment();
            } else {
                HotPathAudit.DIRECT_ENCODER_FALLBACKS.increment();
            }
        }
        return frame;
    }

    private static boolean writeChunkRoot(
            DataOutputStream dos,
            SerializableChunkData data,
            String statusKey,
            int dataVersion
    ) throws IOException {
        ChunkPos pos = data.chunkPos();

        // unnamed root compound header to match NbtIo.write
        dos.writeByte(Tag.TAG_COMPOUND);
        dos.writeUTF("");

        writeIntEntry(dos, "DataVersion", dataVersion);
        writeIntEntry(dos, "xPos", pos.x());
        writeIntEntry(dos, "yPos", data.minSectionY());
        writeIntEntry(dos, "zPos", pos.z());
        writeLongEntry(dos, "LastUpdate", data.lastUpdateTime());
        writeLongEntry(dos, "InhabitedTime", data.inhabitedTime());
        writeStringEntry(dos, "Status", statusKey);

        if (!writeSections(dos, data.sectionData(), data.noiseBiomeChunk())) {
            return false;
        }

        if (data.lightCorrect()) {
            writeByteEntry(dos, "isLightOn", (byte) 1);
        }

        if (!writeCompoundListEntry(dos, "block_entities", data.blockEntities())) {
            return false;
        }

        // entities & carving_mask are PROTOCHUNK-only
        if (data.chunkStatus().getChunkType() == ChunkType.PROTOCHUNK) {
            List<CompoundTag> entities = data.entities();
            if (entities == null || !writeCompoundListEntry(dos, "entities", entities)) {
                return false;
            }
            long[] carvingMask = com.chunking.engine.version.McCompat.carvingMask(data);
            if (carvingMask != null) {
                writeLongArrayEntry(dos, "carving_mask", carvingMask, carvingMask.length);
            }
        }

        ChunkAccess.PackedTicks packedTicks = data.packedTicks();
        if (!writeTickListEntry(dos, "block_ticks", packedTicks.blocks(), BuiltInRegistries.BLOCK,
                BLOCK_ID_CACHE, BLOCK_ID_CACHE_SIZE)) {
            return false;
        }
        if (!writeTickListEntry(dos, "fluid_ticks", packedTicks.fluids(), BuiltInRegistries.FLUID,
                FLUID_ID_CACHE, FLUID_ID_CACHE_SIZE)) {
            return false;
        }

        writePostProcessing(dos, data.postProcessingSections());

        writeHeightmaps(dos, data.heightmaps());

        dos.writeByte(Tag.TAG_COMPOUND);
        dos.writeUTF("structures");
        data.structureData().write(dos);

        dos.writeByte(Tag.TAG_END);
        return true;
    }

    private static boolean writeSections(
            DataOutputStream dos,
            List<SerializableChunkData.SectionData> sections,
            net.minecraft.world.level.biome.NoiseBiomeChunk noiseBiomeChunk
    ) throws IOException {
        int emitted = 0;
        for (int i = 0, n = sections.size(); i < n; i++) {
            SerializableChunkData.SectionData s = sections.get(i);
            if (s != null && (s.chunkSection() != null || s.blockLight() != null || s.skyLight() != null)) {
                emitted++;
            }
        }

        dos.writeByte(Tag.TAG_LIST);
        dos.writeUTF("sections");
        dos.writeByte(emitted == 0 ? Tag.TAG_END : Tag.TAG_COMPOUND);
        dos.writeInt(emitted);

        if (emitted == 0) {
            return true;
        }

        SectionScratch scratch = SECTION_SCRATCH.get();
        for (int i = 0, n = sections.size(); i < n; i++) {
            SerializableChunkData.SectionData s = sections.get(i);
            if (s == null) {
                continue;
            }
            LevelChunkSection chunkSection = s.chunkSection();
            DataLayer blockLight = s.blockLight();
            DataLayer skyLight = s.skyLight();
            if (chunkSection == null && blockLight == null && skyLight == null) {
                continue;
            }

            if (chunkSection != null) {
                PalettedContainer<BlockState> states = chunkSection.getStates();
                PalettedContainerRO<Holder<Biome>> biomesRo = chunkSection.getBiomes();
                if (states == null || !(biomesRo instanceof PalettedContainer<?>)) {
                    return false;
                }
                @SuppressWarnings("unchecked")
                PalettedContainer<Holder<Biome>> biomes = (PalettedContainer<Holder<Biome>>) biomesRo;

                dos.writeByte(Tag.TAG_COMPOUND);
                dos.writeUTF("block_states");
                if (!writePalettedContainer(dos, states, true, scratch)) {
                    return false;
                }

                dos.writeByte(Tag.TAG_COMPOUND);
                dos.writeUTF("biomes");
                if (!writePalettedContainer(dos, biomes, false, scratch)) {
                    return false;
                }

                if (noiseBiomeChunk != null) {
                    PalettedContainerRO<Holder<Biome>> nbRo = noiseBiomeChunk.getSection(s.y());
                    if (nbRo != null) {
                        if (!(nbRo instanceof PalettedContainer<?>)) {
                            if (HotPathAudit.ENABLED && HotPathAudit.DIRECT_ENCODER_FALLBACKS.sum() == 0L) {
                                LOGGER.info("[Chunking] DirectChunkEncoder noiseBiome section not PalettedContainer: {}",
                                        nbRo.getClass().getName());
                            }
                            return false;
                        }
                        @SuppressWarnings("unchecked")
                        PalettedContainer<Holder<Biome>> nb = (PalettedContainer<Holder<Biome>>) nbRo;
                        dos.writeByte(Tag.TAG_COMPOUND);
                        dos.writeUTF("noise_biomes");
                        if (!writePalettedContainer(dos, nb, false, scratch)) {
                            return false;
                        }
                    }
                }
            }

            if (blockLight != null) {
                byte[] blData = com.chunking.engine.lighting.LightMaps.snapshotDataLayerBytes(blockLight);
                if (blData == null) {
                    return false;
                }
                writeByteArrayEntry(dos, "BlockLight", blData);
            }

            if (skyLight != null) {
                byte[] slData = com.chunking.engine.lighting.LightMaps.snapshotDataLayerBytes(skyLight);
                if (slData == null) {
                    return false;
                }
                writeByteArrayEntry(dos, "SkyLight", slData);
            }

            writeByteEntry(dos, "Y", (byte) s.y());
            dos.writeByte(Tag.TAG_END);
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static <T> boolean writePalettedContainer(
            DataOutputStream dos,
            PalettedContainer<T> container,
            boolean isBlockState,
            SectionScratch scratch
    ) throws IOException {
        if ((Object) container instanceof PalettedContainerAccess<?> rawAcc) {
            PalettedContainerAccess<T> acc = (PalettedContainerAccess<T>) rawAcc;
            Strategy<T> strategy = acc.chunking$strategy();
            if (strategy == null) {
                return false;
            }
            container.acquire();
            try {
                PalettedDataAccess<T> d = acc.chunking$dataAccess();
                if (d == null) {
                    return false;
                }
                return writePalettedContainerCore(
                        dos, strategy, d.chunking$storage(), d.chunking$palette(),
                        isBlockState, true, scratch);
            } finally {
                container.release();
            }
        }
        Strategy<T> strategy = ReflectFallback.getStrategy(container);
        if (strategy == null) {
            return false;
        }
        container.acquire();
        try {
            Object dataObj = ReflectFallback.getData(container);
            if (dataObj == null) {
                return false;
            }
            BitStorage storage = ReflectFallback.getStorage(dataObj);
            Palette<T> oldPal = ReflectFallback.getPalette(dataObj);
            return writePalettedContainerCore(
                    dos, strategy, storage, oldPal, isBlockState, false, scratch);
        } finally {
            container.release();
        }
    }

    private static <T> boolean writePalettedContainerCore(
            DataOutputStream dos,
            Strategy<T> strategy,
            BitStorage storage,
            Palette<T> oldPal,
            boolean isBlockState,
            boolean useStrategyAccessor,
            SectionScratch scratch
    ) throws IOException {
        if (storage == null || oldPal == null) {
            return false;
        }
        int oldSize = oldPal.getSize();
        if (oldSize <= 0) {
            return false;
        }

        // single-value container
        if (storage instanceof ZeroBitStorage || oldSize == 1) {
            Tag singleTag = encodeEntry(oldPal.valueFor(0), isBlockState);
            if (singleTag == null) {
                return false;
            }
            writeSingleEntryPalette(dos, singleTag, isBlockState);
            dos.writeByte(Tag.TAG_END);
            return true;
        }

        boolean isDenseLocal = ModCompat.isDenseLocalPalette(oldPal);
        boolean isGlobal = oldPal instanceof GlobalPalette;
        if (!isDenseLocal && !isGlobal) {
            return false;
        }

        int entryCount = strategy.entryCount();

        // skip unpack if <=64 and all ids used
        if (oldSize <= 64
                && storage instanceof SimpleBitStorage sbs
                && isDenseLocal) {
            int bits = sbs.getBits();
            if (bits > 0 && bits <= 64) {
                long[] raw = sbs.getRaw();
                int valuesPerLong = 64 / bits;
                long valueMask = bits == 64 ? -1L : ((1L << bits) - 1L);
                long fullMask = oldSize == 64 ? -1L : ((1L << oldSize) - 1L);
                long usedMask = 0L;
                int remaining = entryCount;
                boolean exactFull = oldSize == (1 << bits);
                for (int word = 0, nWords = raw.length; word < nWords && remaining > 0; word++) {
                    long v = raw[word];
                    int limit = Math.min(valuesPerLong, remaining);
                    for (int k = 0; k < limit; k++) {
                        int oldId = (int) (v & valueMask);
                        if (oldId < 0 || oldId >= oldSize) {
                            return false;
                        }
                        usedMask |= (1L << oldId);
                        v >>>= bits;
                    }
                    remaining -= limit;
                    if (exactFull && usedMask == fullMask) {
                        break;
                    }
                }
                if (usedMask == fullMask) {
                    Configuration cfg = getConfigForPaletteSize(strategy, oldSize, useStrategyAccessor);
                    if (bits == cfg.bitsInStorage()) {
                        Tag[] entryTags = scratch.entryTags;
                        int writtenTags = 0;
                        for (int id = 0; id < oldSize; id++) {
                            Tag t = encodeEntry(oldPal.valueFor(id), isBlockState);
                            if (t == null) {
                                Arrays.fill(entryTags, 0, writtenTags, null);
                                return false;
                            }
                            entryTags[writtenTags++] = t;
                        }
                        writePaletteListAndClear(dos, entryTags, oldSize, isBlockState);
                        writeLongArrayEntry(dos, "data", raw, raw.length);
                        dos.writeByte(Tag.TAG_END);
                        return true;
                    }
                }
            }
        }

        int[] buf = scratch.packBuf;
        if (buf.length < entryCount) {
            buf = new int[entryCount];
            scratch.packBuf = buf;
        }
        storage.unpack(buf);

        if (oldSize > 256 || oldPal instanceof GlobalPalette) {
            return writeLargeOrGlobal(dos, strategy, oldPal, buf, entryCount, scratch, isBlockState, useStrategyAccessor);
        }

        // <=256 palette, may have unused ids or fewer bits
        int[] remap = scratch.remapBuf;
        Arrays.fill(remap, 0, oldSize, 0);
        int usedCount = 0;
        boolean exactFull = oldSize == (1 << storage.getBits());
        for (int i = 0; i < entryCount; i++) {
            int oldId = buf[i];
            if (oldId < 0 || oldId >= oldSize) {
                return false;
            }
            if (remap[oldId] == 0) {
                remap[oldId] = 1;
                if (++usedCount == oldSize && exactFull) {
                    break;
                }
            }
        }

        if (usedCount == 1) {
            int singleId = 0;
            for (int id = 0; id < oldSize; id++) {
                if (remap[id] != 0) {
                    singleId = id;
                    break;
                }
            }
            Tag singleTag = encodeEntry(oldPal.valueFor(singleId), isBlockState);
            if (singleTag == null) {
                return false;
            }
            writeSingleEntryPalette(dos, singleTag, isBlockState);
            dos.writeByte(Tag.TAG_END);
            return true;
        }

        Tag[] entryTags = scratch.entryTags;
        int writtenTags = 0;
        if (usedCount == oldSize) {
            for (int id = 0; id < oldSize; id++) {
                Tag t = encodeEntry(oldPal.valueFor(id), isBlockState);
                if (t == null) {
                    Arrays.fill(entryTags, 0, writtenTags, null);
                    return false;
                }
                entryTags[writtenTags++] = t;
            }
        } else {
            int nextId = 0;
            for (int oldId = 0; oldId < oldSize; oldId++) {
                if (remap[oldId] != 0) {
                    Tag t = encodeEntry(oldPal.valueFor(oldId), isBlockState);
                    if (t == null) {
                        Arrays.fill(entryTags, 0, writtenTags, null);
                        return false;
                    }
                    entryTags[nextId] = t;
                    writtenTags = nextId + 1;
                    remap[oldId] = nextId++;
                }
            }
        }

        writePaletteListAndClear(dos, entryTags, usedCount, isBlockState);

        Configuration cfg = getConfigForPaletteSize(strategy, usedCount, useStrategyAccessor);
        int bits = cfg.bitsInStorage();
        if (bits > 0) {
            if (usedCount == oldSize && bits == storage.getBits() && storage instanceof SimpleBitStorage) {
                long[] raw = storage.getRaw();
                writeLongArrayEntry(dos, "data", raw, raw.length);
            } else {
                if (usedCount != oldSize) {
                    for (int i = 0; i < entryCount; i++) {
                        buf[i] = remap[buf[i]];
                    }
                }
                int packedLen = packBitsIntoScratch(bits, entryCount, buf, scratch);
                writeLongArrayEntry(dos, "data", scratch.packedLongs, packedLen);
            }
        }
        dos.writeByte(Tag.TAG_END);
        return true;
    }

    private static <T> boolean writeLargeOrGlobal(
            DataOutputStream dos,
            Strategy<T> strategy,
            Palette<T> oldPal,
            int[] buf,
            int entryCount,
            SectionScratch scratch,
            boolean isBlockState,
            boolean useStrategyAccessor
    ) throws IOException {
        Int2IntOpenHashMap map = scratch.globalRemap;
        map.clear();
        int[] usedOldIds = scratch.usedOldIds;
        if (usedOldIds.length < entryCount) {
            usedOldIds = new int[entryCount];
            scratch.usedOldIds = usedOldIds;
        }
        int usedCount = 0;
        int lastOld = -1;
        int lastNew = -1;
        for (int i = 0; i < entryCount; i++) {
            int oldId = buf[i];
            int newId;
            if (oldId == lastOld) {
                newId = lastNew;
            } else {
                newId = map.get(oldId);
                if (newId < 0) {
                    newId = usedCount++;
                    usedOldIds[newId] = oldId;
                    map.put(oldId, newId);
                }
                lastOld = oldId;
                lastNew = newId;
            }
            buf[i] = newId;
        }

        Tag[] resolved = new Tag[usedCount];
        for (int i = 0; i < usedCount; i++) {
            Tag t = encodeEntry(oldPal.valueFor(usedOldIds[i]), isBlockState);
            if (t == null) {
                return false;
            }
            resolved[i] = t;
        }

        writePaletteListAndClear(dos, resolved, usedCount, isBlockState);
        if (usedCount > 1) {
            Configuration cfg = getConfigForPaletteSize(strategy, usedCount, useStrategyAccessor);
            int bits = cfg.bitsInStorage();
            if (bits > 0) {
                int packedLen = packBitsIntoScratch(bits, entryCount, buf, scratch);
                writeLongArrayEntry(dos, "data", scratch.packedLongs, packedLen);
            }
        }
        dos.writeByte(Tag.TAG_END);
        return true;
    }

    private static int packBitsIntoScratch(int bits, int entryCount, int[] values, SectionScratch scratch) {
        int valuesPerLong = 64 / bits;
        int len = (entryCount + valuesPerLong - 1) / valuesPerLong;
        long[] data = scratch.packedLongs;
        if (data.length < len) {
            data = new long[len];
            scratch.packedLongs = data;
        }
        long mask = (1L << bits) - 1L;
        int idx = 0;
        for (int word = 0; word < len; word++) {
            long acc = 0L;
            int shift = 0;
            int limit = Math.min(valuesPerLong, entryCount - idx);
            for (int k = 0; k < limit; k++) {
                acc |= ((long) values[idx++] & mask) << shift;
                shift += bits;
            }
            data[word] = acc;
        }
        return len;
    }

    private static void writeSingleEntryPalette(DataOutputStream dos, Tag tag, boolean isBlockState) throws IOException {
        dos.writeByte(Tag.TAG_LIST);
        dos.writeUTF("palette");
        dos.writeByte(isBlockState ? Tag.TAG_COMPOUND : Tag.TAG_STRING);
        dos.writeInt(1);
        if (isBlockState) {
            ((CompoundTag) tag).write(dos);
        } else {
            dos.writeUTF(((StringTag) tag).value());
        }
    }

    private static void writePaletteListAndClear(
            DataOutputStream dos,
            Tag[] tags,
            int count,
            boolean isBlockState
    ) throws IOException {
        dos.writeByte(Tag.TAG_LIST);
        dos.writeUTF("palette");
        dos.writeByte(count == 0 ? Tag.TAG_END : (isBlockState ? Tag.TAG_COMPOUND : Tag.TAG_STRING));
        dos.writeInt(count);
        if (isBlockState) {
            for (int i = 0; i < count; i++) {
                ((CompoundTag) tags[i]).write(dos);
                tags[i] = null;
            }
        } else {
            for (int i = 0; i < count; i++) {
                dos.writeUTF(((StringTag) tags[i]).value());
                tags[i] = null;
            }
        }
    }

    private static boolean writeCompoundListEntry(
            DataOutputStream dos,
            String name,
            List<CompoundTag> list
    ) throws IOException {
        int n = list.size();
        dos.writeByte(Tag.TAG_LIST);
        dos.writeUTF(name);
        dos.writeByte(n == 0 ? Tag.TAG_END : Tag.TAG_COMPOUND);
        dos.writeInt(n);
        for (int i = 0; i < n; i++) {
            CompoundTag ct = list.get(i);
            if (ct == null) {
                return false;
            }
            ct.write(dos);
        }
        return true;
    }

    private static <T> boolean writeTickListEntry(
            DataOutputStream dos,
            String name,
            List<SavedTick<T>> ticks,
            DefaultedRegistry<T> registry,
            ConcurrentHashMap<T, String> cache,
            AtomicInteger cacheSize
    ) throws IOException {
        if (ticks == null) {
            return false;
        }
        int n = ticks.size();
        dos.writeByte(Tag.TAG_LIST);
        dos.writeUTF(name);
        dos.writeByte(n == 0 ? Tag.TAG_END : Tag.TAG_COMPOUND);
        dos.writeInt(n);
        for (int i = 0; i < n; i++) {
            SavedTick<T> tick = ticks.get(i);
            if (tick == null) {
                return false;
            }
            String id = resolveRegistryId(tick.type(), registry, cache, cacheSize);
            BlockPos pos = tick.pos();
            TickPriority priority = tick.priority();
            if (id == null || pos == null || priority == null) {
                return false;
            }
            writeStringEntry(dos, "i", id);
            writeIntEntry(dos, "x", pos.getX());
            writeIntEntry(dos, "y", pos.getY());
            writeIntEntry(dos, "z", pos.getZ());
            writeIntEntry(dos, "t", tick.delay());
            writeIntEntry(dos, "p", priority.getValue());
            dos.writeByte(Tag.TAG_END);
        }
        return true;
    }

    private static void writePostProcessing(DataOutputStream dos, ShortList[] offsets) throws IOException {
        int outerLen = offsets.length;
        dos.writeByte(Tag.TAG_LIST);
        dos.writeUTF("PostProcessing");
        dos.writeByte(outerLen == 0 ? Tag.TAG_END : Tag.TAG_LIST);
        dos.writeInt(outerLen);
        for (int i = 0; i < outerLen; i++) {
            ShortList list = offsets[i];
            int innerLen = list != null ? list.size() : 0;
            dos.writeByte(innerLen == 0 ? Tag.TAG_END : Tag.TAG_SHORT);
            dos.writeInt(innerLen);
            for (int j = 0; j < innerLen; j++) {
                dos.writeShort(list.getShort(j));
            }
        }
    }

    private static void writeHeightmaps(DataOutputStream dos, Map<Heightmap.Types, long[]> heightmaps) throws IOException {
        dos.writeByte(Tag.TAG_COMPOUND);
        dos.writeUTF("Heightmaps");
        for (Map.Entry<Heightmap.Types, long[]> entry : heightmaps.entrySet()) {
            long[] arr = entry.getValue();
            if (arr != null) {
                writeLongArrayEntry(dos, entry.getKey().getSerializationKey(), arr, arr.length);
            }
        }
        dos.writeByte(Tag.TAG_END);
    }

    private static void writeByteEntry(DataOutputStream dos, String name, byte value) throws IOException {
        dos.writeByte(Tag.TAG_BYTE);
        dos.writeUTF(name);
        dos.writeByte(value);
    }

    private static void writeIntEntry(DataOutputStream dos, String name, int value) throws IOException {
        dos.writeByte(Tag.TAG_INT);
        dos.writeUTF(name);
        dos.writeInt(value);
    }

    private static void writeLongEntry(DataOutputStream dos, String name, long value) throws IOException {
        dos.writeByte(Tag.TAG_LONG);
        dos.writeUTF(name);
        dos.writeLong(value);
    }

    private static void writeStringEntry(DataOutputStream dos, String name, String value) throws IOException {
        dos.writeByte(Tag.TAG_STRING);
        dos.writeUTF(name);
        dos.writeUTF(value);
    }

    private static void writeByteArrayEntry(DataOutputStream dos, String name, byte[] data) throws IOException {
        dos.writeByte(Tag.TAG_BYTE_ARRAY);
        dos.writeUTF(name);
        dos.writeInt(data.length);
        dos.write(data, 0, data.length);
    }

    private static void writeLongArrayEntry(DataOutputStream dos, String name, long[] data, int len) throws IOException {
        dos.writeByte(Tag.TAG_LONG_ARRAY);
        dos.writeUTF(name);
        dos.writeInt(len);
        if (EncodedCache.tryWriteLongArrayDirect(dos, data, len)) {
            return;
        }
        for (int i = 0; i < len; i++) {
            dos.writeLong(data[i]);
        }
    }

    private static String resolveStatusKey(ChunkStatus status) {
        String cached = STATUS_ID_CACHE.get(status);
        if (cached != null) {
            return cached;
        }
        Identifier id = BuiltInRegistries.CHUNK_STATUS.getKey(status);
        if (id == null) {
            return null;
        }
        String str = id.toString();
        STATUS_ID_CACHE.putIfAbsent(status, str);
        return str;
    }

    private static <T> String resolveRegistryId(
            T value,
            DefaultedRegistry<T> registry,
            ConcurrentHashMap<T, String> cache,
            AtomicInteger sizeCounter
    ) {
        if (value == null) {
            return null;
        }
        String cached = cache.get(value);
        if (cached != null) {
            return cached;
        }
        Identifier id = registry.getKey(value);
        if (id == null) {
            return null;
        }
        String str = id.toString();
        if (sizeCounter.get() < MAX_ID_CACHE && cache.putIfAbsent(value, str) == null) {
            sizeCounter.incrementAndGet();
        }
        return str;
    }

    private static Configuration getConfigForPaletteSize(
            Strategy<?> strategy,
            int size,
            boolean useStrategyAccessor
    ) {
        if (useStrategyAccessor && (Object) strategy instanceof StrategyAccessor sAcc) {
            return sAcc.chunking$getConfigForPaletteSize(size);
        }
        return ReflectFallback.getConfigForPaletteSize(strategy, size);
    }

    @SuppressWarnings("unchecked")
    private static Tag encodeEntry(Object entry, boolean isBlockState) {
        if (isBlockState) {
            return SectionWriter.getBlockStateTag((BlockState) entry);
        }
        return SectionWriter.getBiomeTag((Holder<Biome>) entry);
    }

    private static final class ReflectFallback {
        private static final Field STRATEGY_FIELD;
        private static final Field DATA_FIELD;
        private static final Field STORAGE_FIELD;
        private static final Field PALETTE_FIELD;
        private static final Method CONFIG_FOR_PALETTE_SIZE_METHOD;

        static {
            try {
                STRATEGY_FIELD = PalettedContainer.class.getDeclaredField("strategy");
                STRATEGY_FIELD.setAccessible(true);
                DATA_FIELD = PalettedContainer.class.getDeclaredField("data");
                DATA_FIELD.setAccessible(true);
                Class<?> dataClass = Class.forName("net.minecraft.world.level.chunk.PalettedContainer$Data");
                STORAGE_FIELD = dataClass.getDeclaredField("storage");
                STORAGE_FIELD.setAccessible(true);
                PALETTE_FIELD = dataClass.getDeclaredField("palette");
                PALETTE_FIELD.setAccessible(true);
                CONFIG_FOR_PALETTE_SIZE_METHOD = Strategy.class.getDeclaredMethod("getConfigurationForPaletteSize", int.class);
                CONFIG_FOR_PALETTE_SIZE_METHOD.setAccessible(true);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Failed to initialize PalettedContainer reflection fallback", e);
            }
        }

        @SuppressWarnings("unchecked")
        static <T> Strategy<T> getStrategy(PalettedContainer<T> container) {
            try {
                return (Strategy<T>) STRATEGY_FIELD.get(container);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }

        static Object getData(PalettedContainer<?> container) {
            try {
                return DATA_FIELD.get(container);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }

        static BitStorage getStorage(Object data) {
            try {
                return (BitStorage) STORAGE_FIELD.get(data);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }

        @SuppressWarnings("unchecked")
        static <T> Palette<T> getPalette(Object data) {
            try {
                return (Palette<T>) PALETTE_FIELD.get(data);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }

        static Configuration getConfigForPaletteSize(Strategy<?> strategy, int size) {
            try {
                return (Configuration) CONFIG_FOR_PALETTE_SIZE_METHOD.invoke(strategy, size);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
