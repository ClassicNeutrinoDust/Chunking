package com.chunking.engine.base.compat;

import com.mojang.datafixers.util.Either;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.TheEndBiomeSource;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.DensityFunction;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.Set;
import com.chunking.engine.noise.access.BeardifierAccess;
import com.chunking.engine.worldgen.biome.access.ClimateParameterListAccess;
import com.chunking.engine.worldgen.biome.access.ClimateRTreeAccess;
import com.chunking.engine.worldgen.biome.access.MultiNoiseBiomeSourceAccess;

// Zero-allocation runtime compatibility detection for external worldgen mods (TerraBlender, Fabric
// Biome API End overrides, Moog's Structure Lib, custom
// net.minecraft.world.level.levelgen.DensityFunctions, and custom BiomeSources).
public final class ModCompat {
    private static final ClassValue<Boolean> VANILLA_CLASS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return type.getName().startsWith("net.minecraft.");
        }
    };

    private static final ClassValue<Boolean> VANILLA_DF_INNER = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return type.getName().startsWith("net.minecraft.world.level.levelgen.DensityFunctions$");
        }
    };

    private static final Class<?> TB_EXTENDED_PARAM_LIST;
    private static final MethodHandle TB_IS_INITIALIZED;
    private static final MethodHandle TB_PARAM_CLONE;
    private static final MethodHandle TB_RECREATE_UNIQUENESS;
    private static final MethodHandle TB_GET_UNIQUENESS;
    private static final MethodHandle TB_GET_TREE;
    private static final MethodHandle TB_SOURCE_CLONE;
    private static final MethodHandle TB_SET_PARAMETERS;
    private static final ResourceKey<Biome> TB_DEFERRED_KEY;
    private static volatile int sessionGeneration = 0;

    private static final class GenCache<K, V> {
        int gen = sessionGeneration;
        final IdentityHashMap<K, V> map = new IdentityHashMap<>(4);

        IdentityHashMap<K, V> currentMap() {
            int g = sessionGeneration;
            if (this.gen != g) {
                this.map.clear();
                this.gen = g;
            }
            return this.map;
        }
    }

    private static final ThreadLocal<GenCache<BiomeSource, BiomeSource>> TB_TL_SOURCE_CACHE =
            ThreadLocal.withInitial(GenCache::new);
    private static final ThreadLocal<GenCache<Climate.ParameterList<?>, Climate.ParameterList<?>>> TB_TL_PARAMS_CACHE =
            ThreadLocal.withInitial(GenCache::new);

    private static final Class<?> LITHIUM_HASH_PALETTE_CLASS = resolveClassOrNull(
            "net.caffeinemc.mods.lithium.common.world.chunk.LithiumHashPalette");

    private static Class<?> resolveClassOrNull(String name) {
        try {
            return Class.forName(name, false, ModCompat.class.getClassLoader());
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean isDenseLocalPalette(net.minecraft.world.level.chunk.Palette<?> palette) {
        return palette instanceof net.minecraft.world.level.chunk.LinearPalette
                || palette instanceof net.minecraft.world.level.chunk.HashMapPalette
                || (LITHIUM_HASH_PALETTE_CLASS != null && palette != null && palette.getClass() == LITHIUM_HASH_PALETTE_CLASS);
    }

    public static void resetSession() {
        sessionGeneration++;
    }

    private static final ClassValue<Boolean> STATELESS_MOD_DF = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            String name = type.getName();
            return "dev.worldgen.tectonic.worldgen.densityfunction.ConfigConstant".equals(name)
                    || "dev.worldgen.tectonic.worldgen.densityfunction.Invert".equals(name)
                    || "dev.worldgen.tectonic.worldgen.densityfunction.ConfigClamp".equals(name)
                    || "dev.worldgen.tectonic.worldgen.densityfunction.ConfigNoise".equals(name);
        }
    };

    private static final ClassValue<Boolean> Y_INVARIANT_MOD_DF = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            String name = type.getName();
            if ("dev.worldgen.tectonic.worldgen.densityfunction.ConfigConstant".equals(name)
                    || "dev.worldgen.tectonic.worldgen.densityfunction.Invert".equals(name)
                    || "dev.worldgen.tectonic.worldgen.densityfunction.ConfigClamp".equals(name)) {
                return Boolean.TRUE;
            }
            return analyzeYInvariantByBytecode(type, new java.util.HashSet<>());
        }
    };

    private static final ClassValue<Boolean> CHUNK_INDEPENDENT_MOD_DF = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            if (STATELESS_MOD_DF.get(type)) {
                return Boolean.TRUE;
            }
            return analyzeChunkIndependentByBytecode(type);
        }
    };

    public static boolean isYInvariantModDensityFunction(Class<?> cls) {
        return cls != null && Y_INVARIANT_MOD_DF.get(cls);
    }

    public static boolean isChunkIndependentModDensityFunctionClass(Class<?> cls) {
        return cls != null && CHUNK_INDEPENDENT_MOD_DF.get(cls);
    }

    private static byte[] readClassBytes(Class<?> type) {
        String resource = "/" + type.getName().replace('.', '/') + ".class";
        try (java.io.InputStream in = type.getResourceAsStream(resource)) {
            return in != null ? in.readAllBytes() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean allInstanceFieldsFinal(Class<?> type) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                int mods = f.getModifiers();
                if (!java.lang.reflect.Modifier.isStatic(mods) && !java.lang.reflect.Modifier.isFinal(mods)) {
                    return false;
                }
            }
        }
        return true;
    }

    // Conservatively proves a modded DensityFunction.compute(FunctionContext) is 2D Y-invariant
    // using Java 25 ClassFile bytecode inspection.
    private static boolean analyzeYInvariantByBytecode(Class<?> type, Set<Class<?>> visiting) {
        if (type == null || type.isInterface() || type.isPrimitive() || type.isArray()
                || type == Object.class || !DensityFunction.class.isAssignableFrom(type)
                || isVanillaClass(type) || !allInstanceFieldsFinal(type) || !visiting.add(type)) {
            return false;
        }
        byte[] bytes = readClassBytes(type);
        if (bytes == null) {
            return false;
        }
        try {
            java.lang.classfile.ClassModel cm = java.lang.classfile.ClassFile.of().parse(bytes);
            java.lang.classfile.MethodModel compute = null;
            for (java.lang.classfile.MethodModel m : cm.methods()) {
                if ("compute".equals(m.methodName().stringValue())
                        && "(Lnet/minecraft/world/level/levelgen/DensityFunction$FunctionContext;)D"
                                .equals(m.methodType().stringValue())) {
                    compute = m;
                    break;
                }
            }
            if (compute == null) {
                return false;
            }
            java.lang.classfile.CodeModel code = compute.code().orElse(null);
            if (code == null) {
                return false;
            }
            String fnCtxInternal = "net/minecraft/world/level/levelgen/DensityFunction$FunctionContext";
            for (java.lang.classfile.CodeElement el : code) {
                switch (el) {
                    case java.lang.classfile.instruction.FieldInstruction fi -> {
                        if (fi.opcode() == java.lang.classfile.Opcode.PUTFIELD
                                || fi.opcode() == java.lang.classfile.Opcode.PUTSTATIC) {
                            return false;
                        }
                    }
                    case java.lang.classfile.instruction.InvokeDynamicInstruction ignored -> {
                        return false;
                    }
                    case java.lang.classfile.instruction.InvokeInstruction inv -> {
                        String owner = inv.owner().asInternalName();
                        String mName = inv.name().stringValue();
                        String desc = inv.type().stringValue();
                        if (fnCtxInternal.equals(owner)) {
                            if ("blockY".equals(mName) && "()I".equals(desc)) {
                                return false;
                            }
                            if (!("blockX".equals(mName) && "()I".equals(desc))
                                    && !("blockZ".equals(mName) && "()I".equals(desc))) {
                                return false;
                            }
                        } else if ("java/lang/Math".equals(owner) || "net/minecraft/util/Mth".equals(owner)) {
                            // Pure math functions are Y-invariant if their inputs are.
                        } else if ("compute".equals(mName)
                                && "(Lnet/minecraft/world/level/levelgen/DensityFunction$FunctionContext;)D".equals(desc)) {
                            // Only allow delegating to a concrete non-vanilla/known Y-invariant DF class.
                            Class<?> target = resolveClassOrNull(owner.replace('/', '.'));
                            if (target == null || target == DensityFunction.class || target.isInterface()
                                    || !analyzeYInvariantByBytecode(target, visiting)) {
                                return false;
                            }
                        } else {
                            // Any other call could escape FunctionContext or read Y/mutable state.
                            return false;
                        }
                    }
                    default -> {
                    }
                }
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            visiting.remove(type);
        }
    }

    // Conservatively proves a modded DensityFunction is chunk-independent (final fields only,
    // no writes, no NoiseChunk/Beardifier/Blender references).
    private static boolean analyzeChunkIndependentByBytecode(Class<?> type) {
        if (type == null || type.isInterface() || type.isPrimitive() || type.isArray()
                || type == Object.class || !DensityFunction.class.isAssignableFrom(type)
                || isVanillaClass(type) || !allInstanceFieldsFinal(type)
                || NOISE_CHUNK_MODIFIED) {
            return false;
        }
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                int mods = f.getModifiers();
                if (java.lang.reflect.Modifier.isStatic(mods)) {
                    continue;
                }
                Class<?> ft = f.getType();
                if (!java.lang.reflect.Modifier.isFinal(mods)
                        || ft.isArray()
                        || java.util.Collection.class.isAssignableFrom(ft)
                        || java.util.Map.class.isAssignableFrom(ft)
                        || ThreadLocal.class.isAssignableFrom(ft)
                        || ft.getName().startsWith("java.util.concurrent.atomic.")) {
                    return false;
                }
            }
        }
        byte[] bytes = readClassBytes(type);
        if (bytes == null) {
            return false;
        }
        try {
            java.lang.classfile.ClassModel cm = java.lang.classfile.ClassFile.of().parse(bytes);
            java.lang.classfile.MethodModel compute = null;
            for (java.lang.classfile.MethodModel m : cm.methods()) {
                if ("compute".equals(m.methodName().stringValue())
                        && "(Lnet/minecraft/world/level/levelgen/DensityFunction$FunctionContext;)D"
                                .equals(m.methodType().stringValue())) {
                    compute = m;
                    break;
                }
            }
            if (compute == null) {
                return false;
            }
            java.lang.classfile.CodeModel code = compute.code().orElse(null);
            if (code == null) {
                return false;
            }
            for (java.lang.classfile.CodeElement el : code) {
                switch (el) {
                    case java.lang.classfile.instruction.InvokeDynamicInstruction ignored -> {
                        return false;
                    }
                    case java.lang.classfile.instruction.ArrayStoreInstruction ignored -> {
                        return false;
                    }
                    case java.lang.classfile.instruction.ThrowInstruction ignored -> {
                        return false;
                    }
                    case java.lang.classfile.instruction.FieldInstruction fi -> {
                        if (fi.opcode() == java.lang.classfile.Opcode.PUTFIELD
                                || fi.opcode() == java.lang.classfile.Opcode.PUTSTATIC) {
                            return false;
                        }
                        String ft = fi.type().stringValue();
                        if (ft.contains("NoiseChunk") || ft.contains("Beardifier") || ft.contains("Blender")
                                || ft.contains("ChunkAccess") || ft.contains("WorldGenRegion")
                                || ft.contains("ServerLevel") || ft.contains("RandomState")
                                || ft.contains("ThreadLocal") || ft.contains("Atomic")
                                || ft.contains("Map") || ft.contains("List")
                                || ft.contains("Set") || ft.contains("Collection")
                                || ft.contains("Queue") || ft.contains("Deque")) {
                            return false;
                        }
                    }
                    case java.lang.classfile.instruction.InvokeInstruction inv -> {
                        String owner = inv.owner().asInternalName();
                        String desc = inv.type().stringValue();
                        if (owner.contains("NoiseChunk") || owner.contains("Beardifier") || owner.contains("Blender")
                                || owner.contains("ChunkAccess") || owner.contains("WorldGenRegion")
                                || owner.contains("ServerLevel") || owner.contains("RandomState")
                                || desc.contains("NoiseChunk") || desc.contains("Beardifier") || desc.contains("Blender")
                                || desc.contains("ChunkAccess") || desc.contains("WorldGenRegion")
                                || desc.contains("ServerLevel") || desc.contains("RandomState")) {
                            return false;
                        }
                    }
                    default -> {
                    }
                }
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static final Class<?> TB_EXTENDED_END_SOURCE;
    private static final Field TB_END_INITIALIZED_FIELD;

    private static final Set<?> FAPI_END_ADDED_BIOMES;

    private static final Class<?> MOOG_ENHANCED_BEARDIFIER;
    private static final MethodHandle MOOG_GET_PIECES;
    private static final MethodHandle MOOG_GET_JUNCTIONS;

    private static final Class<?> BE_TARGET_CHECKER;
    private static final MethodHandle BE_IS_TARGET;

    private static final boolean BIOLITH_LOADED;
    private static final boolean END_BIOME_MOD_LOADED;
    private static final boolean END_BIOME_SOURCE_MODIFIED;
    private static final boolean MULTI_NOISE_SOURCE_MODIFIED;
    private static final boolean NOISE_CHUNK_MODIFIED;

    private static boolean isModLoadedSafe(String modId) {
        try {
            return net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded(modId);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isForeignMixinClass(String mixinClass, String... allowedPrefixes) {
        if (mixinClass == null || mixinClass.isEmpty()) {
            return true;
        }
        if (allowedPrefixes != null) {
            for (String prefix : allowedPrefixes) {
                if (prefix != null && mixinClass.startsWith(prefix)) {
                    return false;
                }
            }
        }
        return true;
    }

    public static boolean isInterfaceMixin(Class<?> target, String mixinClassName) {
        if (target == null || mixinClassName == null || mixinClassName.isEmpty()) {
            return false;
        }
        try {
            Class<?> mc = Class.forName(mixinClassName, false, target.getClassLoader());
            return mc.isInterface() && mc.isAssignableFrom(target);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isMixinBehavioralMethod(String methodName, String targetMethodName) {
        if (methodName == null || methodName.isEmpty()) {
            return false;
        }
        if (targetMethodName != null && methodName.equals(targetMethodName)) {
            return true;
        }
        return methodName.startsWith("handler$")
                || methodName.startsWith("redirect$")
                || methodName.startsWith("wrapMethod$")
                || methodName.startsWith("wrapOperation$")
                || methodName.startsWith("wrapWithCondition$")
                || methodName.startsWith("modify$")
                || methodName.startsWith("localvar$")
                || methodName.startsWith("mixinextras$");
    }

    private static boolean hasForeignMixinMergedMethod(Class<?> type, String targetMethodName, String... allowedPrefixes) {
        if (type == null) {
            return false;
        }
        try {
            for (java.lang.reflect.Method m : type.getDeclaredMethods()) {
                org.spongepowered.asm.mixin.transformer.meta.MixinMerged merged =
                        m.getAnnotation(org.spongepowered.asm.mixin.transformer.meta.MixinMerged.class);
                if (merged != null) {
                    String mixinCls = merged.mixin();
                    if (isInterfaceMixin(type, mixinCls)) {
                        continue;
                    }
                    if (!isMixinBehavioralMethod(m.getName(), targetMethodName)) {
                        continue;
                    }
                    if (isForeignMixinClass(mixinCls, allowedPrefixes)) {
                        com.chunking.engine.ChunkingMod.LOGGER.info(
                                "Chunking detected foreign mixin {} on {}.{}; disabling fast path for safety",
                                mixinCls, type.getName(), m.getName());
                        return true;
                    }
                    continue;
                }
                String name = m.getName();
                if (isMixinBehavioralMethod(name, null)
                        && !name.contains("chunking$")
                        && !name.startsWith("mixinextras$bridge$")) {
                    com.chunking.engine.ChunkingMod.LOGGER.info(
                            "Chunking detected foreign mixin-shaped method {}.{}; disabling fast path for safety",
                            type.getName(), name);
                    return true;
                }
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static {
        Class<?> tbParamCls = null;
        MethodHandle tbInitMh = null;
        MethodHandle tbParamCloneMh = null;
        MethodHandle tbRecreateMh = null;
        MethodHandle tbGetUniqMh = null;
        MethodHandle tbGetTreeMh = null;
        MethodHandle tbSourceCloneMh = null;
        MethodHandle tbSetParamsMh = null;
        ResourceKey<Biome> tbDeferredKey = null;
        try {
            tbParamCls = Class.forName("terrablender.worldgen.IExtendedParameterList");
            tbInitMh = MethodHandles.publicLookup().findVirtual(
                    tbParamCls, "isInitialized", MethodType.methodType(boolean.class))
                    .asType(MethodType.methodType(boolean.class, Object.class));
            tbParamCloneMh = MethodHandles.publicLookup().findVirtual(
                    tbParamCls, "clone", MethodType.methodType(Climate.ParameterList.class));
            tbRecreateMh = MethodHandles.publicLookup().findVirtual(
                    tbParamCls, "recreateUniqueness", MethodType.methodType(void.class));
            tbGetUniqMh = MethodHandles.publicLookup().findVirtual(
                    tbParamCls, "getUniqueness", MethodType.methodType(int.class, int.class, int.class, int.class))
                    .asType(MethodType.methodType(int.class, Object.class, int.class, int.class, int.class));
            Class<?> rtreeCls = Class.forName("net.minecraft.world.level.biome.Climate$RTree");
            tbGetTreeMh = MethodHandles.publicLookup().findVirtual(
                    tbParamCls, "getTree", MethodType.methodType(rtreeCls, int.class))
                    .asType(MethodType.methodType(Object.class, Object.class, int.class));
            Class<?> tbSourceCls = Class.forName("terrablender.worldgen.IExtendedMultiNoiseBiomeSource");
            tbSourceCloneMh = MethodHandles.publicLookup().findVirtual(
                    tbSourceCls, "clone", MethodType.methodType(MultiNoiseBiomeSource.class));
            Class<?> tbAccessCls = Class.forName("terrablender.mixin.MultiNoiseBiomeSourceAccess");
            tbSetParamsMh = MethodHandles.publicLookup().findVirtual(
                    tbAccessCls, "setParameters", MethodType.methodType(void.class, Either.class));
            Class<?> tbRegionCls = Class.forName("terrablender.api.Region");
            @SuppressWarnings("unchecked")
            ResourceKey<Biome> dk = (ResourceKey<Biome>) tbRegionCls.getField("DEFERRED_PLACEHOLDER").get(null);
            tbDeferredKey = dk;
        } catch (Throwable ignored) {
        }
        TB_EXTENDED_PARAM_LIST = tbParamCls;
        TB_IS_INITIALIZED = tbInitMh;
        TB_PARAM_CLONE = tbParamCloneMh;
        TB_RECREATE_UNIQUENESS = tbRecreateMh;
        TB_GET_UNIQUENESS = tbGetUniqMh;
        TB_GET_TREE = tbGetTreeMh;
        TB_SOURCE_CLONE = tbSourceCloneMh;
        TB_SET_PARAMETERS = tbSetParamsMh;
        TB_DEFERRED_KEY = tbDeferredKey;

        Class<?> tbEndCls = null;
        Field tbEndInitField = null;
        try {
            tbEndCls = Class.forName("terrablender.worldgen.IExtendedTheEndBiomeSource");
            Field f = TheEndBiomeSource.class.getDeclaredField("tbInitialized");
            f.setAccessible(true);
            tbEndInitField = f;
        } catch (Throwable ignored) {
        }
        TB_EXTENDED_END_SOURCE = tbEndCls;
        TB_END_INITIALIZED_FIELD = tbEndInitField;

        Set<?> fapiEndSet = null;
        try {
            Class<?> fapiEndCls = Class.forName("net.fabricmc.fabric.impl.biome.TheEndBiomeData");
            Field f = fapiEndCls.getField("ADDED_BIOMES");
            Object val = f.get(null);
            if (val instanceof Set<?> s) {
                fapiEndSet = s;
            }
        } catch (Throwable ignored) {
        }
        FAPI_END_ADDED_BIOMES = fapiEndSet;

        Class<?> moogBeardCls = null;
        MethodHandle moogPiecesMh = null;
        MethodHandle moogJuncMh = null;
        try {
            moogBeardCls = Class.forName(
                    "com.finndog.moogs_structures.world.structures.terrainadaptation.beardifier.EnhancedBeardifierData");
            Class<?> objListCls = Class.forName("it.unimi.dsi.fastutil.objects.ObjectList");
            moogPiecesMh = MethodHandles.publicLookup().findVirtual(
                    moogBeardCls, "moogs_structures_getEnhancedPieces", MethodType.methodType(objListCls))
                    .asType(MethodType.methodType(Collection.class, Object.class));
            moogJuncMh = MethodHandles.publicLookup().findVirtual(
                    moogBeardCls, "moogs_structures_getEnhancedJunctions", MethodType.methodType(objListCls))
                    .asType(MethodType.methodType(Collection.class, Object.class));
        } catch (Throwable ignored) {
        }
        MOOG_ENHANCED_BEARDIFIER = moogBeardCls;
        MOOG_GET_PIECES = moogPiecesMh;
        MOOG_GET_JUNCTIONS = moogJuncMh;

        Class<?> beCheckerCls = null;
        MethodHandle beTargetMh = null;
        try {
            beCheckerCls = Class.forName("org.betterx.betterend.interfaces.BETargetChecker");
            beTargetMh = MethodHandles.publicLookup().findVirtual(
                    beCheckerCls, "be_isTarget", MethodType.methodType(boolean.class))
                    .asType(MethodType.methodType(boolean.class, Object.class));
        } catch (Throwable ignored) {
        }
        BE_TARGET_CHECKER = beCheckerCls;
        BE_IS_TARGET = beTargetMh;

        BIOLITH_LOADED = isModLoadedSafe("biolith");
        END_BIOME_MOD_LOADED = BIOLITH_LOADED
                || isModLoadedSafe("betterend")
                || isModLoadedSafe("bclib");
        END_BIOME_SOURCE_MODIFIED = hasForeignMixinMergedMethod(
                TheEndBiomeSource.class,
                "getNoiseBiome",
                "com.chunking.",
                "net.fabricmc.fabric.mixin.biome.",
                "terrablender.mixin.");
        MULTI_NOISE_SOURCE_MODIFIED = hasForeignMixinMergedMethod(
                MultiNoiseBiomeSource.class,
                "getNoiseBiome",
                "com.chunking.",
                "terrablender.mixin.",
                "net.fabricmc.fabric.mixin.biome.MultiNoiseBiomeSourceMixin",
                "dev.worldgen.lithostitched.mixin.common.mnbs.MNBSMixin");
        NOISE_CHUNK_MODIFIED = hasForeignMixinMergedMethod(
                net.minecraft.world.level.levelgen.NoiseChunk.class,
                "wrapNew",
                "com.chunking.",
                "net.fabricmc.fabric.mixin.biome.NoiseChunkMixin",
                "org.betterx.betterend.mixin.common.NoiseChunkMixin");
    }

    private ModCompat() {}

    public static boolean isVanillaClass(Class<?> cls) {
        return cls != null && VANILLA_CLASS.get(cls);
    }

    public static boolean isVanillaDensityFunctionsInner(Class<?> cls) {
        return cls != null && VANILLA_DF_INNER.get(cls);
    }

    public static boolean isNoiseChunkModified() {
        return NOISE_CHUNK_MODIFIED;
    }

    public static boolean isCustomNoiseChunkTarget(Object noiseChunk) {
        if (noiseChunk == null || BE_TARGET_CHECKER == null || BE_IS_TARGET == null || !BE_TARGET_CHECKER.isInstance(noiseChunk)) {
            return false;
        }
        try {
            return (boolean) BE_IS_TARGET.invokeExact(noiseChunk);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static final MethodHandle NO_BIOME_DELEGATE =
            MethodHandles.constant(BiomeSource.class, null);

    private static boolean isDelegateFieldName(String fieldName) {
        String n = fieldName.toLowerCase(java.util.Locale.ROOT);
        return n.contains("delegate")
                || n.contains("original")
                || n.contains("parent")
                || n.contains("inner")
                || n.contains("wrapped")
                || n.contains("base")
                || n.contains("source");
    }

    private static BiomeSource readFirstDelegateField(MethodHandle[] getters, Object instance) {
        BiomeSource fallback = null;
        for (MethodHandle g : getters) {
            try {
                Object val = g.invoke(instance);
                if (val instanceof java.util.function.Supplier<?> sup) {
                    val = sup.get();
                }
                if (val instanceof BiomeSource bs && bs != instance) {
                    if (bs instanceof MultiNoiseBiomeSource) {
                        return bs;
                    }
                    if (fallback == null) {
                        fallback = bs;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return fallback;
    }

    private static final ClassValue<MethodHandle> WRAPPER_BIOME_DELEGATE = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> type) {
            if (!BiomeSource.class.isAssignableFrom(type) || isVanillaClass(type)) {
                return NO_BIOME_DELEGATE;
            }
            try {
                java.util.List<java.lang.reflect.Field> directFields = new java.util.ArrayList<>(2);
                java.util.List<java.lang.reflect.Field> supplierFields = new java.util.ArrayList<>(2);
                for (Class<?> c = type; c != null && c != BiomeSource.class && c != Object.class; c = c.getSuperclass()) {
                    for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                        if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                            continue;
                        }
                        if (BiomeSource.class.isAssignableFrom(f.getType())) {
                            directFields.add(f);
                        } else if (java.util.function.Supplier.class.isAssignableFrom(f.getType())) {
                            supplierFields.add(f);
                        }
                    }
                }
                if (directFields.size() == 1) {
                    java.lang.reflect.Field match = directFields.get(0);
                    match.setAccessible(true);
                    MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(match.getDeclaringClass(), MethodHandles.lookup());
                    return lookup.unreflectGetter(match).asType(MethodType.methodType(BiomeSource.class, Object.class));
                }
                if (directFields.size() > 1) {
                    java.lang.reflect.Field named = null;
                    for (java.lang.reflect.Field f : directFields) {
                        if (isDelegateFieldName(f.getName())) {
                            if (named != null) {
                                named = null;
                                break;
                            }
                            named = f;
                        }
                    }
                    if (named != null) {
                        named.setAccessible(true);
                        MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(named.getDeclaringClass(), MethodHandles.lookup());
                        return lookup.unreflectGetter(named).asType(MethodType.methodType(BiomeSource.class, Object.class));
                    }
                }
                java.util.List<java.lang.reflect.Field> candidates = !directFields.isEmpty() ? directFields : supplierFields;
                if (candidates.isEmpty()) {
                    return NO_BIOME_DELEGATE;
                }
                MethodHandle[] getters = new MethodHandle[candidates.size()];
                for (int i = 0; i < candidates.size(); i++) {
                    java.lang.reflect.Field f = candidates.get(i);
                    f.setAccessible(true);
                    MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(f.getDeclaringClass(), MethodHandles.lookup());
                    getters[i] = lookup.unreflectGetter(f).asType(MethodType.methodType(Object.class, Object.class));
                }
                MethodHandle reader = MethodHandles.lookup().findStatic(
                        ModCompat.class,
                        "readFirstDelegateField",
                        MethodType.methodType(BiomeSource.class, MethodHandle[].class, Object.class));
                return reader.bindTo(getters);
            } catch (Throwable ignored) {
                return NO_BIOME_DELEGATE;
            }
        }
    };

    // Unwraps wrapper BiomeSources (e.g. Lithostitched InjectorBiomeSource) to locate an underlying
    // vanilla MultiNoiseBiomeSource delegate so its chunk biome grid can be batch-filled with AVX2.
    public static MultiNoiseBiomeSource unwrapDelegateMultiNoiseSource(BiomeSource source) {
        BiomeSource cur = source;
        for (int depth = 0; depth < 3 && cur != null; depth++) {
            if (cur instanceof MultiNoiseBiomeSource mn) {
                return (depth > 0 && isVanillaMultiNoiseSource(mn)) ? mn : null;
            }
            MethodHandle mh = WRAPPER_BIOME_DELEGATE.get(cur.getClass());
            if (mh == NO_BIOME_DELEGATE) {
                return null;
            }
            try {
                cur = (BiomeSource) mh.invokeExact((Object) cur);
            } catch (Throwable ignored) {
                return null;
            }
        }
        return (cur instanceof MultiNoiseBiomeSource mn && isVanillaMultiNoiseSource(mn)) ? mn : null;
    }

    public static boolean isVanillaMultiNoiseSource(BiomeSource source) {
        return source != null
                && source.getClass() == MultiNoiseBiomeSource.class
                && !BIOLITH_LOADED
                && !MULTI_NOISE_SOURCE_MODIFIED;
    }

    public static boolean isVanillaMultiNoiseParams(Climate.ParameterList<?> params) {
        if (params == null || params.getClass() != Climate.ParameterList.class) {
            return false;
        }
        if (TB_EXTENDED_PARAM_LIST != null && TB_EXTENDED_PARAM_LIST.isInstance(params)) {
            if (TB_IS_INITIALIZED == null) {
                return false;
            }
            try {
                if ((boolean) TB_IS_INITIALIZED.invokeExact((Object) params)) {
                    return false;
                }
            } catch (Throwable ignored) {
                return false;
            }
        }
        return true;
    }

    public static boolean isVanillaUnmodifiedEndBiomeSource(TheEndBiomeSource source) {
        if (source == null || source.getClass() != TheEndBiomeSource.class) {
            return false;
        }
        if (END_BIOME_MOD_LOADED || END_BIOME_SOURCE_MODIFIED) {
            return false;
        }
        if (FAPI_END_ADDED_BIOMES != null && !FAPI_END_ADDED_BIOMES.isEmpty()) {
            return false;
        }
        if (FAPI_END_ADDED_BIOMES == null && net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("fabric-biome-api-v1")) {
            return false;
        }
        if (TB_EXTENDED_END_SOURCE != null && TB_EXTENDED_END_SOURCE.isInstance(source)) {
            if (TB_END_INITIALIZED_FIELD == null) {
                return false;
            }
            try {
                if (TB_END_INITIALIZED_FIELD.getBoolean(source)) {
                    return false;
                }
            } catch (Throwable ignored) {
                return false;
            }
        }
        return true;
    }

    public static boolean hasMoogEnhancedBeardifier(Object beardifier) {
        if (beardifier == null || MOOG_ENHANCED_BEARDIFIER == null || !MOOG_ENHANCED_BEARDIFIER.isInstance(beardifier)) {
            return false;
        }
        try {
            if (MOOG_GET_PIECES != null) {
                Collection<?> c = (Collection<?>) MOOG_GET_PIECES.invokeExact(beardifier);
                if (c != null && !c.isEmpty()) {
                    return true;
                }
            }
            if (MOOG_GET_JUNCTIONS != null) {
                Collection<?> c = (Collection<?>) MOOG_GET_JUNCTIONS.invokeExact(beardifier);
                if (c != null && !c.isEmpty()) {
                    return true;
                }
            }
            return false;
        } catch (Throwable ignored) {
            return true;
        }
    }

    public static boolean isEffectivelyEmptyBeardifier(Object beardifier) {
        if (beardifier == null || beardifier == Beardifier.EMPTY) {
            return true;
        }
        if (isVanillaClass(beardifier.getClass()) && "BeardifierMarker".equals(beardifier.getClass().getSimpleName())) {
            return true;
        }
        if (beardifier instanceof BeardifierAccess ba && ba.chunking$getAffectedBox() == null) {
            return !hasMoogEnhancedBeardifier(beardifier);
        }
        return false;
    }

    // Returns a per-thread TerraBlender MultiNoiseBiomeSource clone so worker threads never contend on
    // Area's internal StampedLock or allocate a clone per chunk.
    public static BiomeSource threadLocalBiomeSource(BiomeSource original) {
        if (TB_EXTENDED_PARAM_LIST == null
                || TB_SOURCE_CLONE == null
                || TB_PARAM_CLONE == null
                || TB_RECREATE_UNIQUENESS == null
                || TB_SET_PARAMETERS == null
                || !isVanillaMultiNoiseSource(original)
                || !(original instanceof MultiNoiseBiomeSourceAccess mnAcc)) {
            return original;
        }
        Climate.ParameterList<?> params = mnAcc.chunking$parameters();
        if (params == null || !TB_EXTENDED_PARAM_LIST.isInstance(params) || isVanillaMultiNoiseParams(params)) {
            return original;
        }
        IdentityHashMap<BiomeSource, BiomeSource> map = TB_TL_SOURCE_CACHE.get().currentMap();
        BiomeSource cached = map.get(original);
        if (cached != null) {
            return cached;
        }
        try {
            MultiNoiseBiomeSource clonedSource = (MultiNoiseBiomeSource) TB_SOURCE_CLONE.invoke(original);
            Climate.ParameterList<?> clonedParams = (Climate.ParameterList<?>) TB_PARAM_CLONE.invoke(params);
            TB_RECREATE_UNIQUENESS.invoke(clonedParams);
            TB_SET_PARAMETERS.invoke(clonedSource, Either.left(clonedParams));
            if (map.size() >= 8) {
                map.clear();
            }
            map.put(original, clonedSource);
            return clonedSource;
        } catch (Throwable ignored) {
            return original;
        }
    }

    public static boolean isStatelessModDensityFunction(DensityFunction fn) {
        return fn != null && STATELESS_MOD_DF.get(fn.getClass());
    }

    public static boolean isTerraBlenderInitializedParams(Climate.ParameterList<?> params) {
        if (params == null
                || TB_EXTENDED_PARAM_LIST == null
                || TB_IS_INITIALIZED == null
                || TB_GET_UNIQUENESS == null
                || TB_GET_TREE == null
                || !TB_EXTENDED_PARAM_LIST.isInstance(params)) {
            return false;
        }
        try {
            return (boolean) TB_IS_INITIALIZED.invokeExact((Object) params);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static Climate.ParameterList<?> threadLocalTerraBlenderParams(Climate.ParameterList<?> params) {
        if (params == null || TB_PARAM_CLONE == null || TB_RECREATE_UNIQUENESS == null
                || !isTerraBlenderInitializedParams(params)) {
            return params;
        }
        IdentityHashMap<Climate.ParameterList<?>, Climate.ParameterList<?>> map = TB_TL_PARAMS_CACHE.get().currentMap();
        Climate.ParameterList<?> cached = map.get(params);
        if (cached != null) {
            return cached;
        }
        try {
            Climate.ParameterList<?> cloned = (Climate.ParameterList<?>) TB_PARAM_CLONE.invoke(params);
            TB_RECREATE_UNIQUENESS.invoke(cloned);
            if (map.size() >= 8) {
                map.clear();
            }
            map.put(params, cloned);
            return cloned;
        } catch (Throwable ignored) {
            return params;
        }
    }

    public static int getTerraBlenderUniqueness(Climate.ParameterList<?> params, int qx, int qy, int qz) {
        if (TB_GET_UNIQUENESS == null || params == null) {
            return 0;
        }
        try {
            return (int) TB_GET_UNIQUENESS.invokeExact((Object) params, qx, qy, qz);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    @SuppressWarnings("unchecked")
    public static ClimateRTreeAccess<Holder<Biome>> getTerraBlenderTree(Climate.ParameterList<?> params, int uniqueness) {
        if (TB_GET_TREE == null || params == null) {
            return null;
        }
        try {
            Object tree = TB_GET_TREE.invokeExact((Object) params, uniqueness);
            return (tree instanceof ClimateRTreeAccess<?> acc)
                    ? (ClimateRTreeAccess<Holder<Biome>>) acc
                    : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean isTerraBlenderDeferred(Holder<Biome> holder) {
        return holder != null && TB_DEFERRED_KEY != null && holder.is(TB_DEFERRED_KEY);
    }

    // Zero-allocation raw TerraBlender biome lookup using thread-local ParameterList (no Area lock
    // contention) and flat iterative RTree search without TargetPoint.
    @SuppressWarnings("unchecked")
    public static Holder<Biome> searchTerraBlenderRaw(
            Climate.ParameterList<?> tlParams,
            int qx,
            int qy,
            int qz,
            long t,
            long h,
            long c,
            long e,
            long d,
            long w
    ) {
        if (tlParams == null) {
            return null;
        }
        int uniqueness = getTerraBlenderUniqueness(tlParams, qx, qy, qz);
        ClimateRTreeAccess<Holder<Biome>> tree = getTerraBlenderTree(tlParams, uniqueness);
        if (tree != null) {
            Holder<Biome> found = tree.chunking$searchRaw(t, h, c, e, d, w);
            if (found != null && !isTerraBlenderDeferred(found)) {
                return found;
            }
        }
        ClimateRTreeAccess<Holder<Biome>> vanillaTree = getTerraBlenderTree(tlParams, 0);
        if (vanillaTree != null) {
            return vanillaTree.chunking$searchRaw(t, h, c, e, d, w);
        }
        if (tlParams instanceof ClimateParameterListAccess<?> pAcc) {
            Object idx = pAcc.chunking$index();
            if (idx instanceof ClimateRTreeAccess<?> rtree) {
                return ((ClimateRTreeAccess<Holder<Biome>>) rtree).chunking$searchRaw(t, h, c, e, d, w);
            }
        }
        return null;
    }
}
