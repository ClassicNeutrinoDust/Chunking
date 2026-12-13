package com.chunking.engine.tests;

import com.chunking.engine.io.DirectChunkEncoder;
import com.chunking.engine.io.FrameCache;
import com.chunking.engine.io.TickNbt;
import com.chunking.engine.io.SectionReader;
import com.chunking.engine.io.SectionWriter;
import com.chunking.engine.io.EncodedCache;
import com.chunking.engine.io.RegionKinds;
import com.chunking.engine.scheduler.FrameGuard;
import com.chunking.engine.scheduler.FrameGuardProbe;
import com.chunking.engine.chunk.HolderTable;
import com.chunking.engine.chunk.SectionCounts;
import com.chunking.engine.base.util.FastLongSet;
import com.chunking.engine.chunk.TrackedHolders;
import com.mojang.serialization.Codec;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.shorts.ShortArrayList;
import it.unimi.dsi.fastutil.shorts.ShortList;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.IdMapper;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.Configuration;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.HashMapPalette;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.blending.BlendingData;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.TickPriority;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static com.chunking.engine.tests.TestAssertions.assertTrue;

/**
 * Section NBT encoding, region I/O decoding, and SavedTick/bit-pack tests (suites 5, 8, 9).
 */
public final class IoTests {
    private IoTests() {}

    public static void runAll() throws Exception {
        testFastSectionNbtEncoderParity();
        testDirectChunkEncoderParity();
        testRegionIoAndSectionDecodeParity();
        testSavedTickNbtAndBitPackHelpers();
    }
    public static void testFastSectionNbtEncoderParity() throws Exception {
        HolderLookup.Provider registries = VanillaRegistries.createLookup();
        HolderLookup.RegistryLookup<Biome> biomeLookup = registries.lookupOrThrow(Registries.BIOME);
        IdMapper<Holder<Biome>> biomeIdMap = new IdMapper<>();
        biomeLookup.listElements().forEach(biomeIdMap::add);

        Strategy<BlockState> blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        Strategy<Holder<Biome>> biomeStrategy = Strategy.createForBiomes(biomeIdMap);
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        Holder<Biome> plainsBiome = biomeLookup.getOrThrow(Biomes.PLAINS);

        Codec<PalettedContainer<BlockState>> blockCodec = PalettedContainer.codecRW(
                BlockState.CODEC, blockStrategy, air);
        Codec<Holder<Biome>> biomeEntryCodec = Identifier.CODEC.xmap(
                id -> biomeLookup.getOrThrow(ResourceKey.create(Registries.BIOME, id)),
                h -> h.unwrapKey().orElseThrow().identifier());
        Codec<PalettedContainer<Holder<Biome>>> biomeCodec = PalettedContainer.codecRW(
                biomeEntryCodec, biomeStrategy, plainsBiome);

        List<BlockState> distinctStates = new ArrayList<>(32);
        for (BlockState s : Block.BLOCK_STATE_REGISTRY) {
            if (distinctStates.size() >= 24) {
                break;
            }
            if (s != air) {
                distinctStates.add(s);
            }
        }
        assertTrue(distinctStates.size() >= 20, "Need at least 20 distinct BlockStates");

        // (a) Single-value BlockState container
        PalettedContainer<BlockState> cSingle = new PalettedContainer<>(stone, blockStrategy);
        assertBlockContainerParity("single-value", cSingle, blockCodec);

        // (b) 4-bit LinearPalette with unused palette entries (usedCount < oldSize)
        PalettedContainer<BlockState> cLinearUnused = new PalettedContainer<>(air, blockStrategy);
        cLinearUnused.getAndSetUnchecked(0, 0, 0, stone);
        cLinearUnused.getAndSetUnchecked(1, 0, 0, distinctStates.get(1));
        cLinearUnused.getAndSetUnchecked(2, 0, 0, distinctStates.get(2));
        cLinearUnused.getAndSetUnchecked(3, 0, 0, distinctStates.get(3));
        cLinearUnused.getAndSetUnchecked(1, 0, 0, stone);
        cLinearUnused.getAndSetUnchecked(2, 0, 0, stone);
        assertBlockContainerParity("linear-unused-entries", cLinearUnused, blockCodec);

        // (c) 5-bit HashMapPalette with 20 distinct BlockStates (usedCount == oldSize && bits == storage.getBits())
        PalettedContainer<BlockState> cHash20 = new PalettedContainer<>(air, blockStrategy);
        for (int i = 0; i < 4096; i++) {
            BlockState v = (i % 21 == 0) ? air : distinctStates.get(i % 20);
            cHash20.getAndSetUnchecked(i & 15, (i >> 8) & 15, (i >> 4) & 15, v);
        }
        assertBlockContainerParity("hashmap-5bit-full", cHash20, blockCodec);

        // Overwrite back down to 3 active states while 20 remain in HashMapPalette (usedCount < oldSize shrinkage from 5-bit)
        for (int i = 0; i < 4096; i++) {
            cHash20.getAndSetUnchecked(i & 15, (i >> 8) & 15, (i >> 4) & 15, distinctStates.get(i & 1));
        }
        assertBlockContainerParity("hashmap-5bit-shrunk", cHash20, blockCodec);

        // (d) Over-allocated 5-bit HashMapPalette with 10 distinct entries (usedCount == oldSize == 10 while storage bits == 5 and target bits == 4)
        int[] overAllocIds = new int[4096];
        for (int i = 0; i < 4096; i++) {
            overAllocIds[i] = i % 10;
        }
        Method cfgMethod = Strategy.class.getDeclaredMethod("getConfigurationForBitCount", int.class);
        cfgMethod.setAccessible(true);
        Configuration cfg5 = (Configuration) cfgMethod.invoke(blockStrategy, 5);
        Palette<BlockState> pal10In5Bit = new HashMapPalette<>(5, distinctStates.subList(0, 10));
        BitStorage storage5 = new SimpleBitStorage(5, 4096, overAllocIds);
        Constructor<PalettedContainer> rawCtor = PalettedContainer.class.getDeclaredConstructor(
                Strategy.class, Configuration.class, BitStorage.class, Palette.class);
        rawCtor.setAccessible(true);
        @SuppressWarnings("unchecked")
        PalettedContainer<BlockState> cOverAlloc = rawCtor.newInstance(blockStrategy, cfg5, storage5, pal10In5Bit);
        assertBlockContainerParity("overalloc-5bit-usedCount==oldSize", cOverAlloc, blockCodec);

        // (e) Biome containers with 1, 4, and 10 distinct biomes
        List<Holder<Biome>> biomeList = new ArrayList<>(12);
        biomeLookup.listElements().limit(12).forEach(biomeList::add);
        assertTrue(biomeList.size() >= 10, "Need at least 10 Overworld/Vanilla biomes");

        PalettedContainer<Holder<Biome>> b1 = new PalettedContainer<>(biomeList.get(0), biomeStrategy);
        assertBiomeContainerParity("biomes-1", b1, biomeCodec);

        PalettedContainer<Holder<Biome>> b4 = new PalettedContainer<>(biomeList.get(0), biomeStrategy);
        for (int i = 0; i < 64; i++) {
            b4.getAndSetUnchecked(i & 3, (i >> 4) & 3, (i >> 2) & 3, biomeList.get(i & 3));
        }
        assertBiomeContainerParity("biomes-4", b4, biomeCodec);

        PalettedContainer<Holder<Biome>> b10 = new PalettedContainer<>(biomeList.get(0), biomeStrategy);
        for (int i = 0; i < 64; i++) {
            b10.getAndSetUnchecked(i & 3, (i >> 4) & 3, (i >> 2) & 3, biomeList.get(i % 10));
        }
        assertBiomeContainerParity("biomes-10", b10, biomeCodec);

        System.out.println("[PASS] 5. Fast Section NBT Encoder Parity: block_states (single/linear/5bit-full/5bit-shrunk/overalloc) & biomes (1/4/10)=OK");
    }

    private static void assertBlockContainerParity(
            String label,
            PalettedContainer<BlockState> pc,
            Codec<PalettedContainer<BlockState>> codec
    ) {
        CompoundTag fastTag = SectionWriter.encodeBlockStates(pc);
        assertTrue(fastTag != null, "Fast block_states encode returned null for " + label);
        net.minecraft.nbt.Tag vanillaTag = codec.encodeStart(NbtOps.INSTANCE, pc).getOrThrow();

        PalettedContainer<BlockState> decodedFast = codec.parse(NbtOps.INSTANCE, fastTag).getOrThrow();
        PalettedContainer<BlockState> decodedVanilla = codec.parse(NbtOps.INSTANCE, vanillaTag).getOrThrow();
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    BlockState expected = decodedVanilla.get(x, y, z);
                    BlockState actual = decodedFast.get(x, y, z);
                    BlockState direct = pc.get(x, y, z);
                    if (actual != expected || actual != direct) {
                        throw new AssertionError("BlockState parity mismatch in " + label + " at (" + x + "," + y + "," + z
                                + "): fast=" + actual + " vanilla=" + expected + " orig=" + direct);
                    }
                }
            }
        }
    }

    private static void assertBiomeContainerParity(
            String label,
            PalettedContainer<Holder<Biome>> pc,
            Codec<PalettedContainer<Holder<Biome>>> codec
    ) {
        CompoundTag fastTag = SectionWriter.encodeBiomes(pc);
        assertTrue(fastTag != null, "Fast biomes encode returned null for " + label);
        net.minecraft.nbt.Tag vanillaTag = codec.encodeStart(NbtOps.INSTANCE, pc).getOrThrow();

        PalettedContainer<Holder<Biome>> decodedFast = codec.parse(NbtOps.INSTANCE, fastTag).getOrThrow();
        PalettedContainer<Holder<Biome>> decodedVanilla = codec.parse(NbtOps.INSTANCE, vanillaTag).getOrThrow();
        for (int y = 0; y < 4; y++) {
            for (int z = 0; z < 4; z++) {
                for (int x = 0; x < 4; x++) {
                    Holder<Biome> expected = decodedVanilla.get(x, y, z);
                    Holder<Biome> actual = decodedFast.get(x, y, z);
                    if (!actual.equals(expected)) {
                        throw new AssertionError("Biome parity mismatch in " + label + " at (" + x + "," + y + "," + z
                                + "): fast=" + actual + " vanilla=" + expected);
                    }
                }
            }
        }
    }

    public static void testRegionIoAndSectionDecodeParity() throws Exception {
        // 1. RegionKinds multi-region & concurrency (100k+ coords, negative + positive + upgrades)
        RegionKinds typeTable = new RegionKinds(16);
        int[] baseCoords = {-2048, -33, -32, -1, 0, 1, 31, 32, 62500};
        for (int bx : baseCoords) {
            for (int bz : baseCoords) {
                long p = ChunkPos.pack(bx, bz);
                assertTrue(typeTable.get(p) == RegionKinds.STATE_UNKNOWN, "Must start UNKNOWN");
                typeTable.setProto(p);
                assertTrue(typeTable.get(p) == RegionKinds.STATE_PROTO, "Must become PROTO");
                typeTable.setFull(p);
                assertTrue(typeTable.get(p) == RegionKinds.STATE_FULL, "Must upgrade to FULL");
            }
        }
        try (ExecutorService exec = Executors.newFixedThreadPool(4)) {
            CompletableFuture<?>[] tasks = new CompletableFuture<?>[4];
            for (int t = 0; t < 4; t++) {
                final int tid = t;
                tasks[t] = CompletableFuture.runAsync(() -> {
                    for (int i = tid; i < 104_000; i += 4) {
                        int cx = 62_300 + (i % 400);
                        int cz = 62_300 + (i / 400);
                        long p = ChunkPos.pack(cx, cz);
                        if ((i & 1) == 0) {
                            typeTable.setFull(p);
                        } else {
                            typeTable.setProto(p);
                        }
                    }
                }, exec);
            }
            CompletableFuture.allOf(tasks).join();
        }
        for (int i = 0; i < 104_000; i += 79) {
            int cx = 62_300 + (i % 400);
            int cz = 62_300 + (i / 400);
            int expected = (i & 1) == 0
                    ? RegionKinds.STATE_FULL
                    : RegionKinds.STATE_PROTO;
            assertTrue(typeTable.get(ChunkPos.pack(cx, cz)) == expected, "Concurrent TypeTable mismatch at " + i);
        }
        typeTable.clear();
        assertTrue(typeTable.get(ChunkPos.pack(62_300, 62_300)) == RegionKinds.STATE_UNKNOWN,
                "TypeTable clear must reset state");

        // 2. FrameCache LRU eviction & get/remove
        FrameCache frameCache = new FrameCache(4);
        byte[] dummyFrame = new byte[]{0, 0, 0, 2, 2, 1};
        for (int i = 0; i < 6; i++) {
            frameCache.put(i, dummyFrame);
        }
        assertTrue(frameCache.size() == 4, "FrameCache must enforce maxEntries=4");
        assertTrue(frameCache.get(0) == null && frameCache.get(1) == null, "Oldest frames must evict");
        assertTrue(frameCache.get(2) == dummyFrame && frameCache.get(5) == dummyFrame, "Recent frames must hit");
        frameCache.remove(2);
        assertTrue(frameCache.get(2) == null && frameCache.size() == 3, "Remove must drop entry");

        // 3. EncodedCache encodeDeflateFrame + decodeDeflateFrame exact NBT round-trip
        CompoundTag sampleNbt = new CompoundTag();
        sampleNbt.putInt("xPos", 62500);
        sampleNbt.putInt("zPos", -12345);
        sampleNbt.putString("Status", "minecraft:full");
        sampleNbt.putLongArray("HeightmapData", new long[]{1L, 0x123456789ABCDEF0L, -1L});
        byte[] frame = EncodedCache.encodeDeflateFrame(sampleNbt);
        assertTrue(frame != null && frame.length > 5, "Deflate frame encoding must succeed");
        CompoundTag roundTripped = EncodedCache.decodeDeflateFrame(frame);
        assertTrue(sampleNbt.equals(roundTripped), "decodeDeflateFrame must produce bit-exact CompoundTag");

        // 4. SectionReader round-trip parity vs vanilla CODEC + 5. Section count helper parity
        HolderLookup.Provider registries = VanillaRegistries.createLookup();
        HolderLookup.RegistryLookup<Biome> biomeLookup = registries.lookupOrThrow(Registries.BIOME);
        IdMapper<Holder<Biome>> biomeIdMap = new IdMapper<>();
        biomeLookup.listElements().forEach(biomeIdMap::add);

        Strategy<BlockState> blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        Strategy<Holder<Biome>> biomeStrategy = Strategy.createForBiomes(biomeIdMap);
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();
        BlockState leaves = Blocks.OAK_LEAVES.defaultBlockState();
        BlockState wheat = Blocks.WHEAT.defaultBlockState();

        PalettedContainer<BlockState> sAir = new PalettedContainer<>(air, blockStrategy);
        PalettedContainer<BlockState> sSolid = new PalettedContainer<>(stone, blockStrategy);
        PalettedContainer<BlockState> sLinear = new PalettedContainer<>(air, blockStrategy);
        for (int i = 0; i < 4096; i++) {
            BlockState v = (i % 7 == 0) ? stone : ((i % 11 == 0) ? water : ((i % 13 == 0) ? leaves : ((i % 17 == 0) ? wheat : air)));
            sLinear.getAndSetUnchecked(i & 15, (i >> 8) & 15, (i >> 4) & 15, v);
        }
        List<BlockState> blockSamples = new ArrayList<>(24);
        for (BlockState bs : Block.BLOCK_STATE_REGISTRY) {
            if (blockSamples.size() >= 22) break;
            if (!bs.isAir()) blockSamples.add(bs);
        }
        PalettedContainer<BlockState> sHash5 = new PalettedContainer<>(air, blockStrategy);
        for (int i = 0; i < 4096; i++) {
            BlockState v = (i % 23 == 0) ? water : ((i % 19 == 0) ? wheat : blockSamples.get(i % 20));
            sHash5.getAndSetUnchecked(i & 15, (i >> 8) & 15, (i >> 4) & 15, v);
        }

        Field dataField = PalettedContainer.class.getDeclaredField("data");
        dataField.setAccessible(true);
        Class<?> dataCls = Class.forName("net.minecraft.world.level.chunk.PalettedContainer$Data");
        Field storageField = dataCls.getDeclaredField("storage");
        storageField.setAccessible(true);
        Field paletteField = dataCls.getDeclaredField("palette");
        paletteField.setAccessible(true);

        PalettedContainer<?>[] blockContainers = new PalettedContainer[]{sAir, sSolid, sLinear, sHash5};
        for (int idx = 0; idx < blockContainers.length; idx++) {
            @SuppressWarnings("unchecked")
            PalettedContainer<BlockState> orig = (PalettedContainer<BlockState>) blockContainers[idx];
            CompoundTag encoded = SectionWriter.encodeBlockStates(orig);
            PalettedContainer<BlockState> decoded = SectionReader.decodeBlockStates(encoded, blockStrategy);
            assertTrue(decoded != null, "Fast block decode must handle container #" + idx);
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        assertTrue(decoded.get(x, y, z) == orig.get(x, y, z), "Block decode mismatch at #" + idx);
                    }
                }
            }
            int[] expCounts = new int[4];
            orig.count((bs, cnt) -> {
                if (bs.isAir()) return;
                expCounts[0] += cnt;
                if (bs.isRandomlyTicking()) expCounts[1] += cnt;
                var fs = bs.getFluidState();
                if (!fs.isEmpty()) {
                    expCounts[2] += cnt;
                    if (fs.isRandomlyTicking()) expCounts[3] += cnt;
                }
            });
            Object dObj = dataField.get(decoded);
            @SuppressWarnings("unchecked")
            Palette<BlockState> pal = (Palette<BlockState>) paletteField.get(dObj);
            BitStorage st = (BitStorage) storageField.get(dObj);
            int[] gotCounts = new int[4];
            assertTrue(SectionCounts.tryCountDirect(pal, st, gotCounts),
                    "tryCountDirect must handle container #" + idx);
            for (int c = 0; c < 4; c++) {
                assertTrue(gotCounts[c] == expCounts[c],
                        "Section counter mismatch #" + idx + " slot=" + c + ": got=" + gotCounts[c] + " exp=" + expCounts[c]);
            }
        }

        // Biome fast decode round-trip across 1 and 10 biomes
        List<Holder<Biome>> biomeList = new ArrayList<>(10);
        biomeLookup.listElements().limit(10).forEach(biomeList::add);
        PalettedContainer<Holder<Biome>> bio1 = new PalettedContainer<>(biomeList.get(0), biomeStrategy);
        PalettedContainer<Holder<Biome>> bio4 = new PalettedContainer<>(biomeList.get(0), biomeStrategy);
        for (int i = 0; i < 64; i++) {
            bio4.getAndSetUnchecked(i & 3, (i >> 4) & 3, (i >> 2) & 3, biomeList.get(i % 4));
        }
        for (PalettedContainer<Holder<Biome>> orig : List.of(bio1, bio4)) {
            CompoundTag encoded = SectionWriter.encodeBiomes(orig);
            var decoded = SectionReader.decodeBiomes(encoded, biomeStrategy);
            assertTrue(decoded != null, "Fast biome decode must succeed");
            for (int y = 0; y < 4; y++) {
                for (int z = 0; z < 4; z++) {
                    for (int x = 0; x < 4; x++) {
                        assertTrue(decoded.get(x, y, z).equals(orig.get(x, y, z)), "Biome decode mismatch");
                    }
                }
            }
        }

        System.out.println("[PASS] 8. Region IO & Section Codec: TypeTable (104k) + FrameCache + DeflateRoundTrip + FastSectionDecoder + SectionCounter=OK");
    }

    public static void testSavedTickNbtAndBitPackHelpers() throws Exception {
        // 1. TickNbt: block ticks, fluid ticks, ChunkStatus, and TickPriority parity
        List<SavedTick<Block>> blockTicks = List.of(
                new SavedTick<>(Blocks.STONE, new BlockPos(10, 64, -12), 5, TickPriority.HIGH),
                new SavedTick<>(Blocks.REDSTONE_LAMP, new BlockPos(-3, 0, 19), 0, TickPriority.EXTREMELY_HIGH),
                new SavedTick<>(Blocks.OAK_LEAVES, new BlockPos(15, 120, 7), 42, TickPriority.EXTREMELY_LOW)
        );
        ListTag fastBlockTag = TickNbt.encodeBlockTicks(blockTicks);
        assertTrue(fastBlockTag != null, "encodeBlockTicks must succeed");
        CompoundTag blockWrapper = new CompoundTag();
        blockWrapper.put("block_ticks", fastBlockTag);
        var decodedBlockTicks = TickNbt.decodeBlockTicks(blockWrapper, "block_ticks");
        assertTrue(decodedBlockTicks != null && decodedBlockTicks.isPresent(), "decodeBlockTicks must succeed");
        assertTrue(decodedBlockTicks.get().equals(blockTicks), "Block tick round-trip mismatch");

        Codec<List<SavedTick<Block>>> vanillaBlockCodec = SavedTick.codec(BuiltInRegistries.BLOCK.byNameCodec()).listOf();
        var vanillaBlockTag = vanillaBlockCodec.encodeStart(NbtOps.INSTANCE, blockTicks).getOrThrow();
        assertTrue(vanillaBlockTag.equals(fastBlockTag), "encodeBlockTicks must match vanilla Codec NBT");

        List<SavedTick<Fluid>> fluidTicks = List.of(
                new SavedTick<>(Fluids.WATER, new BlockPos(1, 62, 2), 3, TickPriority.NORMAL),
                new SavedTick<>(Fluids.LAVA, new BlockPos(4, 11, -9), 15, TickPriority.VERY_LOW)
        );
        ListTag fastFluidTag = TickNbt.encodeFluidTicks(fluidTicks);
        assertTrue(fastFluidTag != null, "encodeFluidTicks must succeed");
        CompoundTag fluidWrapper = new CompoundTag();
        fluidWrapper.put("fluid_ticks", fastFluidTag);
        var decodedFluidTicks = TickNbt.decodeFluidTicks(fluidWrapper, "fluid_ticks");
        assertTrue(decodedFluidTicks != null && decodedFluidTicks.isPresent(), "decodeFluidTicks must succeed");
        assertTrue(decodedFluidTicks.get().equals(fluidTicks), "Fluid tick round-trip mismatch");

        // Unknown registry ID must return null so SerializableChunkData falls back cleanly
        CompoundTag unknownTag = new CompoundTag();
        ListTag unknownList = new ListTag();
        CompoundTag badTick = new CompoundTag();
        badTick.putString("i", "chunking:nonexistent_block_id");
        badTick.putInt("x", 0);
        badTick.putInt("y", 0);
        badTick.putInt("z", 0);
        badTick.putInt("t", 1);
        badTick.putInt("p", 0);
        unknownList.add(badTick);
        unknownTag.put("block_ticks", unknownList);
        assertTrue(TickNbt.decodeBlockTicks(unknownTag, "block_ticks") == null,
                "Unknown block tick ID must return null for DFU fallback");
        assertTrue(TickNbt.decodeBlockTicks(new CompoundTag(), "block_ticks").isEmpty(),
                "Absent block_ticks key must return Optional.empty()");

        for (ChunkStatus st : BuiltInRegistries.CHUNK_STATUS) {
            CompoundTag stTag = new CompoundTag();
            stTag.putString("Status", BuiltInRegistries.CHUNK_STATUS.getKey(st).toString());
            var decSt = TickNbt.decodeChunkStatus(stTag, "Status");
            assertTrue(decSt != null && decSt.isPresent() && decSt.get() == st, "ChunkStatus decode mismatch for " + st);
        }
        CompoundTag badStatus = new CompoundTag();
        badStatus.putString("Status", "chunking:nonexistent_status");
        assertTrue(TickNbt.decodeChunkStatus(badStatus, "Status") == null,
                "Unknown ChunkStatus must return null");
        for (int p = -10; p <= 10; p++) {
            TickPriority got = TickNbt.priorityByValue(p);
            TickPriority exp = TickPriority.byValue(p);
            assertTrue(got == exp, "TickPriority mismatch at " + p);
        }

        // 2. SectionWriter packBitsDirect + zeroCopyRaw decoder parity across 0,4,5,6,7,8 bits
        Strategy<BlockState> blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        List<BlockState> paletteSamples = new ArrayList<>();
        for (Block b : BuiltInRegistries.BLOCK) {
            BlockState s = b.defaultBlockState();
            if (s != null) {
                paletteSamples.add(s);
                if (paletteSamples.size() >= 140) break;
            }
        }
        for (int distinct : new int[]{1, 2, 5, 16, 17, 33, 129}) {
            PalettedContainer<BlockState> orig = new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy);
            for (int i = 0; i < 4096; i++) {
                orig.getAndSetUnchecked(i & 15, (i >> 8) & 15, (i >> 4) & 15, paletteSamples.get(i % distinct));
            }
            CompoundTag encoded = SectionWriter.encodeBlockStates(orig);
            assertTrue(encoded != null, "encodeBlockStates must succeed for distinct=" + distinct);
            PalettedContainer<BlockState> decoded = SectionReader.decodeBlockStates(encoded, blockStrategy, true);
            assertTrue(decoded != null, "zeroCopyRaw decodeBlockStates must succeed for distinct=" + distinct);
            for (int i = 0; i < 4096; i += 7) {
                int x = i & 15, y = (i >> 8) & 15, z = (i >> 4) & 15;
                assertTrue(decoded.get(x, y, z) == orig.get(x, y, z),
                        "BlockState bit-pack round-trip mismatch at distinct=" + distinct);
            }
        }

        // 3. TrackedHolders + HolderTable 5,000-op fuzz + concurrent reads
        TrackedHolders<String> tracked = new TrackedHolders<>(64);
        Long2ObjectLinkedOpenHashMap<String> visibleMirror = new Long2ObjectLinkedOpenHashMap<>(64);
        Long2ObjectLinkedOpenHashMap<String> ref = new Long2ObjectLinkedOpenHashMap<>(64);
        HolderTable<String> optTable = new HolderTable<>(64);
        SplittableRandom fuzzRng = new SplittableRandom(0x13D00DL);
        for (int step = 0; step < 5000; step++) {
            long k = fuzzRng.nextInt(0, 600);
            int op = fuzzRng.nextInt(100);
            if (op < 45) {
                String v = "v" + step;
                tracked.put(k, v);
                ref.put(k, v);
            } else if (op < 65) {
                tracked.remove(k);
                ref.remove(k);
            } else if (op < 80) {
                String v = "pa" + step;
                tracked.putIfAbsent(k, v);
                ref.putIfAbsent(k, v);
            } else if (op < 95) {
                String v = "mf" + step;
                tracked.putAndMoveToFirst(k, v);
                ref.putAndMoveToFirst(k, v);
            } else {
                tracked.clear();
                ref.clear();
            }
            if ((step & 7) == 7 || step == 4999) {
                tracked.flushTo(visibleMirror, optTable);
                assertTrue(visibleMirror.equals(ref), "visibleMirror mismatch at step " + step);
                assertTrue(optTable.size() == ref.size(), "optTable size mismatch at step " + step);
                for (var e : ref.long2ObjectEntrySet()) {
                    assertTrue(e.getValue().equals(optTable.get(e.getLongKey())),
                            "optTable value mismatch for key " + e.getLongKey());
                }
            }
        }

        // Concurrent optimistic reader stress during tracked flushes
        AtomicInteger concErr = new AtomicInteger();
        ExecutorService optExec = Executors.newFixedThreadPool(4);
        List<CompletableFuture<Void>> optFuts = new ArrayList<>(4);
        for (int t = 0; t < 4; t++) {
            optFuts.add(CompletableFuture.runAsync(() -> {
                for (int r = 0; r < 25_000; r++) {
                    String val = optTable.get(r & 511);
                    if (val != null && !val.startsWith("v") && !val.startsWith("pa") && !val.startsWith("mf")) {
                        concErr.incrementAndGet();
                    }
                }
            }, optExec));
        }
        for (int w = 0; w < 200; w++) {
            tracked.put(w & 511, "v" + w);
            if ((w & 3) == 3) tracked.flushTo(visibleMirror, optTable);
        }
        CompletableFuture.allOf(optFuts.toArray(CompletableFuture[]::new)).join();
        optExec.shutdown();
        assertTrue(concErr.get() == 0, "Concurrent HolderTable read error");

        // 4. FastLongSet parity & 8-thread concurrency
        FastLongSet striped = new FastLongSet(256);
        it.unimi.dsi.fastutil.longs.LongOpenHashSet refSet = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        for (int i = 0; i < 2000; i++) {
            long k = fuzzRng.nextInt(0, 400);
            if ((i & 3) == 0) {
                assertTrue(striped.remove(k) == refSet.remove(k), "Striped remove parity mismatch");
            } else {
                striped.add(k);
                refSet.add(k);
            }
            assertTrue(striped.contains(k) == refSet.contains(k), "Striped contains parity mismatch");
        }
        ExecutorService setExec = Executors.newFixedThreadPool(8);
        List<CompletableFuture<Void>> setFuts = new ArrayList<>(8);
        for (int t = 0; t < 8; t++) {
            final int tid = t;
            setFuts.add(CompletableFuture.runAsync(() -> {
                for (int i = 0; i < 5000; i++) {
                    long key = ((long) tid << 16) | (i & 255);
                    striped.add(key);
                    if ((i & 1) == 0) striped.remove(key);
                }
            }, setExec));
        }
        CompletableFuture.allOf(setFuts.toArray(CompletableFuture[]::new)).join();
        setExec.shutdown();

        // 5. FrameGuard client-hitch vs dedicated-server isolation
        FrameGuardProbe.init(12);
        FrameGuard gov = FrameGuard.get();
        int serverCap = gov.inFlightCap(12);
        assertTrue(!gov.hasActiveClientFrames(), "Dedicated server must not report active client frames");
        for (int f = 0; f < 12; f++) {
            FrameGuardProbe.feedFrame(16.0D);
        }
        FrameGuardProbe.feedFrame(45.0D); // trigger frame hitch (> max(20, baseline * 1.8 + 4))
        FrameGuardProbe.step();
        assertTrue(gov.hasActiveClientFrames(), "Client frames must be active after feedFrame");
        assertTrue(gov.isInFrameHitch(), "45 ms frame must trigger hitch cooldown");
        assertTrue(gov.inFlightCap(12) < serverCap, "Client frame hitch must back off inFlightCap");
        assertTrue(gov.minChunkPacketsPerFrame() >= 1 && gov.maxChunkPacketsPerFrame() >= gov.minChunkPacketsPerFrame(),
                "Packet budget bounds must be valid");
        FrameGuardProbe.reset();

        // 6. Native thread priority helper must not throw
        com.chunking.engine.base.core.ThreadHints.preferHighPerformanceCurrentThread();

        System.out.println("[PASS] 9. NBT Ticks & Bit-Packed Helpers: FastSavedTickNbt + DirectPack + TrackedHolderMap + StripedSet + GovernorHitch=OK");
    }

    public static void testDirectChunkEncoderParity() throws Exception {
        HolderLookup.Provider registries = VanillaRegistries.createLookup();
        HolderLookup.RegistryLookup<Biome> biomeLookup = registries.lookupOrThrow(Registries.BIOME);
        IdMapper<Holder<Biome>> biomeIdMap = new IdMapper<>();
        biomeLookup.listElements().forEach(biomeIdMap::add);

        Strategy<BlockState> blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        Strategy<Holder<Biome>> biomeStrategy = Strategy.createForBiomes(biomeIdMap);
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();
        Holder<Biome> plains = biomeLookup.getOrThrow(Biomes.PLAINS);
        Holder<Biome> forest = biomeLookup.getOrThrow(Biomes.FOREST);
        Holder<Biome> desert = biomeLookup.getOrThrow(Biomes.DESERT);

        Codec<PalettedContainer<BlockState>> blockCodec = PalettedContainer.codecRW(
                BlockState.CODEC, blockStrategy, air);
        Codec<Holder<Biome>> biomeEntryCodec = Identifier.CODEC.xmap(
                id -> biomeLookup.getOrThrow(ResourceKey.create(Registries.BIOME, id)),
                h -> h.unwrapKey().orElseThrow().identifier());
        Codec<PalettedContainerRO<Holder<Biome>>> biomeRoCodec = PalettedContainer.codecRO(
                biomeEntryCodec, biomeStrategy, plains);

        PalettedContainerFactory factory = new PalettedContainerFactory(
                blockStrategy, air, blockCodec, biomeStrategy, plains, biomeRoCodec);

        List<BlockState> distinctStates = new ArrayList<>(24);
        for (BlockState s : Block.BLOCK_STATE_REGISTRY) {
            if (distinctStates.size() >= 20) {
                break;
            }
            if (s != air && s != stone) {
                distinctStates.add(s);
            }
        }
        assertTrue(distinctStates.size() >= 20, "Need at least 20 distinct BlockStates for DirectChunkEncoder parity");

        // Section 0: single-value states & biomes + both light arrays
        PalettedContainer<BlockState> s0Blocks = new PalettedContainer<>(stone, blockStrategy);
        PalettedContainer<Holder<Biome>> s0Biomes = new PalettedContainer<>(plains, biomeStrategy);
        byte[] bl0 = new byte[2048];
        byte[] sl0 = new byte[2048];
        for (int i = 0; i < 2048; i++) {
            bl0[i] = (byte) (i & 0xFF);
            sl0[i] = (byte) ((i * 7 + 3) & 0xFF);
        }
        SerializableChunkData.SectionData sec0 = new SerializableChunkData.SectionData(
                0, new LevelChunkSection(s0Blocks, s0Biomes), new DataLayer(bl0), new DataLayer(sl0));

        // Section 1: 4-bit linear with unused entries + multi-biome + skyLight only
        PalettedContainer<BlockState> s1Blocks = new PalettedContainer<>(air, blockStrategy);
        s1Blocks.getAndSetUnchecked(0, 0, 0, stone);
        s1Blocks.getAndSetUnchecked(1, 0, 0, distinctStates.get(0));
        s1Blocks.getAndSetUnchecked(2, 0, 0, distinctStates.get(1));
        s1Blocks.getAndSetUnchecked(1, 0, 0, stone);
        PalettedContainer<Holder<Biome>> s1Biomes = new PalettedContainer<>(plains, biomeStrategy);
        s1Biomes.getAndSetUnchecked(1, 0, 0, forest);
        s1Biomes.getAndSetUnchecked(2, 1, 3, desert);
        SerializableChunkData.SectionData sec1 = new SerializableChunkData.SectionData(
                1, new LevelChunkSection(s1Blocks, s1Biomes), null, new DataLayer(sl0.clone()));

        // Section 2: 5-bit HashMapPalette (20+ states, fast path) + blockLight only
        PalettedContainer<BlockState> s2Blocks = new PalettedContainer<>(air, blockStrategy);
        for (int i = 0; i < 4096; i++) {
            BlockState v = (i % 21 == 0) ? air : distinctStates.get(i % 20);
            s2Blocks.getAndSetUnchecked(i & 15, (i >> 8) & 15, (i >> 4) & 15, v);
        }
        PalettedContainer<Holder<Biome>> s2Biomes = new PalettedContainer<>(desert, biomeStrategy);
        SerializableChunkData.SectionData sec2 = new SerializableChunkData.SectionData(
                2, new LevelChunkSection(s2Blocks, s2Biomes), new DataLayer(bl0.clone()), null);

        // Section 3: empty (must be skipped identically to SerializableChunkData.write())
        SerializableChunkData.SectionData sec3Empty = new SerializableChunkData.SectionData(3, null, null, null);

        List<SerializableChunkData.SectionData> sections = List.of(sec0, sec1, sec2, sec3Empty);

        Map<Heightmap.Types, long[]> heightmaps = new EnumMap<>(Heightmap.Types.class);
        heightmaps.put(Heightmap.Types.WORLD_SURFACE, new long[]{0x123456789ABCDEF0L, -1L, 42L});
        heightmaps.put(Heightmap.Types.MOTION_BLOCKING, new long[]{7L, 8L, 9L});

        ChunkAccess.PackedTicks packedTicks = new ChunkAccess.PackedTicks(
                List.of(
                        new SavedTick<>(Blocks.SAND, new BlockPos(32, 65, -16), 5, TickPriority.HIGH),
                        new SavedTick<>(Blocks.REDSTONE_TORCH, new BlockPos(33, 64, -15), 2, TickPriority.NORMAL)
                ),
                List.of(
                        new SavedTick<>(Fluids.WATER, new BlockPos(34, 62, -14), 1, TickPriority.LOW)
                )
        );

        ShortList pp0 = new ShortArrayList(new short[]{12, 345, -1});
        ShortList pp1 = new ShortArrayList();
        ShortList[] postProcessing = new ShortList[]{pp0, pp1, null};

        CompoundTag beTag = new CompoundTag();
        beTag.putString("id", "minecraft:chest");
        beTag.putInt("x", 32);
        beTag.putInt("y", 64);
        beTag.putInt("z", -16);
        CompoundTag entTag = new CompoundTag();
        entTag.putString("id", "minecraft:cow");
        entTag.putDouble("Health", 10.0D);

        CompoundTag structures = new CompoundTag();
        CompoundTag starts = new CompoundTag();
        CompoundTag refs = new CompoundTag();
        refs.putLongArray("minecraft:village_plains", new long[]{12345L, 67890L});
        structures.put("starts", starts);
        structures.put("References", refs);

        // (1) FULL chunk parity
        SerializableChunkData fullData = new SerializableChunkData(
                factory,
                new ChunkPos(2, -1),
                -4,
                987654L,
                12345L,
                ChunkStatus.FULL,
                null,
                null,
                UpgradeData.EMPTY,
                null,
                heightmaps,
                packedTicks,
                postProcessing,
                true,
                sections,
                List.of(entTag),
                List.of(beTag),
                structures
        );
        byte[] fullFrame = DirectChunkEncoder.tryEncodeDeflateFrame(fullData);
        assertTrue(fullFrame != null && fullFrame.length > 5, "DirectChunkEncoder must encode FULL chunk");
        CompoundTag directFull = EncodedCache.decodeDeflateFrame(fullFrame);
        CompoundTag vanillaFull = fullData.write();
        assertTrue(vanillaFull.equals(directFull),
                "DirectChunkEncoder FULL parity mismatch!\nExpected: " + vanillaFull.keySet()
                        + "\nActual:   " + (directFull != null ? directFull.keySet() : "null"));

        // (2) PROTOCHUNK parity (includes entities, carving_mask, lightCorrect=false)
        long[] carvingMask = new long[]{0x0F0F0F0F0F0F0F0FL, 0x55AA55AA55AA55AAL};
        SerializableChunkData protoData = new SerializableChunkData(
                factory,
                new ChunkPos(-5, 7),
                -4,
                1111L,
                2222L,
                ChunkStatus.CARVERS,
                null,
                null,
                UpgradeData.EMPTY,
                carvingMask,
                heightmaps,
                new ChunkAccess.PackedTicks(List.of(), List.of()),
                new ShortList[0],
                false,
                sections,
                List.of(entTag),
                List.of(),
                structures
        );
        byte[] protoFrame = DirectChunkEncoder.tryEncodeDeflateFrame(protoData);
        assertTrue(protoFrame != null && protoFrame.length > 5, "DirectChunkEncoder must encode PROTOCHUNK");
        CompoundTag directProto = EncodedCache.decodeDeflateFrame(protoFrame);
        CompoundTag vanillaProto = protoData.write();
        assertTrue(vanillaProto.equals(directProto),
                "DirectChunkEncoder PROTOCHUNK parity mismatch!\nExpected: " + vanillaProto.keySet()
                        + "\nActual:   " + (directProto != null ? directProto.keySet() : "null"));

        // (3) Clean fallback to null when blendingData != null
        SerializableChunkData blendingChunk = new SerializableChunkData(
                factory, new ChunkPos(0, 0), -4, 0L, 0L, ChunkStatus.FULL,
                new BlendingData.Packed(-4, 20, Optional.empty()), null, UpgradeData.EMPTY, null,
                heightmaps, packedTicks, postProcessing, true, sections, List.of(), List.of(), structures);
        assertTrue(DirectChunkEncoder.tryEncodeDeflateFrame(blendingChunk) == null,
                "DirectChunkEncoder must fall back (null) when blendingData is non-null");

        // (4) Clean fallback to null when upgradeData is non-empty
        CompoundTag upgradeTag = new CompoundTag();
        upgradeTag.putByte("Sides", (byte) 1);
        UpgradeData nonEmptyUpgrade = new UpgradeData(upgradeTag, net.minecraft.world.level.LevelHeightAccessor.create(-64, 384));
        assertTrue(!nonEmptyUpgrade.isEmpty(), "Synthetic UpgradeData must be non-empty");
        SerializableChunkData upgradeChunk = new SerializableChunkData(
                factory, new ChunkPos(0, 0), -4, 0L, 0L, ChunkStatus.FULL,
                null, null, nonEmptyUpgrade, null,
                heightmaps, packedTicks, postProcessing, true, sections, List.of(), List.of(), structures);
        assertTrue(DirectChunkEncoder.tryEncodeDeflateFrame(upgradeChunk) == null,
                "DirectChunkEncoder must fall back (null) when upgradeData is non-empty");

        System.out.println("[PASS] 5b. DirectChunkEncoder Binary NBT Parity: FULL + PROTOCHUNK + Blending/Upgrade Fallback=OK");
    }
}
