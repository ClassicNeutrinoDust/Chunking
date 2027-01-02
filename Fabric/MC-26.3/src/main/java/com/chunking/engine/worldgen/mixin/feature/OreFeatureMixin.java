package com.chunking.engine.worldgen.mixin.feature;

import com.chunking.engine.chunk.access.LevelChunkSectionAccess;
import com.chunking.engine.chunk.access.PalettedContainerAccess;
import com.chunking.engine.chunk.access.PalettedDataAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.BitStorage;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.HashMapPalette;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.feature.AbstractOreFeature;
import net.minecraft.world.level.levelgen.feature.BlockReplacement;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.structure.templatesystem.AlwaysTrueTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.BlockMatchTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.BlockStateMatchTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.RuleTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.TagMatchTest;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;

import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

// TL scratch, bitset, raw[] + palette LUT OreFeature
@Mixin(OreFeature.class)
public abstract class OreFeatureMixin extends AbstractOreFeature {
    @Unique
    private static final Predicate<BlockState> CHUNKING$IS_AIR = BlockBehaviour.BlockStateBase::isAir;

    @Unique
    private static final ThreadLocal<OreScratch> CHUNKING$SCRATCH_TL =
            ThreadLocal.withInitial(OreScratch::new);

    @Unique
    private static final int CHUNKING$LUT_STRIDE = 64;

    @Unique
    private static final int CHUNKING$TID_STRIDE = 4;

    protected OreFeatureMixin(List<BlockReplacement> targetStates, int size, float discardChanceOnAirExposure) {
        super(targetStates, size, discardChanceOnAirExposure);
    }

    @Unique
    private static boolean chunking$isPlainSolid(BlockState state) {
        // Plain solid swaps preserve nonEmpty, ticking, fluid counts and solid heightmaps
        return state != null && !state.isAir() && !state.isRandomlyTicking() && state.getFluidState().isEmpty();
    }

    @Unique
    private static int chunking$expectedRawLen(int bits) {
        return switch (bits) {
            case 1 -> 64;
            case 2 -> 128;
            case 4 -> 256;
            case 5 -> 342;
            case 6 -> 410;
            case 7 -> 456;
            case 8 -> 512;
            default -> -1;
        };
    }

    @Unique
    private static boolean chunking$isStandardBlockLayout(Strategy<BlockState> strategy) {
        return strategy != null
                && strategy.getIndex(1, 0, 0) == 1
                && strategy.getIndex(0, 0, 1) == 16
                && strategy.getIndex(0, 1, 0) == 256;
    }

    @Unique
    private static boolean chunking$isDeterministicRuleTest(RuleTest test) {
        if (test == null) return false;
        Class<?> cls = test.getClass();
        return cls == TagMatchTest.class
                || cls == BlockMatchTest.class
                || cls == BlockStateMatchTest.class
                || cls == AlwaysTrueTest.class;
    }

    @Unique
    private static int chunking$readRawId(long[] raw, int bits, int idx) {
        if (bits == 4) {
            return (int) ((raw[idx >>> 4] >>> ((idx & 15) << 2)) & 15L);
        }
        if (bits == 5) {
            int cell = (idx * 5462) >>> 16;
            return (int) ((raw[cell] >>> ((idx - cell * 12) * 5)) & 31L);
        }
        if (bits == 6) {
            int cell = (idx * 6554) >>> 16;
            return (int) ((raw[cell] >>> ((idx - cell * 10) * 6)) & 63L);
        }
        if (bits == 7) {
            int cell = (idx * 7282) >>> 16;
            return (int) ((raw[cell] >>> ((idx - cell * 9) * 7)) & 127L);
        }
        if (bits == 8) {
            return (int) ((raw[idx >>> 3] >>> ((idx & 7) << 3)) & 255L);
        }
        if (bits == 2) {
            return (int) ((raw[idx >>> 5] >>> ((idx & 31) << 1)) & 3L);
        }
        if (bits == 1) {
            return (int) ((raw[idx >>> 6] >>> (idx & 63)) & 1L);
        }
        return -1;
    }

    @Unique
    private static final class OreMatchPredicate implements Predicate<BlockState> {
        int targetCount;
        RuleTest rt0;
        RuleTest rt1;
        BlockState ts0;
        BlockState ts1;
        BlockReplacement[] targetsArr;
        BlockPos pos;
        RandomSource random;

        @Override
        public boolean test(BlockState state) {
            int n = this.targetCount;
            if (n == 1) return this.rt0.test(state, this.pos, this.random);
            if (n == 2) return this.rt0.test(state, this.pos, this.random) || this.rt1.test(state, this.pos, this.random);
            BlockReplacement[] arr = this.targetsArr;
            for (int t = 0; t < n; t++) {
                if (arr[t].target().test(state, this.pos, this.random)) return true;
            }
            return false;
        }

        BlockState replacementFor(BlockState state) {
            int n = this.targetCount;
            if (n == 1) {
                return this.rt0.test(state, this.pos, this.random) ? this.ts0 : null;
            }
            if (n == 2) {
                if (this.rt0.test(state, this.pos, this.random)) return this.ts0;
                return this.rt1.test(state, this.pos, this.random) ? this.ts1 : null;
            }
            BlockReplacement[] arr = this.targetsArr;
            for (int t = 0; t < n; t++) {
                if (arr[t].target().test(state, this.pos, this.random)) {
                    return arr[t].state();
                }
            }
            return null;
        }
    }

    @Unique
    private static final class OreScratch {
        long[] bits = new long[32];
        double[] coords = new double[256];
        final BlockPos.MutableBlockPos mutPos = new BlockPos.MutableBlockPos();
        final OreSectionCache sectionCache = new OreSectionCache();
        final OreMatchPredicate matchPred = new OreMatchPredicate();
        BlockReplacement[] targetsBuf = new BlockReplacement[4];
        final BlockState[] lutPool = new BlockState[CHUNKING$LUT_STRIDE];
        LevelChunkSection lutSec;
        PalettedDataAccess<BlockState> lutData;
        long[] lutRaw;
        int lutBits;
        int lutSize;
        BlockState cacheKey0;
        BlockState cacheVal0;
        BlockState cacheKey1;
        BlockState cacheVal1;
        boolean inUse;

        void clearLut() {
            this.lutSec = null;
            this.lutData = null;
            this.lutRaw = null;
            this.lutBits = 0;
            this.lutSize = 0;
        }
    }

    @Unique
    private static final class OreSectionCache {
        private long[] keys = new long[16];
        private LevelChunkSection[] sections = new LevelChunkSection[16];
        @SuppressWarnings("unchecked")
        private PalettedContainer<BlockState>[] statesArr = new PalettedContainer[16];
        private BlockState[] uniformStates = new BlockState[16];
        private boolean[] uniformNonAirArr = new boolean[16];
        private boolean[] noAirArr = new boolean[16];
        private byte[] matchFlags = new byte[16]; // 0=untested, 1=may match, 2=skip
        private boolean[] fastLutValid = new boolean[16];
        private long[][] fastRawArr = new long[16][];
        private int[] fastBitsArr = new int[16];
        private int[] fastPalSizeArr = new int[16];
        @SuppressWarnings("unchecked")
        private Palette<BlockState>[] fastPaletteArr = new Palette[16];
        byte[] matchLut = new byte[16 * CHUNKING$LUT_STRIDE];
        int[] targetPalIds = new int[16 * CHUNKING$TID_STRIDE];
        private final int[] slotTable = new int[64];
        private final int[] usedSlots = new int[64];
        private int usedSlotCount;
        private final ChunkAccess[] chunkGrid = new ChunkAccess[9];
        private int gridCenterX = Integer.MIN_VALUE;
        private int gridCenterZ = Integer.MIN_VALUE;
        private int count;

        LevelChunkSection lastSection;
        PalettedContainer<BlockState> lastStates;
        BlockState lastUniform;
        boolean lastUniformNonAir;
        boolean lastNoAir;
        boolean lastFastValid;
        long[] lastFastRaw;
        int lastFastBits;
        int lastFastPalSize;
        int lastLutBase;
        int lastTidBase;
        private byte lastMatchFlag;
        int lastIdx = -1;
        private int lastSecX = Integer.MIN_VALUE;
        private int lastSecY = Integer.MIN_VALUE;
        private int lastSecZ = Integer.MIN_VALUE;

        void initChunkGrid(boolean isRegion, int cx, int cz) {
            this.gridCenterX = isRegion ? cx : Integer.MIN_VALUE;
            this.gridCenterZ = isRegion ? cz : Integer.MIN_VALUE;
        }

        private static int hashSlot(int sx, int sy, int sz) {
            return ((sx * 73856093) ^ (sy * 19349663) ^ (sz * 83492791)) & 63;
        }

        private void select(int i, int sx, int sy, int sz) {
            this.lastSection = this.sections[i];
            this.lastStates = this.statesArr[i];
            this.lastUniform = this.uniformStates[i];
            this.lastUniformNonAir = this.uniformNonAirArr[i];
            this.lastNoAir = this.noAirArr[i];
            this.lastMatchFlag = this.matchFlags[i];
            this.lastFastValid = this.fastLutValid[i];
            this.lastFastRaw = this.fastRawArr[i];
            this.lastFastBits = this.fastBitsArr[i];
            this.lastFastPalSize = this.fastPalSizeArr[i];
            this.lastLutBase = i * CHUNKING$LUT_STRIDE;
            this.lastTidBase = i * CHUNKING$TID_STRIDE;
            this.lastIdx = i;
            this.lastSecX = sx;
            this.lastSecY = sy;
            this.lastSecZ = sz;
        }

        @SuppressWarnings("unchecked")
        private int ensureSection(WorldGenLevel level, int sx, int sy, int sz, int secIdx) {
            if (this.lastIdx >= 0 && this.lastSecX == sx && this.lastSecY == sy && this.lastSecZ == sz) {
                return this.lastIdx;
            }
            long key = SectionPos.asLong(sx, sy, sz);
            int h = hashSlot(sx, sy, sz);
            int mapped = this.slotTable[h];
            if (mapped > 0 && this.keys[mapped - 1] == key) {
                select(mapped - 1, sx, sy, sz);
                return mapped - 1;
            }
            for (int i = 0, n = this.count; i < n; i++) {
                if (this.keys[i] == key) {
                    if (this.slotTable[h] == 0) this.usedSlots[this.usedSlotCount++] = h;
                    this.slotTable[h] = i + 1;
                    select(i, sx, sy, sz);
                    return i;
                }
            }
            ChunkAccess chunk;
            int dx = sx - this.gridCenterX;
            int dz = sz - this.gridCenterZ;
            if (this.gridCenterX != Integer.MIN_VALUE && dx >= -1 && dx <= 1 && dz >= -1 && dz <= 1) {
                int gi = (dx + 1) * 3 + (dz + 1);
                chunk = this.chunkGrid[gi];
                if (chunk == null) {
                    chunk = level.getChunk(sx, sz);
                    this.chunkGrid[gi] = chunk;
                }
            } else {
                chunk = level.getChunk(sx, sz);
            }
            LevelChunkSection sec = chunk.getSection(secIdx);
            PalettedContainer<BlockState> states = null;
            BlockState uniform = null;
            boolean uniformNonAir = false;
            if (sec != null) {
                sec.acquire();
                states = sec.getStates();
                if ((Object) states instanceof PalettedContainerAccess<?> acc) {
                    uniform = ((PalettedContainerAccess<BlockState>) acc).chunking$getSingleUniformValue();
                }
                uniformNonAir = uniform != null && !uniform.isAir();
            }
            if (this.count == this.keys.length) {
                int nc = this.keys.length << 1;
                this.keys = Arrays.copyOf(this.keys, nc);
                this.sections = Arrays.copyOf(this.sections, nc);
                this.statesArr = Arrays.copyOf(this.statesArr, nc);
                this.uniformStates = Arrays.copyOf(this.uniformStates, nc);
                this.uniformNonAirArr = Arrays.copyOf(this.uniformNonAirArr, nc);
                this.noAirArr = Arrays.copyOf(this.noAirArr, nc);
                this.matchFlags = Arrays.copyOf(this.matchFlags, nc);
                this.fastLutValid = Arrays.copyOf(this.fastLutValid, nc);
                this.fastRawArr = Arrays.copyOf(this.fastRawArr, nc);
                this.fastBitsArr = Arrays.copyOf(this.fastBitsArr, nc);
                this.fastPalSizeArr = Arrays.copyOf(this.fastPalSizeArr, nc);
                this.fastPaletteArr = Arrays.copyOf(this.fastPaletteArr, nc);
                this.matchLut = Arrays.copyOf(this.matchLut, nc * CHUNKING$LUT_STRIDE);
                this.targetPalIds = Arrays.copyOf(this.targetPalIds, nc * CHUNKING$TID_STRIDE);
            }
            int idx = this.count++;
            this.keys[idx] = key;
            this.sections[idx] = sec;
            this.statesArr[idx] = states;
            this.uniformStates[idx] = uniform;
            this.uniformNonAirArr[idx] = uniformNonAir;
            this.noAirArr[idx] = uniformNonAir;
            this.matchFlags[idx] = 0;
            this.fastLutValid[idx] = false;
            this.fastRawArr[idx] = null;
            this.fastBitsArr[idx] = 0;
            this.fastPalSizeArr[idx] = 0;
            this.fastPaletteArr[idx] = null;
            if (this.slotTable[h] == 0) this.usedSlots[this.usedSlotCount++] = h;
            this.slotTable[h] = idx + 1;
            select(idx, sx, sy, sz);
            return idx;
        }

        @SuppressWarnings("unchecked")
        private boolean scanPaletteSinglePass(
                int idx,
                PalettedContainer<BlockState> states,
                BlockPos pos,
                RandomSource random,
                int targetCount,
                RuleTest rt0,
                RuleTest rt1,
                BlockReplacement[] targetsArr,
                boolean allTargetsPlainSolid,
                boolean alwaysPlace
        ) {
            if (!((Object) states instanceof PalettedContainerAccess<?> rawAcc)) return false;
            PalettedContainerAccess<BlockState> acc = (PalettedContainerAccess<BlockState>) rawAcc;
            PalettedDataAccess<BlockState> da = acc.chunking$dataAccess();
            if (da == null) return false;
            BitStorage storage = da.chunking$storage();
            Palette<BlockState> palette = da.chunking$palette();
            if (!(storage instanceof SimpleBitStorage simple)
                    || (!(palette instanceof LinearPalette<?>) && !(palette instanceof HashMapPalette<?>))) {
                return false;
            }
            int palSize = palette.getSize();
            if (palSize <= 0 || palSize > CHUNKING$LUT_STRIDE) return false;
            int bits = simple.getBits();
            int expectedLen = chunking$expectedRawLen(bits);
            long[] raw = simple.getRaw();
            boolean layoutOk = expectedLen > 0
                    && raw != null
                    && raw.length == expectedLen
                    && chunking$isStandardBlockLayout(acc.chunking$strategy());

            int lutBase = idx * CHUNKING$LUT_STRIDE;
            byte[] lut = this.matchLut;
            boolean anyMatch = false;
            boolean anyAir = false;
            boolean allMatchedPlain = true;
            boolean ambiguous = false;

            for (int id = 0; id < palSize; id++) {
                BlockState st = palette.valueFor(id);
                if (st.isAir()) anyAir = true;
                int matched = -1;
                if (targetCount == 1) {
                    if (rt0.test(st, pos, random)) matched = 0;
                } else if (targetCount == 2) {
                    if (rt0.test(st, pos, random)) {
                        matched = 0;
                        if (!alwaysPlace && rt1.test(st, pos, random)) ambiguous = true;
                    } else if (rt1.test(st, pos, random)) {
                        matched = 1;
                    }
                } else {
                    for (int t = 0; t < targetCount; t++) {
                        if (targetsArr[t].target().test(st, pos, random)) {
                            matched = t;
                            if (!alwaysPlace) {
                                for (int t2 = t + 1; t2 < targetCount; t2++) {
                                    if (targetsArr[t2].target().test(st, pos, random)) {
                                        ambiguous = true;
                                        break;
                                    }
                                }
                            }
                            break;
                        }
                    }
                }
                lut[lutBase + id] = (byte) matched;
                if (matched >= 0) {
                    anyMatch = true;
                    if (!chunking$isPlainSolid(st)) allMatchedPlain = false;
                }
            }

            if (!anyMatch) {
                this.matchFlags[idx] = 2;
                this.lastMatchFlag = 2;
                this.fastLutValid[idx] = false;
                this.lastFastValid = false;
                return true;
            }
            boolean noAir = !anyAir;
            this.noAirArr[idx] = noAir;
            this.lastNoAir = noAir;
            this.matchFlags[idx] = 1;
            this.lastMatchFlag = 1;

            boolean fastOk = allTargetsPlainSolid
                    && targetCount <= CHUNKING$TID_STRIDE
                    && !ambiguous
                    && allMatchedPlain
                    && layoutOk;
            this.fastLutValid[idx] = fastOk;
            this.lastFastValid = fastOk;
            if (fastOk) {
                this.fastRawArr[idx] = raw;
                this.fastBitsArr[idx] = bits;
                this.fastPalSizeArr[idx] = palSize;
                this.fastPaletteArr[idx] = palette;
                this.lastFastRaw = raw;
                this.lastFastBits = bits;
                this.lastFastPalSize = palSize;
                this.lastLutBase = lutBase;
                int tidBase = idx * CHUNKING$TID_STRIDE;
                this.lastTidBase = tidBase;
                this.targetPalIds[tidBase] = -1;
                this.targetPalIds[tidBase + 1] = -1;
                this.targetPalIds[tidBase + 2] = -1;
                this.targetPalIds[tidBase + 3] = -1;
            } else {
                this.fastRawArr[idx] = null;
                this.fastPaletteArr[idx] = null;
                this.lastFastRaw = null;
            }
            return true;
        }

        @SuppressWarnings("unchecked")
        void refreshAfterFirstWrite(
                int idx,
                int tIdx,
                BlockState placedState,
                BlockPos pos,
                RandomSource random,
                int targetCount,
                RuleTest rt0,
                RuleTest rt1,
                BlockReplacement[] targetsArr,
                boolean allTargetsPlainSolid,
                boolean alwaysPlace
        ) {
            PalettedContainer<BlockState> states = this.statesArr[idx];
            if (states == null || !((Object) states instanceof PalettedContainerAccess<?> rawAcc)) {
                this.fastLutValid[idx] = false;
                this.lastFastValid = false;
                return;
            }
            PalettedContainerAccess<BlockState> acc = (PalettedContainerAccess<BlockState>) rawAcc;
            PalettedDataAccess<BlockState> da = acc.chunking$dataAccess();
            if (da == null) {
                this.fastLutValid[idx] = false;
                this.lastFastValid = false;
                return;
            }
            BitStorage storage = da.chunking$storage();
            Palette<BlockState> palette = da.chunking$palette();
            if (!(storage instanceof SimpleBitStorage simple)
                    || (!(palette instanceof LinearPalette<?>) && !(palette instanceof HashMapPalette<?>))) {
                this.fastLutValid[idx] = false;
                this.lastFastValid = false;
                return;
            }
            int palSize = palette.getSize();
            int bits = simple.getBits();
            int expectedLen = chunking$expectedRawLen(bits);
            long[] raw = simple.getRaw();
            if (palSize <= 0 || palSize > CHUNKING$LUT_STRIDE || expectedLen <= 0 || raw == null || raw.length != expectedLen) {
                this.fastLutValid[idx] = false;
                this.lastFastValid = false;
                return;
            }
            Palette<BlockState> prevPal = this.fastPaletteArr[idx];
            int lutBase = idx * CHUNKING$LUT_STRIDE;
            int tidBase = idx * CHUNKING$TID_STRIDE;
            if (palette != prevPal) {
                // Palette resized: rebuild LUT and drop cached target palette IDs
                if (!scanPaletteSinglePass(idx, states, pos, random, targetCount, rt0, rt1, targetsArr,
                        allTargetsPlainSolid, alwaysPlace) || !this.fastLutValid[idx]) {
                    this.fastLutValid[idx] = false;
                    this.lastFastValid = false;
                    return;
                }
            } else {
                // Same palette: only fill matchLut for newly appended IDs
                int prevSize = this.fastPalSizeArr[idx];
                byte[] lut = this.matchLut;
                for (int id = prevSize; id < palSize; id++) {
                    BlockState st = palette.valueFor(id);
                    int matched = -1;
                    if (targetCount == 1) {
                        if (rt0.test(st, pos, random)) matched = 0;
                    } else if (targetCount == 2) {
                        if (rt0.test(st, pos, random)) matched = 0;
                        else if (rt1.test(st, pos, random)) matched = 1;
                    } else {
                        for (int t = 0; t < targetCount; t++) {
                            if (targetsArr[t].target().test(st, pos, random)) {
                                matched = t;
                                break;
                            }
                        }
                    }
                    if (matched >= 0 && !chunking$isPlainSolid(st)) {
                        this.fastLutValid[idx] = false;
                        this.lastFastValid = false;
                        return;
                    }
                    lut[lutBase + id] = (byte) matched;
                }
                this.fastRawArr[idx] = raw;
                this.fastBitsArr[idx] = bits;
                this.fastPalSizeArr[idx] = palSize;
                this.fastLutValid[idx] = true;
                this.lastFastValid = true;
                this.lastFastRaw = raw;
                this.lastFastBits = bits;
                this.lastFastPalSize = palSize;
                this.lastLutBase = lutBase;
                this.lastTidBase = tidBase;
            }
            for (int id = 0; id < palSize; id++) {
                if (palette.valueFor(id) == placedState) {
                    this.targetPalIds[tidBase + tIdx] = id;
                    break;
                }
            }
            this.lastFastValid = this.fastLutValid[idx];
        }

        boolean loadMatchingSection(
                WorldGenLevel level,
                int sx, int sy, int sz,
                int minSecY, int secCount,
                OreMatchPredicate matchPred,
                boolean deterministic,
                boolean checkAir,
                BlockPos pos,
                RandomSource random,
                int targetCount,
                RuleTest rt0,
                RuleTest rt1,
                BlockReplacement[] targetsArr,
                boolean allTargetsPlainSolid,
                boolean alwaysPlace
        ) {
            int secIdx = sy - minSecY;
            if (secIdx < 0 || secIdx >= secCount) {
                this.lastSection = null;
                this.lastStates = null;
                this.lastUniform = null;
                this.lastUniformNonAir = false;
                this.lastNoAir = false;
                this.lastFastValid = false;
                return false;
            }
            int idx = ensureSection(level, sx, sy, sz, secIdx);
            if (idx < 0 || this.lastSection == null) {
                this.lastFastValid = false;
                return false;
            }
            byte flag = this.lastMatchFlag;
            if (flag == 2) return false;
            if (flag == 1) return true;
            BlockState uniform = this.lastUniform;
            PalettedContainer<BlockState> states = this.lastStates;
            if (deterministic && uniform == null && states != null) {
                if (scanPaletteSinglePass(idx, states, pos, random, targetCount, rt0, rt1, targetsArr,
                        allTargetsPlainSolid, alwaysPlace)) {
                    return this.lastMatchFlag == 1;
                }
            }
            if (deterministic) {
                if (uniform != null) {
                    if (!matchPred.test(uniform)) {
                        this.matchFlags[idx] = 2;
                        this.lastMatchFlag = 2;
                        this.fastLutValid[idx] = false;
                        this.lastFastValid = false;
                        return false;
                    }
                } else if (states != null && !states.maybeHas(matchPred)) {
                    this.matchFlags[idx] = 2;
                    this.lastMatchFlag = 2;
                    this.fastLutValid[idx] = false;
                    this.lastFastValid = false;
                    return false;
                }
            }
            boolean noAir = this.lastUniformNonAir
                    || (checkAir && states != null && !states.maybeHas(CHUNKING$IS_AIR));
            this.noAirArr[idx] = noAir;
            this.lastNoAir = noAir;
            this.matchFlags[idx] = 1;
            this.lastMatchFlag = 1;
            this.fastLutValid[idx] = false;
            this.lastFastValid = false;
            return true;
        }

        void clearUniform(LevelChunkSection sec) {
            if (this.lastSection == sec) {
                this.lastUniform = null;
                this.lastUniformNonAir = false;
                if (this.lastIdx >= 0) {
                    this.uniformStates[this.lastIdx] = null;
                    this.uniformNonAirArr[this.lastIdx] = false;
                }
                return;
            }
            for (int i = 0, n = this.count; i < n; i++) {
                if (this.sections[i] == sec) {
                    this.uniformStates[i] = null;
                    this.uniformNonAirArr[i] = false;
                    return;
                }
            }
        }

        void clearNoAir(LevelChunkSection sec) {
            if (this.lastSection == sec) {
                this.lastUniformNonAir = false;
                this.lastNoAir = false;
                if (this.lastIdx >= 0) {
                    this.uniformNonAirArr[this.lastIdx] = false;
                    this.noAirArr[this.lastIdx] = false;
                }
                return;
            }
            for (int i = 0, n = this.count; i < n; i++) {
                if (this.sections[i] == sec) {
                    this.uniformNonAirArr[i] = false;
                    this.noAirArr[i] = false;
                    return;
                }
            }
        }

        BlockState getBlockState(WorldGenLevel level, int bx, int by, int bz, int minSecY, int secCount) {
            int secIdx = (by >> 4) - minSecY;
            if (secIdx < 0 || secIdx >= secCount) return Blocks.AIR.defaultBlockState();
            int idx = ensureSection(level, bx >> 4, by >> 4, bz >> 4, secIdx);
            if (idx < 0 || this.lastSection == null) return Blocks.AIR.defaultBlockState();
            if (this.lastUniformNonAir || (this.lastMatchFlag == 2 && this.lastUniform != null)) {
                return this.lastUniform;
            }
            return this.lastStates.get(bx & 15, by & 15, bz & 15);
        }

        void releaseAll() {
            for (int i = 0, n = this.count; i < n; i++) {
                LevelChunkSection sec = this.sections[i];
                if (sec != null) {
                    sec.release();
                    this.sections[i] = null;
                }
                this.statesArr[i] = null;
                this.uniformStates[i] = null;
                this.fastLutValid[i] = false;
                this.fastRawArr[i] = null;
                this.fastPaletteArr[i] = null;
            }
            this.count = 0;
            this.lastFastValid = false;
            this.lastFastRaw = null;
            for (int i = 0; i < this.usedSlotCount; i++) {
                this.slotTable[this.usedSlots[i]] = 0;
            }
            this.usedSlotCount = 0;
            Arrays.fill(this.chunkGrid, null);
            this.gridCenterX = Integer.MIN_VALUE;
            this.gridCenterZ = Integer.MIN_VALUE;
            this.lastSection = null;
            this.lastStates = null;
            this.lastUniform = null;
            this.lastUniformNonAir = false;
            this.lastNoAir = false;
            this.lastMatchFlag = 0;
            this.lastIdx = -1;
            this.lastSecX = Integer.MIN_VALUE;
            this.lastSecY = Integer.MIN_VALUE;
            this.lastSecZ = Integer.MIN_VALUE;
        }
    }

    /**
     * @author Chunking
     * @reason Skip veins completely above OCEAN_FLOOR_WG.
     */
    @Overwrite
    public boolean place(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin) {
        float angle = random.nextFloat() * (float) Math.PI;
        float spread = (float) this.size / 8.0F;
        int radius = Mth.ceil(((float) this.size / 16.0F * 2.0F + 1.0F) / 2.0F);
        double sinSpread = Math.sin(angle) * (double) spread;
        double cosSpread = Math.cos(angle) * (double) spread;
        double minX = (double) origin.getX() + sinSpread;
        double maxX = (double) origin.getX() - sinSpread;
        double minZ = (double) origin.getZ() + cosSpread;
        double maxZ = (double) origin.getZ() - cosSpread;
        double minY = (double) (origin.getY() + random.nextInt(3) - 2);
        double maxY = (double) (origin.getY() + random.nextInt(3) - 2);
        int spreadCeil = Mth.ceil(spread);
        int x = origin.getX() - spreadCeil - radius;
        int y = origin.getY() - 2 - radius;
        int z = origin.getZ() - spreadCeil - radius;
        int sizeBox = 2 * (spreadCeil + radius);
        int height = 2 * (2 + radius);

        if (y < level.getMinY()) {
            return this.doPlace(level, random, minX, maxX, minZ, maxZ, minY, maxY, x, y, z, sizeBox, height);
        }
        if (y > level.getMaxY() + 1) {
            return false;
        }

        int maxXBlock = x + sizeBox;
        int maxZBlock = z + sizeBox;
        for (int cx = x >> 4; cx <= (maxXBlock >> 4); cx++) {
            int bxStart = Math.max(x, cx << 4);
            int bxEnd = Math.min(maxXBlock, (cx << 4) + 15);
            for (int cz = z >> 4; cz <= (maxZBlock >> 4); cz++) {
                int bzStart = Math.max(z, cz << 4);
                int bzEnd = Math.min(maxZBlock, (cz << 4) + 15);
                ChunkAccess chunk = level.getChunk(cx, cz);
                for (int bx = bxStart; bx <= bxEnd; bx++) {
                    int lx = bx & 15;
                    for (int bz = bzStart; bz <= bzEnd; bz++) {
                        if (y <= chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, lx, bz & 15) + 1) {
                            return this.doPlace(level, random, minX, maxX, minZ, maxZ, minY, maxY, x, y, z, sizeBox, height);
                        }
                    }
                }
            }
        }
        return false;
    }

    @Unique
    private static void chunking$initSpheres(
            double[] coords,
            int sizeCount,
            double minX, double maxX,
            double minY, double maxY,
            double minZ, double maxZ,
            RandomSource random
    ) {
        for (int i = 0; i < sizeCount; i++) {
            float progress = (float) i / (float) sizeCount;
            double px = Mth.lerp(progress, minX, maxX);
            double py = Mth.lerp(progress, minY, maxY);
            double pz = Mth.lerp(progress, minZ, maxZ);
            double scale = random.nextDouble() * (double) sizeCount / 16.0D;
            double radius = ((double) (Mth.sin((float) Math.PI * progress) + 1.0F) * scale + 1.0D) / 2.0D;
            int b = i * 4;
            coords[b] = px;
            coords[b + 1] = py;
            coords[b + 2] = pz;
            coords[b + 3] = radius;
        }
        for (int i1 = 0; i1 < sizeCount - 1; i1++) {
            int b1 = i1 * 4;
            if (coords[b1 + 3] <= 0.0D) continue;
            for (int i2 = i1 + 1; i2 < sizeCount; i2++) {
                int b2 = i2 * 4;
                if (coords[b2 + 3] <= 0.0D) continue;
                double dx = coords[b1] - coords[b2];
                double dy = coords[b1 + 1] - coords[b2 + 1];
                double dz = coords[b1 + 2] - coords[b2 + 2];
                double dr = coords[b1 + 3] - coords[b2 + 3];
                if (dr * dr > dx * dx + dy * dy + dz * dz) {
                    if (dr > 0.0D) coords[b2 + 3] = -1.0D;
                    else coords[b1 + 3] = -1.0D;
                }
            }
        }
    }

    @Unique
    @SuppressWarnings("unchecked")
    private static void chunking$tryBuildFallbackLut(
            OreScratch scratch,
            boolean matched,
            boolean fastValid,
            boolean deterministic,
            BlockState uniform,
            LevelChunkSection sec,
            PalettedContainer<BlockState> states,
            OreMatchPredicate matchPred
    ) {
        scratch.clearLut();
        if (!matched || fastValid || !deterministic || uniform != null || states == null) {
            return;
        }
        if (!((Object) states instanceof PalettedContainerAccess<?> pca)) {
            return;
        }
        PalettedDataAccess<BlockState> da = ((PalettedContainerAccess<BlockState>) pca).chunking$dataAccess();
        if (da == null) return;
        BitStorage st = da.chunking$storage();
        Palette<BlockState> pal = da.chunking$palette();
        if (!(st instanceof SimpleBitStorage sbs)) return;
        int sb = sbs.getBits();
        int ps = pal.getSize();
        if (ps > 0 && ps <= CHUNKING$LUT_STRIDE
                && (sb == 1 || sb == 2 || sb == 4 || sb == 5 || sb == 6 || sb == 7 || sb == 8)) {
            BlockState[] lutPool = scratch.lutPool;
            for (int pi = 0; pi < ps; pi++) {
                lutPool[pi] = matchPred.replacementFor(pal.valueFor(pi));
            }
            scratch.lutSec = sec;
            scratch.lutData = da;
            scratch.lutRaw = sbs.getRaw();
            scratch.lutBits = sb;
            scratch.lutSize = ps;
        }
    }

    @Unique
    private static int chunking$tryPlaceFastBlock(
            WorldGenLevel level,
            OreSectionCache sc,
            LevelChunkSection section,
            PalettedContainer<BlockState> states,
            boolean secUniformNonAir,
            boolean secNoAir,
            long[] fRaw,
            int fBits,
            int fPalSize,
            int fLutBase,
            int fTidBase,
            int fSecIdx,
            int bx, int by, int bz,
            int relX, int relY, int relZ,
            int minSecY, int secCount,
            boolean alwaysPlace,
            float discardChance,
            RandomSource random,
            BlockPos.MutableBlockPos mutPos,
            int targetCount,
            RuleTest rt0, RuleTest rt1,
            BlockState ts0, BlockState ts1,
            BlockReplacement[] targetsArr,
            boolean allTargetsPlainSolid
    ) {
        int blockIdx = (relY << 8) | (relZ << 4) | relX;
        int rawIdx;
        int shift;
        long mask;
        if (fBits == 4) {
            rawIdx = blockIdx >>> 4;
            shift = (blockIdx & 15) << 2;
            mask = 0xFL;
        } else if (fBits == 8) {
            rawIdx = blockIdx >>> 3;
            shift = (blockIdx & 7) << 3;
            mask = 0xFFL;
        } else if (fBits == 5) {
            rawIdx = (blockIdx * 5462) >>> 16;
            shift = (blockIdx - rawIdx * 12) * 5;
            mask = 0x1FL;
        } else if (fBits == 6) {
            rawIdx = (blockIdx * 6554) >>> 16;
            shift = (blockIdx - rawIdx * 10) * 6;
            mask = 0x3FL;
        } else if (fBits == 7) {
            rawIdx = (blockIdx * 7282) >>> 16;
            shift = (blockIdx - rawIdx * 9) * 7;
            mask = 0x7FL;
        } else if (fBits == 2) {
            rawIdx = blockIdx >>> 5;
            shift = (blockIdx & 31) << 1;
            mask = 0x3L;
        } else {
            rawIdx = blockIdx >>> 6;
            shift = blockIdx & 63;
            mask = 0x1L;
        }
        long word = fRaw[rawIdx];
        int oldId = (int) ((word >>> shift) & mask);
        int tIdx = (oldId < fPalSize) ? sc.matchLut[fLutBase + oldId] : -1;
        if (tIdx < 0) return 0;
        boolean skipAir = alwaysPlace
                || (discardChance < 1.0F && random.nextFloat() >= discardChance);
        if (!skipAir && chunking$isAdjacentToAir(level, sc, states, secUniformNonAir, secNoAir, bx, by, bz, relX, relY, relZ, minSecY, secCount)) {
            return 0;
        }
        int newId = sc.targetPalIds[fTidBase + tIdx];
        if (newId >= 0 && newId < fPalSize && newId < (1 << fBits)) {
            if (oldId != newId) {
                fRaw[rawIdx] = (word & ~(mask << shift)) | (((long) newId) << shift);
            }
            return 1;
        }
        BlockState toPlace = (tIdx == 0) ? ts0 : (tIdx == 1 ? ts1 : targetsArr[tIdx].state());
        ((LevelChunkSectionAccess) section).chunking$setBlockStateUnchecked(relX, relY, relZ, toPlace);
        sc.refreshAfterFirstWrite(
                fSecIdx, tIdx, toPlace, mutPos, random, targetCount, rt0, rt1, targetsArr,
                allTargetsPlainSolid, alwaysPlace);
        return 2;
    }

    @Unique
    @SuppressWarnings("unchecked")
    private static int chunking$tryPlaceFallbackBlock(
            WorldGenLevel level,
            OreScratch scratch,
            OreSectionCache sc,
            OreMatchPredicate matchPred,
            LevelChunkSection section,
            PalettedContainer<BlockState> states,
            BlockState secUniform,
            boolean secUniformNonAir,
            boolean secNoAir,
            boolean deterministic,
            boolean alwaysPlace,
            float discardChance,
            RandomSource random,
            BlockPos.MutableBlockPos mutPos,
            int bx, int by, int bz,
            int relX, int relY, int relZ,
            int minSecY, int secCount
    ) {
        BlockState toPlace;
        if (scratch.lutRaw != null && section == scratch.lutSec) {
            int palId = chunking$readRawId(scratch.lutRaw, scratch.lutBits, (relY << 8) | (relZ << 4) | relX);
            if (palId >= 0 && palId < scratch.lutSize) {
                toPlace = scratch.lutPool[palId];
            } else {
                toPlace = matchPred.replacementFor(states.get(relX, relY, relZ));
            }
        } else {
            BlockState state = secUniform != null ? secUniform : states.get(relX, relY, relZ);
            if (deterministic) {
                if (state == scratch.cacheKey0) {
                    toPlace = scratch.cacheVal0;
                } else if (state == scratch.cacheKey1) {
                    toPlace = scratch.cacheVal1;
                } else {
                    mutPos.set(bx, by, bz);
                    toPlace = matchPred.replacementFor(state);
                    scratch.cacheKey1 = scratch.cacheKey0;
                    scratch.cacheVal1 = scratch.cacheVal0;
                    scratch.cacheKey0 = state;
                    scratch.cacheVal0 = toPlace;
                }
            } else {
                mutPos.set(bx, by, bz);
                toPlace = matchPred.replacementFor(state);
            }
        }
        if (toPlace == null) return 0;
        boolean skipAir = alwaysPlace
                || (discardChance < 1.0F && random.nextFloat() >= discardChance);
        if (!skipAir && chunking$isAdjacentToAir(level, sc, states, secUniformNonAir, secNoAir, bx, by, bz, relX, relY, relZ, minSecY, secCount)) {
            return 0;
        }
        ((LevelChunkSectionAccess) section).chunking$setBlockStateUnchecked(relX, relY, relZ, toPlace);
        int flags = 1;
        if (secUniform != null && toPlace != secUniform) {
            sc.clearUniform(section);
            flags |= 2;
        }
        if (toPlace.isAir() && secNoAir) {
            sc.clearNoAir(section);
            flags |= 4;
        }
        if (scratch.lutData != null && section == scratch.lutSec && (Object) states instanceof PalettedContainerAccess<?> pca) {
            PalettedDataAccess<BlockState> curDa = ((PalettedContainerAccess<BlockState>) pca).chunking$dataAccess();
            if (curDa != scratch.lutData) {
                scratch.clearLut();
            }
        }
        return flags;
    }

    /**
     * @author Chunking
     * @reason TL scratch, long[] bitset, uniform-section skip, per-section palette LUT, direct raw[] writes, C2-sized helpers.
     */
    @Overwrite
    protected boolean doPlace(
            WorldGenLevel level,
            RandomSource random,
            double minX, double maxX,
            double minZ, double maxZ,
            double minY, double maxY,
            int x, int y, int z,
            int sizeBox, int height
    ) {
        int placedCount = 0;
        int sizeCount = this.size;
        List<BlockReplacement> targets = this.targetStates;
        int targetCount = targets.size();
        if (targetCount == 0 || sizeCount <= 0) {
            return false;
        }

        OreScratch scratch = CHUNKING$SCRATCH_TL.get();
        if (scratch.inUse) scratch = new OreScratch();
        scratch.inUse = true;

        OreSectionCache sc = scratch.sectionCache;
        BlockPos.MutableBlockPos mutPos = scratch.mutPos;
        double[] coords = scratch.coords;
        if (coords.length < sizeCount * 4) {
            coords = new double[sizeCount * 4];
            scratch.coords = coords;
        }
        int zStride = sizeBox * height;
        int maxEstBit = (sizeBox + 1) + (height + 1) * sizeBox + (sizeBox + 1) * zStride;
        int minWords = maxEstBit > 0 ? (maxEstBit >>> 6) + 1 : 1;
        long[] bits = scratch.bits;
        if (bits.length < minWords) {
            bits = new long[Math.max(minWords, bits.length << 1)];
            scratch.bits = bits;
        }
        int maxWordUsed = -1;

        try {
            chunking$initSpheres(coords, sizeCount, minX, maxX, minY, maxY, minZ, maxZ, random);

            float discardChance = this.discardChanceOnAirExposure;
            boolean alwaysPlace = discardChance <= 0.0F;
            BlockReplacement[] targetsArr = null;
            if (targetCount > 2) {
                if (scratch.targetsBuf.length < targetCount) {
                    scratch.targetsBuf = new BlockReplacement[targetCount];
                }
                targetsArr = scratch.targetsBuf;
                for (int t = 0; t < targetCount; t++) {
                    targetsArr[t] = targets.get(t);
                }
            }
            BlockReplacement t0 = targets.get(0);
            BlockReplacement t1 = targetCount == 2 ? targets.get(1) : null;
            RuleTest rt0 = t0.target();
            BlockState ts0 = t0.state();
            RuleTest rt1 = t1 != null ? t1.target() : null;
            BlockState ts1 = t1 != null ? t1.state() : null;

            boolean deterministic;
            if (targetCount == 1) deterministic = chunking$isDeterministicRuleTest(rt0);
            else if (targetCount == 2) deterministic = chunking$isDeterministicRuleTest(rt0) && chunking$isDeterministicRuleTest(rt1);
            else {
                deterministic = true;
                for (int t = 0; t < targetCount; t++) {
                    if (!chunking$isDeterministicRuleTest(targetsArr[t].target())) {
                        deterministic = false;
                        break;
                    }
                }
            }

            boolean allTargetsPlainSolid = false;
            if (deterministic && targetCount <= CHUNKING$TID_STRIDE) {
                allTargetsPlainSolid = true;
                for (int t = 0; t < targetCount; t++) {
                    if (!chunking$isPlainSolid(targets.get(t).state())) {
                        allTargetsPlainSolid = false;
                        break;
                    }
                }
            }

            OreMatchPredicate matchPred = scratch.matchPred;
            matchPred.targetCount = targetCount;
            matchPred.rt0 = rt0;
            matchPred.rt1 = rt1;
            matchPred.ts0 = ts0;
            matchPred.ts1 = ts1;
            matchPred.targetsArr = targetsArr;
            matchPred.pos = mutPos;
            matchPred.random = random;

            scratch.clearLut();
            scratch.cacheKey0 = null;
            scratch.cacheVal0 = null;
            scratch.cacheKey1 = null;
            scratch.cacheVal1 = null;

            int minBuildY = level.getMinY();
            int maxBuildY = level.getMaxY();
            int minSecY = SectionPos.blockToSectionCoord(minBuildY);
            int secCount = level.getSectionsCount();

            int maxDx = 0, maxDy = 0, maxDz = 0;
            for (int i = 0; i < sizeCount; i++) {
                int b = i * 4;
                double radius = coords[b + 3];
                if (radius <= 0.0D) continue;
                double cx = coords[b], cy = coords[b + 1], cz = coords[b + 2];
                int sx0 = Math.max(Mth.floor(cx - radius), x);
                int sy0 = Math.max(Mth.floor(cy - radius), y);
                int sz0 = Math.max(Mth.floor(cz - radius), z);
                int ex = Math.max(Mth.floor(cx + radius), sx0);
                int ey = Math.min(Math.max(Mth.floor(cy + radius), sy0), maxBuildY);
                int ez = Math.max(Mth.floor(cz + radius), sz0);
                if (ex - x > maxDx) maxDx = ex - x;
                if (ey - y > maxDy) maxDy = ey - y;
                if (ez - z > maxDz) maxDz = ez - z;
            }
            int zLen = Math.max(1, maxDz + 1);
            int yzLen = Math.max(1, maxDy + 1) * zLen;
            int totalBits = Math.max(1, (maxDx + 1) * yzLen);
            int reqWords = ((totalBits - 1) >>> 6) + 1;
            if (bits.length < reqWords) {
                bits = new long[Math.max(reqWords, bits.length << 1)];
                scratch.bits = bits;
            }

            boolean isRegion = level instanceof WorldGenRegion;
            int centerX = Integer.MIN_VALUE, centerZ = Integer.MIN_VALUE;
            int lastOkX = Integer.MIN_VALUE, lastOkZ = Integer.MIN_VALUE;
            int lastFailX = Integer.MIN_VALUE, lastFailZ = Integer.MIN_VALUE;
            if (isRegion) {
                ChunkPos c = ((WorldGenRegion) level).getCenter();
                centerX = c.x(); centerZ = c.z();
                lastOkX = centerX; lastOkZ = centerZ;
            }
            sc.initChunkGrid(isRegion, centerX, centerZ);

            int cachedSX = Integer.MIN_VALUE, cachedSY = Integer.MIN_VALUE, cachedSZ = Integer.MIN_VALUE;
            LevelChunkSection cachedSec = null;
            PalettedContainer<BlockState> cachedStates = null;
            BlockState cachedUniform = null;
            boolean cachedUniformNonAir = false;
            boolean cachedNoAir = false, cachedMatch = false;
            boolean cachedFastValid = false;
            long[] cachedFastRaw = null;
            int cachedFastBits = 0, cachedFastPalSize = 0, cachedLutBase = 0, cachedTidBase = 0, cachedSecIdx = -1;

            for (int i = 0; i < sizeCount; i++) {
                int b = i * 4;
                double radius = coords[b + 3];
                if (radius <= 0.0D) continue;
                double invR = 1.0D / radius;
                double cx = coords[b], cy = coords[b + 1], cz = coords[b + 2];

                int startX = Math.max(Mth.floor(cx - radius), x);
                int startY = Math.max(Mth.floor(cy - radius), y);
                int startZ = Math.max(Mth.floor(cz - radius), z);
                int endX = Math.max(Mth.floor(cx + radius), startX);
                int endY = Math.max(Mth.floor(cy + radius), startY);
                int endZ = Math.max(Mth.floor(cz + radius), startZ);

                int loopStartY = Math.max(startY, minBuildY);
                int loopEndY = Math.min(endY, maxBuildY);
                if (loopStartY > loopEndY) continue;

                int startSecX = startX >> 4, endSecX = endX >> 4;
                int startSecY = loopStartY >> 4, endSecY = loopEndY >> 4;
                int startSecZ = startZ >> 4, endSecZ = endZ >> 4;

                boolean sphereWritable = isRegion
                        && startSecX == lastOkX && endSecX == lastOkX
                        && startSecZ == lastOkZ && endSecZ == lastOkZ;
                boolean singleSection = isRegion && startSecX == endSecX && startSecY == endSecY && startSecZ == endSecZ;

                if (singleSection) {
                    if (!sphereWritable) {
                        if (startSecX == lastFailX && startSecZ == lastFailZ) continue;
                        if (startSecX != centerX || startSecZ != centerZ) {
                            mutPos.set(startX, loopStartY, startZ);
                            if (!level.ensureCanWrite(mutPos)) {
                                lastFailX = startSecX; lastFailZ = startSecZ;
                                continue;
                            }
                        }
                        lastOkX = startSecX; lastOkZ = startSecZ;
                        sphereWritable = true;
                    }
                    if (startSecX != cachedSX || startSecY != cachedSY || startSecZ != cachedSZ) {
                        cachedSX = startSecX; cachedSY = startSecY; cachedSZ = startSecZ;
                        cachedMatch = sc.loadMatchingSection(
                                level, startSecX, startSecY, startSecZ, minSecY, secCount,
                                matchPred, deterministic, !alwaysPlace,
                                mutPos, random, targetCount, rt0, rt1, targetsArr, allTargetsPlainSolid, alwaysPlace);
                        cachedSec = sc.lastSection;
                        cachedStates = sc.lastStates;
                        cachedUniform = sc.lastUniform;
                        cachedUniformNonAir = sc.lastUniformNonAir;
                        cachedNoAir = sc.lastNoAir;
                        cachedFastValid = sc.lastFastValid;
                        cachedFastRaw = sc.lastFastRaw;
                        cachedFastBits = sc.lastFastBits;
                        cachedFastPalSize = sc.lastFastPalSize;
                        cachedLutBase = sc.lastLutBase;
                        cachedTidBase = sc.lastTidBase;
                        cachedSecIdx = sc.lastIdx;
                        chunking$tryBuildFallbackLut(scratch, cachedMatch, cachedFastValid, deterministic, cachedUniform, cachedSec, cachedStates, matchPred);
                    }
                    if (!cachedMatch || cachedSec == null) continue;
                }

                for (int bx = startX; bx <= endX; bx++) {
                    double dx = ((double) bx + 0.5D - cx) * invR;
                    double dx2 = dx * dx;
                    if (dx2 >= 1.0D) continue;
                    int sx = bx >> 4;
                    int relX = bx & 15;
                    int bitBaseX = (bx - x) * yzLen;

                    for (int by = loopStartY; by <= loopEndY; by++) {
                        double dy = ((double) by + 0.5D - cy) * invR;
                        double dxy2 = dx2 + dy * dy;
                        if (dxy2 >= 1.0D) continue;
                        int sy = by >> 4;
                        int relY = by & 15;
                        int bitBaseXY = bitBaseX + (by - y) * zLen;
                        int zLo, zHi;
                        if (endZ - startZ > 3) {
                            double dzSpan = Math.sqrt(1.0D - dxy2) * radius;
                            zLo = Math.max(startZ, Mth.floor(cz - dzSpan - 0.5D) - 1);
                            zHi = Math.min(endZ, Mth.ceil(cz + dzSpan - 0.5D) + 1);
                        } else {
                            zLo = startZ;
                            zHi = endZ;
                        }

                        for (int bz = zLo; bz <= zHi; bz++) {
                            int bitIndex = bitBaseXY + (bz - z);
                            int wIdx = bitIndex >>> 6;
                            long bitMask = 1L << bitIndex;
                            long word = bits[wIdx];
                            if ((word & bitMask) != 0L) continue;
                            double dz = ((double) bz + 0.5D - cz) * invR;
                            if (dxy2 + dz * dz >= 1.0D) continue;
                            bits[wIdx] = word | bitMask;
                            if (wIdx > maxWordUsed) maxWordUsed = wIdx;

                            int sz = bz >> 4;
                            if (!sphereWritable) {
                                if (isRegion) {
                                    if (sx != lastOkX || sz != lastOkZ) {
                                        if (sx == lastFailX && sz == lastFailZ) { bz |= 15; continue; }
                                        if (sx != centerX || sz != centerZ) {
                                            mutPos.set(bx, by, bz);
                                            if (!level.ensureCanWrite(mutPos)) {
                                                lastFailX = sx; lastFailZ = sz; bz |= 15; continue;
                                            }
                                        }
                                        lastOkX = sx; lastOkZ = sz;
                                    }
                                } else {
                                    mutPos.set(bx, by, bz);
                                    if (!level.ensureCanWrite(mutPos)) continue;
                                }
                            }

                            if (!singleSection && (sx != cachedSX || sy != cachedSY || sz != cachedSZ)) {
                                cachedSX = sx; cachedSY = sy; cachedSZ = sz;
                                cachedMatch = sc.loadMatchingSection(
                                        level, sx, sy, sz, minSecY, secCount,
                                        matchPred, deterministic, !alwaysPlace,
                                        mutPos, random, targetCount, rt0, rt1, targetsArr, allTargetsPlainSolid, alwaysPlace);
                                cachedSec = sc.lastSection;
                                cachedStates = sc.lastStates;
                                cachedUniform = sc.lastUniform;
                                cachedUniformNonAir = sc.lastUniformNonAir;
                                cachedNoAir = sc.lastNoAir;
                                cachedFastValid = sc.lastFastValid;
                                cachedFastRaw = sc.lastFastRaw;
                                cachedFastBits = sc.lastFastBits;
                                cachedFastPalSize = sc.lastFastPalSize;
                                cachedLutBase = sc.lastLutBase;
                                cachedTidBase = sc.lastTidBase;
                                cachedSecIdx = sc.lastIdx;
                                chunking$tryBuildFallbackLut(scratch, cachedMatch, cachedFastValid, deterministic, cachedUniform, cachedSec, cachedStates, matchPred);
                            }
                            if (!cachedMatch || cachedSec == null) {
                                bz |= 15;
                                continue;
                            }

                            int relZ = bz & 15;
                            if (cachedFastValid) {
                                if (cachedFastBits == 4) {
                                    int bIdx = (relY << 8) | (relZ << 4) | relX;
                                    int oId = (int) ((cachedFastRaw[bIdx >>> 4] >>> ((bIdx & 15) << 2)) & 0xFL);
                                    if (oId < cachedFastPalSize && sc.matchLut[cachedLutBase + oId] < 0) {
                                        continue;
                                    }
                                }
                                int res = chunking$tryPlaceFastBlock(
                                        level, sc, cachedSec, cachedStates, cachedUniformNonAir, cachedNoAir,
                                        cachedFastRaw, cachedFastBits, cachedFastPalSize, cachedLutBase, cachedTidBase, cachedSecIdx,
                                        bx, by, bz, relX, relY, relZ, minSecY, secCount,
                                        alwaysPlace, discardChance, random, mutPos,
                                        targetCount, rt0, rt1, ts0, ts1, targetsArr, allTargetsPlainSolid);
                                if (res > 0) {
                                    placedCount++;
                                    if (res == 2) {
                                        cachedFastValid = sc.lastFastValid;
                                        cachedFastRaw = sc.lastFastRaw;
                                        cachedFastBits = sc.lastFastBits;
                                        cachedFastPalSize = sc.lastFastPalSize;
                                    }
                                }
                            } else {
                                int flags = chunking$tryPlaceFallbackBlock(
                                        level, scratch, sc, matchPred, cachedSec, cachedStates,
                                        cachedUniform, cachedUniformNonAir, cachedNoAir,
                                        deterministic, alwaysPlace, discardChance, random, mutPos,
                                        bx, by, bz, relX, relY, relZ, minSecY, secCount);
                                if (flags != 0) {
                                    placedCount++;
                                    if ((flags & 2) != 0) cachedUniform = null;
                                    if ((flags & 4) != 0) { cachedUniformNonAir = false; cachedNoAir = false; }
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            OreMatchPredicate mp = scratch.matchPred;
            mp.rt0 = null; mp.rt1 = null; mp.ts0 = null; mp.ts1 = null;
            mp.targetsArr = null; mp.pos = null; mp.random = null;
            scratch.clearLut();
            scratch.cacheKey0 = null; scratch.cacheVal0 = null;
            scratch.cacheKey1 = null; scratch.cacheVal1 = null;
            Arrays.fill(scratch.lutPool, null);
            if (targetCount > 2) Arrays.fill(scratch.targetsBuf, 0, targetCount, null);
            sc.releaseAll();
            if (maxWordUsed >= 0) Arrays.fill(bits, 0, maxWordUsed + 1, 0L);
            scratch.inUse = false;
        }
        return placedCount > 0;
    }

    @Unique
    private static boolean chunking$isAdjacentToAir(
            WorldGenLevel level, OreSectionCache sc,
            PalettedContainer<BlockState> curStates,
            boolean curUniformNonAir, boolean curNoAir,
            int x, int y, int z, int rx, int ry, int rz,
            int minSecY, int secCount
    ) {
        if (curNoAir && rx > 0 && rx < 15 && ry > 0 && ry < 15 && rz > 0 && rz < 15) {
            return false;
        }
        if (rx > 0 && rx < 15 && ry > 0 && ry < 15 && rz > 0 && rz < 15) {
            if (curUniformNonAir) return false;
            return curStates.get(rx - 1, ry, rz).isAir()
                    || curStates.get(rx + 1, ry, rz).isAir()
                    || curStates.get(rx, ry - 1, rz).isAir()
                    || curStates.get(rx, ry + 1, rz).isAir()
                    || curStates.get(rx, ry, rz - 1).isAir()
                    || curStates.get(rx, ry, rz + 1).isAir();
        }
        return sc.getBlockState(level, x - 1, y, z, minSecY, secCount).isAir()
                || sc.getBlockState(level, x + 1, y, z, minSecY, secCount).isAir()
                || sc.getBlockState(level, x, y - 1, z, minSecY, secCount).isAir()
                || sc.getBlockState(level, x, y + 1, z, minSecY, secCount).isAir()
                || sc.getBlockState(level, x, y, z - 1, minSecY, secCount).isAir()
                || sc.getBlockState(level, x, y, z + 1, minSecY, secCount).isAir();
    }
}
