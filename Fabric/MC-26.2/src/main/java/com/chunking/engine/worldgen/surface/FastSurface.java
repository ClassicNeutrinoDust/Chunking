package com.chunking.engine.worldgen.surface;

import com.chunking.engine.chunk.access.LevelChunkSectionAccess;
import com.chunking.engine.chunk.access.PalettedContainerAccess;
import com.chunking.engine.chunk.access.PalettedDataAccess;
import com.chunking.engine.worldgen.mixin.accessor.random.LegacyPositionalAccessor;
import com.chunking.engine.worldgen.mixin.accessor.surface.SurfaceContextAccessor;
import com.chunking.engine.worldgen.mixin.accessor.random.XoroshiroPositionalAccessor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.util.BitStorage;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.BlockColumn;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.SurfaceSystem;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.carver.CarvingContext;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;

import java.lang.ref.WeakReference;

import java.lang.invoke.CallSite;
import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import com.chunking.engine.worldgen.surface.access.SequenceRuleAccess;
import com.chunking.engine.worldgen.surface.access.SequenceSourceAccess;
import com.chunking.engine.worldgen.surface.access.SurfaceConditionAccess;

// bridge into protected SurfaceRules types
public final class FastSurface extends SurfaceRules {
    // only on LazyCondition so C2 keeps it single-target
    public interface LazyFastAccess {
        int chunking$getLazyKind();

        SurfaceContextAccessor chunking$getLazyContext();

        boolean chunking$testXZ(long curXZ);

        boolean chunking$testY(long curY);
    }

    private static final int COND_GENERIC = 0;
    private static final int COND_LAZY_XZ = 1;
    private static final int COND_LAZY_Y = 2;
    private static final int COND_VERT_GRAD = 3;
    private static final int COND_BIOME = 4;
    private static final int COND_RAW_COND = 5;

    private static final MethodHandle LAZY_CONTEXT_GETTER = resolveLazyContextGetter();
    private static final MethodHandle BIOME_COND_THIS0_GETTER = resolveBiomeCondThis0Getter();
    private static final MethodHandle BIOME_SRC_BIOMES_GETTER = resolveBiomeSrcBiomesGetter();
    private static final MethodHandle TEST_RULE_CTOR = resolveTestRuleCtor();
    private static final MethodHandle NOT_COND_CTOR = resolveNotCondCtor();
    private static final Class<?> STATE_RULE_CLASS = resolveClass("net.minecraft.world.level.levelgen.SurfaceRules$StateRule");
    private static final Class<?> LAZY_XZ_CLASS = resolveClass("net.minecraft.world.level.levelgen.SurfaceRules$LazyXZCondition");
    private static final Class<?> LAZY_Y_CLASS = resolveClass("net.minecraft.world.level.levelgen.SurfaceRules$LazyYCondition");
    private static final Class<?> COND_CLASS = resolveClass("net.minecraft.world.level.levelgen.SurfaceRules$Condition");
    private static final MethodHandle COND_TEST_MH = resolveCondTestHandle();
    private static final Class<?> NOT_COND_CLASS = resolveClass("net.minecraft.world.level.levelgen.SurfaceRules$NotCondition");
    private static final Class<?> BIOME_COND_SRC_CLASS = resolveClass("net.minecraft.world.level.levelgen.SurfaceRules$BiomeConditionSource");
    private static final Class<?> BIOME_COND_CLASS = resolveClass("net.minecraft.world.level.levelgen.SurfaceRules$BiomeConditionSource$1BiomeCondition");
    private static final Class<?> VERT_GRAD_COND_CLASS = resolveClass("net.minecraft.world.level.levelgen.SurfaceRules$VerticalGradientConditionSource$1VerticalGradientCondition");
    private static final Class<?> ABOVE_PRELIM_COND_CLASS = resolveClass("net.minecraft.world.level.levelgen.SurfaceRules$Context$AbovePreliminarySurfaceCondition");
    private static final MethodHandle NOT_COND_TARGET_GETTER = resolveNotCondTargetGetter();
    private static final MethodHandle VERT_GRAD_TRUE_GETTER = resolveVertGradIntGetter("val$trueAtAndBelow");
    private static final MethodHandle VERT_GRAD_FALSE_GETTER = resolveVertGradIntGetter("val$falseAtAndAbove");
    private static final MethodHandle VERT_GRAD_RNG_GETTER = resolveVertGradRngGetter();

    // optional Lithostitched folding (null when absent)
    private static final Class<?> LITHO_BIOME_SRC_CLASS = resolveClass("dev.worldgen.lithostitched.impl.worldgen.surface.condition.BiomeCondition");
    private static final MethodHandle LITHO_BIOME_GETTER = resolveZeroArgGetter(LITHO_BIOME_SRC_CLASS, "biomes", HolderSet.class);
    private static final Class<?> LITHO_BIOME_COND_CLASS = resolveClass("dev.worldgen.lithostitched.impl.worldgen.surface.condition.BiomeCondition$Condition");
    private static final MethodHandle LITHO_BIOME_COND_THIS0_GETTER = resolveFieldByType(LITHO_BIOME_COND_CLASS, LITHO_BIOME_SRC_CLASS);
    private static final Class<?> LITHO_ALL_OF_SRC_CLASS = resolveClass("dev.worldgen.lithostitched.impl.worldgen.surface.condition.AllOfCondition");
    private static final MethodHandle LITHO_ALL_OF_GETTER = resolveZeroArgGetter(LITHO_ALL_OF_SRC_CLASS, "conditions", List.class);
    private static final MethodHandle LITHO_ALL_OF_COND_CTOR = resolveListCtor("dev.worldgen.lithostitched.impl.worldgen.surface.condition.AllOfCondition$Condition");
    private static final Class<?> LITHO_ANY_OF_SRC_CLASS = resolveClass("dev.worldgen.lithostitched.impl.worldgen.surface.condition.AnyOfCondition");
    private static final MethodHandle LITHO_ANY_OF_GETTER = resolveZeroArgGetter(LITHO_ANY_OF_SRC_CLASS, "conditions", List.class);
    private static final MethodHandle LITHO_ANY_OF_COND_CTOR = resolveListCtor("dev.worldgen.lithostitched.impl.worldgen.surface.condition.AnyOfCondition$Condition");

    // optional TerraBlender unwrap (null if absent)
    private static final Class<?> TB_NS_RULE_CLASS = resolveClass("terrablender.worldgen.surface.NamespacedSurfaceRuleSource$NamespacedRule");
    private static final MethodHandle TB_NS_BASE_GETTER = resolveFieldByType(TB_NS_RULE_CLASS, SurfaceRule.class);
    private static final MethodHandle TB_NS_SOURCES_GETTER = resolveFieldByType(TB_NS_RULE_CLASS, java.util.Map.class);

    private static MethodHandle resolveFieldByType(Class<?> owner, Class<?> fieldType) {
        if (owner == null) {
            return null;
        }
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(owner, MethodHandles.lookup());
            java.lang.reflect.Field match = null;
            for (java.lang.reflect.Field f : owner.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                if (fieldType.isAssignableFrom(f.getType())) {
                    if (match != null) {
                        return null; // ambiguous layout -> fall back safely
                    }
                    match = f;
                }
            }
            if (match == null) {
                return null;
            }
            match.setAccessible(true);
            return lookup.unreflectGetter(match).asType(MethodType.methodType(fieldType, Object.class));
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static final SurfaceRule NEVER_MATCH_RULE = (x, y, z) -> null;

    private static volatile Object alwaysFalseCondition = synthesizeConstCondition(false);
    private static volatile Object alwaysTrueCondition = synthesizeConstCondition(true);

    private static BlockState extractStateRule(SurfaceRule rule) {
        return isStateRule(rule) ? rule.tryApply(0, 0, 0) : null;
    }

    // final wrapper to unwrap Not/VertGrad/Biome
    static final class CompiledCond {
        final int tag;
        final boolean negate;
        final boolean isXZ;
        final SurfaceContextAccessor ctx;
        final SurfaceConditionAccess generic;
        final Object rawCond;
        final LazyFastAccess lazy;

        // COND_VERT_GRAD fields
        final int trueAtAndBelow;
        final int falseAtAndAbove;
        final PositionalRandomFactory randomFactory;
        final int rngKind; // 0 = fallback, 1 = Xoroshiro, 2 = Legacy
        final long seedLo;
        final long seedHi;

        // BiomeCondition extends LazyYCondition
        final HolderSet<Biome> biomes;
        long biomeLastY;
        boolean biomeCachedResult;
        Holder<Biome> lastBiome;
        boolean lastBiomeMatch;
        final boolean isAbovePrelim;

        private CompiledCond(
                int tag,
                boolean negate,
                boolean isXZ,
                SurfaceContextAccessor ctx,
                SurfaceConditionAccess generic,
                Object rawCond,
                LazyFastAccess lazy,
                int trueAtAndBelow,
                int falseAtAndAbove,
                PositionalRandomFactory randomFactory,
                int rngKind,
                long seedLo,
                long seedHi,
                HolderSet<Biome> biomes
        ) {
            this(tag, negate, isXZ, ctx, generic, rawCond, lazy,
                    trueAtAndBelow, falseAtAndAbove, randomFactory, rngKind, seedLo, seedHi, biomes, false);
        }

        private CompiledCond(
                int tag,
                boolean negate,
                boolean isXZ,
                SurfaceContextAccessor ctx,
                SurfaceConditionAccess generic,
                Object rawCond,
                LazyFastAccess lazy,
                int trueAtAndBelow,
                int falseAtAndAbove,
                PositionalRandomFactory randomFactory,
                int rngKind,
                long seedLo,
                long seedHi,
                HolderSet<Biome> biomes,
                boolean isAbovePrelim
        ) {
            this.tag = tag;
            this.negate = negate;
            this.isXZ = isXZ;
            this.ctx = ctx;
            this.generic = generic;
            this.rawCond = rawCond;
            this.lazy = lazy;
            this.trueAtAndBelow = trueAtAndBelow;
            this.falseAtAndAbove = falseAtAndAbove;
            this.randomFactory = randomFactory;
            this.rngKind = rngKind;
            this.seedLo = seedLo;
            this.seedHi = seedHi;
            this.biomes = biomes;
            this.biomeLastY = (ctx != null) ? (ctx.chunking$getLastUpdateY() - 1L) : Long.MIN_VALUE;
            this.isAbovePrelim = isAbovePrelim;
        }

        static CompiledCond compile(SurfaceConditionAccess orig) {
            return compile((Object) orig);
        }

        static CompiledCond compile(Object orig) {
            if (orig == null) {
                return null;
            }
            boolean neg = false;
            Object cur = orig;
            while (cur != null
                    && NOT_COND_CLASS != null
                    && cur.getClass() == NOT_COND_CLASS
                    && NOT_COND_TARGET_GETTER != null) {
                try {
                    Object inner = NOT_COND_TARGET_GETTER.invokeExact(cur);
                    if (inner == null) {
                        break;
                    }
                    neg = !neg;
                    cur = inner;
                } catch (Throwable ignored) {
                    break;
                }
            }

            if (cur != null
                    && VERT_GRAD_COND_CLASS != null
                    && cur.getClass() == VERT_GRAD_COND_CLASS
                    && VERT_GRAD_TRUE_GETTER != null
                    && VERT_GRAD_FALSE_GETTER != null
                    && VERT_GRAD_RNG_GETTER != null
                    && cur instanceof LazyFastAccess lfa) {
                SurfaceContextAccessor ctx = lfa.chunking$getLazyContext();
                if (ctx != null) {
                    try {
                        int trueBelow = (int) VERT_GRAD_TRUE_GETTER.invokeExact(cur);
                        int falseAbove = (int) VERT_GRAD_FALSE_GETTER.invokeExact(cur);
                        PositionalRandomFactory rf = (PositionalRandomFactory) VERT_GRAD_RNG_GETTER.invokeExact(cur);
                        if (rf != null) {
                            int rKind = 0;
                            long sLo = 0L;
                            long sHi = 0L;
                            if (rf instanceof XoroshiroPositionalAccessor xoro) {
                                rKind = 1;
                                sLo = xoro.chunking$getSeedLo();
                                sHi = xoro.chunking$getSeedHi();
                            } else if (rf instanceof LegacyPositionalAccessor legacy) {
                                rKind = 2;
                                sLo = legacy.chunking$getSeed();
                            }
                            return new CompiledCond(
                                    COND_VERT_GRAD, neg, false, ctx, null, null, null,
                                    trueBelow, falseAbove, rf, rKind, sLo, sHi, null
                            );
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }

            if (cur != null
                    && BIOME_COND_CLASS != null
                    && cur.getClass() == BIOME_COND_CLASS
                    && cur instanceof LazyFastAccess lfa) {
                SurfaceContextAccessor ctx = lfa.chunking$getLazyContext();
                HolderSet<Biome> set = extractBiomeConditionBiomes(cur);
                if (ctx != null && set != null) {
                    return new CompiledCond(
                            COND_BIOME, neg, false, ctx, null, null, null,
                            0, 0, null, 0, 0L, 0L, set
                    );
                }
            }

            if (cur != null
                    && LITHO_BIOME_SRC_CLASS != null
                    && LITHO_BIOME_GETTER != null
                    && LITHO_BIOME_COND_CLASS != null
                    && LITHO_BIOME_COND_THIS0_GETTER != null
                    && cur.getClass() == LITHO_BIOME_COND_CLASS) {
                SurfaceContextAccessor ctx = null;
                if (cur instanceof LazyFastAccess lfa) {
                    ctx = lfa.chunking$getLazyContext();
                } else if (LAZY_CONTEXT_GETTER != null && (
                        (LAZY_XZ_CLASS != null && LAZY_XZ_CLASS.isInstance(cur))
                        || (LAZY_Y_CLASS != null && LAZY_Y_CLASS.isInstance(cur)))) {
                    try {
                        ctx = (SurfaceContextAccessor) LAZY_CONTEXT_GETTER.invokeExact(cur);
                    } catch (Throwable ignored) {
                    }
                }
                if (ctx != null) {
                    try {
                        Object src = LITHO_BIOME_COND_THIS0_GETTER.invokeExact(cur);
                        @SuppressWarnings("unchecked")
                        HolderSet<Biome> set = (HolderSet<Biome>) LITHO_BIOME_GETTER.invokeExact(src);
                        if (set != null) {
                            return new CompiledCond(
                                    COND_BIOME, neg, false, ctx, null, null, null,
                                    0, 0, null, 0, 0L, 0L, set
                            );
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }

            if (cur instanceof LazyFastAccess lfa) {
                int kind = lfa.chunking$getLazyKind();
                SurfaceContextAccessor ctx = lfa.chunking$getLazyContext();
                if (kind == 1 && ctx != null) {
                    return new CompiledCond(
                            COND_LAZY_XZ, neg, true, ctx, null, null, lfa,
                            0, 0, null, 0, 0L, 0L, null
                    );
                }
                if (kind == 2 && ctx != null) {
                    return new CompiledCond(
                            COND_LAZY_Y, neg, false, ctx, null, null, lfa,
                            0, 0, null, 0, 0L, 0L, null
                    );
                }
            }

            boolean abovePrelim = !neg
                    && cur != null
                    && ABOVE_PRELIM_COND_CLASS != null
                    && cur.getClass() == ABOVE_PRELIM_COND_CLASS;

            if (cur instanceof SurfaceConditionAccess acc) {
                return new CompiledCond(
                        COND_GENERIC, neg, false, null, acc, null, null,
                        0, 0, null, 0, 0L, 0L, null, abovePrelim
                );
            }
            if (COND_TEST_MH != null && COND_CLASS != null && COND_CLASS.isInstance(cur)) {
                return new CompiledCond(
                        COND_RAW_COND, neg, false, null, null, cur, null,
                        0, 0, null, 0, 0L, 0L, null, abovePrelim
                );
            }
            if (orig instanceof SurfaceConditionAccess acc) {
                return new CompiledCond(
                        COND_GENERIC, false, false, null, acc, null, null,
                        0, 0, null, 0, 0L, 0L, null
                );
            }
            if (COND_TEST_MH != null && COND_CLASS != null && COND_CLASS.isInstance(orig)) {
                return new CompiledCond(
                        COND_RAW_COND, false, false, null, null, orig, null,
                        0, 0, null, 0, 0L, 0L, null
                );
            }
            return null;
        }

        boolean evalVertGradAtY(int y) {
            if (y <= this.trueAtAndBelow) {
                return true;
            }
            if (y >= this.falseAtAndAbove) {
                return false;
            }
            return evalVerticalGradientBandFast(
                    this.ctx, y, this.trueAtAndBelow, this.falseAtAndAbove,
                    this.randomFactory, this.rngKind, this.seedLo, this.seedHi
            );
        }

        boolean eval(long curXZ, long curY) {
            boolean res;
            switch (this.tag) {
                case COND_VERT_GRAD -> {
                    int y = this.ctx.chunking$getBlockY();
                    if (y <= this.trueAtAndBelow) {
                        res = true;
                    } else if (y >= this.falseAtAndAbove) {
                        res = false;
                    } else {
                        res = evalVerticalGradientBandFast(
                                this.ctx, y, this.trueAtAndBelow, this.falseAtAndAbove,
                                this.randomFactory, this.rngKind, this.seedLo, this.seedHi
                        );
                    }
                }
                case COND_BIOME -> {
                    if (curY == this.biomeLastY) {
                        res = this.biomeCachedResult;
                    } else {
                        Holder<Biome> cur = this.ctx.chunking$getBiome();
                        if (cur != null && cur == this.lastBiome) {
                            res = this.lastBiomeMatch;
                        } else {
                            res = cur != null && this.biomes.contains(cur);
                            this.lastBiome = cur;
                            this.lastBiomeMatch = res;
                        }
                        this.biomeCachedResult = res;
                        this.biomeLastY = curY;
                    }
                }
                case COND_LAZY_XZ -> res = this.lazy.chunking$testXZ(curXZ);
                case COND_LAZY_Y -> res = this.lazy.chunking$testY(curY);
                case COND_RAW_COND -> res = invokeRawCondition(this.rawCond);
                default -> res = this.generic.chunking$test();
            }
            return res ^ this.negate;
        }

        boolean evalStandalone() {
            boolean res;
            switch (this.tag) {
                case COND_VERT_GRAD -> {
                    int y = this.ctx.chunking$getBlockY();
                    if (y <= this.trueAtAndBelow) {
                        res = true;
                    } else if (y >= this.falseAtAndAbove) {
                        res = false;
                    } else {
                        res = evalVerticalGradientBandFast(
                                this.ctx, y, this.trueAtAndBelow, this.falseAtAndAbove,
                                this.randomFactory, this.rngKind, this.seedLo, this.seedHi
                        );
                    }
                }
                case COND_BIOME -> {
                    long curY = this.ctx.chunking$getLastUpdateY();
                    if (curY == this.biomeLastY) {
                        res = this.biomeCachedResult;
                    } else {
                        Holder<Biome> cur = this.ctx.chunking$getBiome();
                        if (cur != null && cur == this.lastBiome) {
                            res = this.lastBiomeMatch;
                        } else {
                            res = cur != null && this.biomes.contains(cur);
                            this.lastBiome = cur;
                            this.lastBiomeMatch = res;
                        }
                        this.biomeCachedResult = res;
                        this.biomeLastY = curY;
                    }
                }
                case COND_LAZY_XZ -> res = this.lazy.chunking$testXZ(this.ctx.chunking$getLastUpdateXZ());
                case COND_LAZY_Y -> res = this.lazy.chunking$testY(this.ctx.chunking$getLastUpdateY());
                case COND_RAW_COND -> res = invokeRawCondition(this.rawCond);
                default -> res = this.generic.chunking$test();
            }
            return res ^ this.negate;
        }
    }

    public static final class FastTestRule implements SurfaceRule {
        final SurfaceConditionAccess cond;
        final CompiledCond compiledCond;
        final SurfaceRule followup;
        final BlockState directState;

        public FastTestRule(SurfaceConditionAccess cond, SurfaceRule followup) {
            this(cond, CompiledCond.compile(cond), followup);
        }

        FastTestRule(SurfaceConditionAccess cond, CompiledCond compiledCond, SurfaceRule followup) {
            this.cond = cond;
            this.compiledCond = compiledCond;
            this.followup = followup;
            this.directState = extractStateRule(followup);
        }

        public SurfaceConditionAccess cond() {
            return this.cond;
        }

        public SurfaceRule followup() {
            return this.followup;
        }

        @Override
        public BlockState tryApply(int x, int y, int z) {
            if (!this.compiledCond.evalStandalone()) {
                return null;
            }
            return this.directState != null ? this.directState : this.followup.tryApply(x, y, z);
        }
    }

    public static final class FastAnd2Rule implements SurfaceRule {
        final CompiledCond cond1;
        final CompiledCond cond2;
        final SurfaceRule followup;
        final BlockState directState;

        public FastAnd2Rule(
                SurfaceConditionAccess cond1,
                SurfaceConditionAccess cond2,
                SurfaceRule followup
        ) {
            this(CompiledCond.compile(cond1), CompiledCond.compile(cond2), followup);
        }

        FastAnd2Rule(CompiledCond cond1, CompiledCond cond2, SurfaceRule followup) {
            this.cond1 = cond1;
            this.cond2 = cond2;
            this.followup = followup;
            this.directState = extractStateRule(followup);
        }

        @Override
        public BlockState tryApply(int x, int y, int z) {
            if (!(this.cond1.evalStandalone() && this.cond2.evalStandalone())) {
                return null;
            }
            return this.directState != null ? this.directState : this.followup.tryApply(x, y, z);
        }
    }

    public static final class FastAnd3Rule implements SurfaceRule {
        final CompiledCond cond1;
        final CompiledCond cond2;
        final CompiledCond cond3;
        final SurfaceRule followup;
        final BlockState directState;

        public FastAnd3Rule(
                SurfaceConditionAccess cond1,
                SurfaceConditionAccess cond2,
                SurfaceConditionAccess cond3,
                SurfaceRule followup
        ) {
            this(CompiledCond.compile(cond1), CompiledCond.compile(cond2), CompiledCond.compile(cond3), followup);
        }

        FastAnd3Rule(CompiledCond cond1, CompiledCond cond2, CompiledCond cond3, SurfaceRule followup) {
            this.cond1 = cond1;
            this.cond2 = cond2;
            this.cond3 = cond3;
            this.followup = followup;
            this.directState = extractStateRule(followup);
        }

        @Override
        public BlockState tryApply(int x, int y, int z) {
            if (!(this.cond1.evalStandalone()
                    && this.cond2.evalStandalone()
                    && this.cond3.evalStandalone())) {
                return null;
            }
            return this.directState != null ? this.directState : this.followup.tryApply(x, y, z);
        }
    }

    public static final class FastAnd4Rule implements SurfaceRule {
        final CompiledCond cond1;
        final CompiledCond cond2;
        final CompiledCond cond3;
        final CompiledCond cond4;
        final SurfaceRule followup;
        final BlockState directState;

        public FastAnd4Rule(
                SurfaceConditionAccess cond1,
                SurfaceConditionAccess cond2,
                SurfaceConditionAccess cond3,
                SurfaceConditionAccess cond4,
                SurfaceRule followup
        ) {
            this(
                    CompiledCond.compile(cond1),
                    CompiledCond.compile(cond2),
                    CompiledCond.compile(cond3),
                    CompiledCond.compile(cond4),
                    followup
            );
        }

        FastAnd4Rule(
                CompiledCond cond1,
                CompiledCond cond2,
                CompiledCond cond3,
                CompiledCond cond4,
                SurfaceRule followup
        ) {
            this.cond1 = cond1;
            this.cond2 = cond2;
            this.cond3 = cond3;
            this.cond4 = cond4;
            this.followup = followup;
            this.directState = extractStateRule(followup);
        }

        @Override
        public BlockState tryApply(int x, int y, int z) {
            if (!(this.cond1.evalStandalone()
                    && this.cond2.evalStandalone()
                    && this.cond3.evalStandalone()
                    && this.cond4.evalStandalone())) {
                return null;
            }
            return this.directState != null ? this.directState : this.followup.tryApply(x, y, z);
        }
    }

    public static final class FlatSequenceRule implements SurfaceRule {
        private static final int BIOME_FILTER_MIN_RULES = 16;
        private static final int BIOME_FILTER_MIN_GATED = 4;

        private SurfaceRule[] rules;
        final CompiledCond[] conds1;
        final CompiledCond[] conds2;
        final CompiledCond[] conds3;
        final CompiledCond[] conds4;
        final BlockState[] directStates;
        final SurfaceRule[] thens;
        final SurfaceContextAccessor ctx;
        long lastDeadMaskXZ;
        long deadMask;
        final long[] deadWords;

        private final long liveMask;
        final boolean useBiomeFilter;
        private Holder<Biome> lastFilterBiome;
        private int[] lastActiveRules;
        private java.util.IdentityHashMap<Holder<Biome>, int[]> biomeActiveCache;

        int[] belowPrelimIndices;
        int[] generalBelowPrelimIndices;
        long belowPrelimMask;
        boolean belowUseBiomeFilter;
        private Holder<Biome> lastBelowBiome;
        private BiomeBelowInfo lastBelowInfo;
        private java.util.IdentityHashMap<Holder<Biome>, BiomeBelowInfo> biomeBelowInfoCache;
        boolean hasAnyAbovePrelim;
        int lastMinSurfY = Integer.MIN_VALUE;
        boolean belowPrelimPureVertGrad;
        boolean allAbovePrelim;
        int belowPrelimMaxY;
        boolean hasUniformFill;
        int uniformFillMinY;
        int uniformFillMaxY;
        BlockState uniformFillState;

        private static final class BiomeBelowInfo {
            final int[] activeBelow;
            final boolean pureVertGrad;
            final boolean allAbovePrelim;
            final int belowMaxY;

            BiomeBelowInfo(int[] activeBelow, boolean pureVertGrad, boolean allAbovePrelim, int belowMaxY) {
                this.activeBelow = activeBelow;
                this.pureVertGrad = pureVertGrad;
                this.allAbovePrelim = allAbovePrelim;
                this.belowMaxY = belowMaxY;
            }
        }

        FlatSequenceRule(SurfaceRule[] rules) {
            this(rules, null);
        }

        FlatSequenceRule(SurfaceRule[] rules, SurfaceContextAccessor ctx) {
            this.rules = rules;
            int len = rules.length;
            CompiledCond[] c1 = new CompiledCond[len];
            CompiledCond[] c2 = new CompiledCond[len];
            CompiledCond[] c3 = new CompiledCond[len];
            CompiledCond[] c4 = new CompiledCond[len];
            BlockState[] ds = new BlockState[len];
            SurfaceRule[] th = new SurfaceRule[len];
            SurfaceContextAccessor resolvedCtx = ctx;
            for (int i = 0; i < len; i++) {
                SurfaceRule r = rules[i];
                if (r instanceof FastTestRule ft) {
                    c1[i] = ft.compiledCond;
                    if (resolvedCtx == null && ft.compiledCond.ctx != null) {
                        resolvedCtx = ft.compiledCond.ctx;
                    }
                    ds[i] = ft.directState;
                    th[i] = ft.followup;
                } else if (r instanceof FastAnd2Rule fa2) {
                    c1[i] = fa2.cond1;
                    c2[i] = fa2.cond2;
                    if (resolvedCtx == null) {
                        resolvedCtx = fa2.cond1.ctx != null ? fa2.cond1.ctx : fa2.cond2.ctx;
                    }
                    ds[i] = fa2.directState;
                    th[i] = fa2.followup;
                } else if (r instanceof FastAnd3Rule fa3) {
                    c1[i] = fa3.cond1;
                    c2[i] = fa3.cond2;
                    c3[i] = fa3.cond3;
                    if (resolvedCtx == null) {
                        resolvedCtx = fa3.cond1.ctx != null ? fa3.cond1.ctx
                                : (fa3.cond2.ctx != null ? fa3.cond2.ctx : fa3.cond3.ctx);
                    }
                    ds[i] = fa3.directState;
                    th[i] = fa3.followup;
                } else if (r instanceof FastAnd4Rule fa4) {
                    c1[i] = fa4.cond1;
                    c2[i] = fa4.cond2;
                    c3[i] = fa4.cond3;
                    c4[i] = fa4.cond4;
                    if (resolvedCtx == null) {
                        resolvedCtx = fa4.cond1.ctx != null ? fa4.cond1.ctx
                                : (fa4.cond2.ctx != null ? fa4.cond2.ctx
                                : (fa4.cond3.ctx != null ? fa4.cond3.ctx : fa4.cond4.ctx));
                    }
                    ds[i] = fa4.directState;
                    th[i] = fa4.followup;
                } else {
                    ds[i] = extractStateRule(r);
                    th[i] = r;
                }
            }
            this.conds1 = c1;
            this.conds2 = c2;
            this.conds3 = c3;
            this.conds4 = c4;
            this.directStates = ds;
            this.thens = th;
            this.ctx = resolvedCtx;
            this.lastDeadMaskXZ = (resolvedCtx != null) ? (resolvedCtx.chunking$getLastUpdateXZ() - 1L) : Long.MIN_VALUE;
            this.deadMask = 0L;
            this.deadWords = len > 64 ? new long[(len + 63) >>> 6] : null;
            this.liveMask = len <= 64 ? (len == 64 ? -1L : ((1L << len) - 1L)) : 0L;
            this.useBiomeFilter = resolvedCtx != null && shouldUseBiomeFilter(c1, c2, c3, c4, len);
            initPrelimMasks(c1, c2, ds, len);
        }

        FlatSequenceRule(
                CompiledCond[] c1,
                CompiledCond[] c2,
                CompiledCond[] c3,
                CompiledCond[] c4,
                BlockState[] ds,
                SurfaceRule[] th,
                SurfaceContextAccessor ctx
        ) {
            this.rules = null;
            this.conds1 = c1;
            this.conds2 = c2;
            this.conds3 = c3;
            this.conds4 = c4;
            this.directStates = ds;
            this.thens = th;
            this.ctx = ctx;
            this.lastDeadMaskXZ = (ctx != null) ? (ctx.chunking$getLastUpdateXZ() - 1L) : Long.MIN_VALUE;
            this.deadMask = 0L;
            int ruleLen = th.length;
            this.deadWords = ruleLen > 64 ? new long[(ruleLen + 63) >>> 6] : null;
            this.liveMask = ruleLen <= 64 ? (ruleLen == 64 ? -1L : ((1L << ruleLen) - 1L)) : 0L;
            this.useBiomeFilter = ctx != null && shouldUseBiomeFilter(c1, c2, c3, c4, ruleLen);
            initPrelimMasks(c1, c2, ds, ruleLen);
        }

        private static boolean shouldUseBiomeFilter(
                CompiledCond[] c1, CompiledCond[] c2, CompiledCond[] c3, CompiledCond[] c4, int len
        ) {
            if (len <= BIOME_FILTER_MIN_RULES) {
                return false;
            }
            int gated = 0;
            for (int i = 0; i < len; i++) {
                if ((c1[i] != null && c1[i].tag == COND_BIOME && c1[i].biomes != null)
                        || (c2[i] != null && c2[i].tag == COND_BIOME && c2[i].biomes != null)
                        || (c3[i] != null && c3[i].tag == COND_BIOME && c3[i].biomes != null)
                        || (c4[i] != null && c4[i].tag == COND_BIOME && c4[i].biomes != null)) {
                    if (++gated >= BIOME_FILTER_MIN_GATED) {
                        return true;
                    }
                }
            }
            return false;
        }

        private int[] resolveActiveRules(Holder<Biome> biome) {
            java.util.IdentityHashMap<Holder<Biome>, int[]> map = this.biomeActiveCache;
            if (map == null) {
                map = new java.util.IdentityHashMap<>(8);
                this.biomeActiveCache = map;
            } else {
                int[] cached = map.get(biome);
                if (cached != null) {
                    this.lastFilterBiome = biome;
                    this.lastActiveRules = cached;
                    return cached;
                }
            }
            CompiledCond[] c1s = this.conds1;
            CompiledCond[] c2s = this.conds2;
            CompiledCond[] c3s = this.conds3;
            CompiledCond[] c4s = this.conds4;
            int len = this.thens.length;
            int[] tmp = new int[len];
            int count = 0;
            for (int i = 0; i < len; i++) {
                CompiledCond c1 = c1s[i];
                if (c1 != null && c1.tag == COND_BIOME && c1.biomes != null) {
                    if (!((biome != null && c1.biomes.contains(biome)) ^ c1.negate)) {
                        continue;
                    }
                }
                CompiledCond c2 = c2s[i];
                if (c2 != null && c2.tag == COND_BIOME && c2.biomes != null) {
                    if (!((biome != null && c2.biomes.contains(biome)) ^ c2.negate)) {
                        continue;
                    }
                }
                CompiledCond c3 = c3s[i];
                if (c3 != null && c3.tag == COND_BIOME && c3.biomes != null) {
                    if (!((biome != null && c3.biomes.contains(biome)) ^ c3.negate)) {
                        continue;
                    }
                }
                CompiledCond c4 = c4s[i];
                if (c4 != null && c4.tag == COND_BIOME && c4.biomes != null) {
                    if (!((biome != null && c4.biomes.contains(biome)) ^ c4.negate)) {
                        continue;
                    }
                }
                tmp[count++] = i;
            }
            int[] active = (count == len) ? tmp : java.util.Arrays.copyOf(tmp, count);
            if (biome != null) {
                map.put(biome, active);
                this.lastFilterBiome = biome;
                this.lastActiveRules = active;
            }
            return active;
        }

        private static boolean isRuleAbovePrelim(CompiledCond c1, CompiledCond c2, CompiledCond c3, CompiledCond c4) {
            return (c1 != null && c1.isAbovePrelim)
                    || (c2 != null && c2.isAbovePrelim)
                    || (c3 != null && c3.isAbovePrelim)
                    || (c4 != null && c4.isAbovePrelim);
        }

        private void initPrelimMasks(CompiledCond[] c1, CompiledCond[] c2, BlockState[] ds, int ruleLen) {
            CompiledCond[] c3 = this.conds3;
            CompiledCond[] c4 = this.conds4;
            boolean pureVg = ruleLen > 0;
            boolean hasAbovePrelim = false;
            int maxBelowY = Integer.MIN_VALUE;
            int belowCount = 0;
            int generalBelowCount = 0;
            for (int i = 0; i < ruleLen; i++) {
                CompiledCond cond1 = c1[i];
                if (isRuleAbovePrelim(cond1, c2[i], c3[i], c4[i])) {
                    hasAbovePrelim = true;
                    continue;
                }
                generalBelowCount++;
                if (cond1 != null && cond1.tag == COND_VERT_GRAD && !cond1.negate
                        && c2[i] == null && ds[i] != null) {
                    belowCount++;
                    int exclMaxY = Math.max(cond1.falseAtAndAbove,
                            cond1.trueAtAndBelow == Integer.MAX_VALUE ? Integer.MAX_VALUE : cond1.trueAtAndBelow + 1);
                    if (exclMaxY > maxBelowY) {
                        maxBelowY = exclMaxY;
                    }
                } else {
                    pureVg = false;
                }
            }
            int[] bpIdx = (pureVg && hasAbovePrelim && belowCount > 0) ? new int[belowCount] : null;
            if (bpIdx != null) {
                int w = 0;
                for (int i = 0; i < ruleLen; i++) {
                    if (!isRuleAbovePrelim(c1[i], c2[i], c3[i], c4[i])) {
                        bpIdx[w++] = i;
                    }
                }
            }
            int[] genBpIdx = null;
            if (hasAbovePrelim && !pureVg && generalBelowCount < ruleLen) {
                genBpIdx = new int[generalBelowCount];
                int w = 0;
                for (int i = 0; i < ruleLen; i++) {
                    if (!isRuleAbovePrelim(c1[i], c2[i], c3[i], c4[i])) {
                        genBpIdx[w++] = i;
                    }
                }
            }
            long bpMask = 0L;
            boolean belowBiomeFilt = false;
            if (genBpIdx != null) {
                if (ruleLen <= 64) {
                    for (int idx : genBpIdx) {
                        bpMask |= (1L << idx);
                    }
                }
                if (this.ctx != null) {
                    for (int idx : genBpIdx) {
                        if ((c1[idx] != null && c1[idx].tag == COND_BIOME && c1[idx].biomes != null)
                                || (c2[idx] != null && c2[idx].tag == COND_BIOME && c2[idx].biomes != null)
                                || (c3[idx] != null && c3[idx].tag == COND_BIOME && c3[idx].biomes != null)
                                || (c4[idx] != null && c4[idx].tag == COND_BIOME && c4[idx].biomes != null)) {
                            belowBiomeFilt = true;
                            break;
                        }
                    }
                }
            }
            this.belowPrelimIndices = bpIdx;
            this.generalBelowPrelimIndices = genBpIdx;
            this.belowPrelimMask = bpMask;
            this.belowUseBiomeFilter = belowBiomeFilt;
            this.hasAnyAbovePrelim = hasAbovePrelim;
            this.belowPrelimPureVertGrad = pureVg && hasAbovePrelim;
            this.allAbovePrelim = pureVg && hasAbovePrelim && belowCount == 0;
            this.belowPrelimMaxY = (bpIdx != null) ? maxBelowY : Integer.MIN_VALUE;

            boolean uFill = false;
            int uMinY = Integer.MAX_VALUE;
            int uMaxY = Integer.MIN_VALUE;
            BlockState uState = null;
            if (bpIdx != null) {
                int prevMaxFalse = Integer.MIN_VALUE;
                long bestSpan = 0L;
                for (int i : bpIdx) {
                    CompiledCond vg = c1[i];
                    if (vg.trueAtAndBelow >= prevMaxFalse) {
                        long estLo = (prevMaxFalse == Integer.MIN_VALUE)
                                ? ((long) vg.trueAtAndBelow - 1L)
                                : (long) prevMaxFalse;
                        long span = (long) vg.trueAtAndBelow - estLo;
                        if (span > bestSpan) {
                            bestSpan = span;
                            uFill = true;
                            uMinY = prevMaxFalse;
                            uMaxY = vg.trueAtAndBelow;
                            uState = ds[i];
                        }
                    }
                    int exclMaxY = Math.max(vg.falseAtAndAbove,
                            vg.trueAtAndBelow == Integer.MAX_VALUE ? Integer.MAX_VALUE : vg.trueAtAndBelow + 1);
                    if (exclMaxY > prevMaxFalse) {
                        prevMaxFalse = exclMaxY;
                    }
                }
            }
            this.hasUniformFill = uFill;
            this.uniformFillMinY = uMinY;
            this.uniformFillMaxY = uMaxY;
            this.uniformFillState = uState;
        }

        BlockState tryApplyBelowPrelimVertGrad(int y) {
            int[] bp = this.belowPrelimIndices;
            if (bp == null) {
                return null;
            }
            CompiledCond[] c1s = this.conds1;
            BlockState[] ds = this.directStates;
            for (int i : bp) {
                if (c1s[i].evalVertGradAtY(y)) {
                    return ds[i];
                }
            }
            return null;
        }

        SurfaceRule[] materializeRules() {
            SurfaceRule[] existing = this.rules;
            if (existing != null) {
                return existing;
            }
            int len = this.thens.length;
            SurfaceRule[] built = new SurfaceRule[len];
            for (int i = 0; i < len; i++) {
                CompiledCond c1 = this.conds1[i];
                CompiledCond c2 = this.conds2[i];
                CompiledCond c3 = this.conds3[i];
                CompiledCond c4 = this.conds4[i];
                SurfaceRule th = this.thens[i];
                if (c1 == null) {
                    built[i] = th;
                } else if (c2 == null) {
                    built[i] = new FastTestRule(c1.generic, c1, th);
                } else if (c3 == null) {
                    built[i] = new FastAnd2Rule(c1, c2, th);
                } else if (c4 == null) {
                    built[i] = new FastAnd3Rule(c1, c2, c3, th);
                } else {
                    built[i] = new FastAnd4Rule(c1, c2, c3, c4, th);
                }
            }
            this.rules = built;
            return built;
        }

        public SurfaceRule[] rules() {
            return materializeRules();
        }

        public int ruleCount() {
            return this.thens.length;
        }

        private BiomeBelowInfo resolveBelowInfo(Holder<Biome> biome) {
            java.util.IdentityHashMap<Holder<Biome>, BiomeBelowInfo> map = this.biomeBelowInfoCache;
            if (map == null) {
                map = new java.util.IdentityHashMap<>(8);
                this.biomeBelowInfoCache = map;
            } else {
                BiomeBelowInfo cached = map.get(biome);
                if (cached != null) {
                    this.lastBelowBiome = biome;
                    this.lastBelowInfo = cached;
                    return cached;
                }
            }
            int[] genBp = this.generalBelowPrelimIndices;
            CompiledCond[] c1s = this.conds1;
            CompiledCond[] c2s = this.conds2;
            CompiledCond[] c3s = this.conds3;
            CompiledCond[] c4s = this.conds4;
            BlockState[] ds = this.directStates;
            int[] tmp = new int[genBp.length];
            int count = 0;
            boolean pureVg = true;
            int maxBelowY = Integer.MIN_VALUE;
            for (int k = 0; k < genBp.length; k++) {
                int i = genBp[k];
                CompiledCond c1 = c1s[i];
                if (c1 != null && c1.tag == COND_BIOME && c1.biomes != null
                        && !((biome != null && c1.biomes.contains(biome)) ^ c1.negate)) {
                    continue;
                }
                CompiledCond c2 = c2s[i];
                if (c2 != null && c2.tag == COND_BIOME && c2.biomes != null
                        && !((biome != null && c2.biomes.contains(biome)) ^ c2.negate)) {
                    continue;
                }
                CompiledCond c3 = c3s[i];
                if (c3 != null && c3.tag == COND_BIOME && c3.biomes != null
                        && !((biome != null && c3.biomes.contains(biome)) ^ c3.negate)) {
                    continue;
                }
                CompiledCond c4 = c4s[i];
                if (c4 != null && c4.tag == COND_BIOME && c4.biomes != null
                        && !((biome != null && c4.biomes.contains(biome)) ^ c4.negate)) {
                    continue;
                }
                tmp[count++] = i;
                if (pureVg) {
                    if (c1 != null && c1.tag == COND_VERT_GRAD && !c1.negate
                            && c2 == null && ds[i] != null) {
                        int exclMaxY = Math.max(c1.falseAtAndAbove,
                                c1.trueAtAndBelow == Integer.MAX_VALUE ? Integer.MAX_VALUE : c1.trueAtAndBelow + 1);
                        if (exclMaxY > maxBelowY) {
                            maxBelowY = exclMaxY;
                        }
                    } else {
                        pureVg = false;
                    }
                }
            }
            int[] active = (count == tmp.length) ? tmp : java.util.Arrays.copyOf(tmp, count);
            BiomeBelowInfo info = new BiomeBelowInfo(active, pureVg && count > 0, count == 0, maxBelowY);
            if (biome != null) {
                map.put(biome, info);
                this.lastBelowBiome = biome;
                this.lastBelowInfo = info;
            }
            return info;
        }

        private BlockState evalSubset(
                int x, int y, int z, long curXZ, long curY, long dead, long[] dw, int[] indices, boolean skipBiomeCond
        ) {
            CompiledCond[] c1s = this.conds1;
            CompiledCond[] c2s = this.conds2;
            CompiledCond[] c3s = this.conds3;
            CompiledCond[] c4s = this.conds4;
            BlockState[] ds = this.directStates;
            SurfaceRule[] ts = this.thens;
            for (int k = 0; k < indices.length; k++) {
                int i = indices[k];
                if (dw != null) {
                    if ((dw[i >>> 6] & (1L << i)) != 0L) {
                        continue;
                    }
                } else if (((dead >>> i) & 1L) != 0L) {
                    continue;
                }
                CompiledCond c1 = c1s[i];
                if (c1 != null) {
                    if (!(skipBiomeCond && c1.tag == COND_BIOME) && !c1.eval(curXZ, curY)) {
                        if (c1.isXZ) {
                            if (dw != null) {
                                dw[i >>> 6] |= (1L << i);
                            } else {
                                dead |= (1L << i);
                                this.deadMask = dead;
                            }
                        }
                        continue;
                    }
                    CompiledCond c2 = c2s[i];
                    if (c2 != null) {
                        if (!(skipBiomeCond && c2.tag == COND_BIOME) && !c2.eval(curXZ, curY)) {
                            if (c2.isXZ) {
                                if (dw != null) {
                                    dw[i >>> 6] |= (1L << i);
                                } else {
                                    dead |= (1L << i);
                                    this.deadMask = dead;
                                }
                            }
                            continue;
                        }
                        CompiledCond c3 = c3s[i];
                        if (c3 != null) {
                            if (!(skipBiomeCond && c3.tag == COND_BIOME) && !c3.eval(curXZ, curY)) {
                                if (c3.isXZ) {
                                    if (dw != null) {
                                        dw[i >>> 6] |= (1L << i);
                                    } else {
                                        dead |= (1L << i);
                                        this.deadMask = dead;
                                    }
                                }
                                continue;
                            }
                            CompiledCond c4 = c4s[i];
                            if (c4 != null && !(skipBiomeCond && c4.tag == COND_BIOME) && !c4.eval(curXZ, curY)) {
                                if (c4.isXZ) {
                                    if (dw != null) {
                                        dw[i >>> 6] |= (1L << i);
                                    } else {
                                        dead |= (1L << i);
                                        this.deadMask = dead;
                                    }
                                }
                                continue;
                            }
                        }
                    }
                }
                BlockState direct = ds[i];
                if (direct != null) {
                    return direct;
                }
                BlockState state = ts[i].tryApply(x, y, z);
                if (state != null) {
                    return state;
                }
            }
            return null;
        }

        private BlockState tryApplyBitmask64(int x, int y, int z, long curXZ, long curY, long dead, long mask) {
            CompiledCond[] c1s = this.conds1;
            CompiledCond[] c2s = this.conds2;
            CompiledCond[] c3s = this.conds3;
            CompiledCond[] c4s = this.conds4;
            BlockState[] ds = this.directStates;
            SurfaceRule[] ts = this.thens;
            for (long m = (~dead) & mask; m != 0L; m &= (m - 1L)) {
                int i = Long.numberOfTrailingZeros(m);
                CompiledCond c1 = c1s[i];
                if (c1 != null) {
                    if (!c1.eval(curXZ, curY)) {
                        if (c1.isXZ) {
                            dead |= (1L << i);
                            this.deadMask = dead;
                        }
                        continue;
                    }
                    CompiledCond c2 = c2s[i];
                    if (c2 != null) {
                        if (!c2.eval(curXZ, curY)) {
                            if (c2.isXZ) {
                                dead |= (1L << i);
                                this.deadMask = dead;
                            }
                            continue;
                        }
                        CompiledCond c3 = c3s[i];
                        if (c3 != null) {
                            if (!c3.eval(curXZ, curY)) {
                                if (c3.isXZ) {
                                    dead |= (1L << i);
                                    this.deadMask = dead;
                                }
                                continue;
                            }
                            CompiledCond c4 = c4s[i];
                            if (c4 != null && !c4.eval(curXZ, curY)) {
                                if (c4.isXZ) {
                                    dead |= (1L << i);
                                    this.deadMask = dead;
                                }
                                continue;
                            }
                        }
                    }
                }
                BlockState direct = ds[i];
                if (direct != null) {
                    return direct;
                }
                BlockState state = ts[i].tryApply(x, y, z);
                if (state != null) {
                    return state;
                }
            }
            return null;
        }

        private BlockState tryApplyWide(int x, int y, int z, long curXZ, long curY, long[] dw) {
            CompiledCond[] c1s = this.conds1;
            CompiledCond[] c2s = this.conds2;
            CompiledCond[] c3s = this.conds3;
            CompiledCond[] c4s = this.conds4;
            BlockState[] ds = this.directStates;
            SurfaceRule[] ts = this.thens;
            int len = ts.length;
            for (int i = 0; i < len; i++) {
                if ((dw[i >>> 6] & (1L << i)) != 0L) {
                    continue;
                }
                CompiledCond c1 = c1s[i];
                if (c1 != null) {
                    if (!c1.eval(curXZ, curY)) {
                        if (c1.isXZ) {
                            dw[i >>> 6] |= (1L << i);
                        }
                        continue;
                    }
                    CompiledCond c2 = c2s[i];
                    if (c2 != null) {
                        if (!c2.eval(curXZ, curY)) {
                            if (c2.isXZ) {
                                dw[i >>> 6] |= (1L << i);
                            }
                            continue;
                        }
                        CompiledCond c3 = c3s[i];
                        if (c3 != null) {
                            if (!c3.eval(curXZ, curY)) {
                                if (c3.isXZ) {
                                    dw[i >>> 6] |= (1L << i);
                                }
                                continue;
                            }
                            CompiledCond c4 = c4s[i];
                            if (c4 != null && !c4.eval(curXZ, curY)) {
                                if (c4.isXZ) {
                                    dw[i >>> 6] |= (1L << i);
                                }
                                continue;
                            }
                        }
                    }
                }
                BlockState direct = ds[i];
                if (direct != null) {
                    return direct;
                }
                BlockState state = ts[i].tryApply(x, y, z);
                if (state != null) {
                    return state;
                }
            }
            return null;
        }

        @Override
        public BlockState tryApply(int x, int y, int z) {
            return tryApplyWithBiome(x, y, z, null);
        }

        BlockState tryApplyWithBiome(int x, int y, int z, Holder<Biome> preBiome) {
            SurfaceContextAccessor ctxAcc = this.ctx;
            long curXZ = 0L;
            long curY = 0L;
            long dead = 0L;
            long[] dw = this.deadWords;
            if (ctxAcc != null) {
                curXZ = ctxAcc.chunking$getLastUpdateXZ();
                curY = ctxAcc.chunking$getLastUpdateY();
                if (curXZ != this.lastDeadMaskXZ) {
                    this.lastDeadMaskXZ = curXZ;
                    this.deadMask = 0L;
                    if (dw != null) {
                        java.util.Arrays.fill(dw, 0L);
                    }
                    if (this.hasAnyAbovePrelim) {
                        this.lastMinSurfY = ctxAcc.chunking$getMinSurfaceLevel();
                    }
                } else {
                    dead = this.deadMask;
                }
                if (this.hasAnyAbovePrelim && y < this.lastMinSurfY) {
                    if (this.allAbovePrelim) {
                        return null;
                    }
                    if (this.belowPrelimPureVertGrad) {
                        return (y < this.belowPrelimMaxY) ? tryApplyBelowPrelimVertGrad(y) : null;
                    }
                    int[] genBp = this.generalBelowPrelimIndices;
                    if (genBp != null) {
                        if (this.belowUseBiomeFilter) {
                            Holder<Biome> curBiome = (preBiome != null) ? preBiome : ctxAcc.chunking$getBiome();
                            BiomeBelowInfo info = (curBiome != null && curBiome == this.lastBelowBiome)
                                    ? this.lastBelowInfo
                                    : resolveBelowInfo(curBiome);
                            if (info.allAbovePrelim) {
                                return null;
                            }
                            if (info.pureVertGrad) {
                                if (y >= info.belowMaxY) {
                                    return null;
                                }
                                CompiledCond[] c1s = this.conds1;
                                BlockState[] ds = this.directStates;
                                for (int idx : info.activeBelow) {
                                    if (c1s[idx].evalVertGradAtY(y)) {
                                        return ds[idx];
                                    }
                                }
                                return null;
                            }
                            return evalSubset(x, y, z, curXZ, curY, dead, dw, info.activeBelow, true);
                        }
                        if (dw == null && this.belowPrelimMask != 0L) {
                            return tryApplyBitmask64(x, y, z, curXZ, curY, dead, this.belowPrelimMask);
                        }
                        return evalSubset(x, y, z, curXZ, curY, dead, dw, genBp, false);
                    }
                }
            }
            if (this.useBiomeFilter) {
                Holder<Biome> curBiome = (preBiome != null) ? preBiome : ctxAcc.chunking$getBiome();
                int[] active = (curBiome != null && curBiome == this.lastFilterBiome)
                        ? this.lastActiveRules
                        : resolveActiveRules(curBiome);
                return active.length == 0
                        ? null
                        : evalSubset(x, y, z, curXZ, curY, dead, dw, active, true);
            }
            if (dw == null) {
                return tryApplyBitmask64(x, y, z, curXZ, curY, dead, this.liveMask);
            }
            return tryApplyWide(x, y, z, curXZ, curY, dw);
        }
    }

    // single-ns fast path: nsRule, then baseRule
    private static final class FallbackPairRule implements SurfaceRule {
        final SurfaceRule primary;
        final SurfaceRule fallback;
        final FlatSequenceRule belowPrelimFast;

        FallbackPairRule(SurfaceRule primary, SurfaceRule fallback) {
            this.primary = primary;
            this.fallback = fallback;
            this.belowPrelimFast = (primary instanceof FlatSequenceRule p && p.allAbovePrelim
                    && fallback instanceof FlatSequenceRule f && f.belowPrelimPureVertGrad)
                    ? f : null;
        }

        @Override
        public BlockState tryApply(int x, int y, int z) {
            BlockState state = this.primary.tryApply(x, y, z);
            return state != null ? state : this.fallback.tryApply(x, y, z);
        }
    }

    // cached wrapper for multi-namespace chunks
    private static final class FastNamespacedRule implements SurfaceRule {
        private static final SurfaceRule NO_NS_RULE = (x, y, z) -> null;

        private final SurfaceContextAccessor ctxAcc;
        private final SurfaceRule baseRule;
        private final java.util.Map<String, SurfaceRule> sources;
        private final java.util.IdentityHashMap<Holder<Biome>, SurfaceRule> biomeNsRules;
        final FlatSequenceRule belowPrelimFast;
        private final boolean allNsSkipBelowPrelim;
        private long lastMinSurfXZ = Long.MIN_VALUE;
        private int lastMinSurfY = Integer.MIN_VALUE;
        private Holder<Biome> lastBiome;
        private SurfaceRule lastNsRule;

        FastNamespacedRule(
                SurfaceContextAccessor ctxAcc,
                SurfaceRule baseRule,
                java.util.Map<String, SurfaceRule> sources,
                java.util.IdentityHashMap<Holder<Biome>, SurfaceRule> prebuilt,
                FlatSequenceRule belowPrelimFast,
                boolean allNsSkipBelowPrelim
        ) {
            this.ctxAcc = ctxAcc;
            this.baseRule = baseRule;
            this.sources = sources;
            this.biomeNsRules = prebuilt;
            this.belowPrelimFast = belowPrelimFast;
            this.allNsSkipBelowPrelim = allNsSkipBelowPrelim;
        }

        @Override
        public BlockState tryApply(int x, int y, int z) {
            if (this.allNsSkipBelowPrelim) {
                long curXZ = this.ctxAcc.chunking$getLastUpdateXZ();
                if (curXZ != this.lastMinSurfXZ) {
                    this.lastMinSurfXZ = curXZ;
                    this.lastMinSurfY = this.ctxAcc.chunking$getMinSurfaceLevel();
                }
                if (y < this.lastMinSurfY) {
                    return this.baseRule.tryApply(x, y, z);
                }
            }
            Holder<Biome> biome = this.ctxAcc.chunking$getBiome();
            if (biome != null) {
                SurfaceRule nsRule;
                if (biome == this.lastBiome) {
                    nsRule = this.lastNsRule;
                } else {
                    nsRule = this.biomeNsRules.get(biome);
                    if (nsRule == null) {
                        String ns = biome.unwrapKey().map(k -> k.identifier().getNamespace()).orElse(null);
                        SurfaceRule found = (ns != null) ? this.sources.get(ns) : null;
                        nsRule = (found != null && found != this.baseRule) ? found : NO_NS_RULE;
                        this.biomeNsRules.put(biome, nsRule);
                    }
                    this.lastBiome = biome;
                    this.lastNsRule = nsRule;
                }
                if (nsRule != NO_NS_RULE) {
                    BlockState state = (nsRule instanceof FlatSequenceRule fsr)
                            ? fsr.tryApplyWithBiome(x, y, z, biome)
                            : nsRule.tryApply(x, y, z);
                    if (state != null) {
                        return state;
                    }
                }
            }
            return (this.baseRule instanceof FlatSequenceRule baseFsr)
                    ? baseFsr.tryApplyWithBiome(x, y, z, biome)
                    : this.baseRule.tryApply(x, y, z);
        }
    }

    @SuppressWarnings("unchecked")
    private static SurfaceRule unwrapNamespacedRule(
            SurfaceRule rule,
            SurfaceContextAccessor ctxAcc,
            Set<Holder<Biome>> possibleBiomes
    ) {
        if (TB_NS_RULE_CLASS == null || TB_NS_BASE_GETTER == null || TB_NS_SOURCES_GETTER == null
                || !TB_NS_RULE_CLASS.isInstance(rule)) {
            return rule;
        }
        try {
            SurfaceRule baseRule = (SurfaceRule) TB_NS_BASE_GETTER.invokeExact((Object) rule);
            java.util.Map<String, SurfaceRule> sources =
                    (java.util.Map<String, SurfaceRule>) TB_NS_SOURCES_GETTER.invokeExact((Object) rule);
            if (baseRule == null || sources == null) {
                return rule;
            }
            if (sources.isEmpty()) {
                return baseRule;
            }
            if (possibleBiomes != null && !possibleBiomes.isEmpty()) {
                java.util.IdentityHashMap<Holder<Biome>, SurfaceRule> map =
                        new java.util.IdentityHashMap<>(possibleBiomes.size() * 2);
                SurfaceRule soleNs = null;
                boolean sawAny = false;
                boolean allSame = true;
                boolean allNsOnlyAbovePrelim = true;
                for (Holder<Biome> b : possibleBiomes) {
                    if (b == null) {
                        continue;
                    }
                    String ns = b.unwrapKey().map(k -> k.identifier().getNamespace()).orElse(null);
                    SurfaceRule found = (ns != null) ? sources.get(ns) : null;
                    SurfaceRule entry = (found != null && found != baseRule) ? found : FastNamespacedRule.NO_NS_RULE;
                    map.put(b, entry);
                    if (entry != FastNamespacedRule.NO_NS_RULE
                            && !(entry instanceof FlatSequenceRule ef && ef.allAbovePrelim)) {
                        allNsOnlyAbovePrelim = false;
                    }
                    if (!sawAny) {
                        soleNs = entry;
                        sawAny = true;
                    } else if (soleNs != entry) {
                        allSame = false;
                    }
                }
                if (sawAny && allSame) {
                    return (soleNs == FastNamespacedRule.NO_NS_RULE)
                            ? baseRule
                            : new FallbackPairRule(soleNs, baseRule);
                }
                FlatSequenceRule sharedBelow = (allNsOnlyAbovePrelim && baseRule instanceof FlatSequenceRule bf && bf.belowPrelimPureVertGrad)
                        ? bf
                        : null;
                return new FastNamespacedRule(ctxAcc, baseRule, sources, map, sharedBelow, allNsOnlyAbovePrelim);
            }
            return new FastNamespacedRule(ctxAcc, baseRule, sources, new java.util.IdentityHashMap<>(8), null, false);
        } catch (Throwable ignored) {
            return rule;
        }
    }

    // dead-rule bitmask when rules.length > 64
    public static final class LargeFlatSequenceRule implements SurfaceRule {
        private SurfaceRule[] rules;
        final CompiledCond[] conds1;
        final CompiledCond[] conds2;
        final CompiledCond[] conds3;
        final CompiledCond[] conds4;
        final BlockState[] directStates;
        final SurfaceRule[] thens;
        final SurfaceContextAccessor ctx;
        final long[] deadWords;
        long lastDeadMaskXZ;

        LargeFlatSequenceRule(SurfaceRule[] rules, SurfaceContextAccessor ctx) {
            this.rules = rules;
            int len = rules.length;
            CompiledCond[] c1 = new CompiledCond[len];
            CompiledCond[] c2 = new CompiledCond[len];
            CompiledCond[] c3 = new CompiledCond[len];
            CompiledCond[] c4 = new CompiledCond[len];
            BlockState[] ds = new BlockState[len];
            SurfaceRule[] th = new SurfaceRule[len];
            SurfaceContextAccessor resolvedCtx = ctx;
            for (int i = 0; i < len; i++) {
                SurfaceRule r = rules[i];
                if (r instanceof FastTestRule ft) {
                    c1[i] = ft.compiledCond;
                    if (resolvedCtx == null && ft.compiledCond.ctx != null) {
                        resolvedCtx = ft.compiledCond.ctx;
                    }
                    ds[i] = ft.directState;
                    th[i] = ft.followup;
                } else if (r instanceof FastAnd2Rule fa2) {
                    c1[i] = fa2.cond1;
                    c2[i] = fa2.cond2;
                    if (resolvedCtx == null) {
                        resolvedCtx = fa2.cond1.ctx != null ? fa2.cond1.ctx : fa2.cond2.ctx;
                    }
                    ds[i] = fa2.directState;
                    th[i] = fa2.followup;
                } else if (r instanceof FastAnd3Rule fa3) {
                    c1[i] = fa3.cond1;
                    c2[i] = fa3.cond2;
                    c3[i] = fa3.cond3;
                    if (resolvedCtx == null) {
                        resolvedCtx = fa3.cond1.ctx != null ? fa3.cond1.ctx
                                : (fa3.cond2.ctx != null ? fa3.cond2.ctx : fa3.cond3.ctx);
                    }
                    ds[i] = fa3.directState;
                    th[i] = fa3.followup;
                } else if (r instanceof FastAnd4Rule fa4) {
                    c1[i] = fa4.cond1;
                    c2[i] = fa4.cond2;
                    c3[i] = fa4.cond3;
                    c4[i] = fa4.cond4;
                    if (resolvedCtx == null) {
                        resolvedCtx = fa4.cond1.ctx != null ? fa4.cond1.ctx
                                : (fa4.cond2.ctx != null ? fa4.cond2.ctx
                                : (fa4.cond3.ctx != null ? fa4.cond3.ctx : fa4.cond4.ctx));
                    }
                    ds[i] = fa4.directState;
                    th[i] = fa4.followup;
                } else {
                    ds[i] = extractStateRule(r);
                    th[i] = r;
                }
            }
            this.conds1 = c1;
            this.conds2 = c2;
            this.conds3 = c3;
            this.conds4 = c4;
            this.directStates = ds;
            this.thens = th;
            this.ctx = resolvedCtx;
            this.deadWords = new long[(len + 63) >>> 6];
            this.lastDeadMaskXZ = (resolvedCtx != null) ? (resolvedCtx.chunking$getLastUpdateXZ() - 1L) : Long.MIN_VALUE;
        }

        LargeFlatSequenceRule(
                CompiledCond[] c1,
                CompiledCond[] c2,
                CompiledCond[] c3,
                CompiledCond[] c4,
                BlockState[] ds,
                SurfaceRule[] th,
                SurfaceContextAccessor ctx
        ) {
            this.rules = null;
            this.conds1 = c1;
            this.conds2 = c2;
            this.conds3 = c3;
            this.conds4 = c4;
            this.directStates = ds;
            this.thens = th;
            this.ctx = ctx;
            this.deadWords = new long[(th.length + 63) >>> 6];
            this.lastDeadMaskXZ = (ctx != null) ? (ctx.chunking$getLastUpdateXZ() - 1L) : Long.MIN_VALUE;
        }

        SurfaceRule[] materializeRules() {
            SurfaceRule[] existing = this.rules;
            if (existing != null) {
                return existing;
            }
            int len = this.thens.length;
            SurfaceRule[] built = new SurfaceRule[len];
            for (int i = 0; i < len; i++) {
                CompiledCond c1 = this.conds1[i];
                CompiledCond c2 = this.conds2[i];
                CompiledCond c3 = this.conds3[i];
                CompiledCond c4 = this.conds4[i];
                SurfaceRule th = this.thens[i];
                if (c1 == null) {
                    built[i] = th;
                } else if (c2 == null) {
                    built[i] = new FastTestRule(c1.generic, c1, th);
                } else if (c3 == null) {
                    built[i] = new FastAnd2Rule(c1, c2, th);
                } else if (c4 == null) {
                    built[i] = new FastAnd3Rule(c1, c2, c3, th);
                } else {
                    built[i] = new FastAnd4Rule(c1, c2, c3, c4, th);
                }
            }
            this.rules = built;
            return built;
        }

        public SurfaceRule[] rules() {
            return materializeRules();
        }

        public int ruleCount() {
            return this.thens.length;
        }

        @Override
        public BlockState tryApply(int x, int y, int z) {
            SurfaceContextAccessor ctxAcc = this.ctx;
            long curXZ = 0L;
            long curY = 0L;
            long[] dw = this.deadWords;
            if (ctxAcc != null) {
                curXZ = ctxAcc.chunking$getLastUpdateXZ();
                curY = ctxAcc.chunking$getLastUpdateY();
                if (curXZ != this.lastDeadMaskXZ) {
                    this.lastDeadMaskXZ = curXZ;
                    Arrays.fill(dw, 0L);
                }
            }
            CompiledCond[] c1s = this.conds1;
            CompiledCond[] c2s = this.conds2;
            CompiledCond[] c3s = this.conds3;
            CompiledCond[] c4s = this.conds4;
            BlockState[] ds = this.directStates;
            SurfaceRule[] ts = this.thens;
            for (int i = 0, len = ts.length; i < len; i++) {
                int wi = i >>> 6;
                long bit = 1L << i;
                if ((dw[wi] & bit) != 0L) {
                    continue;
                }
                CompiledCond c1 = c1s[i];
                if (c1 != null) {
                    if (!c1.eval(curXZ, curY)) {
                        if (c1.isXZ) {
                            dw[wi] |= bit;
                        }
                        continue;
                    }
                    CompiledCond c2 = c2s[i];
                    if (c2 != null) {
                        if (!c2.eval(curXZ, curY)) {
                            if (c2.isXZ) {
                                dw[wi] |= bit;
                            }
                            continue;
                        }
                        CompiledCond c3 = c3s[i];
                        if (c3 != null) {
                            if (!c3.eval(curXZ, curY)) {
                                if (c3.isXZ) {
                                    dw[wi] |= bit;
                                }
                                continue;
                            }
                            CompiledCond c4 = c4s[i];
                            if (c4 != null && !c4.eval(curXZ, curY)) {
                                if (c4.isXZ) {
                                    dw[wi] |= bit;
                                }
                                continue;
                            }
                        }
                    }
                }
                BlockState direct = ds[i];
                if (direct != null) {
                    return direct;
                }
                BlockState state = ts[i].tryApply(x, y, z);
                if (state != null) {
                    return state;
                }
            }
            return null;
        }
    }

    public static BlockState tryApplyRule(Object rule, int x, int y, int z) {
        return ((SurfaceRule) rule).tryApply(x, y, z);
    }

    public static RuleSource dummyNilRuleSource() {
        return new RuleSource() {
            @Override
            public com.mojang.serialization.MapCodec<? extends RuleSource> codec() {
                throw new UnsupportedOperationException();
            }

            @Override
            public SurfaceRule apply(Context ctx) {
                return NEVER_MATCH_RULE;
            }
        };
    }

    public static RuleSource constRuleSource(Object ruleObj) {
        final SurfaceRule target = (SurfaceRule) ruleObj;
        return new RuleSource() {
            @Override
            public com.mojang.serialization.MapCodec<? extends RuleSource> codec() {
                throw new UnsupportedOperationException();
            }

            @Override
            public SurfaceRule apply(Context ctx) {
                return target;
            }
        };
    }

    public static RuleSource dummyUnmatchedRuleSource() {
        final SurfaceRule unmatched = (x, y, z) -> null;
        return new RuleSource() {
            @Override
            public com.mojang.serialization.MapCodec<? extends RuleSource> codec() {
                throw new UnsupportedOperationException();
            }

            @Override
            public SurfaceRule apply(Context ctx) {
                return unmatched;
            }
        };
    }

    private FastSurface() {}

    private static MethodHandle resolveCondTestHandle() {
        if (COND_CLASS == null) {
            return null;
        }
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(SurfaceRules.class, MethodHandles.lookup());
            return lookup.findVirtual(COND_CLASS, "test", MethodType.methodType(boolean.class))
                    .asType(MethodType.methodType(boolean.class, Object.class));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean invokeRawCondition(Object cond) {
        try {
            return (boolean) COND_TEST_MH.invokeExact(cond);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Failed invoking SurfaceRules.Condition.test()", t);
        }
    }

    private static MethodHandle resolveZeroArgGetter(Class<?> cls, String name, Class<?> retType) {
        if (cls == null) {
            return null;
        }
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(cls, MethodHandles.lookup());
            return lookup.findVirtual(cls, name, MethodType.methodType(retType))
                    .asType(MethodType.methodType(retType, Object.class));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static MethodHandle resolveListCtor(String className) {
        Class<?> cls = resolveClass(className);
        if (cls == null) {
            return null;
        }
        try {
            Constructor<?> ctor = cls.getDeclaredConstructor(List.class);
            ctor.setAccessible(true);
            return MethodHandles.lookup().unreflectConstructor(ctor)
                    .asType(MethodType.methodType(Object.class, List.class));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Class<?> resolveClass(String name) {
        try {
            return Class.forName(name, false, SurfaceRules.class.getClassLoader());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static MethodHandle resolveLazyContextGetter() {
        try {
            Class<?> lazyClass = Class.forName(
                    "net.minecraft.world.level.levelgen.SurfaceRules$LazyCondition",
                    false,
                    SurfaceRules.class.getClassLoader()
            );
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(lazyClass, MethodHandles.lookup());
            Field ctxField = lazyClass.getDeclaredField("context");
            return lookup.unreflectGetter(ctxField).asType(MethodType.methodType(Object.class, Object.class));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static MethodHandle resolveBiomeCondThis0Getter() {
        try {
            Class<?> c = Class.forName(
                    "net.minecraft.world.level.levelgen.SurfaceRules$BiomeConditionSource$1BiomeCondition",
                    false,
                    SurfaceRules.class.getClassLoader()
            );
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(c, MethodHandles.lookup());
            for (Field f : c.getDeclaredFields()) {
                if (f.getName().startsWith("this$") || f.getType().getName().endsWith("$BiomeConditionSource")) {
                    return lookup.unreflectGetter(f).asType(MethodType.methodType(Object.class, Object.class));
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static MethodHandle resolveBiomeSrcBiomesGetter() {
        try {
            Class<?> c = Class.forName(
                    "net.minecraft.world.level.levelgen.SurfaceRules$BiomeConditionSource",
                    false,
                    SurfaceRules.class.getClassLoader()
            );
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(c, MethodHandles.lookup());
            Field f = c.getDeclaredField("biomes");
            return lookup.unreflectGetter(f).asType(MethodType.methodType(HolderSet.class, Object.class));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static MethodHandle resolveNotCondTargetGetter() {
        if (NOT_COND_CLASS == null || COND_CLASS == null) {
            return null;
        }
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(NOT_COND_CLASS, MethodHandles.lookup());
            for (Field f : NOT_COND_CLASS.getDeclaredFields()) {
                if (f.getType() == COND_CLASS) {
                    return lookup.unreflectGetter(f).asType(MethodType.methodType(Object.class, Object.class));
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static MethodHandle resolveVertGradIntGetter(String fieldName) {
        if (VERT_GRAD_COND_CLASS == null) {
            return null;
        }
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(VERT_GRAD_COND_CLASS, MethodHandles.lookup());
            Field f = VERT_GRAD_COND_CLASS.getDeclaredField(fieldName);
            return lookup.unreflectGetter(f).asType(MethodType.methodType(int.class, Object.class));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static MethodHandle resolveVertGradRngGetter() {
        if (VERT_GRAD_COND_CLASS == null) {
            return null;
        }
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(VERT_GRAD_COND_CLASS, MethodHandles.lookup());
            Field f = VERT_GRAD_COND_CLASS.getDeclaredField("val$randomFactory");
            return lookup.unreflectGetter(f).asType(MethodType.methodType(PositionalRandomFactory.class, Object.class));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static MethodHandle resolveTestRuleCtor() {
        try {
            Class<?> condClass = Class.forName(
                    "net.minecraft.world.level.levelgen.SurfaceRules$Condition",
                    false,
                    SurfaceRules.class.getClassLoader()
            );
            Class<?> testClass = Class.forName(
                    "net.minecraft.world.level.levelgen.SurfaceRules$TestRule",
                    false,
                    SurfaceRules.class.getClassLoader()
            );
            Constructor<?> ctor = testClass.getDeclaredConstructor(condClass, SurfaceRule.class);
            ctor.setAccessible(true);
            return MethodHandles.lookup().unreflectConstructor(ctor)
                    .asType(MethodType.methodType(Object.class, Object.class, Object.class));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static MethodHandle resolveNotCondCtor() {
        try {
            Class<?> condClass = Class.forName(
                    "net.minecraft.world.level.levelgen.SurfaceRules$Condition",
                    false,
                    SurfaceRules.class.getClassLoader()
            );
            Class<?> notClass = Class.forName(
                    "net.minecraft.world.level.levelgen.SurfaceRules$NotCondition",
                    false,
                    SurfaceRules.class.getClassLoader()
            );
            Constructor<?> ctor = notClass.getDeclaredConstructor(condClass);
            ctor.setAccessible(true);
            return MethodHandles.lookup().unreflectConstructor(ctor)
                    .asType(MethodType.methodType(Object.class, Object.class));
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean alwaysFalseImpl() {
        return false;
    }

    public static boolean alwaysTrueImpl() {
        return true;
    }

    private static Object synthesizeConstCondition(boolean value) {
        try {
            Class<?> condClass = Class.forName(
                    "net.minecraft.world.level.levelgen.SurfaceRules$Condition",
                    false,
                    SurfaceRules.class.getClassLoader()
            );
            MethodHandles.Lookup privateLookup = MethodHandles.privateLookupIn(SurfaceRules.class, MethodHandles.lookup());
            MethodHandle impl = privateLookup.findStatic(
                    FastSurface.class,
                    value ? "alwaysTrueImpl" : "alwaysFalseImpl",
                    MethodType.methodType(boolean.class)
            );
            CallSite cs = LambdaMetafactory.metafactory(
                    privateLookup,
                    "test",
                    MethodType.methodType(condClass),
                    MethodType.methodType(boolean.class),
                    impl,
                    MethodType.methodType(boolean.class)
            );
            return cs.getTarget().invoke();
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static Object registerAlwaysFalse(Object cond) {
        Object cur = alwaysFalseCondition;
        if (cur == null && cond != null) {
            alwaysFalseCondition = cond;
            return cond;
        }
        return cur != null ? cur : cond;
    }

    public static Object registerAlwaysTrue(Object cond) {
        Object cur = alwaysTrueCondition;
        if (cur == null && cond != null) {
            alwaysTrueCondition = cond;
            return cond;
        }
        return cur != null ? cur : cond;
    }

    public static Object alwaysFalse() {
        return alwaysFalseCondition;
    }

    public static Object alwaysTrue() {
        return alwaysTrueCondition;
    }

    public static boolean isAlwaysFalse(Object cond) {
        Object f = alwaysFalseCondition;
        return f != null && cond == f;
    }

    public static boolean isAlwaysTrue(Object cond) {
        Object t = alwaysTrueCondition;
        return t != null && cond == t;
    }

    public static Object foldNotCondition(Object inner) {
        if (inner == null) {
            return null;
        }
        if (isAlwaysFalse(inner)) {
            return alwaysTrueCondition;
        }
        if (isAlwaysTrue(inner)) {
            return alwaysFalseCondition;
        }
        return null;
    }

    public static boolean isNeverMatch(Object rule) {
        return rule == NEVER_MATCH_RULE;
    }

    public static boolean isStateRule(Object rule) {
        return rule != null && STATE_RULE_CLASS != null && rule.getClass() == STATE_RULE_CLASS;
    }

    public static int classifyLazyCondition(Object cond) {
        if (LAZY_XZ_CLASS != null && LAZY_XZ_CLASS.isInstance(cond)) {
            return 1;
        }
        if (LAZY_Y_CLASS != null && LAZY_Y_CLASS.isInstance(cond)) {
            return 2;
        }
        return 0;
    }

    public static SurfaceContextAccessor getLazyContextAccessor(Object lazyConditionSelf) {
        try {
            Object ctxObj = LAZY_CONTEXT_GETTER.invokeExact(lazyConditionSelf);
            return (SurfaceContextAccessor) ctxObj;
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to read SurfaceRules.LazyCondition.context", t);
        }
    }

    public static boolean canBuildTestRule() {
        return TEST_RULE_CTOR != null;
    }

    public static boolean canCompileCondition() {
        return COND_TEST_MH != null;
    }

    private static final MethodHandle BIOME_COND_CTOR = resolveBiomeCondCtor();

    private static MethodHandle resolveBiomeCondCtor() {
        try {
            Class<?> srcCls = Class.forName(
                    "net.minecraft.world.level.levelgen.SurfaceRules$BiomeConditionSource",
                    false,
                    SurfaceRules.class.getClassLoader()
            );
            Class<?> ctxCls = Class.forName(
                    "net.minecraft.world.level.levelgen.SurfaceRules$Context",
                    false,
                    SurfaceRules.class.getClassLoader()
            );
            Class<?> condCls = Class.forName(
                    "net.minecraft.world.level.levelgen.SurfaceRules$BiomeConditionSource$1BiomeCondition",
                    false,
                    SurfaceRules.class.getClassLoader()
            );
            Constructor<?> ctor = condCls.getDeclaredConstructor(srcCls, ctxCls);
            ctor.setAccessible(true);
            return MethodHandles.lookup().unreflectConstructor(ctor)
                    .asType(MethodType.methodType(Object.class, Object.class, Object.class));
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static Object newTestRule(Object cond, Object followup) {
        if (followup instanceof SurfaceRule rule) {
            CompiledCond compiled = CompiledCond.compile(cond);
            if (compiled != null) {
                if (rule instanceof FastTestRule ft) {
                    return new FastAnd2Rule(compiled, ft.compiledCond, ft.followup);
                }
                if (rule instanceof FastAnd2Rule fa2) {
                    return new FastAnd3Rule(compiled, fa2.cond1, fa2.cond2, fa2.followup);
                }
                if (rule instanceof FastAnd3Rule fa3) {
                    return new FastAnd4Rule(compiled, fa3.cond1, fa3.cond2, fa3.cond3, fa3.followup);
                }
                SurfaceConditionAccess cAcc = (cond instanceof SurfaceConditionAccess acc) ? acc : null;
                return new FastTestRule(cAcc, compiled, rule);
            }
        }
        try {
            return TEST_RULE_CTOR.invokeExact(cond, followup);
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to construct SurfaceRules.TestRule", t);
        }
    }

    public static boolean canBuildNotCondition() {
        return NOT_COND_CTOR != null;
    }

    public static Object newNotCondition(Object inner) {
        try {
            return NOT_COND_CTOR.invokeExact(inner);
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to construct SurfaceRules.NotCondition", t);
        }
    }

    private static final Class<?> TEST_RULE_SRC_CLASS = resolveClass("net.minecraft.world.level.levelgen.SurfaceRules$TestRuleSource");
    private static final MethodHandle TEST_RULE_IF_TRUE_GETTER = resolveObjectFieldGetter(TEST_RULE_SRC_CLASS, "ifTrue", ConditionSource.class);
    private static final MethodHandle TEST_RULE_THEN_RUN_GETTER = resolveObjectFieldGetter(TEST_RULE_SRC_CLASS, "thenRun", RuleSource.class);
    private static final Class<?> NOT_COND_SRC_CLASS = resolveClass("net.minecraft.world.level.levelgen.SurfaceRules$NotConditionSource");
    private static final MethodHandle NOT_COND_SRC_TARGET_GETTER = resolveObjectFieldGetter(NOT_COND_SRC_CLASS, "target", ConditionSource.class);
    private static final Class<?> BLOCK_RULE_SRC_CLASS = resolveClass("net.minecraft.world.level.levelgen.SurfaceRules$BlockRuleSource");
    private static final MethodHandle BLOCK_RULE_STATE_GETTER = resolveObjectFieldGetter(BLOCK_RULE_SRC_CLASS, "resultState", BlockState.class);
    private static final MethodHandle BLOCK_RULE_RULE_GETTER = resolveObjectFieldGetter(BLOCK_RULE_SRC_CLASS, "rule", SurfaceRule.class);

    private static MethodHandle resolveObjectFieldGetter(Class<?> owner, String fieldName, Class<?> fieldType) {
        if (owner == null) {
            return null;
        }
        try {
            MethodHandles.Lookup lk = MethodHandles.privateLookupIn(owner, MethodHandles.lookup());
            Field f = owner.getDeclaredField(fieldName);
            return lk.unreflectGetter(f).asType(MethodType.methodType(fieldType, Object.class));
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static Object evalRuleSource(RuleSource source, Object ctxObj) {
        if (TEST_RULE_SRC_CLASS != null
                && source.getClass() == TEST_RULE_SRC_CLASS
                && TEST_RULE_IF_TRUE_GETTER != null
                && TEST_RULE_THEN_RUN_GETTER != null
                && (canBuildTestRule() || canCompileCondition())) {
            try {
                ConditionSource ifTrue = (ConditionSource) TEST_RULE_IF_TRUE_GETTER.invokeExact((Object) source);
                Object cond = evalConditionSource(ifTrue, ctxObj);
                if (isAlwaysFalse(cond)) {
                    return NEVER_MATCH_RULE;
                }
                RuleSource thenRun = (RuleSource) TEST_RULE_THEN_RUN_GETTER.invokeExact((Object) source);
                Object followup = evalRuleSource(thenRun, ctxObj);
                if (followup == null || isNeverMatch(followup)) {
                    return NEVER_MATCH_RULE;
                }
                if (isAlwaysTrue(cond)) {
                    return followup;
                }
                return newTestRule(cond, followup);
            } catch (Throwable ignored) {
            }
        }
        return source.apply((Context) ctxObj);
    }

    private static final class PossibleBiomesCache {
        Set<Holder<Biome>> lastSet;
        int lastSize;
        @SuppressWarnings("unchecked")
        Holder<Biome>[] arr = (Holder<Biome>[]) new Holder<?>[0];
    }

    private static final ThreadLocal<PossibleBiomesCache> POSSIBLE_BIOMES_TL =
            ThreadLocal.withInitial(PossibleBiomesCache::new);

    @SuppressWarnings("unchecked")
    private static Holder<Biome>[] possibleBiomesArray(Set<Holder<Biome>> possible) {
        int sz = possible.size();
        boolean cacheable = sz > 4 && possible.getClass() != java.util.HashSet.class;
        PossibleBiomesCache cache = cacheable ? POSSIBLE_BIOMES_TL.get() : null;
        if (cache != null && cache.lastSet == possible && cache.lastSize == sz) {
            return cache.arr;
        }
        Holder<Biome>[] arr = (Holder<Biome>[]) new Holder<?>[sz];
        int i = 0;
        for (Holder<Biome> b : possible) {
            arr[i++] = b;
        }
        if (cache != null) {
            cache.lastSet = possible;
            cache.lastSize = sz;
            cache.arr = arr;
        }
        return arr;
    }

    @SuppressWarnings("unchecked")
    public static Object evalConditionSource(ConditionSource source, Object ctxObj) {
        if (LITHO_BIOME_SRC_CLASS != null) {
            Class<?> cls = source.getClass();
            Object af = alwaysFalseCondition;
            Object at = alwaysTrueCondition;
            if (af != null && at != null) {
                if (cls == LITHO_BIOME_SRC_CLASS && LITHO_BIOME_GETTER != null
                        && ctxObj instanceof SurfaceContextAccessor ctxAcc) {
                    Set<Holder<Biome>> possible = ctxAcc.chunking$getPossibleBiomes();
                    if (possible != null) {
                        try {
                            HolderSet<Biome> biomes = (HolderSet<Biome>) LITHO_BIOME_GETTER.invokeExact((Object) source);
                            boolean anyMatch = false;
                            boolean allMatch = true;
                            Holder<Biome>[] arr = possibleBiomesArray(possible);
                            for (int i = 0; i < arr.length; i++) {
                                if (biomes.contains(arr[i])) {
                                    anyMatch = true;
                                } else {
                                    allMatch = false;
                                }
                                if (anyMatch && !allMatch) {
                                    break;
                                }
                            }
                            if (!anyMatch) {
                                return af;
                            }
                            if (allMatch) {
                                return at;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                } else if (cls == LITHO_ALL_OF_SRC_CLASS && LITHO_ALL_OF_GETTER != null) {
                    try {
                        List<ConditionSource> list = (List<ConditionSource>) LITHO_ALL_OF_GETTER.invokeExact((Object) source);
                        Object first = null;
                        ArrayList<Object> kept = null;
                        for (int i = 0, n = list.size(); i < n; i++) {
                            Object c = evalConditionSource(list.get(i), ctxObj);
                            if (c == af) {
                                return af;
                            }
                            if (c == at) {
                                continue;
                            }
                            if (first == null) {
                                first = c;
                            } else {
                                if (kept == null) {
                                    kept = new ArrayList<>(n - i + 1);
                                    kept.add(first);
                                }
                                kept.add(c);
                            }
                        }
                        if (first == null) {
                            return at;
                        }
                        if (kept == null) {
                            return first;
                        }
                        if (LITHO_ALL_OF_COND_CTOR != null) {
                            return LITHO_ALL_OF_COND_CTOR.invokeExact((List<?>) kept);
                        }
                    } catch (Throwable ignored) {
                    }
                } else if (cls == LITHO_ANY_OF_SRC_CLASS && LITHO_ANY_OF_GETTER != null) {
                    try {
                        List<ConditionSource> list = (List<ConditionSource>) LITHO_ANY_OF_GETTER.invokeExact((Object) source);
                        Object first = null;
                        ArrayList<Object> kept = null;
                        for (int i = 0, n = list.size(); i < n; i++) {
                            Object c = evalConditionSource(list.get(i), ctxObj);
                            if (c == at) {
                                return at;
                            }
                            if (c == af) {
                                continue;
                            }
                            if (first == null) {
                                first = c;
                            } else {
                                if (kept == null) {
                                    kept = new ArrayList<>(n - i + 1);
                                    kept.add(first);
                                }
                                kept.add(c);
                            }
                        }
                        if (first == null) {
                            return af;
                        }
                        if (kept == null) {
                            return first;
                        }
                        if (LITHO_ANY_OF_COND_CTOR != null) {
                            return LITHO_ANY_OF_COND_CTOR.invokeExact((List<?>) kept);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        Object af = alwaysFalseCondition;
        Object at = alwaysTrueCondition;
        if (af != null && at != null
                && BIOME_COND_SRC_CLASS != null
                && source.getClass() == BIOME_COND_SRC_CLASS
                && BIOME_SRC_BIOMES_GETTER != null
                && BIOME_COND_CTOR != null) {
            try {
                if (ctxObj instanceof SurfaceContextAccessor ctxAcc) {
                    Set<Holder<Biome>> possible = ctxAcc.chunking$getPossibleBiomes();
                    if (possible != null) {
                        HolderSet<Biome> biomes = (HolderSet<Biome>) BIOME_SRC_BIOMES_GETTER.invokeExact((Object) source);
                        boolean anyMatch = false;
                        boolean allMatch = true;
                        Holder<Biome>[] arr = possibleBiomesArray(possible);
                        for (int i = 0; i < arr.length; i++) {
                            if (biomes.contains(arr[i])) {
                                anyMatch = true;
                            } else {
                                allMatch = false;
                            }
                            if (anyMatch && !allMatch) {
                                break;
                            }
                        }
                        if (!anyMatch) {
                            return af;
                        }
                        if (allMatch) {
                            return at;
                        }
                    }
                }
                return BIOME_COND_CTOR.invokeExact((Object) source, ctxObj);
            } catch (Throwable ignored) {
            }
        }
        return ((Function<Object, ?>) (Object) source).apply(ctxObj);
    }

    public static Holder<Biome> getContextBiome(Object lazyConditionSelf) {
        if (lazyConditionSelf instanceof LazyFastAccess lfa) {
            SurfaceContextAccessor acc = lfa.chunking$getLazyContext();
            if (acc != null) {
                return acc.chunking$getBiome();
            }
        }
        try {
            Object ctxObj = LAZY_CONTEXT_GETTER.invokeExact(lazyConditionSelf);
            return ((SurfaceContextAccessor) ctxObj).chunking$getBiome();
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to read SurfaceRules.LazyCondition.context", t);
        }
    }

    @SuppressWarnings("unchecked")
    public static HolderSet<Biome> extractBiomeConditionBiomes(Object biomeCondition) {
        if (BIOME_COND_THIS0_GETTER == null || BIOME_SRC_BIOMES_GETTER == null) {
            return null;
        }
        try {
            Object src = BIOME_COND_THIS0_GETTER.invokeExact(biomeCondition);
            return (HolderSet<Biome>) BIOME_SRC_BIOMES_GETTER.invokeExact(src);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean canFastEvalVerticalGradient() {
        return LAZY_CONTEXT_GETTER != null;
    }

    public static Object[] toRuleArray(List<?> rules) {
        return rules.toArray(new SurfaceRule[0]);
    }

    private static final ThreadLocal<ArrayList<SurfaceRule>> FLATTEN_SCRATCH =
            ThreadLocal.withInitial(() -> new ArrayList<>(32));
    private static final ThreadLocal<int[]> FLATTEN_DEPTH =
            ThreadLocal.withInitial(() -> new int[1]);

    // matches XoroshiroRandomSource.at(x,y,z).nextDouble()
    public static double fastXoroshiroDoubleAt(long seedLo, long seedHi, int x, int y, int z) {
        long lo = Mth.getSeed(x, y, z) ^ seedLo;
        long hi = seedHi;
        if ((lo | hi) == 0L) {
            lo = -7046029254386353131L;
            hi = 7640891576956012809L;
        }
        long bits = Long.rotateLeft(lo + hi, 17) + lo;
        return (double) (bits >>> 11) * 1.1102230246251565E-16D;
    }

    private static boolean flattenSequenceInto(List<RuleSource> sources, Context ctx, ArrayList<SurfaceRule> out) {
        int n = sources.size();
        for (int i = 0; i < n; i++) {
            RuleSource src = sources.get(i);
            if (src instanceof SequenceSourceAccess subSeq) {
                if (flattenSequenceInto(subSeq.chunking$sequence(), ctx, out)) {
                    return true;
                }
                continue;
            }
            SurfaceRule child = (SurfaceRule) evalRuleSource(src, ctx);
            if (child == null || child == NEVER_MATCH_RULE) {
                continue;
            }
            if (child instanceof FlatSequenceRule fseq) {
                SurfaceRule[] sub = fseq.materializeRules();
                for (int j = 0; j < sub.length; j++) {
                    SurfaceRule sr = sub[j];
                    if (sr == null || sr == NEVER_MATCH_RULE) {
                        continue;
                    }
                    out.add(sr);
                    if (extractStateRule(sr) != null) {
                        return true;
                    }
                }
            } else if (child instanceof LargeFlatSequenceRule lfseq) {
                SurfaceRule[] sub = lfseq.materializeRules();
                for (int j = 0; j < sub.length; j++) {
                    SurfaceRule sr = sub[j];
                    if (sr == null || sr == NEVER_MATCH_RULE) {
                        continue;
                    }
                    out.add(sr);
                    if (extractStateRule(sr) != null) {
                        return true;
                    }
                }
            } else if (child instanceof SequenceRuleAccess seqAcc) {
                Object[] sub = seqAcc.chunking$flatRules();
                for (int j = 0; j < sub.length; j++) {
                    SurfaceRule sr = (SurfaceRule) sub[j];
                    if (sr == null || sr == NEVER_MATCH_RULE) {
                        continue;
                    }
                    out.add(sr);
                    if (extractStateRule(sr) != null) {
                        return true;
                    }
                }
            } else {
                out.add(child);
                if (extractStateRule(child) != null) {
                    return true;
                }
            }
        }
        return false;
    }

    public static Object buildFlattenedSequence(List<RuleSource> sources, Object ctxObj) {
        Context ctx = (Context) ctxObj;
        int n = sources.size();
        if (n == 0) {
            return NEVER_MATCH_RULE;
        }
        if (n == 1) {
            SurfaceRule single = (SurfaceRule) evalRuleSource(sources.get(0), ctx);
            return single == null ? NEVER_MATCH_RULE : single;
        }
        int[] depthBox = FLATTEN_DEPTH.get();
        boolean useScratch = depthBox[0] == 0;
        ArrayList<SurfaceRule> flat = useScratch ? FLATTEN_SCRATCH.get() : new ArrayList<>(n);
        depthBox[0]++;
        try {
            if (useScratch) {
                flat.clear();
            }
            flattenSequenceInto(sources, ctx, flat);
            int sz = flat.size();
            if (sz == 0) {
                return NEVER_MATCH_RULE;
            }
            if (sz == 1) {
                return flat.get(0);
            }
            SurfaceContextAccessor ctxAcc =
                    (ctxObj instanceof SurfaceContextAccessor acc) ? acc : null;
            SurfaceRule[] arr = flat.toArray(new SurfaceRule[sz]);
            return new FlatSequenceRule(arr, ctxAcc);
        } finally {
            if (useScratch) {
                flat.clear();
            }
            depthBox[0]--;
        }
    }

    // compiled sequence AST + pruned plan cache
    private static final int SPEC_GENERIC = 0;
    private static final int SPEC_BIOME = 1;
    private static final int SPEC_NOT = 2;
    private static final int SPEC_LITHO_ALL_OF = 3;
    private static final int SPEC_LITHO_ANY_OF = 4;

    private static final class ConditionSpec {
        final int kind;
        final ConditionSource raw;
        final HolderSet<Biome> biomes;
        final ConditionSpec inner;
        final ConditionSpec[] children;

        private ConditionSpec(
                int kind,
                ConditionSource raw,
                HolderSet<Biome> biomes,
                ConditionSpec inner,
                ConditionSpec[] children
        ) {
            this.kind = kind;
            this.raw = raw;
            this.biomes = biomes;
            this.inner = inner;
            this.children = children;
        }

        @SuppressWarnings("unchecked")
        static ConditionSpec compile(ConditionSource src) {
            if (src == null) {
                return null;
            }
            Class<?> cls = src.getClass();
            if (BIOME_COND_SRC_CLASS != null && cls == BIOME_COND_SRC_CLASS && BIOME_SRC_BIOMES_GETTER != null) {
                try {
                    HolderSet<Biome> set = (HolderSet<Biome>) BIOME_SRC_BIOMES_GETTER.invokeExact((Object) src);
                    if (set != null) {
                        return new ConditionSpec(SPEC_BIOME, src, set, null, null);
                    }
                } catch (Throwable ignored) {
                }
            }
            if (LITHO_BIOME_SRC_CLASS != null && cls == LITHO_BIOME_SRC_CLASS && LITHO_BIOME_GETTER != null) {
                try {
                    HolderSet<Biome> set = (HolderSet<Biome>) LITHO_BIOME_GETTER.invokeExact((Object) src);
                    if (set != null) {
                        return new ConditionSpec(SPEC_BIOME, src, set, null, null);
                    }
                } catch (Throwable ignored) {
                }
            }
            if (NOT_COND_SRC_CLASS != null && cls == NOT_COND_SRC_CLASS && NOT_COND_SRC_TARGET_GETTER != null) {
                try {
                    ConditionSource target = (ConditionSource) NOT_COND_SRC_TARGET_GETTER.invokeExact((Object) src);
                    if (target != null) {
                        return new ConditionSpec(SPEC_NOT, src, null, compile(target), null);
                    }
                } catch (Throwable ignored) {
                }
            }
            if (LITHO_ALL_OF_SRC_CLASS != null && cls == LITHO_ALL_OF_SRC_CLASS && LITHO_ALL_OF_GETTER != null) {
                try {
                    List<ConditionSource> list = (List<ConditionSource>) LITHO_ALL_OF_GETTER.invokeExact((Object) src);
                    if (list != null) {
                        ConditionSpec[] ch = new ConditionSpec[list.size()];
                        for (int i = 0; i < ch.length; i++) {
                            ch[i] = compile(list.get(i));
                        }
                        return new ConditionSpec(SPEC_LITHO_ALL_OF, src, null, null, ch);
                    }
                } catch (Throwable ignored) {
                }
            }
            if (LITHO_ANY_OF_SRC_CLASS != null && cls == LITHO_ANY_OF_SRC_CLASS && LITHO_ANY_OF_GETTER != null) {
                try {
                    List<ConditionSource> list = (List<ConditionSource>) LITHO_ANY_OF_GETTER.invokeExact((Object) src);
                    if (list != null) {
                        ConditionSpec[] ch = new ConditionSpec[list.size()];
                        for (int i = 0; i < ch.length; i++) {
                            ch[i] = compile(list.get(i));
                        }
                        return new ConditionSpec(SPEC_LITHO_ANY_OF, src, null, null, ch);
                    }
                } catch (Throwable ignored) {
                }
            }
            return new ConditionSpec(SPEC_GENERIC, src, null, null, null);
        }

        // returns PRUNED_TRUE, PRUNED_FALSE, or a PrunedCond
        Object prune(Holder<Biome>[] possible) {
            return switch (this.kind) {
                case SPEC_BIOME -> {
                    if (possible == null) {
                        yield new PrunedCond(this.raw, null, null, 0);
                    }
                    if (possible.length == 0) {
                        yield PRUNED_FALSE;
                    }
                    boolean anyMatch = false;
                    boolean allMatch = true;
                    for (int i = 0; i < possible.length; i++) {
                        if (this.biomes.contains(possible[i])) {
                            anyMatch = true;
                        } else {
                            allMatch = false;
                        }
                        if (anyMatch && !allMatch) {
                            break;
                        }
                    }
                    if (!anyMatch) {
                        yield PRUNED_FALSE;
                    }
                    if (allMatch) {
                        yield PRUNED_TRUE;
                    }
                    yield new PrunedCond(this.raw, null, null, 0);
                }
                case SPEC_NOT -> {
                    Object innerPruned = this.inner.prune(possible);
                    if (innerPruned == PRUNED_FALSE) {
                        yield PRUNED_TRUE;
                    }
                    if (innerPruned == PRUNED_TRUE) {
                        yield PRUNED_FALSE;
                    }
                    yield new PrunedCond(this.raw, (PrunedCond) innerPruned, null, 1);
                }
                case SPEC_LITHO_ALL_OF -> {
                    ConditionSpec[] ch = this.children;
                    PrunedCond first = null;
                    ArrayList<PrunedCond> kept = null;
                    boolean changed = false;
                    for (int i = 0; i < ch.length; i++) {
                        Object p = ch[i].prune(possible);
                        if (p == PRUNED_FALSE) {
                            yield PRUNED_FALSE;
                        }
                        if (p == PRUNED_TRUE) {
                            changed = true;
                            continue;
                        }
                        PrunedCond pc = (PrunedCond) p;
                        if (first == null) {
                            first = pc;
                        } else {
                            if (kept == null) {
                                kept = new ArrayList<>(ch.length - i + 1);
                                kept.add(first);
                            }
                            kept.add(pc);
                        }
                    }
                    if (first == null) {
                        yield PRUNED_TRUE;
                    }
                    if (kept == null) {
                        yield first;
                    }
                    if (!changed || LITHO_ALL_OF_COND_CTOR == null) {
                        yield new PrunedCond(this.raw, null, null, 0);
                    }
                    yield new PrunedCond(this.raw, null, kept.toArray(PrunedCond[]::new), 2);
                }
                case SPEC_LITHO_ANY_OF -> {
                    ConditionSpec[] ch = this.children;
                    PrunedCond first = null;
                    ArrayList<PrunedCond> kept = null;
                    boolean changed = false;
                    for (int i = 0; i < ch.length; i++) {
                        Object p = ch[i].prune(possible);
                        if (p == PRUNED_TRUE) {
                            yield PRUNED_TRUE;
                        }
                        if (p == PRUNED_FALSE) {
                            changed = true;
                            continue;
                        }
                        PrunedCond pc = (PrunedCond) p;
                        if (first == null) {
                            first = pc;
                        } else {
                            if (kept == null) {
                                kept = new ArrayList<>(ch.length - i + 1);
                                kept.add(first);
                            }
                            kept.add(pc);
                        }
                    }
                    if (first == null) {
                        yield PRUNED_FALSE;
                    }
                    if (kept == null) {
                        yield first;
                    }
                    if (!changed || LITHO_ANY_OF_COND_CTOR == null) {
                        yield new PrunedCond(this.raw, null, null, 0);
                    }
                    yield new PrunedCond(this.raw, null, kept.toArray(PrunedCond[]::new), 3);
                }
                default -> new PrunedCond(this.raw, null, null, 0);
            };
        }
    }

    private static final Object PRUNED_TRUE = new Object();
    private static final Object PRUNED_FALSE = new Object();

    private static final class PrunedCond {
        final ConditionSource raw;
        final PrunedCond inner;
        final PrunedCond[] list;
        final int mode; // 0=raw 1=not 2=lithoAll 3=lithoAny

        PrunedCond(ConditionSource raw, PrunedCond inner, PrunedCond[] list, int mode) {
            this.raw = raw;
            this.inner = inner;
            this.list = list;
            this.mode = mode;
        }

        @SuppressWarnings("unchecked")
        Object instantiate(Context ctx) {
            return switch (this.mode) {
                case 1 -> {
                    if (canBuildNotCondition()) {
                        Object innerCond = this.inner.instantiate(ctx);
                        Object folded = foldNotCondition(innerCond);
                        yield folded != null ? folded : newNotCondition(innerCond);
                    }
                    yield ((Function<Object, ?>) (Object) this.raw).apply(ctx);
                }
                case 2 -> {
                    try {
                        ArrayList<Object> built = new ArrayList<>(this.list.length);
                        for (int i = 0; i < this.list.length; i++) {
                            built.add(this.list[i].instantiate(ctx));
                        }
                        yield LITHO_ALL_OF_COND_CTOR.invokeExact((List<?>) built);
                    } catch (Throwable ignored) {
                        yield ((Function<Object, ?>) (Object) this.raw).apply(ctx);
                    }
                }
                case 3 -> {
                    try {
                        ArrayList<Object> built = new ArrayList<>(this.list.length);
                        for (int i = 0; i < this.list.length; i++) {
                            built.add(this.list[i].instantiate(ctx));
                        }
                        yield LITHO_ANY_OF_COND_CTOR.invokeExact((List<?>) built);
                    } catch (Throwable ignored) {
                        yield ((Function<Object, ?>) (Object) this.raw).apply(ctx);
                    }
                }
                default -> ((Function<Object, ?>) (Object) this.raw).apply(ctx);
            };
        }
    }

    private static final class BlueprintNode {
        final ConditionSpec[] conds; // length 0..4
        final BlockState directState;
        final SurfaceRule directStateRule;
        final RuleSource fallbackRule;
        final SequenceBlueprint subSequence;

        BlueprintNode(
                ConditionSpec[] conds,
                BlockState directState,
                SurfaceRule directStateRule,
                RuleSource fallbackRule,
                SequenceBlueprint subSequence
        ) {
            this.conds = conds;
            this.directState = directState;
            this.directStateRule = directStateRule;
            this.fallbackRule = fallbackRule;
            this.subSequence = subSequence;
        }
    }

    private static final class PrunedEntry {
        final PrunedCond c1;
        final PrunedCond c2;
        final PrunedCond c3;
        final PrunedCond c4;
        final PrunedCond[] extraConds;
        final BlockState directState;
        final SurfaceRule stateRule;
        final RuleSource fallbackRule;

        PrunedEntry(
                PrunedCond c1,
                PrunedCond c2,
                PrunedCond c3,
                PrunedCond c4,
                BlockState directState,
                SurfaceRule stateRule,
                RuleSource fallbackRule
        ) {
            this(c1, c2, c3, c4, null, directState, stateRule, fallbackRule);
        }

        PrunedEntry(
                PrunedCond c1,
                PrunedCond c2,
                PrunedCond c3,
                PrunedCond c4,
                PrunedCond[] extraConds,
                BlockState directState,
                SurfaceRule stateRule,
                RuleSource fallbackRule
        ) {
            this.c1 = c1;
            this.c2 = c2;
            this.c3 = c3;
            this.c4 = c4;
            this.extraConds = extraConds;
            this.directState = directState;
            this.stateRule = stateRule;
            this.fallbackRule = fallbackRule;
        }
    }

    private static final class PrunedPlan {
        final PrunedEntry[] entries;

        PrunedPlan(PrunedEntry[] entries) {
            this.entries = entries;
        }

        SurfaceRule instantiate(Context ctx, SurfaceContextAccessor ctxAcc) {
            PrunedEntry[] es = this.entries;
            int len = es.length;
            if (len == 0) {
                return NEVER_MATCH_RULE;
            }
            if (len == 1) {
                PrunedEntry e0 = es[0];
                if (e0.c1 == null) {
                    return e0.stateRule != null ? e0.stateRule : e0.fallbackRule.apply(ctx);
                }
            }
            CompiledCond[] c1s = new CompiledCond[len];
            CompiledCond[] c2s = new CompiledCond[len];
            CompiledCond[] c3s = new CompiledCond[len];
            CompiledCond[] c4s = new CompiledCond[len];
            BlockState[] ds = new BlockState[len];
            SurfaceRule[] th = new SurfaceRule[len];
            SurfaceContextAccessor resolvedCtx = ctxAcc;
            for (int i = 0; i < len; i++) {
                PrunedEntry e = es[i];
                if (e.c1 != null) {
                    CompiledCond cc1 = CompiledCond.compile(e.c1.instantiate(ctx));
                    c1s[i] = cc1;
                    if (resolvedCtx == null && cc1 != null && cc1.ctx != null) resolvedCtx = cc1.ctx;
                }
                if (e.c2 != null) {
                    CompiledCond cc2 = CompiledCond.compile(e.c2.instantiate(ctx));
                    c2s[i] = cc2;
                    if (resolvedCtx == null && cc2 != null && cc2.ctx != null) resolvedCtx = cc2.ctx;
                }
                if (e.c3 != null) {
                    CompiledCond cc3 = CompiledCond.compile(e.c3.instantiate(ctx));
                    c3s[i] = cc3;
                    if (resolvedCtx == null && cc3 != null && cc3.ctx != null) resolvedCtx = cc3.ctx;
                }
                if (e.c4 != null) {
                    CompiledCond cc4 = CompiledCond.compile(e.c4.instantiate(ctx));
                    c4s[i] = cc4;
                    if (resolvedCtx == null && cc4 != null && cc4.ctx != null) resolvedCtx = cc4.ctx;
                }
                if (e.extraConds != null) {
                    SurfaceRule sr = e.directState != null ? e.stateRule : e.fallbackRule.apply(ctx);
                    if (sr == null) {
                        sr = NEVER_MATCH_RULE;
                    }
                    PrunedCond[] extras = e.extraConds;
                    for (int j = extras.length - 1; j >= 0; j--) {
                        sr = (SurfaceRule) newTestRule(extras[j].instantiate(ctx), sr);
                    }
                    ds[i] = null;
                    th[i] = sr;
                } else if (e.directState != null) {
                    ds[i] = e.directState;
                    th[i] = e.stateRule;
                } else {
                    SurfaceRule sr = e.fallbackRule.apply(ctx);
                    ds[i] = extractStateRule(sr);
                    th[i] = sr != null ? sr : NEVER_MATCH_RULE;
                }
            }
            return new FlatSequenceRule(c1s, c2s, c3s, c4s, ds, th, resolvedCtx);
        }
    }

    private static final class BiomeSetKey {
        Holder<Biome>[] biomes;
        int len;
        int hash;

        BiomeSetKey(Holder<Biome>[] biomes, int len, int hash) {
            this.biomes = biomes;
            this.len = len;
            this.hash = hash;
        }

        void setProbe(Holder<Biome>[] buf, int len, int hash) {
            this.biomes = buf;
            this.len = len;
            this.hash = hash;
        }

        BiomeSetKey copyImmutable() {
            Holder<Biome>[] copy = Arrays.copyOf(this.biomes, this.len);
            return new BiomeSetKey(copy, this.len, this.hash);
        }

        @Override
        public int hashCode() {
            return this.hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof BiomeSetKey other)) return false;
            if (this.hash != other.hash || this.len != other.len) return false;
            Holder<Biome>[] a = this.biomes;
            Holder<Biome>[] b = other.biomes;
            int n = this.len;
            for (int i = 0; i < n; i++) {
                Holder<Biome> x = a[i];
                boolean found = false;
                for (int j = 0; j < n; j++) {
                    if (x == b[j]) {
                        found = true;
                        break;
                    }
                }
                if (!found) return false;
            }
            return true;
        }
    }

    private static final ThreadLocal<BiomeSetKey> BIOME_PROBE_TL =
            ThreadLocal.withInitial(() -> new BiomeSetKey(null, 0, 0));

    @SuppressWarnings("unchecked")
    private static final Holder<Biome>[] EMPTY_BIOMES = (Holder<Biome>[]) new Holder<?>[0];

    public static final class SequenceBlueprint {
        final List<RuleSource> rawSources;
        final BlueprintNode[] nodes;
        final ConcurrentHashMap<Holder<Biome>, PrunedPlan> singleBiomeCache = new ConcurrentHashMap<>(32);
        final ConcurrentHashMap<BiomeSetKey, PrunedPlan> multiBiomeCache = new ConcurrentHashMap<>(64);
        private volatile PrunedPlan emptyBiomePlan;
        private volatile PrunedPlan unprunedPlan;

        SequenceBlueprint(List<RuleSource> rawSources, BlueprintNode[] nodes) {
            this.rawSources = rawSources;
            this.nodes = nodes;
        }

        PrunedPlan getOrBuildEmptyBiomePlan() {
            PrunedPlan p = this.emptyBiomePlan;
            if (p != null) {
                return p;
            }
            p = buildPlan(EMPTY_BIOMES);
            this.emptyBiomePlan = p;
            return p;
        }

        PrunedPlan getOrBuildUnprunedPlan() {
            PrunedPlan p = this.unprunedPlan;
            if (p != null) {
                return p;
            }
            p = buildPlan(null);
            this.unprunedPlan = p;
            return p;
        }

        private boolean pruneInto(Holder<Biome>[] possible, PrunedCond[] prefix, int prefixLen, ArrayList<PrunedEntry> out) {
            BlueprintNode[] ns = this.nodes;
            for (int i = 0; i < ns.length; i++) {
                BlueprintNode node = ns[i];
                PrunedCond[] kept = null;
                PrunedCond[] extraConds = null;
                int extraCount = 0;
                int keptCount = prefixLen;
                boolean dead = false;
                ConditionSpec[] cs = node.conds;
                for (int c = 0; c < cs.length; c++) {
                    Object p = cs[c].prune(possible);
                    if (p == PRUNED_FALSE) {
                        dead = true;
                        break;
                    }
                    if (p == PRUNED_TRUE) {
                        continue;
                    }
                    if (kept == null) {
                        kept = new PrunedCond[4];
                        if (prefixLen > 0) {
                            System.arraycopy(prefix, 0, kept, 0, prefixLen);
                        }
                    }
                    if (keptCount < 4) {
                        kept[keptCount++] = (PrunedCond) p;
                    } else {
                        if (extraConds == null) {
                            extraConds = new PrunedCond[Math.max(2, cs.length - c)];
                        } else if (extraCount == extraConds.length) {
                            extraConds = Arrays.copyOf(extraConds, extraConds.length << 1);
                        }
                        extraConds[extraCount++] = (PrunedCond) p;
                    }
                }
                if (dead) {
                    continue;
                }
                if (extraConds != null) {
                    PrunedCond[] trimmedExtras = (extraCount == extraConds.length)
                            ? extraConds : Arrays.copyOf(extraConds, extraCount);
                    RuleSource base = node.subSequence != null
                            ? new SequenceRuleSourceProxy(node.subSequence)
                            : node.fallbackRule;
                    out.add(new PrunedEntry(kept[0], kept[1], kept[2], kept[3], trimmedExtras,
                            node.directState, node.directStateRule, base));
                    continue;
                }
                PrunedCond[] eff = kept != null ? kept : prefix;
                if (node.subSequence != null) {
                    if (node.subSequence.pruneInto(possible, eff, keptCount, out)) {
                        return true;
                    }
                    continue;
                }
                PrunedCond c1 = keptCount > 0 ? eff[0] : null;
                PrunedCond c2 = keptCount > 1 ? eff[1] : null;
                PrunedCond c3 = keptCount > 2 ? eff[2] : null;
                PrunedCond c4 = keptCount > 3 ? eff[3] : null;
                out.add(new PrunedEntry(c1, c2, c3, c4, node.directState, node.directStateRule, node.fallbackRule));
                if (keptCount == 0 && node.directState != null) {
                    return true;
                }
            }
            return false;
        }

        PrunedPlan getOrBuildPlan(Holder<Biome>[] possible) {
            if (possible.length == 1) {
                Holder<Biome> sole = possible[0];
                PrunedPlan cached = this.singleBiomeCache.get(sole);
                if (cached != null) {
                    return cached;
                }
                PrunedPlan built = buildPlan(possible);
                if (this.singleBiomeCache.size() < 512) {
                    this.singleBiomeCache.put(sole, built);
                }
                return built;
            }
            int hash = 0;
            for (int i = 0; i < possible.length; i++) {
                hash += Integer.rotateLeft(System.identityHashCode(possible[i]), 3) ^ 0x9E3779B9;
            }
            BiomeSetKey probe = BIOME_PROBE_TL.get();
            probe.setProbe(possible, possible.length, hash);
            PrunedPlan cached = this.multiBiomeCache.get(probe);
            if (cached != null) {
                return cached;
            }
            PrunedPlan built = buildPlan(possible);
            if (this.multiBiomeCache.size() > 8192) {
                int removeTarget = this.multiBiomeCache.size() >>> 1;
                var it = this.multiBiomeCache.keySet().iterator();
                while (it.hasNext() && removeTarget-- > 0) {
                    it.next();
                    it.remove();
                }
            }
            this.multiBiomeCache.put(probe.copyImmutable(), built);
            return built;
        }

        private PrunedPlan buildPlan(Holder<Biome>[] possible) {
            ArrayList<PrunedEntry> out = new ArrayList<>(Math.max(8, this.nodes.length));
            pruneInto(possible, EMPTY_PRUNED_CONDS, 0, out);
            return new PrunedPlan(out.toArray(PrunedEntry[]::new));
        }
    }

    private static final PrunedCond[] EMPTY_PRUNED_CONDS = new PrunedCond[0];

    private static final class SequenceRuleSourceProxy implements RuleSource {
        final SequenceBlueprint bp;

        SequenceRuleSourceProxy(SequenceBlueprint bp) {
            this.bp = bp;
        }

        @Override
        public com.mojang.serialization.MapCodec<? extends RuleSource> codec() {
            throw new UnsupportedOperationException();
        }

        @Override
        public SurfaceRule apply(Context ctx) {
            return (SurfaceRule) applySequenceBlueprint(this.bp, ctx);
        }
    }

    private static final ConditionSpec[] EMPTY_COND_SPECS = new ConditionSpec[0];

    private static boolean collectBlueprintNodes(List<RuleSource> sources, ArrayList<BlueprintNode> out) {
        int n = sources.size();
        for (int i = 0; i < n; i++) {
            RuleSource src = sources.get(i);
            if (src == null) {
                continue;
            }
            if (src instanceof SequenceSourceAccess subSeq) {
                if (collectBlueprintNodes(subSeq.chunking$sequence(), out)) {
                    return true;
                }
                continue;
            }
            if (BLOCK_RULE_SRC_CLASS != null && src.getClass() == BLOCK_RULE_SRC_CLASS
                    && BLOCK_RULE_STATE_GETTER != null && BLOCK_RULE_RULE_GETTER != null) {
                try {
                    BlockState bs = (BlockState) BLOCK_RULE_STATE_GETTER.invokeExact((Object) src);
                    SurfaceRule sr = (SurfaceRule) BLOCK_RULE_RULE_GETTER.invokeExact((Object) src);
                    if (bs != null && sr != null) {
                        out.add(new BlueprintNode(EMPTY_COND_SPECS, bs, sr, src, null));
                        return true;
                    }
                } catch (Throwable ignored) {
                }
            }
            if (TEST_RULE_SRC_CLASS != null && src.getClass() == TEST_RULE_SRC_CLASS
                    && TEST_RULE_IF_TRUE_GETTER != null && TEST_RULE_THEN_RUN_GETTER != null) {
                try {
                    ConditionSpec[] conds = new ConditionSpec[4];
                    int count = 0;
                    RuleSource cur = src;
                    while (cur != null && cur.getClass() == TEST_RULE_SRC_CLASS) {
                        ConditionSource ifTrue = (ConditionSource) TEST_RULE_IF_TRUE_GETTER.invokeExact((Object) cur);
                        if (count == conds.length) {
                            conds = Arrays.copyOf(conds, conds.length << 1);
                        }
                        conds[count++] = ConditionSpec.compile(ifTrue);
                        cur = (RuleSource) TEST_RULE_THEN_RUN_GETTER.invokeExact((Object) cur);
                    }
                    ConditionSpec[] trimmed = Arrays.copyOf(conds, count);
                    if (cur instanceof SequenceSourceAccess subSeq) {
                        SequenceBlueprint subBp = compileSequenceBlueprint(subSeq.chunking$sequence());
                        out.add(new BlueprintNode(trimmed, null, null, null, subBp));
                        continue;
                    }
                    if (BLOCK_RULE_SRC_CLASS != null && cur != null && cur.getClass() == BLOCK_RULE_SRC_CLASS
                            && BLOCK_RULE_STATE_GETTER != null && BLOCK_RULE_RULE_GETTER != null) {
                        BlockState bs = (BlockState) BLOCK_RULE_STATE_GETTER.invokeExact((Object) cur);
                        SurfaceRule sr = (SurfaceRule) BLOCK_RULE_RULE_GETTER.invokeExact((Object) cur);
                        if (bs != null && sr != null) {
                            out.add(new BlueprintNode(trimmed, bs, sr, cur, null));
                            continue;
                        }
                    }
                    out.add(new BlueprintNode(trimmed, null, null, cur, null));
                    continue;
                } catch (Throwable ignored) {
                }
            }
            out.add(new BlueprintNode(EMPTY_COND_SPECS, null, null, src, null));
        }
        return false;
    }

    public static SequenceBlueprint compileSequenceBlueprint(List<RuleSource> sources) {
        if (sources == null || sources.isEmpty()) {
            return new SequenceBlueprint(List.of(), new BlueprintNode[0]);
        }
        ArrayList<BlueprintNode> nodes = new ArrayList<>(sources.size());
        collectBlueprintNodes(sources, nodes);
        return new SequenceBlueprint(sources, nodes.toArray(BlueprintNode[]::new));
    }

    private static final java.util.concurrent.atomic.AtomicInteger SESSION_GEN =
            new java.util.concurrent.atomic.AtomicInteger();

    public static void clearSessionCaches() {
        SESSION_GEN.incrementAndGet();
        TOP_MATERIAL_CACHE_TL.remove();
    }

    private static final class TopMaterialCache {
        int gen;
        WeakReference<ChunkAccess> chunkRef;
        WeakReference<SurfaceSystem> systemRef;
        WeakReference<RuleSource> ruleSourceRef;
        WeakReference<NoiseChunk> noiseChunkRef;
        WeakReference<WorldGenerationContext> genCtxRef;
        @SuppressWarnings("unchecked")
        final Holder<Biome>[] biomes = (Holder<Biome>[]) new Holder<?>[4];
        final Context[] ctxs = new Context[4];
        final SurfaceRule[] rules = new SurfaceRule[4];
        int count;
        int nextEvict;

        void resetFor(
                int curGen,
                ChunkAccess chunk,
                SurfaceSystem system,
                RuleSource ruleSource,
                NoiseChunk noiseChunk,
                WorldGenerationContext genCtx
        ) {
            this.gen = curGen;
            this.chunkRef = new WeakReference<>(chunk);
            this.systemRef = new WeakReference<>(system);
            this.ruleSourceRef = new WeakReference<>(ruleSource);
            this.noiseChunkRef = new WeakReference<>(noiseChunk);
            this.genCtxRef = new WeakReference<>(genCtx);
            for (int i = 0; i < this.count; i++) {
                this.biomes[i] = null;
                this.ctxs[i] = null;
                this.rules[i] = null;
            }
            this.count = 0;
            this.nextEvict = 0;
        }
    }

    private static final ThreadLocal<TopMaterialCache> TOP_MATERIAL_CACHE_TL =
            ThreadLocal.withInitial(TopMaterialCache::new);

    public static void clearTopMaterialCache() {
        TopMaterialCache cache = TOP_MATERIAL_CACHE_TL.get();
        cache.chunkRef = null;
        cache.systemRef = null;
        cache.ruleSourceRef = null;
        cache.noiseChunkRef = null;
        cache.genCtxRef = null;
        for (int i = 0; i < cache.count; i++) {
            cache.biomes[i] = null;
            cache.ctxs[i] = null;
            cache.rules[i] = null;
        }
        cache.count = 0;
        cache.nextEvict = 0;
    }

    // caches single-biome Context + pruned rule per chunk
    public static Optional<BlockState> topMaterialFast(
            SurfaceSystem system,
            RuleSource ruleSource,
            CarvingContext carvingCtx,
            Function<BlockPos, Holder<Biome>> biomeGetter,
            ChunkAccess chunk,
            NoiseChunk noiseChunk,
            BlockPos pos,
            boolean hasFluid
    ) {
        if (CTX_CTOR == null) {
            return null;
        }
        Holder<Biome> singleBiome = biomeGetter.apply(pos);
        if (singleBiome == null) {
            return null;
        }
        int curGen = SESSION_GEN.get();
        TopMaterialCache cache = TOP_MATERIAL_CACHE_TL.get();
        ChunkAccess cachedChunk = cache.chunkRef != null ? cache.chunkRef.get() : null;
        if (cache.gen != curGen
                || cachedChunk != chunk
                || (cache.systemRef == null || cache.systemRef.get() != system)
                || (cache.ruleSourceRef == null || cache.ruleSourceRef.get() != ruleSource)
                || (cache.noiseChunkRef == null || cache.noiseChunkRef.get() != noiseChunk)
                || (cache.genCtxRef == null || cache.genCtxRef.get() != carvingCtx)) {
            cache.resetFor(curGen, chunk, system, ruleSource, noiseChunk, carvingCtx);
        }
        Context ctx = null;
        SurfaceRule rule = null;
        for (int i = 0; i < cache.count; i++) {
            if (cache.biomes[i] == singleBiome) {
                ctx = cache.ctxs[i];
                rule = cache.rules[i];
                if (ctx == null || rule == null) {
                    ctx = null;
                    rule = null;
                }
                break;
            }
        }
        if (ctx == null) {
            final Holder<Biome> captured = singleBiome;
            Function<BlockPos, Holder<Biome>> constBiomeFn = p -> captured;
            try {
                ctx = (Context) CTX_CTOR.invokeExact(
                        system,
                        carvingCtx.randomState(),
                        chunk,
                        noiseChunk,
                        constBiomeFn,
                        (WorldGenerationContext) carvingCtx,
                        Set.of(captured)
                );
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Throwable t) {
                return null;
            }
            rule = ruleSource.apply(ctx);
            int slot;
            if (cache.count < 4) {
                slot = cache.count++;
            } else {
                slot = cache.nextEvict;
                cache.nextEvict = (slot + 1) & 3;
            }
            cache.biomes[slot] = singleBiome;
            cache.ctxs[slot] = ctx;
            cache.rules[slot] = rule;
        }
        SurfaceContextAccessor ctxAcc = (SurfaceContextAccessor) (Object) ctx;
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        ctxAcc.chunking$updateXZ(x, z);
        ctxAcc.chunking$updateY(1, 1, hasFluid ? y + 1 : Integer.MIN_VALUE, y);
        return Optional.ofNullable(rule.tryApply(x, y, z));
    }

    public static Object applySequenceBlueprint(SequenceBlueprint bp, Object ctxObj) {
        if (!(ctxObj instanceof Context ctx)) {
            return buildFlattenedSequence(bp.rawSources, ctxObj);
        }
        if (!(ctxObj instanceof SurfaceContextAccessor ctxAcc)) {
            return bp.getOrBuildUnprunedPlan().instantiate(ctx, null);
        }
        Set<Holder<Biome>> possible = ctxAcc.chunking$getPossibleBiomes();
        if (possible == null) {
            return bp.getOrBuildUnprunedPlan().instantiate(ctx, ctxAcc);
        }
        if (possible.isEmpty()) {
            return bp.getOrBuildEmptyBiomePlan().instantiate(ctx, ctxAcc);
        }
        Holder<Biome>[] arr = possibleBiomesArray(possible);
        PrunedPlan plan = bp.getOrBuildPlan(arr);
        return plan.instantiate(ctx, ctxAcc);
    }

    public static Object compileRuleList(List<?> rules) {
        if (rules == null || rules.isEmpty()) {
            return NEVER_MATCH_RULE;
        }
        int n = rules.size();
        ArrayList<SurfaceRule> flat = new ArrayList<>(n);
        outer:
        for (int i = 0; i < n; i++) {
            SurfaceRule child = (SurfaceRule) rules.get(i);
            if (child == null || child == NEVER_MATCH_RULE) {
                continue;
            }
            if (child instanceof FlatSequenceRule fseq) {
                for (SurfaceRule sr : fseq.materializeRules()) {
                    if (sr == null || sr == NEVER_MATCH_RULE) continue;
                    flat.add(sr);
                    if (extractStateRule(sr) != null) break outer;
                }
            } else if (child instanceof LargeFlatSequenceRule lfseq) {
                for (SurfaceRule sr : lfseq.materializeRules()) {
                    if (sr == null || sr == NEVER_MATCH_RULE) continue;
                    flat.add(sr);
                    if (extractStateRule(sr) != null) break outer;
                }
            } else if (child instanceof SequenceRuleAccess seqAcc) {
                for (Object o : seqAcc.chunking$flatRules()) {
                    SurfaceRule sr = (SurfaceRule) o;
                    if (sr == null || sr == NEVER_MATCH_RULE) continue;
                    flat.add(sr);
                    if (extractStateRule(sr) != null) break outer;
                }
            } else {
                flat.add(child);
                if (extractStateRule(child) != null) break;
            }
        }
        int sz = flat.size();
        if (sz == 0) {
            return NEVER_MATCH_RULE;
        }
        if (sz == 1) {
            return flat.get(0);
        }
        SurfaceRule[] arr = flat.toArray(new SurfaceRule[sz]);
        return new FlatSequenceRule(arr, null);
    }

    public static BlockState evalSequence(Object[] arrObj, int x, int y, int z) {
        SurfaceRule[] arr = (SurfaceRule[]) arrObj;
        for (int i = 0, len = arr.length; i < len; i++) {
            BlockState state = arr[i].tryApply(x, y, z);
            if (state != null) {
                return state;
            }
        }
        return null;
    }

    public static BlockState evalListFallback(List<?> rules, int x, int y, int z) {
        for (int i = 0, n = rules.size(); i < n; i++) {
            BlockState state = ((SurfaceRule) rules.get(i)).tryApply(x, y, z);
            if (state != null) {
                return state;
            }
        }
        return null;
    }

    public static boolean evalVerticalGradient(
            Object conditionSelf,
            int trueAtAndBelow,
            int falseAtAndAbove,
            PositionalRandomFactory randomFactory,
            boolean fastRandom
    ) {
        SurfaceContextAccessor acc;
        if (conditionSelf instanceof LazyFastAccess lfa && lfa.chunking$getLazyContext() != null) {
            acc = lfa.chunking$getLazyContext();
        } else {
            try {
                Object ctxObj = LAZY_CONTEXT_GETTER.invokeExact(conditionSelf);
                acc = (SurfaceContextAccessor) ctxObj;
            } catch (Throwable t) {
                throw new IllegalStateException("Failed to read SurfaceRules.LazyCondition.context", t);
            }
        }
        int y = acc.chunking$getBlockY();
        if (y <= trueAtAndBelow) {
            return true;
        }
        if (y >= falseAtAndAbove) {
            return false;
        }
        return evalVerticalGradientBand(acc, y, trueAtAndBelow, falseAtAndAbove, randomFactory, fastRandom);
    }

    private static boolean evalVerticalGradientBandFast(
            SurfaceContextAccessor acc,
            int y,
            int trueAtAndBelow,
            int falseAtAndAbove,
            PositionalRandomFactory randomFactory,
            int rngKind,
            long seedLo,
            long seedHi
    ) {
        int x = acc.chunking$getBlockX();
        int z = acc.chunking$getBlockZ();
        double chance = 1.0D - (double) (y - trueAtAndBelow) / (double) (falseAtAndAbove - trueAtAndBelow);
        if (rngKind == 1) {
            long lo = Mth.getSeed(x, y, z) ^ seedLo;
            long hi = seedHi;
            if ((lo | hi) == 0L) {
                lo = -7046029254386353131L;
                hi = 7640891576956012809L;
            }
            long bits = Long.rotateLeft(lo + hi, 17) + lo;
            float f = (float) (bits >>> 40) * 5.9604645E-8F;
            return (double) f < chance;
        }
        if (rngKind == 2) {
            long s = ((Mth.getSeed(x, y, z) ^ seedLo) ^ 25214903917L) & 281474976710655L;
            s = (s * 25214903917L + 11L) & 281474976710655L;
            float f = (float) ((int) (s >>> 24)) * 5.9604645E-8F;
            return (double) f < chance;
        }
        return (double) randomFactory.at(x, y, z).nextFloat() < chance;
    }

    private static boolean evalVerticalGradientBand(
            SurfaceContextAccessor acc,
            int y,
            int trueAtAndBelow,
            int falseAtAndAbove,
            PositionalRandomFactory randomFactory,
            boolean fastRandom
    ) {
        int x = acc.chunking$getBlockX();
        int z = acc.chunking$getBlockZ();
        double chance = 1.0D - (double) (y - trueAtAndBelow) / (double) (falseAtAndAbove - trueAtAndBelow);
        if (fastRandom && randomFactory instanceof XoroshiroPositionalAccessor xoro) {
            long lo = Mth.getSeed(x, y, z) ^ xoro.chunking$getSeedLo();
            long hi = xoro.chunking$getSeedHi();
            if ((lo | hi) == 0L) {
                lo = -7046029254386353131L;
                hi = 7640891576956012809L;
            }
            long bits = Long.rotateLeft(lo + hi, 17) + lo;
            float f = (float) (bits >>> 40) * 5.9604645E-8F;
            return (double) f < chance;
        }
        if (fastRandom && randomFactory instanceof LegacyPositionalAccessor legacy) {
            long s = ((Mth.getSeed(x, y, z) ^ legacy.chunking$getSeed()) ^ 25214903917L) & 281474976710655L;
            s = (s * 25214903917L + 11L) & 281474976710655L;
            float f = (float) ((int) (s >>> 24)) * 5.9604645E-8F;
            return (double) f < chance;
        }
        return (double) randomFactory.at(x, y, z).nextFloat() < chance;
    }

    // callbacks for rare biome extensions
    public interface SurfaceExtensions {
        void erodedBadlands(BlockColumn column, int x, int z, int height, LevelHeightAccessor level);

        default int chunking$getSurfaceDepth(int x, int z) {
            throw new UnsupportedOperationException("chunking$getSurfaceDepth");
        }

        void frozenOcean(
                int minSurfaceLevel,
                Biome biome,
                BlockColumn column,
                BlockPos.MutableBlockPos pos,
                int x,
                int z,
                int height
        );
    }

    private static final FluidState EMPTY_FLUID_STATE = Fluids.EMPTY.defaultFluidState();
    private static final BlockState AIR_STATE = Blocks.AIR.defaultBlockState();
    private static final BlockState WATER_STATE = Blocks.WATER.defaultBlockState();
    private static final BlockState CAVE_AIR_STATE = Blocks.CAVE_AIR.defaultBlockState();
    private static final BlockState LAVA_STATE = Blocks.LAVA.defaultBlockState();
    private static final BlockState STONE_STATE = Blocks.STONE.defaultBlockState();
    private static final BlockState DEEPSLATE_STATE = Blocks.DEEPSLATE.defaultBlockState();
    private static final BlockState NETHERRACK_STATE = Blocks.NETHERRACK.defaultBlockState();
    private static final BlockState END_STONE_STATE = Blocks.END_STONE.defaultBlockState();
    private static final BlockState DIRT_STATE = Blocks.DIRT.defaultBlockState();
    private static final BlockState GRASS_BLOCK_STATE = Blocks.GRASS_BLOCK.defaultBlockState();
    private static final BlockState BEDROCK_STATE = Blocks.BEDROCK.defaultBlockState();
    private static final BlockState SAND_STATE = Blocks.SAND.defaultBlockState();
    private static final BlockState GRAVEL_STATE = Blocks.GRAVEL.defaultBlockState();
    private static final BlockState TERRACOTTA_STATE = Blocks.TERRACOTTA.defaultBlockState();
    private static final BlockState CLAY_STATE = Blocks.CLAY.defaultBlockState();
    private static final BlockState SNOW_BLOCK_STATE = Blocks.SNOW_BLOCK.defaultBlockState();

    private static final ThreadLocal<BlockState[]> COLUMN_BUFFER = new ThreadLocal<>();
    private static final ThreadLocal<int[]> MIN_SURF_Y_TL = ThreadLocal.withInitial(() -> new int[256]);

    private static final MethodHandle CTX_CTOR;

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            Class<?> ctxClass = SurfaceRules.Context.class;
            Constructor<?> c = ctxClass.getDeclaredConstructor(
                    SurfaceSystem.class,
                    RandomState.class,
                    ChunkAccess.class,
                    NoiseChunk.class,
                    Function.class,
                    WorldGenerationContext.class,
                    Set.class
            );
            c.setAccessible(true);
            CTX_CTOR = lookup.unreflectConstructor(c).asType(MethodType.methodType(
                    SurfaceRules.Context.class,
                    SurfaceSystem.class,
                    RandomState.class,
                    ChunkAccess.class,
                    NoiseChunk.class,
                    Function.class,
                    WorldGenerationContext.class,
                    Set.class
            ));
        } catch (Throwable t) {
            throw new ExceptionInInitializerError(t);
        }
    }

    private static final class FastBiomeLookup implements Function<BlockPos, Holder<Biome>> {
        private final Holder<Biome> soleBiome;
        private final BiomeManager biomeManager;
        private final PalettedContainerRO<Holder<Biome>>[] biomeContainers;
        private final Holder<Biome>[] uniformBiomes;
        private final int minSecY;
        private final int baseX;
        private final int baseZ;

        private int lastQx = Integer.MIN_VALUE;
        private int lastQy = Integer.MIN_VALUE;
        private int lastQz = Integer.MIN_VALUE;
        private Holder<Biome> lastQuartUniform;
        private boolean lastQuartChecked;

        private int lastX = Integer.MIN_VALUE;
        private int lastY = Integer.MIN_VALUE;
        private int lastZ = Integer.MIN_VALUE;
        private Holder<Biome> lastBiome;
        // 16-slot border cache for BiomeManager.getBiome
        private final long[] blockCacheKeys = new long[16];
        @SuppressWarnings("unchecked")
        private final Holder<Biome>[] blockCacheVals = (Holder<Biome>[]) new Holder<?>[16];

        @SuppressWarnings("unchecked")
        FastBiomeLookup(
                BiomeManager biomeManager,
                Set<Holder<Biome>> possibleBiomes,
                LevelChunkSection[] sections,
                int minSecY,
                int baseX,
                int baseZ
        ) {
            Holder<Biome> sole = null;
            if (possibleBiomes != null && possibleBiomes.size() == 1) {
                sole = possibleBiomes.iterator().next();
            }
            this.soleBiome = sole;
            this.biomeManager = biomeManager;
            this.minSecY = minSecY;
            this.baseX = baseX;
            this.baseZ = baseZ;
            if (sole != null) {
                this.biomeContainers = null;
                this.uniformBiomes = null;
            } else {
                int len = sections.length;
                PalettedContainerRO<Holder<Biome>>[] containers = new PalettedContainerRO[len];
                Holder<Biome>[] uniforms = new Holder[len];
                for (int i = 0; i < len; i++) {
                    PalettedContainerRO<Holder<Biome>> bCont = sections[i].getBiomes();
                    containers[i] = bCont;
                    if ((Object) bCont instanceof PalettedContainerAccess<?> acc) {
                        uniforms[i] = ((PalettedContainerAccess<Holder<Biome>>) acc).chunking$getSingleUniformValue();
                    }
                }
                this.biomeContainers = containers;
                this.uniformBiomes = uniforms;
            }
        }

        @Override
        public Holder<Biome> apply(BlockPos pos) {
            if (this.soleBiome != null) {
                return this.soleBiome;
            }
            int bx = pos.getX();
            int by = pos.getY();
            int bz = pos.getZ();
            if (this.lastBiome != null && bx == this.lastX && by == this.lastY && bz == this.lastZ) {
                return this.lastBiome;
            }
            int lx = bx - this.baseX;
            int lz = bz - this.baseZ;
            if (lx >= 2 && lx <= 13 && lz >= 2 && lz <= 13) {
                int qx = (bx - 2) >> 2;
                int qy = (by - 2) >> 2;
                int qz = (bz - 2) >> 2;
                boolean sameQuart = qx == this.lastQx && qy == this.lastQy && qz == this.lastQz;
                if (sameQuart && this.lastQuartUniform != null) {
                    return this.lastQuartUniform;
                }
                if (!(sameQuart && this.lastQuartChecked)) {
                    int secIdx = (qy >> 2) - this.minSecY;
                    if (secIdx >= 0 && secIdx < this.biomeContainers.length) {
                        int lqy = qy & 3;
                        Holder<Biome> single = this.uniformBiomes[secIdx];
                        if (single != null
                                && (lqy < 3
                                    || (secIdx + 1 < this.uniformBiomes.length
                                        && this.uniformBiomes[secIdx + 1] == single))) {
                            this.lastQx = qx;
                            this.lastQy = qy;
                            this.lastQz = qz;
                            this.lastQuartUniform = single;
                            this.lastQuartChecked = true;
                            return single;
                        }
                        if (lqy < 3 || secIdx + 1 < this.biomeContainers.length) {
                            int lqx = (lx - 2) >> 2;
                            int lqz = (lz - 2) >> 2;
                            PalettedContainerRO<Holder<Biome>> c0 = this.biomeContainers[secIdx];
                            PalettedContainerRO<Holder<Biome>> c1 = (lqy < 3) ? c0 : this.biomeContainers[secIdx + 1];
                            int lqy1 = (lqy < 3) ? (lqy + 1) : 0;
                            Holder<Biome> b0 = c0.get(lqx, lqy, lqz);
                            if (b0 == c0.get(lqx + 1, lqy, lqz)
                                    && b0 == c0.get(lqx, lqy, lqz + 1)
                                    && b0 == c0.get(lqx + 1, lqy, lqz + 1)
                                    && b0 == c1.get(lqx, lqy1, lqz)
                                    && b0 == c1.get(lqx + 1, lqy1, lqz)
                                    && b0 == c1.get(lqx, lqy1, lqz + 1)
                                    && b0 == c1.get(lqx + 1, lqy1, lqz + 1)) {
                                this.lastQx = qx;
                                this.lastQy = qy;
                                this.lastQz = qz;
                                this.lastQuartUniform = b0;
                                this.lastQuartChecked = true;
                                return b0;
                            }
                            this.lastQx = qx;
                            this.lastQy = qy;
                            this.lastQz = qz;
                            this.lastQuartUniform = null;
                            this.lastQuartChecked = true;
                        }
                    }
                }
            }
            long bKey = ((long) (bx & 0x3FFFFFF) << 38) | ((long) (bz & 0x3FFFFFF) << 12) | (by & 0xFFFL);
            int slot = (bx * 73 + bz * 13 + by) & 15;
            Holder<Biome> cached = this.blockCacheVals[slot];
            if (cached != null && this.blockCacheKeys[slot] == bKey) {
                this.lastX = bx;
                this.lastY = by;
                this.lastZ = bz;
                this.lastBiome = cached;
                return cached;
            }
            Holder<Biome> b = this.biomeManager.getBiome(pos);
            this.blockCacheKeys[slot] = bKey;
            this.blockCacheVals[slot] = b;
            this.lastX = bx;
            this.lastY = by;
            this.lastZ = bz;
            this.lastBiome = b;
            return b;
        }
    }

    private static Function<BlockPos, Holder<Biome>> wrapFastBiomeLookup(
            BiomeManager biomeManager,
            Set<Holder<Biome>> possibleBiomes,
            LevelChunkSection[] sections,
            int minSecY,
            int baseX,
            int baseZ
    ) {
        return new FastBiomeLookup(biomeManager, possibleBiomes, sections, minSecY, baseX, baseZ);
    }

    // section-cached buildSurface for ProtoChunks
    public static void buildSurfaceFast(
            SurfaceSystem system,
            BlockState defBlock,
            BlockState stoneDefaultBlock,
            RandomState randomState,
            BiomeManager biomeManager,
            boolean useLegacyRandom,
            WorldGenerationContext generationContext,
            ProtoChunk pc,
            NoiseChunk noiseChunk,
            SurfaceRules.RuleSource ruleSource,
            Set<Holder<Biome>> possibleBiomes,
            SurfaceExtensions extensions
    ) {
        BlockPos.MutableBlockPos colPos = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos biomePos = new BlockPos.MutableBlockPos();
        int baseX = pc.getPos().getMinBlockX();
        int baseZ = pc.getPos().getMinBlockZ();
        int minY = pc.getMinY();
        int height = pc.getHeight();
        int maxY = minY + height - 1;
        int minSecY = minY >> 4;
        LevelChunkSection[] sections = pc.getSections();
        boolean defIsFastSolid = stoneDefaultBlock != null
                && defBlock == stoneDefaultBlock
                && defBlock.blocksMotion()
                && !(defBlock.getBlock() instanceof LeavesBlock);
        boolean allowDirectWrite = pc.getPersistedStatus().isBefore(ChunkStatus.INITIALIZE_LIGHT);

        BlockState[] colBuf = COLUMN_BUFFER.get();
        if (colBuf == null || colBuf.length < height) {
            colBuf = new BlockState[Math.max(height, 384)];
            COLUMN_BUFFER.set(colBuf);
        }

        boolean hasErodedBadlands = false;
        boolean hasFrozenOcean = false;
        if (possibleBiomes == null || possibleBiomes.isEmpty()) {
            hasErodedBadlands = true;
            hasFrozenOcean = true;
        } else {
            for (Holder<Biome> b : possibleBiomes) {
                if (!hasErodedBadlands && b.is(Biomes.ERODED_BADLANDS)) {
                    hasErodedBadlands = true;
                }
                if (!hasFrozenOcean && (b.is(Biomes.FROZEN_OCEAN) || b.is(Biomes.DEEP_FROZEN_OCEAN))) {
                    hasFrozenOcean = true;
                }
                if (hasErodedBadlands && hasFrozenOcean) {
                    break;
                }
            }
        }
        boolean needTopBiome = hasErodedBadlands || hasFrozenOcean;

        BlockColumn fastCol = needTopBiome ? new BlockColumn() {
            @Override
            public BlockState getBlock(int y) {
                return pc.getBlockState(colPos.setY(y));
            }

            @Override
            public void setBlock(int y, BlockState state) {
                if (y >= minY && y <= maxY) {
                    pc.setBlockState(colPos.setY(y), state, 0);
                }
            }
        } : null;

        Function<BlockPos, Holder<Biome>> fastBiomeFn = wrapFastBiomeLookup(
                biomeManager, possibleBiomes, sections, minSecY, baseX, baseZ);

        SurfaceRules.Context context;
        try {
            context = (SurfaceRules.Context) CTX_CTOR.invokeExact(
                    system,
                    randomState,
                    (ChunkAccess) pc,
                    noiseChunk,
                    fastBiomeFn,
                    generationContext,
                    possibleBiomes
            );
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException("Failed to create SurfaceRules.Context", t);
        }
        SurfaceRules.SurfaceRule rawRule = ruleSource.apply(context);
        SurfaceContextAccessor ctxAcc = (SurfaceContextAccessor) (Object) context;
        SurfaceRules.SurfaceRule rule = unwrapNamespacedRule(rawRule, ctxAcc, possibleBiomes);

        FlatSequenceRule flatBelowFast;
        if (rule instanceof FlatSequenceRule fsr && fsr.belowPrelimPureVertGrad) {
            flatBelowFast = fsr;
        } else if (rule instanceof FallbackPairRule fpr) {
            flatBelowFast = fpr.belowPrelimFast;
        } else if (rule instanceof FastNamespacedRule fnr) {
            flatBelowFast = fnr.belowPrelimFast;
        } else {
            flatBelowFast = null;
        }
        boolean fastDirectUniformFill = flatBelowFast != null
                && flatBelowFast.hasUniformFill
                && allowDirectWrite
                && defIsFastSolid
                && canDirectSectionWrite(flatBelowFast.uniformFillState);

        int[] preMinSurfYs = null;
        long bulkReplacedMask = 0L;
        long bulkUniformMask = 0L;
        boolean[] bulkReplacedArr = null;
        boolean[] bulkUniformArr = null;
        BlockState bulkFillState = null;

        if (fastDirectUniformFill
                && flatBelowFast.uniformFillState != null
                && flatBelowFast.uniformFillState != defBlock
                && !flatBelowFast.uniformFillState.isAir()
                && !flatBelowFast.uniformFillState.isRandomlyTicking()
                && flatBelowFast.uniformFillState.getFluidState().isEmpty()) {
            bulkFillState = flatBelowFast.uniformFillState;
            int uMinBulk = Math.max(minY, flatBelowFast.uniformFillMinY);
            int uMaxBulk = Math.min(maxY, Math.min(flatBelowFast.uniformFillMaxY, flatBelowFast.belowPrelimMaxY - 1));
            if (uMaxBulk >= uMinBulk + 15) {
                int[] minSurfBuf = MIN_SURF_Y_TL.get();
                int chunkMinSurfY = Integer.MAX_VALUE;
                double p00 = noiseChunk.preliminarySurfaceLevel(baseX, baseZ);
                double p10 = noiseChunk.preliminarySurfaceLevel(baseX + 16, baseZ);
                double p01 = noiseChunk.preliminarySurfaceLevel(baseX, baseZ + 16);
                double p11 = noiseChunk.preliminarySurfaceLevel(baseX + 16, baseZ + 16);
                for (int lz = 0; lz < 16; lz++) {
                    int wz = baseZ + lz;
                    int zOff = lz << 4;
                    double dz = (lz) / 16.0F;
                    for (int lx = 0; lx < 16; lx++) {
                        int wx = baseX + lx;
                        int prelim = Mth.floor(Mth.lerp2((lx) / 16.0F, dz, p00, p10, p01, p11));
                        int ms = prelim + extensions.chunking$getSurfaceDepth(wx, wz) - 8;
                        minSurfBuf[zOff | lx] = ms;
                        if (ms < chunkMinSurfY) {
                            chunkMinSurfY = ms;
                        }
                    }
                }
                preMinSurfYs = minSurfBuf;
                int maxBulkSecIdx = sections.length;
                if (maxBulkSecIdx > 64) {
                    bulkReplacedArr = new boolean[maxBulkSecIdx];
                    bulkUniformArr = new boolean[maxBulkSecIdx];
                }
                for (int sIdx = 0; sIdx < maxBulkSecIdx; sIdx++) {
                    int secMinY = (minSecY + sIdx) << 4;
                    int secMaxY = secMinY + 15;
                    if (secMinY < uMinBulk || secMaxY > uMaxBulk || secMaxY >= chunkMinSurfY) {
                        continue;
                    }
                    LevelChunkSection sec = sections[sIdx];
                    if (sec == null || sec.hasOnlyAir()) {
                        continue;
                    }
                    LevelChunkSectionAccess secAcc = (LevelChunkSectionAccess) sec;
                    @SuppressWarnings("unchecked")
                    PalettedContainerAccess<BlockState> pca = (PalettedContainerAccess<BlockState>) (Object) sec.getStates();
                    BlockState uniform = pca.chunking$getSingleUniformValue();
                    if (uniform == defBlock) {
                        if (secAcc.chunking$tryFillUniformSolid(bulkFillState)) {
                            if (bulkReplacedArr != null) {
                                bulkReplacedArr[sIdx] = true;
                                bulkUniformArr[sIdx] = true;
                            } else {
                                long bit = 1L << sIdx;
                                bulkReplacedMask |= bit;
                                bulkUniformMask |= bit;
                            }
                        }
                        continue;
                    }
                    if (uniform != null) {
                        continue;
                    }
                    PalettedDataAccess<BlockState> dataAcc = pca.chunking$dataAccess();
                    if (dataAcc == null || dataAcc.chunking$isCowShared()) {
                        continue;
                    }
                    Palette<BlockState> pal = dataAcc.chunking$palette();
                    if (secAcc.chunking$nonEmptyBlockCount() == 4096 && secAcc.chunking$fluidCount() == 0) {
                        int ps = pal.getSize();
                        if ((ps == 1 && pal.valueFor(0) == defBlock)
                                || (ps == 2 && ((pal.valueFor(0) == AIR_STATE && pal.valueFor(1) == defBlock)
                                || (pal.valueFor(0) == defBlock && pal.valueFor(1) == AIR_STATE)))) {
                            if (secAcc.chunking$tryFillUniformSolid(bulkFillState)) {
                                if (bulkReplacedArr != null) {
                                    bulkReplacedArr[sIdx] = true;
                                    bulkUniformArr[sIdx] = true;
                                } else {
                                    long bit = 1L << sIdx;
                                    bulkReplacedMask |= bit;
                                    bulkUniformMask |= bit;
                                }
                                continue;
                            }
                        }
                    }
                    BitStorage bsStorage = dataAcc.chunking$storage();
                    if (bsStorage instanceof SimpleBitStorage sbs
                            && sbs.getBits() == 4
                            && com.chunking.engine.base.compat.ModCompat.isDenseLocalPalette(pal)) {
                        long[] raw = sbs.getRaw();
                        if (raw != null && raw.length == 256) {
                            int ps = pal.getSize();
                            int defId = -1;
                            int fillId = -1;
                            for (int pi = 0; pi < ps; pi++) {
                                BlockState v = pal.valueFor(pi);
                                if (v == defBlock) {
                                    defId = pi;
                                } else if (v == bulkFillState) {
                                    fillId = pi;
                                }
                            }
                            if (defId < 0) {
                                if (bulkReplacedArr != null) {
                                    bulkReplacedArr[sIdx] = true;
                                } else {
                                    bulkReplacedMask |= (1L << sIdx);
                                }
                                continue;
                            }
                            if (fillId < 0 && ps < 16) {
                                @SuppressWarnings("unchecked")
                                int assigned = pal.idFor(bulkFillState, (net.minecraft.world.level.chunk.PaletteResize<BlockState>) (Object) sec.getStates());
                                if (assigned >= 0 && assigned < 16) {
                                    fillId = assigned;
                                }
                            }
                            if (fillId >= 0 && fillId < 16) {
                                long defPat = (long) defId * 0x1111111111111111L;
                                long fillLong = (long) fillId;
                                for (int wi = 0; wi < 256; wi++) {
                                    long w = raw[wi];
                                    long x = w ^ defPat;
                                    long nz = (x | ((x & 0x7777777777777777L) + 0x7777777777777777L)) & 0x8888888888888888L;
                                    long match = ~nz & 0x8888888888888888L;
                                    if (match != 0L) {
                                        long out = w;
                                        do {
                                            int shift = Long.numberOfTrailingZeros(match) - 3;
                                            out = (out & ~(0xFL << shift)) | (fillLong << shift);
                                            match &= match - 1L;
                                        } while (match != 0L);
                                        raw[wi] = out;
                                    }
                                }
                                if (bulkReplacedArr != null) {
                                    bulkReplacedArr[sIdx] = true;
                                } else {
                                    bulkReplacedMask |= (1L << sIdx);
                                }
                            }
                        }
                    }
                }
            }
        }

        for (int lz = 0; lz < 16; lz++) {
            int wz = baseZ + lz;
            colPos.setZ(wz);
            int zOff = lz << 4;
            for (int lx = 0; lx < 16; lx++) {
                int wx = baseX + lx;
                colPos.setX(wx);

                int initTopY = pc.getHeight(Heightmap.Types.WORLD_SURFACE_WG, lx, lz) + 1;
                Holder<Biome> topBiome = needTopBiome
                        ? fastBiomeFn.apply(biomePos.set(wx, useLegacyRandom ? 0 : initTopY, wz))
                        : null;
                int topY = initTopY;
                if (hasErodedBadlands && topBiome != null && topBiome.is(Biomes.ERODED_BADLANDS)) {
                    extensions.erodedBadlands(fastCol, wx, wz, initTopY, pc);
                    topY = pc.getHeight(Heightmap.Types.WORLD_SURFACE_WG, lx, lz) + 1;
                }

                ctxAcc.chunking$updateXZ(wx, wz);
                int minSurfY = flatBelowFast != null
                        ? (preMinSurfYs != null ? preMinSurfYs[zOff | lx] : ctxAcc.chunking$getMinSurfaceLevel())
                        : Integer.MIN_VALUE;

                int fillTopY = Math.min(topY, maxY);
                if (fillTopY >= minY) {
                    int maxSecIdx = (fillTopY >> 4) - minSecY;
                    int colXZ = zOff | lx;
                    for (int sIdx = 0; sIdx <= maxSecIdx; sIdx++) {
                        LevelChunkSection sec = sections[sIdx];
                        int secBaseIdx = sIdx << 4;
                        int maxLy = (sIdx == maxSecIdx) ? (fillTopY & 15) : 15;
                        boolean isBulkUniform = bulkUniformArr != null
                                ? bulkUniformArr[sIdx]
                                : (sIdx < 64 && (bulkUniformMask & (1L << sIdx)) != 0L);
                        if (isBulkUniform) {
                            for (int ly = 0; ly <= maxLy; ly++) {
                                colBuf[secBaseIdx + ly] = bulkFillState;
                            }
                            continue;
                        }
                        if (sec.hasOnlyAir()) {
                            for (int ly = 0; ly <= maxLy; ly++) {
                                colBuf[secBaseIdx + ly] = AIR_STATE;
                            }
                            continue;
                        }
                        PalettedContainer<BlockState> states = sec.getStates();
                        @SuppressWarnings("unchecked")
                        PalettedContainerAccess<BlockState> pca = (PalettedContainerAccess<BlockState>) (Object) states;
                        BlockState uniform = pca.chunking$getSingleUniformValue();
                        if (uniform != null) {
                            for (int ly = 0; ly <= maxLy; ly++) {
                                colBuf[secBaseIdx + ly] = uniform;
                            }
                            continue;
                        }
                        PalettedDataAccess<BlockState> dataAcc = pca.chunking$dataAccess();
                        if (dataAcc != null) {
                            BitStorage bsStorage = dataAcc.chunking$storage();
                            Palette<BlockState> pal = dataAcc.chunking$palette();
                            if (bsStorage instanceof SimpleBitStorage sbs
                                    && com.chunking.engine.base.compat.ModCompat.isDenseLocalPalette(pal)) {
                                int bits = sbs.getBits();
                                if (bits >= 1 && bits <= 15) {
                                    long[] raw = sbs.getRaw();
                                    int valuesPerLong = 64 / bits;
                                    long valueMask = (1L << bits) - 1L;
                                    int cellIdx = colXZ / valuesPerLong;
                                    int subIdx = colXZ - cellIdx * valuesPerLong;
                                    int stepCell = 256 / valuesPerLong;
                                    int stepSub = 256 - stepCell * valuesPerLong;
                                    for (int ly = 0; ly <= maxLy; ly++) {
                                        int id = (int) ((raw[cellIdx] >>> (subIdx * bits)) & valueMask);
                                        colBuf[secBaseIdx + ly] = pal.valueFor(id);
                                        cellIdx += stepCell;
                                        subIdx += stepSub;
                                        if (subIdx >= valuesPerLong) {
                                            subIdx -= valuesPerLong;
                                            cellIdx++;
                                        }
                                    }
                                    continue;
                                }
                            }
                        }
                        for (int ly = 0; ly <= maxLy; ly++) {
                            colBuf[secBaseIdx + ly] = states.get(lx, ly, lz);
                        }
                    }
                }

                int stoneDepthAbove = 0;
                int waterHeight = Integer.MIN_VALUE;
                int minStoneY = Integer.MAX_VALUE;

                for (int y = topY; y >= minY; y--) {
                    if (flatBelowFast != null && y < minSurfY) {
                        break;
                    }
                    BlockState state = (y > maxY) ? AIR_STATE : colBuf[y - minY];
                    if (!(defIsFastSolid && state == defBlock)
                            && state != DEEPSLATE_STATE
                            && state != STONE_STATE) {
                        if (state == AIR_STATE || state == CAVE_AIR_STATE) {
                            stoneDepthAbove = 0;
                            waterHeight = Integer.MIN_VALUE;
                            continue;
                        }
                        if (state == WATER_STATE || state == LAVA_STATE) {
                            if (waterHeight == Integer.MIN_VALUE) {
                                waterHeight = y + 1;
                            }
                            continue;
                        }
                        if (state.isAir()) {
                            stoneDepthAbove = 0;
                            waterHeight = Integer.MIN_VALUE;
                            continue;
                        }
                        FluidState fluid = state.getFluidState();
                        if (fluid != EMPTY_FLUID_STATE && !fluid.isEmpty()) {
                            if (waterHeight == Integer.MIN_VALUE) {
                                waterHeight = y + 1;
                            }
                            continue;
                        }
                    }

                    if (minStoneY >= y) {
                        minStoneY = DimensionType.WAY_BELOW_MIN_Y;
                        for (int y2 = y - 1; y2 >= minY; y2--) {
                            BlockState bs = (y2 > maxY) ? AIR_STATE : colBuf[y2 - minY];
                            if (!(defIsFastSolid && bs == defBlock) && !isFastStone(bs, stoneDefaultBlock)) {
                                minStoneY = y2 + 1;
                                break;
                            }
                        }
                        if (minStoneY == DimensionType.WAY_BELOW_MIN_Y) {
                            // vanilla reads minY - 1, which is VOID_AIR
                            minStoneY = minY;
                        }
                    }

                    stoneDepthAbove++;
                    if (state != defBlock) {
                        continue;
                    }
                    int stoneDepthBelow = y - minStoneY + 1;
                    ctxAcc.chunking$updateY(stoneDepthAbove, stoneDepthBelow, waterHeight, y);
                    BlockState next = rule.tryApply(wx, y, wz);
                    if (next != null && next != state) {
                        if (allowDirectWrite && defIsFastSolid && canDirectSectionWrite(next)) {
                            ((LevelChunkSectionAccess) sections[(y >> 4) - minSecY]).chunking$setBlockStateUnchecked(lx, y & 15, lz, next);
                        } else {
                            pc.setBlockState(colPos.setY(y), next, 0);
                        }
                    }
                }

                if (flatBelowFast != null && flatBelowFast.belowPrelimIndices != null) {
                    int startBelowY = Math.min(topY, Math.min(minSurfY - 1, Math.min(maxY, flatBelowFast.belowPrelimMaxY - 1)));
                    if (startBelowY >= minY) {
                        if (flatBelowFast.hasUniformFill) {
                            int uMax = Math.min(startBelowY, flatBelowFast.uniformFillMaxY);
                            int uMin = Math.max(minY, flatBelowFast.uniformFillMinY);
                            for (int by = startBelowY; by > uMax; by--) {
                                if (colBuf[by - minY] != defBlock) {
                                    continue;
                                }
                                BlockState next = flatBelowFast.tryApplyBelowPrelimVertGrad(by);
                                if (next != null && next != defBlock) {
                                    if (allowDirectWrite && defIsFastSolid && canDirectSectionWrite(next)) {
                                        ((LevelChunkSectionAccess) sections[(by >> 4) - minSecY]).chunking$setBlockStateUnchecked(lx, by & 15, lz, next);
                                    } else {
                                        pc.setBlockState(colPos.setY(by), next, 0);
                                    }
                                }
                            }
                            if (uMax >= uMin) {
                                BlockState fillState = flatBelowFast.uniformFillState;
                                if (fillState != defBlock) {
                                    if (fastDirectUniformFill) {
                                        for (int by = uMax; by >= uMin; by--) {
                                            int sIdx = (by >> 4) - minSecY;
                                            boolean isBulk = bulkReplacedArr != null
                                                    ? bulkReplacedArr[sIdx]
                                                    : (sIdx < 64 && (bulkReplacedMask & (1L << sIdx)) != 0L);
                                            if (isBulk) {
                                                by = (minSecY + sIdx) << 4;
                                                continue;
                                            }
                                            if (colBuf[by - minY] == defBlock) {
                                                ((LevelChunkSectionAccess) sections[sIdx]).chunking$setBlockStateUnchecked(lx, by & 15, lz, fillState);
                                            }
                                        }
                                    } else {
                                        for (int by = uMax; by >= uMin; by--) {
                                            if (colBuf[by - minY] == defBlock) {
                                                pc.setBlockState(colPos.setY(by), fillState, 0);
                                            }
                                        }
                                    }
                                }
                            }
                            int lowerStart = Math.min(startBelowY, uMin - 1);
                            for (int by = lowerStart; by >= minY; by--) {
                                if (colBuf[by - minY] != defBlock) {
                                    continue;
                                }
                                BlockState next = flatBelowFast.tryApplyBelowPrelimVertGrad(by);
                                if (next != null && next != defBlock) {
                                    if (allowDirectWrite && defIsFastSolid && canDirectSectionWrite(next)) {
                                        ((LevelChunkSectionAccess) sections[(by >> 4) - minSecY]).chunking$setBlockStateUnchecked(lx, by & 15, lz, next);
                                    } else {
                                        pc.setBlockState(colPos.setY(by), next, 0);
                                    }
                                }
                            }
                        } else {
                            for (int by = startBelowY; by >= minY; by--) {
                                if (colBuf[by - minY] != defBlock) {
                                    continue;
                                }
                                BlockState next = flatBelowFast.tryApplyBelowPrelimVertGrad(by);
                                if (next != null && next != defBlock) {
                                    if (allowDirectWrite && defIsFastSolid && canDirectSectionWrite(next)) {
                                        ((LevelChunkSectionAccess) sections[(by >> 4) - minSecY]).chunking$setBlockStateUnchecked(lx, by & 15, lz, next);
                                    } else {
                                        pc.setBlockState(colPos.setY(by), next, 0);
                                    }
                                }
                            }
                        }
                    }
                }

                if (hasFrozenOcean && topBiome != null
                        && (topBiome.is(Biomes.FROZEN_OCEAN) || topBiome.is(Biomes.DEEP_FROZEN_OCEAN))) {
                    extensions.frozenOcean(ctxAcc.chunking$getMinSurfaceLevel(), topBiome.value(), fastCol, biomePos, wx, wz, initTopY);
                }
            }
        }
    }

    private static boolean isFastStone(BlockState state, BlockState stoneDefaultBlock) {
        if (state == stoneDefaultBlock && state != null) {
            return true;
        }
        if (state == AIR_STATE || state == WATER_STATE || state == CAVE_AIR_STATE || state == LAVA_STATE) {
            return false;
        }
        if (state == DEEPSLATE_STATE || state == STONE_STATE || state == NETHERRACK_STATE || state == END_STONE_STATE) {
            return true;
        }
        if (state.isAir()) {
            return false;
        }
        FluidState fluid = state.getFluidState();
        return fluid == EMPTY_FLUID_STATE || fluid.isEmpty();
    }

    private static boolean canDirectSectionWrite(BlockState state) {
        if (state == DEEPSLATE_STATE
                || state == DIRT_STATE
                || state == GRASS_BLOCK_STATE
                || state == BEDROCK_STATE
                || state == SAND_STATE
                || state == GRAVEL_STATE
                || state == STONE_STATE
                || state == TERRACOTTA_STATE
                || state == CLAY_STATE
                || state == SNOW_BLOCK_STATE) {
            return true;
        }
        if (state == AIR_STATE || state == CAVE_AIR_STATE || state == WATER_STATE || state == LAVA_STATE) {
            return false;
        }
        if (state.isAir()
                || !state.blocksMotion()
                || state.getBlock() instanceof LeavesBlock
                || state.hasBlockEntity()
                || state.getLightEmission() != 0) {
            return false;
        }
        FluidState fluid = state.getFluidState();
        return fluid == EMPTY_FLUID_STATE || fluid.isEmpty();
    }
}
