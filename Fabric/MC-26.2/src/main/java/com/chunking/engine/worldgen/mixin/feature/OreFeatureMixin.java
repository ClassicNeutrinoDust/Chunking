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
import net.minecraft.world.level.chunk.HashMapPalette;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration;
import net.minecraft.world.level.levelgen.structure.templatesystem.AlwaysTrueTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.BlockMatchTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.BlockStateMatchTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.RuleTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.TagMatchTest;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

@Mixin(OreFeature.class)
public abstract class OreFeatureMixin {
    @Unique
    private static final Predicate<BlockState> CHUNKING$IS_AIR = BlockBehaviour.BlockStateBase::isAir;

    @Unique
    private static final ThreadLocal<OreScratch> CHUNKING$SCRATCH_TL =
            ThreadLocal.withInitial(OreScratch::new);

    @Unique
    private static final int CHUNKING$LUT_STRIDE = 64;

    @Unique
    private static final int CHUNKING$TID_STRIDE = 4;

    @Unique
    private static boolean chunking$isPlainSolid(BlockState state) {
        return state != null && !state.isAir() && !state.isRandomlyTicking() && state.getFluidState().isEmpty();
    }

    @Unique
    private static int chunking$expectedRawLen(int bits) {
        return switch (bits) {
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
        if (test == null) {
            return false;
        }
        Class<?> cls = test.getClass();
        return cls == TagMatchTest.class
                || cls == BlockMatchTest.class
                || cls == BlockStateMatchTest.class
                || cls == AlwaysTrueTest.class;
    }

    @Unique
    private static boolean chunking$matchesAnyTarget(
            BlockState state,
            RandomSource random,
            int targetCount,
            OreConfiguration.TargetBlockState t0,
            OreConfiguration.TargetBlockState t1,
            OreConfiguration.TargetBlockState[] targetsArr
    ) {
        if (targetCount == 1) {
            return t0.target.test(state, random);
        }
        if (targetCount == 2) {
            return t0.target.test(state, random) || t1.target.test(state, random);
        }
        for (int t = 0; t < targetCount; t++) {
            if (targetsArr[t].target.test(state, random)) {
                return true;
            }
        }
        return false;
    }

    @Unique
    private static final class OreMatchPredicate implements Predicate<BlockState> {
        private int targetCount;
        private RuleTest rt0;
        private RuleTest rt1;
        private OreConfiguration.TargetBlockState[] targetsArr;
        private RandomSource random;

        void configure(
                int targetCount,
                RuleTest rt0,
                RuleTest rt1,
                OreConfiguration.TargetBlockState[] targetsArr,
                RandomSource random
        ) {
            this.targetCount = targetCount;
            this.rt0 = rt0;
            this.rt1 = rt1;
            this.targetsArr = targetsArr;
            this.random = random;
        }

        void clear() {
            this.targetCount = 0;
            this.rt0 = null;
            this.rt1 = null;
            this.targetsArr = null;
            this.random = null;
        }

        @Override
        public boolean test(BlockState state) {
            int n = this.targetCount;
            if (n == 1) {
                return this.rt0.test(state, this.random);
            }
            if (n == 2) {
                return this.rt0.test(state, this.random) || this.rt1.test(state, this.random);
            }
            OreConfiguration.TargetBlockState[] arr = this.targetsArr;
            for (int t = 0; t < n; t++) {
                if (arr[t].target.test(state, this.random)) {
                    return true;
                }
            }
            return false;
        }
    }

    @Unique
    private static final class OreScratch {
        long[] bits = new long[32];
        double[] coords = new double[256];
        final BlockPos.MutableBlockPos mutPos = new BlockPos.MutableBlockPos();
        final OreSectionCache sectionCache = new OreSectionCache();
        final OreMatchPredicate matchPred = new OreMatchPredicate();
        boolean inUse;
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
        private byte[] matchFlags = new byte[16]; // 0 = untested, 1 = may match / mixed, 2 = non-matching
        private boolean[] fastLutValid = new boolean[16];
        private long[][] fastRawArr = new long[16][];
        private int[] fastBitsArr = new int[16];
        private int[] fastPalSizeArr = new int[16];
        @SuppressWarnings("unchecked")
        private Palette<BlockState>[] fastPaletteArr = new Palette[16];
        byte[] matchLut = new byte[16 * CHUNKING$LUT_STRIDE];
        int[] targetPalIds = new int[16 * CHUNKING$TID_STRIDE];
        private int[] slotTable = new int[64]; // direct-mapped cache: idx + 1, 0 = empty
        private int[] usedSlots = new int[64];
        private int usedSlotCount;
        private int lastSecX = Integer.MIN_VALUE;
        private int lastSecY = Integer.MIN_VALUE;
        private int lastSecZ = Integer.MIN_VALUE;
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
        private long lastSectionKey = Long.MIN_VALUE;

        void initChunkGrid(boolean isRegion, int centerX, int centerZ) {
            if (isRegion) {
                this.gridCenterX = centerX;
                this.gridCenterZ = centerZ;
            } else {
                this.gridCenterX = Integer.MIN_VALUE;
                this.gridCenterZ = Integer.MIN_VALUE;
            }
        }

        private static int hashSlot(int sx, int sy, int sz) {
            return ((sx * 73856093) ^ (sy * 19349663) ^ (sz * 83492791)) & 63;
        }

        private void putSlot(int h, int idxPlusOne) {
            if (this.slotTable[h] == 0) {
                this.usedSlots[this.usedSlotCount++] = h;
            }
            this.slotTable[h] = idxPlusOne;
        }

        private void selectCached(int i, long key, int sx, int sy, int sz) {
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
            this.lastSectionKey = key;
            this.lastSecX = sx;
            this.lastSecY = sy;
            this.lastSecZ = sz;
        }

        @SuppressWarnings("unchecked")
        private int ensureSectionIndex(WorldGenLevel level, int sx, int sy, int sz, int secIdx) {
            if (this.lastIdx >= 0 && this.lastSecX == sx && this.lastSecY == sy && this.lastSecZ == sz) {
                return this.lastIdx;
            }
            long key = SectionPos.asLong(sx, sy, sz);
            long[] ks = this.keys;
            int h = hashSlot(sx, sy, sz);
            int mapped = this.slotTable[h];
            if (mapped > 0) {
                int i = mapped - 1;
                if (ks[i] == key) {
                    selectCached(i, key, sx, sy, sz);
                    return i;
                }
            }
            for (int i = 0, n = this.count; i < n; i++) {
                if (ks[i] == key) {
                    putSlot(h, i + 1);
                    selectCached(i, key, sx, sy, sz);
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
                if ((Object) states instanceof PalettedContainerAccess<?> palAcc) {
                    uniform = ((PalettedContainerAccess<BlockState>) palAcc).chunking$getSingleUniformValue();
                }
                uniformNonAir = uniform != null && !uniform.isAir();
            }
            LevelChunkSection[] secs = this.sections;
            PalettedContainer<BlockState>[] stArr = this.statesArr;
            BlockState[] uniArr = this.uniformStates;
            boolean[] uniNonAir = this.uniformNonAirArr;
            boolean[] noAir = this.noAirArr;
            byte[] flags = this.matchFlags;
            boolean[] fValid = this.fastLutValid;
            long[][] fRaw = this.fastRawArr;
            int[] fBits = this.fastBitsArr;
            int[] fPalSz = this.fastPalSizeArr;
            Palette<BlockState>[] fPal = this.fastPaletteArr;
            if (this.count == ks.length) {
                int newCap = ks.length << 1;
                ks = Arrays.copyOf(ks, newCap);
                secs = Arrays.copyOf(secs, newCap);
                stArr = Arrays.copyOf(stArr, newCap);
                uniArr = Arrays.copyOf(uniArr, newCap);
                uniNonAir = Arrays.copyOf(uniNonAir, newCap);
                noAir = Arrays.copyOf(noAir, newCap);
                flags = Arrays.copyOf(flags, newCap);
                fValid = Arrays.copyOf(fValid, newCap);
                fRaw = Arrays.copyOf(fRaw, newCap);
                fBits = Arrays.copyOf(fBits, newCap);
                fPalSz = Arrays.copyOf(fPalSz, newCap);
                fPal = Arrays.copyOf(fPal, newCap);
                this.matchLut = Arrays.copyOf(this.matchLut, newCap * CHUNKING$LUT_STRIDE);
                this.targetPalIds = Arrays.copyOf(this.targetPalIds, newCap * CHUNKING$TID_STRIDE);
                this.keys = ks;
                this.sections = secs;
                this.statesArr = stArr;
                this.uniformStates = uniArr;
                this.uniformNonAirArr = uniNonAir;
                this.noAirArr = noAir;
                this.matchFlags = flags;
                this.fastLutValid = fValid;
                this.fastRawArr = fRaw;
                this.fastBitsArr = fBits;
                this.fastPalSizeArr = fPalSz;
                this.fastPaletteArr = fPal;
            }
            int idx = this.count++;
            ks[idx] = key;
            secs[idx] = sec;
            stArr[idx] = states;
            uniArr[idx] = uniform;
            uniNonAir[idx] = uniformNonAir;
            noAir[idx] = uniformNonAir;
            flags[idx] = 0;
            fValid[idx] = false;
            fRaw[idx] = null;
            fBits[idx] = 0;
            fPalSz[idx] = 0;
            fPal[idx] = null;
            this.putSlot(h, idx + 1);
            selectCached(idx, key, sx, sy, sz);
            return idx;
        }

        @SuppressWarnings("unchecked")
        private boolean scanPaletteSinglePass(
                int idx,
                PalettedContainer<BlockState> states,
                RandomSource random,
                int targetCount,
                RuleTest rt0,
                RuleTest rt1,
                OreConfiguration.TargetBlockState[] targetsArr,
                boolean allTargetsPlainSolid,
                boolean alwaysPlace,
                boolean checkAir
        ) {
            if (!((Object) states instanceof PalettedContainerAccess<?> rawAcc)) {
                return false;
            }
            PalettedContainerAccess<BlockState> acc = (PalettedContainerAccess<BlockState>) rawAcc;
            PalettedDataAccess<BlockState> d = acc.chunking$dataAccess();
            if (d == null) {
                return false;
            }
            BitStorage storage = d.chunking$storage();
            Palette<BlockState> palette = d.chunking$palette();
            if (!(storage instanceof SimpleBitStorage simple)
                    || (!(palette instanceof LinearPalette<?>) && !(palette instanceof HashMapPalette<?>))) {
                return false;
            }
            int palSize = palette.getSize();
            if (palSize <= 0 || palSize > CHUNKING$LUT_STRIDE) {
                return false;
            }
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
                if (st.isAir()) {
                    anyAir = true;
                }
                int matched = -1;
                if (targetCount == 1) {
                    if (rt0.test(st, random)) {
                        matched = 0;
                    }
                } else if (targetCount == 2) {
                    if (rt0.test(st, random)) {
                        matched = 0;
                        if (!alwaysPlace && rt1.test(st, random)) {
                            ambiguous = true;
                        }
                    } else if (rt1.test(st, random)) {
                        matched = 1;
                    }
                } else {
                    for (int t = 0; t < targetCount; t++) {
                        if (targetsArr[t].target.test(st, random)) {
                            matched = t;
                            if (!alwaysPlace) {
                                for (int t2 = t + 1; t2 < targetCount; t2++) {
                                    if (targetsArr[t2].target.test(st, random)) {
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
                    if (!chunking$isPlainSolid(st)) {
                        allMatchedPlain = false;
                    }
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
                RandomSource random,
                int targetCount,
                RuleTest rt0,
                RuleTest rt1,
                OreConfiguration.TargetBlockState[] targetsArr,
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
            PalettedDataAccess<BlockState> d = acc.chunking$dataAccess();
            if (d == null) {
                this.fastLutValid[idx] = false;
                this.lastFastValid = false;
                return;
            }
            BitStorage storage = d.chunking$storage();
            Palette<BlockState> palette = d.chunking$palette();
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
                // palette resized: rebuild LUT, drop cached IDs
                if (!scanPaletteSinglePass(idx, states, random, targetCount, rt0, rt1, targetsArr,
                        allTargetsPlainSolid, alwaysPlace, !alwaysPlace)) {
                    this.fastLutValid[idx] = false;
                    this.lastFastValid = false;
                    return;
                }
                if (!this.fastLutValid[idx]) {
                    return;
                }
            } else {
                // same palette: only fill matchLut for newly added IDs
                int prevSize = this.fastPalSizeArr[idx];
                byte[] lut = this.matchLut;
                for (int id = prevSize; id < palSize; id++) {
                    BlockState st = palette.valueFor(id);
                    int matched = -1;
                    if (targetCount == 1) {
                        if (rt0.test(st, random)) {
                            matched = 0;
                        }
                    } else if (targetCount == 2) {
                        if (rt0.test(st, random)) {
                            matched = 0;
                        } else if (rt1.test(st, random)) {
                            matched = 1;
                        }
                    } else {
                        for (int t = 0; t < targetCount; t++) {
                            if (targetsArr[t].target.test(st, random)) {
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
            // find palette ID of the state we just wrote
            int foundId = -1;
            for (int id = 0; id < palSize; id++) {
                if (palette.valueFor(id) == placedState) {
                    foundId = id;
                    break;
                }
            }
            if (foundId >= 0) {
                this.targetPalIds[tidBase + tIdx] = foundId;
            }
            this.lastFastValid = this.fastLutValid[idx];
        }

        boolean loadMatchingSection(
                WorldGenLevel level,
                int sx,
                int sy,
                int sz,
                int minSecY,
                int sectionsCount,
                OreMatchPredicate matchPred,
                boolean deterministicRules,
                boolean checkAir,
                RandomSource random,
                int targetCount,
                RuleTest rt0,
                RuleTest rt1,
                OreConfiguration.TargetBlockState[] targetsArr,
                boolean allTargetsPlainSolid,
                boolean alwaysPlace
        ) {
            int secIdx = sy - minSecY;
            if (secIdx < 0 || secIdx >= sectionsCount) {
                this.lastSection = null;
                this.lastStates = null;
                this.lastUniform = null;
                this.lastUniformNonAir = false;
                this.lastNoAir = false;
                this.lastFastValid = false;
                return false;
            }
            int idx = ensureSectionIndex(level, sx, sy, sz, secIdx);
            if (idx < 0 || this.lastSection == null) {
                this.lastFastValid = false;
                return false;
            }
            byte flag = this.lastMatchFlag;
            if (flag == 2) {
                return false;
            }
            if (flag == 1) {
                return true;
            }
            BlockState uniform = this.lastUniform;
            PalettedContainer<BlockState> states = this.lastStates;
            if (deterministicRules && uniform == null && states != null) {
                if (scanPaletteSinglePass(idx, states, random, targetCount, rt0, rt1, targetsArr,
                        allTargetsPlainSolid, alwaysPlace, checkAir)) {
                    return this.lastMatchFlag == 1;
                }
            }
            if (deterministicRules) {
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
            boolean noAir = this.lastUniformNonAir || (checkAir && states != null && !states.maybeHas(CHUNKING$IS_AIR));
            this.noAirArr[idx] = noAir;
            this.lastNoAir = noAir;
            this.matchFlags[idx] = 1;
            this.lastMatchFlag = 1;
            this.fastLutValid[idx] = false;
            this.lastFastValid = false;
            return true;
        }

        void clearUniform(LevelChunkSection section) {
            if (this.lastSection == section) {
                this.lastUniform = null;
                this.lastUniformNonAir = false;
                if (this.lastIdx >= 0) {
                    this.uniformStates[this.lastIdx] = null;
                    this.uniformNonAirArr[this.lastIdx] = false;
                }
                return;
            }
            LevelChunkSection[] secs = this.sections;
            for (int i = 0, n = this.count; i < n; i++) {
                if (secs[i] == section) {
                    this.uniformStates[i] = null;
                    this.uniformNonAirArr[i] = false;
                    return;
                }
            }
        }

        void clearNoAir(LevelChunkSection section) {
            if (this.lastSection == section) {
                this.lastUniformNonAir = false;
                this.lastNoAir = false;
                if (this.lastIdx >= 0) {
                    this.uniformNonAirArr[this.lastIdx] = false;
                    this.noAirArr[this.lastIdx] = false;
                }
                return;
            }
            LevelChunkSection[] secs = this.sections;
            for (int i = 0, n = this.count; i < n; i++) {
                if (secs[i] == section) {
                    this.uniformNonAirArr[i] = false;
                    this.noAirArr[i] = false;
                    return;
                }
            }
        }

        BlockState getBlockState(WorldGenLevel level, int bx, int by, int bz, int minSecY, int sectionsCount) {
            int sy = by >> 4;
            int secIdx = sy - minSecY;
            if (secIdx < 0 || secIdx >= sectionsCount) {
                return Blocks.AIR.defaultBlockState();
            }
            int idx = ensureSectionIndex(level, bx >> 4, sy, bz >> 4, secIdx);
            if (idx < 0 || this.lastSection == null) {
                return Blocks.AIR.defaultBlockState();
            }
            if (this.lastUniformNonAir || (this.lastMatchFlag == 2 && this.lastUniform != null)) {
                return this.lastUniform;
            }
            return this.lastStates.get(bx & 15, by & 15, bz & 15);
        }

        void releaseAll() {
            LevelChunkSection[] secs = this.sections;
            PalettedContainer<BlockState>[] stArr = this.statesArr;
            BlockState[] uniArr = this.uniformStates;
            boolean[] fValid = this.fastLutValid;
            long[][] fRaw = this.fastRawArr;
            Palette<BlockState>[] fPal = this.fastPaletteArr;
            for (int i = 0, n = this.count; i < n; i++) {
                LevelChunkSection sec = secs[i];
                if (sec != null) {
                    sec.release();
                    secs[i] = null;
                }
                stArr[i] = null;
                uniArr[i] = null;
                fValid[i] = false;
                fRaw[i] = null;
                fPal[i] = null;
            }
            this.count = 0;
            this.lastFastValid = false;
            this.lastFastRaw = null;
            int used = this.usedSlotCount;
            if (used > 0) {
                int[] st = this.slotTable;
                int[] us = this.usedSlots;
                for (int i = 0; i < used; i++) {
                    st[us[i]] = 0;
                }
                this.usedSlotCount = 0;
            }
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
            this.lastSectionKey = Long.MIN_VALUE;
            this.lastSecX = Integer.MIN_VALUE;
            this.lastSecY = Integer.MIN_VALUE;
            this.lastSecZ = Integer.MIN_VALUE;
        }
    }

    @Shadow
    protected static boolean shouldSkipAirCheck(RandomSource random, float discardChanceOnAirExposure) {
        throw new AssertionError();
    }

    /**
     * @author Chunking
     * @reason Check OCEAN_FLOOR_WG per chunk with build-height fast paths.
     */
    @Overwrite
    public boolean place(FeaturePlaceContext<OreConfiguration> context) {
        RandomSource random = context.random();
        BlockPos origin = context.origin();
        WorldGenLevel level = context.level();
        OreConfiguration config = context.config();
        float angle = random.nextFloat() * (float) Math.PI;
        float spread = (float) config.size / 8.0F;
        int radius = Mth.ceil(((float) config.size / 16.0F * 2.0F + 1.0F) / 2.0F);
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
        int size = 2 * (spreadCeil + radius);
        int height = 2 * (2 + radius);

        int minBuildY = level.getMinY();
        if (y < minBuildY) {
            return this.doPlace(level, random, config, minX, maxX, minZ, maxZ, minY, maxY, x, y, z, size, height);
        }
        if (y > level.getMaxY() + 1) {
            return false;
        }

        int maxXBlock = x + size;
        int maxZBlock = z + size;
        int minChunkX = x >> 4;
        int maxChunkX = maxXBlock >> 4;
        int minChunkZ = z >> 4;
        int maxChunkZ = maxZBlock >> 4;

        for (int cx = minChunkX; cx <= maxChunkX; cx++) {
            int bxStart = Math.max(x, cx << 4);
            int bxEnd = Math.min(maxXBlock, (cx << 4) + 15);
            for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                int bzStart = Math.max(z, cz << 4);
                int bzEnd = Math.min(maxZBlock, (cz << 4) + 15);
                ChunkAccess chunk = level.getChunk(cx, cz);
                for (int bx = bxStart; bx <= bxEnd; bx++) {
                    int lx = bx & 15;
                    for (int bz = bzStart; bz <= bzEnd; bz++) {
                        if (y <= chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, lx, bz & 15) + 1) {
                            return this.doPlace(level, random, config, minX, maxX, minZ, maxZ, minY, maxY, x, y, z, size, height);
                        }
                    }
                }
            }
        }
        return false;
    }

    /**
     * @author Chunking
     * @reason TL scratch, long[] bitset, uniform-section skip, RuleTest cache.
     */
    @Overwrite
    protected boolean doPlace(
            WorldGenLevel level,
            RandomSource random,
            OreConfiguration config,
            double minX,
            double maxX,
            double minZ,
            double maxZ,
            double minY,
            double maxY,
            int x,
            int y,
            int z,
            int size,
            int height
    ) {
        int placedCount = 0;
        OreScratch scratch = CHUNKING$SCRATCH_TL.get();
        if (scratch.inUse) {
            scratch = new OreScratch();
        }
        scratch.inUse = true;

        OreSectionCache sectionCache = scratch.sectionCache;
        BlockPos.MutableBlockPos mutPos = scratch.mutPos;
        int sizeCount = config.size;
        int neededDoubles = sizeCount * 4;
        double[] coords = scratch.coords;
        if (coords.length < neededDoubles) {
            coords = new double[neededDoubles];
            scratch.coords = coords;
        }

        int zStride = size * height;
        int maxEstBit = (size + 1) + (height + 1) * size + (size + 1) * zStride;
        int minWords = maxEstBit > 0 ? (maxEstBit >>> 6) + 1 : 1;
        long[] bits = scratch.bits;
        if (bits.length < minWords) {
            bits = new long[Math.max(minWords, bits.length << 1)];
            scratch.bits = bits;
        }
        int maxWordUsed = -1;

        try {
            for (int i = 0; i < sizeCount; i++) {
                float progress = (float) i / (float) sizeCount;
                double px = Mth.lerp(progress, minX, maxX);
                double py = Mth.lerp(progress, minY, maxY);
                double pz = Mth.lerp(progress, minZ, maxZ);
                double scale = random.nextDouble() * (double) sizeCount / 16.0D;
                double radius = ((double) (Mth.sin((float) Math.PI * progress) + 1.0F) * scale + 1.0D) / 2.0D;
                int base = i * 4;
                coords[base] = px;
                coords[base + 1] = py;
                coords[base + 2] = pz;
                coords[base + 3] = radius;
            }

            List<OreConfiguration.TargetBlockState> targetStates = config.targetStates;
            int targetCount = targetStates.size();
            if (targetCount == 0) {
                return false;
            }

            for (int i1 = 0; i1 < sizeCount - 1; i1++) {
                int base1 = i1 * 4;
                if (coords[base1 + 3] <= 0.0D) {
                    continue;
                }
                for (int i2 = i1 + 1; i2 < sizeCount; i2++) {
                    int base2 = i2 * 4;
                    if (coords[base2 + 3] <= 0.0D) {
                        continue;
                    }
                    double dx = coords[base1] - coords[base2];
                    double dy = coords[base1 + 1] - coords[base2 + 1];
                    double dz = coords[base1 + 2] - coords[base2 + 2];
                    double dr = coords[base1 + 3] - coords[base2 + 3];
                    if (dr * dr > dx * dx + dy * dy + dz * dz) {
                        if (dr > 0.0D) {
                            coords[base2 + 3] = -1.0D;
                        } else {
                            coords[base1 + 3] = -1.0D;
                        }
                    }
                }
            }

            float discardChance = config.discardChanceOnAirExposure;
            boolean alwaysPlace = discardChance <= 0.0F;
            OreConfiguration.TargetBlockState[] targetsArr = targetCount > 2
                    ? targetStates.toArray(new OreConfiguration.TargetBlockState[targetCount])
                    : null;
            OreConfiguration.TargetBlockState t0 = targetStates.get(0);
            OreConfiguration.TargetBlockState t1 = targetCount == 2 ? targetStates.get(1) : null;
            RuleTest rt0 = t0.target;
            BlockState ts0 = t0.state;
            RuleTest rt1 = t1 != null ? t1.target : null;
            BlockState ts1 = t1 != null ? t1.state : null;

            boolean deterministicRules;
            if (targetCount == 1) {
                deterministicRules = chunking$isDeterministicRuleTest(rt0);
            } else if (targetCount == 2) {
                deterministicRules = chunking$isDeterministicRuleTest(rt0) && chunking$isDeterministicRuleTest(rt1);
            } else {
                deterministicRules = true;
                for (int t = 0; t < targetCount; t++) {
                    if (!chunking$isDeterministicRuleTest(targetsArr[t].target)) {
                        deterministicRules = false;
                        break;
                    }
                }
            }

            OreMatchPredicate matchPred = scratch.matchPred;
            if (deterministicRules) {
                matchPred.configure(targetCount, rt0, rt1, targetsArr, random);
            }

            boolean allTargetsPlainSolid = false;
            if (deterministicRules && targetCount <= CHUNKING$TID_STRIDE) {
                allTargetsPlainSolid = true;
                for (int t = 0; t < targetCount; t++) {
                    if (!chunking$isPlainSolid(targetStates.get(t).state)) {
                        allTargetsPlainSolid = false;
                        break;
                    }
                }
            }
            byte[] matchLut = sectionCache.matchLut;
            int[] targetPalIds = sectionCache.targetPalIds;

            // 2-slot cache for deterministic RuleTests
            BlockState cacheKey0 = null;
            BlockState cacheVal0 = null;
            BlockState cacheKey1 = null;
            BlockState cacheVal1 = null;

            int minBuildY = level.getMinY();
            int maxBuildY = level.getMaxY();
            int minSecY = SectionPos.blockToSectionCoord(minBuildY);
            int sectionsCount = level.getSectionsCount();

            boolean isWorldGenRegion = level instanceof WorldGenRegion;
            int lastOkChunkX = Integer.MIN_VALUE;
            int lastOkChunkZ = Integer.MIN_VALUE;
            int lastFailChunkX = Integer.MIN_VALUE;
            int lastFailChunkZ = Integer.MIN_VALUE;
            int centerChunkX = Integer.MIN_VALUE;
            int centerChunkZ = Integer.MIN_VALUE;
            if (isWorldGenRegion) {
                ChunkPos center = ((WorldGenRegion) level).getCenter();
                centerChunkX = center.x();
                centerChunkZ = center.z();
                lastOkChunkX = centerChunkX;
                lastOkChunkZ = centerChunkZ;
            }
            sectionCache.initChunkGrid(isWorldGenRegion, centerChunkX, centerChunkZ);

            int cachedSecX = Integer.MIN_VALUE;
            int cachedSecY = Integer.MIN_VALUE;
            int cachedSecZ = Integer.MIN_VALUE;
            LevelChunkSection cachedSection = null;
            PalettedContainer<BlockState> cachedStates = null;
            BlockState cachedUniform = null;
            boolean cachedUniformNonAir = false;
            boolean cachedNoAir = false;
            boolean cachedSectionMatches = false;
            boolean cachedFastValid = false;
            long[] cachedFastRaw = null;
            int cachedFastBits = 0;
            int cachedFastPalSize = 0;
            int cachedLutBase = 0;
            int cachedTidBase = 0;
            int cachedSecIdx = -1;

            for (int i = 0; i < sizeCount; i++) {
                int base = i * 4;
                double radius = coords[base + 3];
                if (radius <= 0.0D) {
                    continue;
                }
                double invR = 1.0D / radius;
                double cx = coords[base];
                double cy = coords[base + 1];
                double cz = coords[base + 2];

                int startX = Math.max(Mth.floor(cx - radius), x);
                int startY = Math.max(Mth.floor(cy - radius), y);
                int startZ = Math.max(Mth.floor(cz - radius), z);
                int endX = Math.max(Mth.floor(cx + radius), startX);
                int endY = Math.max(Mth.floor(cy + radius), startY);
                int endZ = Math.max(Mth.floor(cz + radius), startZ);

                int loopStartY = Math.max(startY, minBuildY);
                int loopEndY = Math.min(endY, maxBuildY);
                if (loopStartY > loopEndY) {
                    continue;
                }

                int startSecX = startX >> 4;
                int endSecX = endX >> 4;
                int startSecY = loopStartY >> 4;
                int endSecY = loopEndY >> 4;
                int startSecZ = startZ >> 4;
                int endSecZ = endZ >> 4;

                boolean sphereWritable = isWorldGenRegion
                        && startSecX == lastOkChunkX && endSecX == lastOkChunkX
                        && startSecZ == lastOkChunkZ && endSecZ == lastOkChunkZ;

                LevelChunkSection singleSection = null;
                PalettedContainer<BlockState> singleStates = null;
                BlockState singleUniform = null;
                boolean singleUniformNonAir = false;
                boolean singleNoAir = false;
                boolean singleFastValid = false;
                long[] singleFastRaw = null;
                int singleFastBits = 0;
                int singleFastPalSize = 0;
                int singleLutBase = 0;
                int singleTidBase = 0;
                int singleSecIdx = -1;
                if (isWorldGenRegion && startSecX == endSecX && startSecY == endSecY && startSecZ == endSecZ) {
                    if (!sphereWritable) {
                        if (startSecX != lastOkChunkX || startSecZ != lastOkChunkZ) {
                            if (startSecX == lastFailChunkX && startSecZ == lastFailChunkZ) {
                                continue;
                            }
                            if (startSecX != centerChunkX || startSecZ != centerChunkZ) {
                                mutPos.set(startX, loopStartY, startZ);
                                if (!level.ensureCanWrite(mutPos)) {
                                    lastFailChunkX = startSecX;
                                    lastFailChunkZ = startSecZ;
                                    continue;
                                }
                            }
                            lastOkChunkX = startSecX;
                            lastOkChunkZ = startSecZ;
                        }
                        sphereWritable = true;
                    }
                    if (startSecX != cachedSecX || startSecY != cachedSecY || startSecZ != cachedSecZ) {
                        cachedSecX = startSecX;
                        cachedSecY = startSecY;
                        cachedSecZ = startSecZ;
                        cachedSectionMatches = sectionCache.loadMatchingSection(
                                level, startSecX, startSecY, startSecZ, minSecY, sectionsCount,
                                matchPred, deterministicRules, !alwaysPlace,
                                random, targetCount, rt0, rt1, targetsArr, allTargetsPlainSolid, alwaysPlace);
                        matchLut = sectionCache.matchLut;
                        targetPalIds = sectionCache.targetPalIds;
                        cachedSection = sectionCache.lastSection;
                        cachedStates = sectionCache.lastStates;
                        cachedUniform = sectionCache.lastUniform;
                        cachedUniformNonAir = sectionCache.lastUniformNonAir;
                        cachedNoAir = sectionCache.lastNoAir;
                        cachedFastValid = sectionCache.lastFastValid;
                        cachedFastRaw = sectionCache.lastFastRaw;
                        cachedFastBits = sectionCache.lastFastBits;
                        cachedFastPalSize = sectionCache.lastFastPalSize;
                        cachedLutBase = sectionCache.lastLutBase;
                        cachedTidBase = sectionCache.lastTidBase;
                        cachedSecIdx = sectionCache.lastIdx;
                    }
                    if (!cachedSectionMatches) {
                        continue;
                    }
                    singleSection = cachedSection;
                    singleStates = cachedStates;
                    singleUniform = cachedUniform;
                    singleUniformNonAir = cachedUniformNonAir;
                    singleNoAir = cachedNoAir;
                    singleFastValid = cachedFastValid;
                    singleFastRaw = cachedFastRaw;
                    singleFastBits = cachedFastBits;
                    singleFastPalSize = cachedFastPalSize;
                    singleLutBase = cachedLutBase;
                    singleTidBase = cachedTidBase;
                    singleSecIdx = cachedSecIdx;
                }

                for (int bx = startX; bx <= endX; bx++) {
                    double dx = ((double) bx + 0.5D - cx) * invR;
                    double dx2 = dx * dx;
                    if (dx2 >= 1.0D) {
                        continue;
                    }
                    int sx = bx >> 4;
                    int relX = bx & 15;
                    int bitBaseX = bx - x;

                    for (int by = loopStartY; by <= loopEndY; by++) {
                        double dy = ((double) by + 0.5D - cy) * invR;
                        double dxy2 = dx2 + dy * dy;
                        if (dxy2 >= 1.0D) {
                            continue;
                        }
                        int sy = by >> 4;
                        int relY = by & 15;
                        int bitBaseXY = bitBaseX + (by - y) * size;
                        int zLo;
                        int zHi;
                        if (endZ - startZ > 8) {
                            double dzSpan = Math.sqrt(1.0D - dxy2) * radius;
                            zLo = Math.max(startZ, Mth.floor(cz - dzSpan - 0.5D) - 1);
                            zHi = Math.min(endZ, Mth.ceil(cz + dzSpan - 0.5D) + 1);
                        } else {
                            zLo = startZ;
                            zHi = endZ;
                        }

                        for (int bz = zLo; bz <= zHi; bz++) {
                            double dz = ((double) bz + 0.5D - cz) * invR;
                            if (dxy2 + dz * dz >= 1.0D) {
                                continue;
                            }
                            int bitIndex = bitBaseXY + (bz - z) * zStride;
                            int wordIdx = bitIndex >>> 6;
                            if (wordIdx >= bits.length) {
                                bits = Arrays.copyOf(bits, Math.max(wordIdx + 1, bits.length << 1));
                                scratch.bits = bits;
                            }
                            long bitMask = 1L << bitIndex;
                            if ((bits[wordIdx] & bitMask) != 0L) {
                                continue;
                            }
                            bits[wordIdx] |= bitMask;
                            if (wordIdx > maxWordUsed) {
                                maxWordUsed = wordIdx;
                            }

                            int sz = bz >> 4;
                            if (!sphereWritable) {
                                if (isWorldGenRegion) {
                                    if (sx != lastOkChunkX || sz != lastOkChunkZ) {
                                        if (sx == lastFailChunkX && sz == lastFailChunkZ) {
                                            bz |= 15;
                                            continue;
                                        }
                                        if (sx != centerChunkX || sz != centerChunkZ) {
                                            mutPos.set(bx, by, bz);
                                            if (!level.ensureCanWrite(mutPos)) {
                                                lastFailChunkX = sx;
                                                lastFailChunkZ = sz;
                                                bz |= 15;
                                                continue;
                                            }
                                        }
                                        lastOkChunkX = sx;
                                        lastOkChunkZ = sz;
                                    }
                                } else {
                                    mutPos.set(bx, by, bz);
                                    if (!level.ensureCanWrite(mutPos)) {
                                        continue;
                                    }
                                }
                            }

                            LevelChunkSection section;
                            PalettedContainer<BlockState> states;
                            BlockState secUniform;
                            boolean secUniformNonAir;
                            boolean secNoAir;
                            boolean secFastValid;
                            long[] fRaw;
                            int fBits;
                            int fPalSize;
                            int fLutBase;
                            int fTidBase;
                            int fSecIdx;
                            if (singleSection != null) {
                                section = singleSection;
                                states = singleStates;
                                secUniform = singleUniform;
                                secUniformNonAir = singleUniformNonAir;
                                secNoAir = singleNoAir;
                                secFastValid = singleFastValid;
                                fRaw = singleFastRaw;
                                fBits = singleFastBits;
                                fPalSize = singleFastPalSize;
                                fLutBase = singleLutBase;
                                fTidBase = singleTidBase;
                                fSecIdx = singleSecIdx;
                            } else {
                                if (sx != cachedSecX || sy != cachedSecY || sz != cachedSecZ) {
                                    cachedSecX = sx;
                                    cachedSecY = sy;
                                    cachedSecZ = sz;
                                    cachedSectionMatches = sectionCache.loadMatchingSection(
                                            level, sx, sy, sz, minSecY, sectionsCount,
                                            matchPred, deterministicRules, !alwaysPlace,
                                            random, targetCount, rt0, rt1, targetsArr, allTargetsPlainSolid, alwaysPlace);
                                    matchLut = sectionCache.matchLut;
                                    targetPalIds = sectionCache.targetPalIds;
                                    cachedSection = sectionCache.lastSection;
                                    cachedStates = sectionCache.lastStates;
                                    cachedUniform = sectionCache.lastUniform;
                                    cachedUniformNonAir = sectionCache.lastUniformNonAir;
                                    cachedNoAir = sectionCache.lastNoAir;
                                    cachedFastValid = sectionCache.lastFastValid;
                                    cachedFastRaw = sectionCache.lastFastRaw;
                                    cachedFastBits = sectionCache.lastFastBits;
                                    cachedFastPalSize = sectionCache.lastFastPalSize;
                                    cachedLutBase = sectionCache.lastLutBase;
                                    cachedTidBase = sectionCache.lastTidBase;
                                    cachedSecIdx = sectionCache.lastIdx;
                                }
                                if (!cachedSectionMatches) {
                                    bz |= 15;
                                    continue;
                                }
                                section = cachedSection;
                                states = cachedStates;
                                secUniform = cachedUniform;
                                secUniformNonAir = cachedUniformNonAir;
                                secNoAir = cachedNoAir;
                                secFastValid = cachedFastValid;
                                fRaw = cachedFastRaw;
                                fBits = cachedFastBits;
                                fPalSize = cachedFastPalSize;
                                fLutBase = cachedLutBase;
                                fTidBase = cachedTidBase;
                                fSecIdx = cachedSecIdx;
                            }

                            int relZ = bz & 15;
                            if (secFastValid) {
                                int blockIdx = (relY << 8) | (relZ << 4) | relX;
                                int wIdx;
                                int shift;
                                long mask;
                                if (fBits == 4) {
                                    wIdx = blockIdx >>> 4;
                                    shift = (blockIdx & 15) << 2;
                                    mask = 0xFL;
                                } else if (fBits == 8) {
                                    wIdx = blockIdx >>> 3;
                                    shift = (blockIdx & 7) << 3;
                                    mask = 0xFFL;
                                } else if (fBits == 5) {
                                    wIdx = (blockIdx * 5462) >>> 16;
                                    shift = (blockIdx - wIdx * 12) * 5;
                                    mask = 0x1FL;
                                } else if (fBits == 6) {
                                    wIdx = (blockIdx * 6554) >>> 16;
                                    shift = (blockIdx - wIdx * 10) * 6;
                                    mask = 0x3FL;
                                } else {
                                    wIdx = (blockIdx * 7282) >>> 16;
                                    shift = (blockIdx - wIdx * 9) * 7;
                                    mask = 0x7FL;
                                }
                                long word = fRaw[wIdx];
                                int oldId = (int) ((word >>> shift) & mask);
                                int tIdx = (oldId < fPalSize) ? matchLut[fLutBase + oldId] : -1;
                                if (tIdx < 0) {
                                    continue;
                                }
                                if (!(alwaysPlace
                                        || shouldSkipAirCheck(random, discardChance)
                                        || !chunking$isAdjacentToAir(
                                        level, sectionCache, states, secUniformNonAir, secNoAir,
                                        bx, by, bz, relX, relY, relZ, minSecY, sectionsCount))) {
                                    continue;
                                }
                                int newId = targetPalIds[fTidBase + tIdx];
                                if (newId >= 0 && newId < fPalSize && newId < (1 << fBits)) {
                                    if (oldId != newId) {
                                        fRaw[wIdx] = (word & ~(mask << shift)) | (((long) newId) << shift);
                                    }
                                    placedCount++;
                                    continue;
                                }
                                BlockState toPlace = (tIdx == 0) ? ts0 : (tIdx == 1 ? ts1 : targetsArr[tIdx].state);
                                ((LevelChunkSectionAccess) section).chunking$setBlockStateUnchecked(relX, relY, relZ, toPlace);
                                placedCount++;
                                sectionCache.refreshAfterFirstWrite(
                                        fSecIdx, tIdx, toPlace, random, targetCount, rt0, rt1, targetsArr,
                                        allTargetsPlainSolid, alwaysPlace);
                                matchLut = sectionCache.matchLut;
                                targetPalIds = sectionCache.targetPalIds;
                                boolean newValid = sectionCache.lastFastValid;
                                long[] newRaw = sectionCache.lastFastRaw;
                                int newBits = sectionCache.lastFastBits;
                                int newPalSz = sectionCache.lastFastPalSize;
                                if (section == cachedSection) {
                                    cachedFastValid = newValid;
                                    cachedFastRaw = newRaw;
                                    cachedFastBits = newBits;
                                    cachedFastPalSize = newPalSz;
                                }
                                if (section == singleSection) {
                                    singleFastValid = newValid;
                                    singleFastRaw = newRaw;
                                    singleFastBits = newBits;
                                    singleFastPalSize = newPalSz;
                                }
                                continue;
                            }
                            BlockState state = secUniform != null ? secUniform : states.get(relX, relY, relZ);

                            if (deterministicRules) {
                                BlockState targetToPlace;
                                boolean resolved = false;
                                if (state == cacheKey0) {
                                    targetToPlace = cacheVal0;
                                    resolved = true;
                                } else if (state == cacheKey1) {
                                    targetToPlace = cacheVal1;
                                    resolved = true;
                                } else {
                                    targetToPlace = null;
                                    boolean cacheable = true;
                                    if (targetCount == 1) {
                                        if (rt0.test(state, random)) {
                                            targetToPlace = ts0;
                                        }
                                    } else if (targetCount == 2) {
                                        if (rt0.test(state, random)) {
                                            targetToPlace = ts0;
                                            if (!alwaysPlace && rt1.test(state, random)) {
                                                cacheable = false;
                                            }
                                        } else if (rt1.test(state, random)) {
                                            targetToPlace = ts1;
                                        }
                                    } else {
                                        for (int t = 0; t < targetCount; t++) {
                                            if (targetsArr[t].target.test(state, random)) {
                                                targetToPlace = targetsArr[t].state;
                                                if (!alwaysPlace) {
                                                    for (int t2 = t + 1; t2 < targetCount; t2++) {
                                                        if (targetsArr[t2].target.test(state, random)) {
                                                            cacheable = false;
                                                            break;
                                                        }
                                                    }
                                                }
                                                break;
                                            }
                                        }
                                    }
                                    if (cacheable) {
                                        cacheKey1 = cacheKey0;
                                        cacheVal1 = cacheVal0;
                                        cacheKey0 = state;
                                        cacheVal0 = targetToPlace;
                                        resolved = true;
                                    }
                                }

                                if (resolved) {
                                    if (targetToPlace != null
                                            && (alwaysPlace
                                            || shouldSkipAirCheck(random, discardChance)
                                            || !chunking$isAdjacentToAir(
                                            level, sectionCache, states, secUniformNonAir, secNoAir,
                                            bx, by, bz, relX, relY, relZ, minSecY, sectionsCount))) {
                                        ((LevelChunkSectionAccess) section).chunking$setBlockStateUnchecked(relX, relY, relZ, targetToPlace);
                                        if (secUniform != null && targetToPlace != secUniform) {
                                            if (section == singleSection) {
                                                singleUniform = null;
                                            }
                                            if (section == cachedSection) {
                                                cachedUniform = null;
                                            }
                                            sectionCache.clearUniform(section);
                                        }
                                        if (targetToPlace.isAir() && secNoAir) {
                                            if (section == singleSection) {
                                                singleUniformNonAir = false;
                                                singleNoAir = false;
                                            }
                                            if (section == cachedSection) {
                                                cachedUniformNonAir = false;
                                                cachedNoAir = false;
                                            }
                                            sectionCache.clearNoAir(section);
                                        }
                                        placedCount++;
                                    }
                                    continue;
                                }
                            }

                            if (targetCount == 1) {
                                if (rt0.test(state, random)
                                        && (alwaysPlace
                                        || shouldSkipAirCheck(random, discardChance)
                                        || !chunking$isAdjacentToAir(
                                        level, sectionCache, states, secUniformNonAir, secNoAir,
                                        bx, by, bz, relX, relY, relZ, minSecY, sectionsCount))) {
                                    ((LevelChunkSectionAccess) section).chunking$setBlockStateUnchecked(relX, relY, relZ, ts0);
                                    if (secUniform != null && ts0 != secUniform) {
                                        if (section == singleSection) {
                                            singleUniform = null;
                                        }
                                        if (section == cachedSection) {
                                            cachedUniform = null;
                                        }
                                        sectionCache.clearUniform(section);
                                    }
                                    if (ts0.isAir() && secNoAir) {
                                        if (section == singleSection) {
                                            singleUniformNonAir = false;
                                            singleNoAir = false;
                                        }
                                        if (section == cachedSection) {
                                            cachedUniformNonAir = false;
                                            cachedNoAir = false;
                                        }
                                        sectionCache.clearNoAir(section);
                                    }
                                    placedCount++;
                                }
                            } else if (targetCount == 2) {
                                if (rt0.test(state, random)
                                        && (alwaysPlace
                                        || shouldSkipAirCheck(random, discardChance)
                                        || !chunking$isAdjacentToAir(
                                        level, sectionCache, states, secUniformNonAir, secNoAir,
                                        bx, by, bz, relX, relY, relZ, minSecY, sectionsCount))) {
                                    ((LevelChunkSectionAccess) section).chunking$setBlockStateUnchecked(relX, relY, relZ, ts0);
                                    if (secUniform != null && ts0 != secUniform) {
                                        if (section == singleSection) {
                                            singleUniform = null;
                                        }
                                        if (section == cachedSection) {
                                            cachedUniform = null;
                                        }
                                        sectionCache.clearUniform(section);
                                    }
                                    if (ts0.isAir() && secNoAir) {
                                        if (section == singleSection) {
                                            singleUniformNonAir = false;
                                            singleNoAir = false;
                                        }
                                        if (section == cachedSection) {
                                            cachedUniformNonAir = false;
                                            cachedNoAir = false;
                                        }
                                        sectionCache.clearNoAir(section);
                                    }
                                    placedCount++;
                                } else if (rt1.test(state, random)
                                        && (alwaysPlace
                                        || shouldSkipAirCheck(random, discardChance)
                                        || !chunking$isAdjacentToAir(
                                        level, sectionCache, states, secUniformNonAir, secNoAir,
                                        bx, by, bz, relX, relY, relZ, minSecY, sectionsCount))) {
                                    ((LevelChunkSectionAccess) section).chunking$setBlockStateUnchecked(relX, relY, relZ, ts1);
                                    if (secUniform != null && ts1 != secUniform) {
                                        if (section == singleSection) {
                                            singleUniform = null;
                                        }
                                        if (section == cachedSection) {
                                            cachedUniform = null;
                                        }
                                        sectionCache.clearUniform(section);
                                    }
                                    if (ts1.isAir() && secNoAir) {
                                        if (section == singleSection) {
                                            singleUniformNonAir = false;
                                            singleNoAir = false;
                                        }
                                        if (section == cachedSection) {
                                            cachedUniformNonAir = false;
                                            cachedNoAir = false;
                                        }
                                        sectionCache.clearNoAir(section);
                                    }
                                    placedCount++;
                                }
                            } else {
                                for (int t = 0; t < targetCount; t++) {
                                    OreConfiguration.TargetBlockState targetState = targetsArr[t];
                                    if (targetState.target.test(state, random)
                                            && (alwaysPlace
                                            || shouldSkipAirCheck(random, discardChance)
                                            || !chunking$isAdjacentToAir(
                                            level, sectionCache, states, secUniformNonAir, secNoAir,
                                            bx, by, bz, relX, relY, relZ, minSecY, sectionsCount))) {
                                        BlockState toPlace = targetState.state;
                                        ((LevelChunkSectionAccess) section).chunking$setBlockStateUnchecked(relX, relY, relZ, toPlace);
                                        if (secUniform != null && toPlace != secUniform) {
                                            if (section == singleSection) {
                                                singleUniform = null;
                                            }
                                            if (section == cachedSection) {
                                                cachedUniform = null;
                                            }
                                            sectionCache.clearUniform(section);
                                        }
                                        if (toPlace.isAir() && secNoAir) {
                                            if (section == singleSection) {
                                                singleUniformNonAir = false;
                                                singleNoAir = false;
                                            }
                                            if (section == cachedSection) {
                                                cachedUniformNonAir = false;
                                                cachedNoAir = false;
                                            }
                                            sectionCache.clearNoAir(section);
                                        }
                                        placedCount++;
                                        break;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            scratch.matchPred.clear();
            sectionCache.releaseAll();
            if (maxWordUsed >= 0) {
                Arrays.fill(bits, 0, maxWordUsed + 1, 0L);
            }
            scratch.inUse = false;
        }

        return placedCount > 0;
    }

    @Unique
    private static boolean chunking$isAirNeighbor(
            WorldGenLevel level,
            OreSectionCache sectionCache,
            PalettedContainer<BlockState> curStates,
            boolean curUniformNonAir,
            int x, int y, int z,
            int relX, int relY, int relZ,
            int minSecY, int sectionsCount
    ) {
        if (relX >= 0 && relX <= 15 && relY >= 0 && relY <= 15 && relZ >= 0 && relZ <= 15) {
            return !curUniformNonAir && curStates.get(relX, relY, relZ).isAir();
        }
        return sectionCache.getBlockState(level, x, y, z, minSecY, sectionsCount).isAir();
    }

    @Unique
    private static boolean chunking$isAdjacentToAir(
            WorldGenLevel level,
            OreSectionCache sectionCache,
            PalettedContainer<BlockState> curStates,
            boolean curUniformNonAir,
            boolean curNoAir,
            int x, int y, int z,
            int relX, int relY, int relZ,
            int minSecY, int sectionsCount
    ) {
        if (curNoAir && relX > 0 && relX < 15 && relY > 0 && relY < 15 && relZ > 0 && relZ < 15) {
            return false;
        }
        return chunking$isAirNeighbor(level, sectionCache, curStates, curUniformNonAir, x, y - 1, z, relX, relY - 1, relZ, minSecY, sectionsCount)
                || chunking$isAirNeighbor(level, sectionCache, curStates, curUniformNonAir, x, y + 1, z, relX, relY + 1, relZ, minSecY, sectionsCount)
                || chunking$isAirNeighbor(level, sectionCache, curStates, curUniformNonAir, x, y, z - 1, relX, relY, relZ - 1, minSecY, sectionsCount)
                || chunking$isAirNeighbor(level, sectionCache, curStates, curUniformNonAir, x, y, z + 1, relX, relY, relZ + 1, minSecY, sectionsCount)
                || chunking$isAirNeighbor(level, sectionCache, curStates, curUniformNonAir, x - 1, y, z, relX - 1, relY, relZ, minSecY, sectionsCount)
                || chunking$isAirNeighbor(level, sectionCache, curStates, curUniformNonAir, x + 1, y, z, relX + 1, relY, relZ, minSecY, sectionsCount);
    }
}
