package com.chunking.engine.chunk.mixin;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.chunk.mixin.accessor.StrategyAccessor;
import com.chunking.engine.chunk.access.PalettedContainerAccess;
import com.chunking.engine.chunk.access.PalettedDataAccess;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ThreadingDetector;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.chunk.Configuration;
import net.minecraft.world.level.chunk.HashMapPalette;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PaletteResize;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.SingleValuePalette;
import net.minecraft.world.level.chunk.Strategy;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.LongStream;

// caches last palette hit; adds bulk cell fills
@Mixin(PalettedContainer.class)
public abstract class PalettedContainerMixin<T> implements PalettedContainerAccess<T> {
    @Shadow
    private volatile PalettedContainer.Data<T> data;

    @Shadow
    @Final
    private Strategy<T> strategy;

    @Unique
    private static final MethodHandle CHUNKING$SINGLE_VAL_SETTER = chunking$resolveSingleValSetter();

    @Unique
    private static MethodHandle chunking$resolveSingleValSetter() {
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(SingleValuePalette.class, MethodHandles.lookup());
            for (Field f : SingleValuePalette.class.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && f.getType() == Object.class) {
                    return lookup.unreflectSetter(f).asType(MethodType.methodType(void.class, Object.class, Object.class));
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    @Unique private Palette<T> chunking$lastPalette;
    @Unique private T chunking$lastVal;
    @Unique private int chunking$lastId;

    @Unique private Palette<T> chunking$lastPrevPalette;
    @Unique private int chunking$lastPrevId;
    @Unique private boolean chunking$hasPrevId;
    @Unique private T chunking$lastPrevVal;

    @Unique private boolean chunking$resizedDuringIdFor;

    @Unique private Palette<T> chunking$idCachePalette;
    @Unique private T chunking$idCacheAirVal;
    @Unique private int chunking$idCacheAirId;
    @Unique private T chunking$idCacheDefVal;
    @Unique private int chunking$idCacheDefId;

    @Unique private byte chunking$strategyKind;

    @Unique
    private byte chunking$initStrategyKind() {
        Strategy<T> s = this.strategy;
        byte kind;
        if (s.getIndex(1, 0, 0) == 1 && s.getIndex(0, 0, 1) == 16 && s.getIndex(0, 1, 0) == 256) {
            kind = 1;
        } else if (s.getIndex(1, 0, 0) == 1 && s.getIndex(0, 0, 1) == 4 && s.getIndex(0, 1, 0) == 16) {
            kind = 2;
        } else {
            kind = -1;
        }
        this.chunking$strategyKind = kind;
        return kind;
    }

    @Unique
    private static <E> E chunking$valueFor(Palette<E> palette, int id) {
        if (palette instanceof LinearPalette<E> linear) {
            return linear.valueFor(id);
        }
        if (palette instanceof HashMapPalette<E> hash) {
            return hash.valueFor(id);
        }
        return palette.valueFor(id);
    }

    /**
     * @author Chunking
     * @reason Direct index math for 16x16x16 and 4x4x4 layouts.
     */
    @Overwrite
    public T get(int x, int y, int z) {
        byte kind = this.chunking$strategyKind;
        if (kind == 0) {
            kind = chunking$initStrategyKind();
        }
        int index;
        if (kind == 1) {
            index = (y << 8) | (z << 4) | x;
        } else if (kind == 2) {
            index = (y << 4) | (z << 2) | x;
        } else {
            index = this.strategy.getIndex(x, y, z);
        }
        return this.get(index);
    }

    /**
     * @author Chunking
     * @reason Fast lock-free PalettedContainer.get path.
     */
    @Overwrite
    public T get(int index) {
        PalettedDataAccess<T> d = chunking$data();
        BitStorage storage = d.chunking$storage();
        Palette<T> palette = d.chunking$palette();
        if (storage instanceof ZeroBitStorage) {
            return palette instanceof SingleValuePalette<T> single
                    ? single.valueFor(0)
                    : palette.valueFor(0);
        }
        int id;
        if (storage instanceof SimpleBitStorage simple) {
            int bits = simple.getBits();
            if (bits == 4) {
                id = (int) ((simple.getRaw()[index >>> 4] >>> ((index & 15) << 2)) & 15L);
            } else if (bits == 8) {
                id = (int) ((simple.getRaw()[index >>> 3] >>> ((index & 7) << 3)) & 255L);
            } else if (bits == 2) {
                id = (int) ((simple.getRaw()[index >>> 5] >>> ((index & 31) << 1)) & 3L);
            } else if (bits == 1) {
                id = (int) ((simple.getRaw()[index >>> 6] >>> (index & 63)) & 1L);
            } else if (bits == 5 && (index & ~4095) == 0) {
                int cellIndex = (index * 5462) >>> 16;
                id = (int) ((simple.getRaw()[cellIndex] >>> ((index - cellIndex * 12) * 5)) & 31L);
            } else if (bits == 6 && (index & ~4095) == 0) {
                int cellIndex = (index * 6554) >>> 16;
                id = (int) ((simple.getRaw()[cellIndex] >>> ((index - cellIndex * 10) * 6)) & 63L);
            } else if (bits == 7 && (index & ~4095) == 0) {
                int cellIndex = (index * 7282) >>> 16;
                id = (int) ((simple.getRaw()[cellIndex] >>> ((index - cellIndex * 9) * 7)) & 127L);
            } else {
                id = simple.get(index);
            }
        } else {
            id = storage.get(index);
        }
        return chunking$valueFor(palette, id);
    }

    @Unique
    private boolean chunking$isStandard4Bit(BitStorage storage) {
        if (storage.getBits() != 4) {
            return false;
        }
        long[] raw = storage.getRaw();
        Strategy<T> s = this.strategy;
        return raw != null && raw.length == 256
                && s.getIndex(1, 0, 0) == 1
                && s.getIndex(0, 0, 1) == 16
                && s.getIndex(0, 1, 0) == 256;
    }

    @Unique
    private void chunking$clearCaches() {
        this.chunking$lastPalette = null;
        this.chunking$lastPrevPalette = null;
        this.chunking$hasPrevId = false;
        this.chunking$idCachePalette = null;
    }

    @Override
    @SuppressWarnings("unchecked")
    public void chunking$detachIfCow() {
        PalettedContainer.Data<T> cur = this.data;
        if (cur != null && ((PalettedDataAccess<T>) (Object) cur).chunking$isCowShared()) {
            this.data = cur.copy();
            chunking$clearCaches();
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public void chunking$installDataFromLocal(PalettedDataAccess<T> srcData) {
        if (srcData == null) {
            return;
        }
        srcData.chunking$markCowShared();
        this.data = (PalettedContainer.Data<T>) (Object) srcData;
        chunking$clearCaches();
    }

    @Inject(method = "onResize", at = @At("HEAD"))
    private void chunking$invalidateCacheOnResize(int bits, T objectAdded, CallbackInfoReturnable<Integer> cir) {
        chunking$detachIfCow();
        chunking$clearCaches();
        this.chunking$resizedDuringIdFor = true;
    }

    @Inject(
            method = {
                    "getAndSet(IIILjava/lang/Object;)Ljava/lang/Object;",
                    "getAndSetUnchecked(IIILjava/lang/Object;)Ljava/lang/Object;",
                    "getAndSet(ILjava/lang/Object;)Ljava/lang/Object;"
            },
            at = @At("HEAD")
    )
    private void chunking$cowDetachOnGetAndSet(CallbackInfoReturnable<T> cir) {
        chunking$detachIfCow();
    }

    @Inject(
            method = {
                    "set(IIILjava/lang/Object;)V",
                    "set(ILjava/lang/Object;)V",
                    "read(Lnet/minecraft/network/FriendlyByteBuf;)V"
            },
            at = @At("HEAD")
    )
    private void chunking$cowDetachOnSetOrRead(CallbackInfo ci) {
        chunking$detachIfCow();
    }

    @Inject(method = "fillUnchecked", at = @At("HEAD"), require = 0)
    private void chunking$cowDetachOnFillUnchecked(CallbackInfo ci) {
        chunking$detachIfCow();
    }

    @WrapOperation(
            method = "<init>(Lnet/minecraft/world/level/chunk/PalettedContainer;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/PalettedContainer$Data;copy()Lnet/minecraft/world/level/chunk/PalettedContainer$Data;"
            ),
            require = 0
    )
    private PalettedContainer.Data<T> chunking$cowCopyData(
            PalettedContainer.Data<T> srcData,
            Operation<PalettedContainer.Data<T>> original
    ) {
        if ((Object) srcData instanceof PalettedDataAccess<?> acc) {
            acc.chunking$markCowShared();
            return srcData;
        }
        return original.call(srcData);
    }

    @Override
    public boolean chunking$trySetUniformSingleValue(T value) {
        if (value == null) {
            return false;
        }
        chunking$detachIfCow();
        try {
            PalettedDataAccess<T> d = chunking$data();
            if (!(d.chunking$storage() instanceof ZeroBitStorage)) {
                return false;
            }
            Palette<T> pal = d.chunking$palette();
            if (pal instanceof SingleValuePalette) {
                if (CHUNKING$SINGLE_VAL_SETTER != null) {
                    CHUNKING$SINGLE_VAL_SETTER.invokeExact((Object) pal, (Object) value);
                    java.lang.invoke.VarHandle.releaseFence();
                    this.chunking$lastPalette = null;
                    this.chunking$lastPrevPalette = null;
                    this.chunking$hasPrevId = false;
                    this.chunking$idCachePalette = null;
                    return true;
                }
                if (pal.valueFor(0) == value) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    @Override
    public T chunking$getSingleUniformValue() {
        try {
            PalettedDataAccess<T> d = chunking$data();
            if (d.chunking$storage() instanceof ZeroBitStorage) {
                return d.chunking$palette().valueFor(0);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    @WrapOperation(
            method = "getAndSet(ILjava/lang/Object;)Ljava/lang/Object;",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/Palette;idFor(Ljava/lang/Object;Lnet/minecraft/world/level/chunk/PaletteResize;)I"
            ),
            require = 0
    )
    private int chunking$cachedIdFor(
            Palette<T> palette,
            T value,
            PaletteResize<T> resize,
            Operation<Integer> original
    ) {
        if (ModConfig.SIMD_NOISE && palette == this.chunking$lastPalette && value == this.chunking$lastVal) {
            return this.chunking$lastId;
        }
        this.chunking$resizedDuringIdFor = false;
        int id = original.call(palette, value, resize);
        if (!this.chunking$resizedDuringIdFor) {
            this.chunking$lastPalette = palette;
            this.chunking$lastVal = value;
            this.chunking$lastId = id;
        }
        return id;
    }

    @WrapOperation(
            method = "getAndSet(ILjava/lang/Object;)Ljava/lang/Object;",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/Palette;valueFor(I)Ljava/lang/Object;"
            ),
            require = 0
    )
    private T chunking$cachedValueFor(
            Palette<T> palette,
            int id,
            Operation<T> original
    ) {
        if (ModConfig.SIMD_NOISE
                && this.chunking$hasPrevId
                && palette == this.chunking$lastPrevPalette
                && id == this.chunking$lastPrevId) {
            return this.chunking$lastPrevVal;
        }
        T val = original.call(palette, id);
        this.chunking$lastPrevPalette = palette;
        this.chunking$lastPrevId = id;
        this.chunking$hasPrevId = true;
        this.chunking$lastPrevVal = val;
        return val;
    }

    @Override
    @SuppressWarnings("unchecked")
    public int chunking$fillCellBox(
            int localBaseX,
            int localBaseY,
            int localBaseZ,
            int cw,
            int ch,
            T value,
            T airValue,
            Consumer<T> nonAirOverwriteHandler
    ) {
        chunking$detachIfCow();
        PalettedDataAccess<T> d = chunking$data();
        if (d.chunking$storage() instanceof ZeroBitStorage) {
            T curUniform = d.chunking$palette().valueFor(0);
            if (curUniform == value) {
                return 0;
            }
            if (localBaseX == 0 && localBaseY == 0 && localBaseZ == 0 && cw == 16 && ch == 16
                    && curUniform == airValue
                    && chunking$trySetUniformSingleValue(value)) {
                return 4096;
            }
        }
        Palette<T> curPal = d.chunking$palette();
        int newId;
        int airId;
        if (curPal == this.chunking$idCachePalette && value == this.chunking$idCacheDefVal && airValue == this.chunking$idCacheAirVal) {
            newId = this.chunking$idCacheDefId;
            airId = this.chunking$idCacheAirId;
        } else {
            PaletteResize<T> resize = (PaletteResize<T>) (Object) this;
            newId = curPal.idFor(value, resize);
            try {
                d = chunking$data();
            } catch (Throwable t) {
                return -1;
            }
            airId = d.chunking$palette().idFor(airValue, resize);
            try {
                PalettedDataAccess<T> dAfter = chunking$data();
                if (dAfter != d) {
                    d = dAfter;
                    newId = d.chunking$palette().idFor(value, resize);
                }
            } catch (Throwable t) {
                return -1;
            }
        }
        BitStorage storage = d.chunking$storage();
        if (storage instanceof ZeroBitStorage) {
            return 0;
        }
        Palette<T> palette = d.chunking$palette();
        this.chunking$idCachePalette = palette;
        this.chunking$idCacheAirVal = airValue;
        this.chunking$idCacheAirId = airId;
        this.chunking$idCacheDefVal = value;
        this.chunking$idCacheDefId = newId;
        if (cw == 16 && localBaseX == 0 && chunking$isStandard4Bit(storage)) {
            long[] raw = storage.getRaw();
            long newRow = (long) newId * 0x1111111111111111L;
            long airRow = (long) airId * 0x1111111111111111L;
            int addedNonAir = 0;
            for (int y = 0; y < ch; y++) {
                int yBase = (localBaseY + y) << 4;
                for (int z = 0; z < 16; z++) {
                    int wIdx = yBase | (localBaseZ + z);
                    long cur = raw[wIdx];
                    if (cur == airRow) {
                        addedNonAir += 16;
                        raw[wIdx] = newRow;
                    } else if (cur != newRow) {
                        for (int x = 0; x < 16; x++) {
                            int prev = (int) ((cur >>> (x << 2)) & 0xFL);
                            if (prev == airId) {
                                addedNonAir++;
                            } else if (prev != newId && nonAirOverwriteHandler != null) {
                                nonAirOverwriteHandler.accept(palette.valueFor(prev));
                            }
                        }
                        raw[wIdx] = newRow;
                    }
                }
            }
            return addedNonAir;
        } else if (cw == 4 && (localBaseX & 3) == 0 && chunking$isStandard4Bit(storage)) {
            long[] raw = storage.getRaw();
            int shift = localBaseX << 2;
            long rowMask = 0xFFFFL << shift;
            long invRowMask = ~rowMask;
            long newRow = ((long) newId * 0x1111L) << shift;
            long airRow = ((long) airId * 0x1111L) << shift;
            int addedNonAir = 0;
            for (int y = 0; y < ch; y++) {
                int yBase = (localBaseY + y) << 4;
                for (int z = 0; z < 4; z++) {
                    int wIdx = yBase | (localBaseZ + z);
                    long cur = raw[wIdx];
                    long prevGrp = cur & rowMask;
                    if (prevGrp == airRow) {
                        addedNonAir += 4;
                        raw[wIdx] = (cur & invRowMask) | newRow;
                    } else if (prevGrp != newRow) {
                        for (int x = 0; x < 4; x++) {
                            int s = shift + (x << 2);
                            int prev = (int) ((cur >>> s) & 0xFL);
                            if (prev == airId) {
                                addedNonAir++;
                            } else if (prev != newId && nonAirOverwriteHandler != null) {
                                nonAirOverwriteHandler.accept(palette.valueFor(prev));
                            }
                            cur = (cur & ~(0xFL << s)) | ((long) newId << s);
                        }
                        raw[wIdx] = cur;
                    }
                }
            }
            return addedNonAir;
        } else if (cw == 8 && (localBaseX & 7) == 0 && chunking$isStandard4Bit(storage)) {
            long[] raw = storage.getRaw();
            int shift = localBaseX << 2;
            long rowMask = 0xFFFFFFFFL << shift;
            long invRowMask = ~rowMask;
            long newRow = ((long) newId * 0x11111111L) << shift;
            long airRow = ((long) airId * 0x11111111L) << shift;
            int addedNonAir = 0;
            for (int y = 0; y < ch; y++) {
                int yBase = (localBaseY + y) << 4;
                for (int z = 0; z < 8; z++) {
                    int wIdx = yBase | (localBaseZ + z);
                    long cur = raw[wIdx];
                    long prevGrp = cur & rowMask;
                    if (prevGrp == airRow) {
                        addedNonAir += 8;
                        raw[wIdx] = (cur & invRowMask) | newRow;
                    } else if (prevGrp != newRow) {
                        for (int x = 0; x < 8; x++) {
                            int s = shift + (x << 2);
                            int prev = (int) ((cur >>> s) & 0xFL);
                            if (prev == airId) {
                                addedNonAir++;
                            } else if (prev != newId && nonAirOverwriteHandler != null) {
                                nonAirOverwriteHandler.accept(palette.valueFor(prev));
                            }
                            cur = (cur & ~(0xFL << s)) | ((long) newId << s);
                        }
                        raw[wIdx] = cur;
                    }
                }
            }
            return addedNonAir;
        }
        Strategy<T> strat = this.strategy;
        int addedNonAir = 0;
        for (int y = 0; y < ch; y++) {
            int ly = localBaseY + y;
            for (int z = 0; z < cw; z++) {
                int lz = localBaseZ + z;
                for (int x = 0; x < cw; x++) {
                    int idx = strat.getIndex(localBaseX + x, ly, lz);
                    int prev = storage.getAndSet(idx, newId);
                    if (prev == airId) {
                        addedNonAir++;
                    } else if (prev != newId && nonAirOverwriteHandler != null) {
                        nonAirOverwriteHandler.accept(palette.valueFor(prev));
                    }
                }
            }
        }
        return addedNonAir;
    }

    @Unique
    @SuppressWarnings("unchecked")
    private PalettedDataAccess<T> chunking$data() {
        return (PalettedDataAccess<T>) (Object) this.data;
    }

    @Override
    public Strategy<T> chunking$strategy() {
        return this.strategy;
    }

    @Override
    public PalettedDataAccess<T> chunking$dataAccess() {
        return chunking$data();
    }

    @Override
    @SuppressWarnings("unchecked")
    public long chunking$fillMixedDensityCell(
            int localBaseX,
            int localBaseY,
            int localBaseZ,
            int cellBaseY,
            int cw,
            int ch,
            double[] fullVals,
            T defaultVal,
            T fluidVal,
            int fluidMaxExclusiveY,
            T airValue,
            Consumer<T> nonAirOverwriteHandler
    ) {
        chunking$detachIfCow();
        PalettedDataAccess<T> d = chunking$data();
        Palette<T> curPal = d.chunking$palette();
        PaletteResize<T> resize = (PaletteResize<T>) (Object) this;
        int defaultId;
        int airId;
        int fluidId = -1;
        try {
            PalettedDataAccess<T> dAfterDefault;
            if (curPal == this.chunking$idCachePalette
                    && defaultVal == this.chunking$idCacheDefVal
                    && airValue == this.chunking$idCacheAirVal) {
                defaultId = this.chunking$idCacheDefId;
                airId = this.chunking$idCacheAirId;
                dAfterDefault = d;
            } else {
                defaultId = curPal.idFor(defaultVal, resize);
                dAfterDefault = chunking$data();
                airId = dAfterDefault.chunking$palette().idFor(airValue, resize);
            }
            if (fluidVal != null && fluidVal != airValue) {
                fluidId = chunking$data().chunking$palette().idFor(fluidVal, resize);
            }
            PalettedDataAccess<T> dAfter = chunking$data();
            if (dAfter != dAfterDefault) {
                d = dAfter;
                airId = d.chunking$palette().idFor(airValue, resize);
                defaultId = d.chunking$palette().idFor(defaultVal, resize);
                if (fluidVal != null && fluidVal != airValue) {
                    fluidId = d.chunking$palette().idFor(fluidVal, resize);
                }
            } else {
                d = dAfter;
            }
        } catch (Throwable t) {
            return -1L;
        }
        BitStorage storage = d.chunking$storage();
        if (storage instanceof ZeroBitStorage) {
            return -1L;
        }
        Palette<T> palette = d.chunking$palette();
        this.chunking$idCachePalette = palette;
        this.chunking$idCacheAirVal = airValue;
        this.chunking$idCacheAirId = airId;
        this.chunking$idCacheDefVal = defaultVal;
        this.chunking$idCacheDefId = defaultId;
        if ((cw == 4 || cw == 8) && (localBaseX & (cw - 1)) == 0 && chunking$isStandard4Bit(storage)) {
            long[] raw = storage.getRaw();
            int nonEmptyAdded = 0;
            int fluidWritten = 0;
            int baseShift = localBaseX << 2;
            int strideY = cw * cw;
            for (int inY = ch - 1; inY >= 0; inY--) {
                int yBase = (localBaseY + inY) << 4;
                int rowBase = (ch - 1 - inY) * strideY;
                boolean fluidAtY = fluidId >= 0 && (cellBaseY + inY) < fluidMaxExclusiveY;
                for (int inZ = 0; inZ < cw; inZ++) {
                    int wIdx = yBase | (localBaseZ + inZ);
                    long cur = raw[wIdx];
                    long updated = cur;
                    for (int inX = 0; inX < cw; inX++) {
                        double dens = fullVals[rowBase + inX * cw + inZ];
                        int targetId;
                        boolean isSolid;
                        if (dens > 0.0D) {
                            targetId = defaultId;
                            isSolid = true;
                        } else if (fluidAtY) {
                            targetId = fluidId;
                            isSolid = false;
                        } else {
                            continue;
                        }
                        int shift = baseShift + (inX << 2);
                        int prev = (int) ((updated >>> shift) & 0xFL);
                        if (prev == airId) {
                            nonEmptyAdded++;
                            if (!isSolid) {
                                fluidWritten++;
                            }
                        } else if (prev != targetId) {
                            if (nonAirOverwriteHandler != null) {
                                nonAirOverwriteHandler.accept(palette.valueFor(prev));
                            }
                            if (!isSolid) {
                                fluidWritten++;
                            }
                        }
                        updated = (updated & ~(0xFL << shift)) | ((long) targetId << shift);
                    }
                    if (updated != cur) {
                        raw[wIdx] = updated;
                    }
                }
            }
            return ((long) fluidWritten << 32) | (nonEmptyAdded & 0xFFFFFFFFL);
        }
        Strategy<T> strat = this.strategy;
        int nonEmptyAdded = 0;
        int fluidWritten = 0;
        int cellIdx = 0;
        for (int inY = ch - 1; inY >= 0; inY--) {
            int ly = localBaseY + inY;
            boolean fluidAtY = fluidId >= 0 && (cellBaseY + inY) < fluidMaxExclusiveY;
            for (int inX = 0; inX < cw; inX++) {
                int lx = localBaseX + inX;
                for (int inZ = 0; inZ < cw; inZ++) {
                    double dens = fullVals[cellIdx++];
                    int targetId;
                    boolean isSolid;
                    if (dens > 0.0D) {
                        targetId = defaultId;
                        isSolid = true;
                    } else if (fluidAtY) {
                        targetId = fluidId;
                        isSolid = false;
                    } else {
                        continue;
                    }
                    int idx = strat.getIndex(lx, ly, localBaseZ + inZ);
                    int prev = storage.getAndSet(idx, targetId);
                    if (prev == airId) {
                        nonEmptyAdded++;
                        if (!isSolid) {
                            fluidWritten++;
                        }
                    } else if (prev != targetId) {
                        if (nonAirOverwriteHandler != null) {
                            nonAirOverwriteHandler.accept(palette.valueFor(prev));
                        }
                        if (!isSolid) {
                            fluidWritten++;
                        }
                    }
                }
            }
        }
        return ((long) fluidWritten << 32) | (nonEmptyAdded & 0xFFFFFFFFL);
    }

    @Override
    @SuppressWarnings("unchecked")
    public int chunking$writeStateCell(
            int localBaseX,
            int localBaseY,
            int localBaseZ,
            int cw,
            int ch,
            T[] cellStates,
            T defaultVal,
            T airValue,
            int[] outExtraCounts
    ) {
        chunking$detachIfCow();
        PalettedDataAccess<T> d = chunking$data();
        Palette<T> curPal = d.chunking$palette();
        PaletteResize<T> resize = (PaletteResize<T>) (Object) this;
        int airId;
        int defaultId;
        if (curPal == this.chunking$idCachePalette
                && defaultVal == this.chunking$idCacheDefVal
                && airValue == this.chunking$idCacheAirVal) {
            defaultId = this.chunking$idCacheDefId;
            airId = this.chunking$idCacheAirId;
        } else {
            try {
                airId = curPal.idFor(airValue, resize);
                d = chunking$data();
                defaultId = d.chunking$palette().idFor(defaultVal, resize);
                PalettedDataAccess<T> dAfter = chunking$data();
                if (dAfter != d) {
                    d = dAfter;
                    airId = d.chunking$palette().idFor(airValue, resize);
                    defaultId = d.chunking$palette().idFor(defaultVal, resize);
                }
            } catch (Throwable t) {
                return -1;
            }
        }
        BitStorage storage = d.chunking$storage();
        if (storage instanceof ZeroBitStorage) {
            return -1;
        }
        Palette<T> palette = d.chunking$palette();
        this.chunking$idCachePalette = palette;
        this.chunking$idCacheAirVal = airValue;
        this.chunking$idCacheAirId = airId;
        this.chunking$idCacheDefVal = defaultVal;
        this.chunking$idCacheDefId = defaultId;
        boolean fast4 = (cw == 4 || cw == 8) && (localBaseX & (cw - 1)) == 0 && chunking$isStandard4Bit(storage);
        long[] raw4 = fast4 ? storage.getRaw() : null;
        Strategy<T> strat = this.strategy;
        T lastVal = defaultVal;
        int lastId = defaultId;
        boolean defaultHasExtra = defaultVal instanceof net.minecraft.world.level.block.state.BlockState defBs
                && (defBs.isRandomlyTicking() || !defBs.getFluidState().isEmpty());
        int addedNonAir = 0;
        int tickingAdded = 0;
        int fluidAdded = 0;
        int tickingFluidAdded = 0;
        if (fast4) {
            int strideY = cw * cw;
            for (int inY = ch - 1; inY >= 0; inY--) {
                int ly = localBaseY + inY;
                int yBase = ly << 4;
                int rowBase = (ch - 1 - inY) * strideY;
                for (int inZ = 0; inZ < cw; inZ++) {
                    int wIdx = yBase | (localBaseZ + inZ);
                    long cur = fast4 ? raw4[wIdx] : 0L;
                    long updated = cur;
                    for (int inX = 0; inX < cw; inX++) {
                        T val = cellStates[rowBase + inX * cw + inZ];
                        if (val == null || val == airValue) {
                            continue;
                        }
                        int id;
                        if (val == defaultVal) {
                            id = defaultId;
                        } else if (val == lastVal) {
                            id = lastId;
                        } else {
                            if (fast4 && updated != cur) {
                                raw4[wIdx] = updated;
                                cur = updated;
                            }
                            id = palette.idFor(val, resize);
                            try {
                                PalettedDataAccess<T> dAfter = chunking$data();
                                if (dAfter != d) {
                                    d = dAfter;
                                    palette = d.chunking$palette();
                                    storage = d.chunking$storage();
                                    fast4 = (cw == 4 || cw == 8) && (localBaseX & (cw - 1)) == 0 && chunking$isStandard4Bit(storage);
                                    raw4 = fast4 ? storage.getRaw() : null;
                                    airId = palette.idFor(airValue, resize);
                                    defaultId = palette.idFor(defaultVal, resize);
                                    id = palette.idFor(val, resize);
                                    this.chunking$idCachePalette = palette;
                                    this.chunking$idCacheAirVal = airValue;
                                    this.chunking$idCacheAirId = airId;
                                    this.chunking$idCacheDefVal = defaultVal;
                                    this.chunking$idCacheDefId = defaultId;
                                    if (fast4) {
                                        cur = raw4[wIdx];
                                        updated = cur;
                                    }
                                }
                            } catch (Throwable t) {
                                return -1;
                            }
                            lastVal = val;
                            lastId = id;
                        }
                        int prev;
                        if (fast4) {
                            int shift = (localBaseX + inX) << 2;
                            prev = (int) ((updated >>> shift) & 0xFL);
                            updated = (updated & ~(0xFL << shift)) | ((long) id << shift);
                        } else {
                            prev = storage.getAndSet(strat.getIndex(localBaseX + inX, ly, localBaseZ + inZ), id);
                        }
                        if (prev == airId) {
                            if (val instanceof net.minecraft.world.level.block.state.BlockState bs) {
                                if (!bs.isAir()) {
                                    addedNonAir++;
                                }
                                if (defaultHasExtra || val != defaultVal) {
                                    if (bs.isRandomlyTicking()) {
                                        tickingAdded++;
                                    }
                                    net.minecraft.world.level.material.FluidState fs = bs.getFluidState();
                                    if (!fs.isEmpty()) {
                                        fluidAdded++;
                                        if (fs.isRandomlyTicking()) {
                                            tickingFluidAdded++;
                                        }
                                    }
                                }
                            } else {
                                addedNonAir++;
                            }
                        } else if (prev != id) {
                            boolean newIsAir = val instanceof net.minecraft.world.level.block.state.BlockState bsNew && bsNew.isAir();
                            T prevVal = palette.valueFor(prev);
                            if (prevVal instanceof net.minecraft.world.level.block.state.BlockState oldBs) {
                                if (oldBs.isAir()) {
                                    if (!newIsAir) {
                                        addedNonAir++;
                                    }
                                } else {
                                    if (newIsAir) {
                                        addedNonAir--;
                                    }
                                    if (oldBs.isRandomlyTicking()) {
                                        tickingAdded--;
                                    }
                                    net.minecraft.world.level.material.FluidState oldFs = oldBs.getFluidState();
                                    if (!oldFs.isEmpty()) {
                                        fluidAdded--;
                                        if (oldFs.isRandomlyTicking()) {
                                            tickingFluidAdded--;
                                        }
                                    }
                                }
                            }
                            if (val instanceof net.minecraft.world.level.block.state.BlockState bs) {
                                if (bs.isRandomlyTicking()) {
                                    tickingAdded++;
                                }
                                net.minecraft.world.level.material.FluidState fs = bs.getFluidState();
                                if (!fs.isEmpty()) {
                                    fluidAdded++;
                                    if (fs.isRandomlyTicking()) {
                                        tickingFluidAdded++;
                                    }
                                }
                            }
                        }
                    }
                    if (fast4 && updated != cur) {
                        raw4[wIdx] = updated;
                    }
                }
            }
        } else {
            int cellIdx = 0;
            for (int inY = ch - 1; inY >= 0; inY--) {
                int ly = localBaseY + inY;
                for (int inX = 0; inX < cw; inX++) {
                    int lx = localBaseX + inX;
                    for (int inZ = 0; inZ < cw; inZ++) {
                        T val = cellStates[cellIdx++];
                        if (val == null || val == airValue) {
                            continue;
                        }
                        int id;
                        if (val == defaultVal) {
                            id = defaultId;
                        } else if (val == lastVal) {
                            id = lastId;
                        } else {
                            id = palette.idFor(val, resize);
                            try {
                                PalettedDataAccess<T> dAfter = chunking$data();
                                if (dAfter != d) {
                                    d = dAfter;
                                    palette = d.chunking$palette();
                                    storage = d.chunking$storage();
                                    airId = palette.idFor(airValue, resize);
                                    defaultId = palette.idFor(defaultVal, resize);
                                    id = palette.idFor(val, resize);
                                }
                            } catch (Throwable t) {
                                return -1;
                            }
                            lastVal = val;
                            lastId = id;
                        }
                        int idx = strat.getIndex(lx, ly, localBaseZ + inZ);
                        int prev = storage.getAndSet(idx, id);
                        if (prev == airId) {
                            if (val instanceof net.minecraft.world.level.block.state.BlockState bs) {
                                if (!bs.isAir()) {
                                    addedNonAir++;
                                }
                                if (defaultHasExtra || val != defaultVal) {
                                    if (bs.isRandomlyTicking()) {
                                        tickingAdded++;
                                    }
                                    net.minecraft.world.level.material.FluidState fs = bs.getFluidState();
                                    if (!fs.isEmpty()) {
                                        fluidAdded++;
                                        if (fs.isRandomlyTicking()) {
                                            tickingFluidAdded++;
                                        }
                                    }
                                }
                            } else {
                                addedNonAir++;
                            }
                        } else if (prev != id) {
                            boolean newIsAir = val instanceof net.minecraft.world.level.block.state.BlockState bsNew && bsNew.isAir();
                            T prevVal = palette.valueFor(prev);
                            if (prevVal instanceof net.minecraft.world.level.block.state.BlockState oldBs) {
                                if (oldBs.isAir()) {
                                    if (!newIsAir) {
                                        addedNonAir++;
                                    }
                                } else {
                                    if (newIsAir) {
                                        addedNonAir--;
                                    }
                                    if (oldBs.isRandomlyTicking()) {
                                        tickingAdded--;
                                    }
                                    net.minecraft.world.level.material.FluidState oldFs = oldBs.getFluidState();
                                    if (!oldFs.isEmpty()) {
                                        fluidAdded--;
                                        if (oldFs.isRandomlyTicking()) {
                                            tickingFluidAdded--;
                                        }
                                    }
                                }
                            }
                            if (val instanceof net.minecraft.world.level.block.state.BlockState bs) {
                                if (bs.isRandomlyTicking()) {
                                    tickingAdded++;
                                }
                                net.minecraft.world.level.material.FluidState fs = bs.getFluidState();
                                if (!fs.isEmpty()) {
                                    fluidAdded++;
                                    if (fs.isRandomlyTicking()) {
                                        tickingFluidAdded++;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        outExtraCounts[0] = tickingAdded;
        outExtraCounts[1] = fluidAdded;
        outExtraCounts[2] = tickingFluidAdded;
        return addedNonAir;
    }

    @Override
    @SuppressWarnings("unchecked")
    public long chunking$fillSectionFromDensityF32(
            float[] vals,
            int sizeY,
            int yStart,
            T solidVal,
            T nonSolidVal,
            T airVal,
            net.minecraft.world.level.levelgen.Heightmap oceanFloor,
            net.minecraft.world.level.levelgen.Heightmap worldSurface,
            long[] oceanDone,
            long[] surfDone,
            int secBaseY
    ) {
        chunking$detachIfCow();
        PalettedDataAccess<T> d = chunking$data();
        if (!(d.chunking$storage() instanceof ZeroBitStorage) || d.chunking$palette().valueFor(0) != airVal) {
            return -1L;
        }
        boolean hasFluid = nonSolidVal != airVal;
        PaletteResize<T> resize = (PaletteResize<T>) (Object) this;
        try {
            d.chunking$palette().idFor(airVal, resize);
            chunking$data().chunking$palette().idFor(solidVal, resize);
            if (hasFluid) {
                chunking$data().chunking$palette().idFor(nonSolidVal, resize);
            }
            d = chunking$data();
        } catch (Throwable t) {
            return -1L;
        }
        BitStorage storage = d.chunking$storage();
        if (!chunking$isStandard4Bit(storage)) {
            return -1L;
        }
        Palette<T> pal = d.chunking$palette();
        int airId = pal.idFor(airVal, resize);
        int solidId = pal.idFor(solidVal, resize);
        int fluidId = hasFluid ? pal.idFor(nonSolidVal, resize) : airId;
        if (chunking$data() != d) {
            return -1L;
        }
        this.chunking$idCachePalette = pal;
        this.chunking$idCacheAirVal = airVal;
        this.chunking$idCacheAirId = airId;
        this.chunking$idCacheDefVal = solidVal;
        this.chunking$idCacheDefId = solidId;

        net.minecraft.world.level.block.state.BlockState solidState = (net.minecraft.world.level.block.state.BlockState) solidVal;
        net.minecraft.world.level.block.state.BlockState nonSolidState = (net.minecraft.world.level.block.state.BlockState) nonSolidVal;
        long[] raw = storage.getRaw();
        int strideX = 16 * sizeY;
        int solidCount = 0;
        int fluidCount = 0;

        boolean doHm = (oceanFloor != null || worldSurface != null);
        for (int yi = 15; yi >= 0; yi--) {
            int by = secBaseY + yi;
            int yBase = yi << 4;
            for (int zi = 0; zi < 16; zi++) {
                int rowOff = zi * sizeY + yStart + yi;
                long word = 0L;
                if (!doHm) {
                    if (!hasFluid) {
                        for (int xi = 0; xi < 16; xi++) {
                            if (vals[xi * strideX + rowOff] > 0.0F) {
                                word |= ((long) solidId) << (xi << 2);
                                solidCount++;
                            } else if (airId != 0) {
                                word |= ((long) airId) << (xi << 2);
                            }
                        }
                    } else {
                        for (int xi = 0; xi < 16; xi++) {
                            boolean isSolid = vals[xi * strideX + rowOff] > 0.0F;
                            word |= ((long) (isSolid ? solidId : fluidId)) << (xi << 2);
                            if (isSolid) {
                                solidCount++;
                            } else {
                                fluidCount++;
                            }
                        }
                    }
                    raw[yBase | zi] = word;
                    continue;
                }
                int wordIdx = zi >>> 2;
                int shift16 = (zi & 3) << 4;
                int rowPending = (int) (((~(oceanDone[wordIdx] & surfDone[wordIdx])) >>> shift16) & 0xFFFFL);
                if (!hasFluid) {
                    for (int xi = 0; xi < 16; xi++) {
                        if (vals[xi * strideX + rowOff] > 0.0F) {
                            word |= ((long) solidId) << (xi << 2);
                            solidCount++;
                            if ((rowPending & (1 << xi)) != 0) {
                                long bit = 1L << (shift16 + xi);
                                if (oceanFloor != null && (oceanDone[wordIdx] & bit) == 0L && oceanFloor.update(xi, by, zi, solidState)) {
                                    oceanDone[wordIdx] |= bit;
                                }
                                if (worldSurface != null && (surfDone[wordIdx] & bit) == 0L && worldSurface.update(xi, by, zi, solidState)) {
                                    surfDone[wordIdx] |= bit;
                                }
                            }
                        } else if (airId != 0) {
                            word |= ((long) airId) << (xi << 2);
                        }
                    }
                } else {
                    for (int xi = 0; xi < 16; xi++) {
                        boolean isSolid = vals[xi * strideX + rowOff] > 0.0F;
                        int id = isSolid ? solidId : fluidId;
                        word |= ((long) id) << (xi << 2);
                        if (isSolid) {
                            solidCount++;
                        } else {
                            fluidCount++;
                        }
                        if ((rowPending & (1 << xi)) != 0) {
                            net.minecraft.world.level.block.state.BlockState st = isSolid ? solidState : nonSolidState;
                            long bit = 1L << (shift16 + xi);
                            if (oceanFloor != null && (oceanDone[wordIdx] & bit) == 0L && oceanFloor.update(xi, by, zi, st)) {
                                oceanDone[wordIdx] |= bit;
                            }
                            if (worldSurface != null && (surfDone[wordIdx] & bit) == 0L && worldSurface.update(xi, by, zi, st)) {
                                surfDone[wordIdx] |= bit;
                            }
                        }
                    }
                }
                raw[yBase | zi] = word;
            }
        }
        return ((long) fluidCount << 32) | ((solidCount + fluidCount) & 0xFFFFFFFFL);
    }

    @Override
    @SuppressWarnings("unchecked")
    public boolean chunking$fillAquiferSectionFromDensityF32(
            float[] vals,
            int sizeY,
            int yStart,
            T defaultBlock,
            T airState,
            T waterState,
            T lavaState,
            net.minecraft.world.level.levelgen.Aquifer aquifer,
            boolean airAboveSkip,
            int skipAboveY,
            net.minecraft.world.level.levelgen.Heightmap oceanFloor,
            net.minecraft.world.level.levelgen.Heightmap worldSurface,
            long[] oceanDone,
            long[] surfDone,
            net.minecraft.world.level.chunk.ChunkAccess chunk,
            net.minecraft.core.BlockPos.MutableBlockPos mutPos,
            int minBX,
            int secBaseY,
            int minBZ,
            int[] outCounts
    ) {
        chunking$detachIfCow();
        PalettedDataAccess<T> d = chunking$data();
        if (!(d.chunking$storage() instanceof ZeroBitStorage) || d.chunking$palette().valueFor(0) != airState) {
            return false;
        }
        PaletteResize<T> resize = (PaletteResize<T>) (Object) this;
        try {
            d.chunking$palette().idFor(airState, resize);
            chunking$data().chunking$palette().idFor(defaultBlock, resize);
            d = chunking$data();
        } catch (Throwable t) {
            return false;
        }
        BitStorage storage = d.chunking$storage();
        if (!chunking$isStandard4Bit(storage)) {
            return false;
        }
        Palette<T> pal = d.chunking$palette();
        int airId = pal.idFor(airState, resize);
        if (airId != 0 || chunking$data() != d) {
            return false;
        }
        int solidId = pal.idFor(defaultBlock, resize);
        if (chunking$data() != d) {
            return false;
        }
        this.chunking$idCachePalette = pal;
        this.chunking$idCacheAirVal = airState;
        this.chunking$idCacheAirId = 0;
        this.chunking$idCacheDefVal = defaultBlock;
        this.chunking$idCacheDefId = solidId;

        net.minecraft.world.level.block.state.BlockState defBs = (net.minecraft.world.level.block.state.BlockState) defaultBlock;
        net.minecraft.world.level.block.state.BlockState waterBs = (net.minecraft.world.level.block.state.BlockState) waterState;
        net.minecraft.world.level.block.state.BlockState lavaBs = (net.minecraft.world.level.block.state.BlockState) lavaState;
        boolean lavaBlockTick = lavaBs.isRandomlyTicking();
        boolean lavaFluidTick = lavaBs.getFluidState().isRandomlyTicking();

        long[] raw = storage.getRaw();
        long[] zRaw = new long[16];
        boolean fast4 = true;
        int waterId = -1;
        int lavaId = -1;
        int strideX = 16 * sizeY;
        int nonEmpty = 0;
        int tickingBlock = 0;
        int fluidCount = 0;
        int tickingFluid = 0;

        boolean doHm = (oceanFloor != null || worldSurface != null);
        com.chunking.engine.worldgen.noise.Aquifer263Access fastAq =
                (aquifer instanceof com.chunking.engine.worldgen.noise.Aquifer263Access a) ? a : null;
        net.minecraft.world.level.block.state.BlockState ncSolid = net.minecraft.world.level.levelgen.NoiseColumn.SOLID;
        net.minecraft.world.level.block.state.BlockState ncAir = net.minecraft.world.level.levelgen.NoiseColumn.AIR;
        for (int zi = 0; zi < 16; zi++) {
            int bz = minBZ + zi;
            int zOff = zi * sizeY + yStart;
            int colBase = zi << 4;
            if (fast4) {
                Arrays.fill(zRaw, 0L);
            }
            for (int xi = 0; xi < 16; xi++) {
                int bx = minBX + xi;
                int xzOff = xi * strideX + zOff;
                int col = colBase | xi;
                long bit = 1L << (col & 63);
                int wordIdx = col >>> 6;
                boolean oDone = !doHm || oceanFloor == null || (oceanDone[wordIdx] & bit) != 0L;
                boolean sDone = !doHm || worldSurface == null || (surfDone[wordIdx] & bit) != 0L;
                int shift = xi << 2;
                long solidBits = ((long) solidId) << shift;
                long waterBits = waterId >= 0 ? ((long) waterId) << shift : 0L;
                long lavaBits = lavaId >= 0 ? ((long) lavaId) << shift : 0L;

                for (int yi = 15; yi >= 0; yi--) {
                    int by = secBaseY + yi;
                    float dv = vals[xzOff + yi];
                    net.minecraft.world.level.block.state.BlockState state;
                    boolean schedFluid = false;
                    int wId = -1;
                    long wBits = 0L;
                    if (dv > 0.0F) {
                        if (oDone && sDone && fast4) {
                            zRaw[yi] |= solidBits;
                            nonEmpty++;
                            continue;
                        }
                        state = defBs;
                        wId = solidId;
                        wBits = solidBits;
                        nonEmpty++;
                    } else if (airAboveSkip && by > skipAboveY) {
                        continue;
                    } else {
                        state = (fastAq != null)
                                ? fastAq.chunking$computeSubstanceFast(bx, by, bz, dv)
                                : aquifer.computeSubstance(bx, by, bz, dv);
                        if (state == null || state == ncSolid) {
                            if (oDone && sDone && fast4) {
                                zRaw[yi] |= solidBits;
                                nonEmpty++;
                                continue;
                            }
                            state = defBs;
                            wId = solidId;
                            wBits = solidBits;
                            nonEmpty++;
                        } else if (state == airState || state == ncAir) {
                            continue;
                        } else {
                            schedFluid = (fastAq != null)
                                    ? fastAq.chunking$shouldScheduleFluidUpdateFast()
                                    : aquifer.shouldScheduleFluidUpdate();
                            if (state == waterBs) {
                                if (waterId < 0) {
                                    if (fast4) {
                                        for (int fy = 0; fy < 16; fy++) {
                                            raw[(fy << 4) | zi] = zRaw[fy];
                                        }
                                    }
                                    waterId = pal.idFor(waterState, resize);
                                    PalettedDataAccess<T> dAfter = chunking$data();
                                    if (dAfter != d) {
                                        d = dAfter;
                                        pal = d.chunking$palette();
                                        storage = d.chunking$storage();
                                        fast4 = chunking$isStandard4Bit(storage);
                                        raw = fast4 ? storage.getRaw() : null;
                                        if (fast4) {
                                            for (int fy = 0; fy < 16; fy++) {
                                                zRaw[fy] = raw[(fy << 4) | zi];
                                            }
                                        }
                                        solidId = pal.idFor(defaultBlock, resize);
                                        waterId = pal.idFor(waterState, resize);
                                        if (lavaId >= 0) lavaId = pal.idFor(lavaState, resize);
                                        solidBits = ((long) solidId) << shift;
                                        lavaBits = lavaId >= 0 ? ((long) lavaId) << shift : 0L;
                                        this.chunking$idCachePalette = pal;
                                        this.chunking$idCacheDefId = solidId;
                                    }
                                    waterBits = ((long) waterId) << shift;
                                }
                                wId = waterId;
                                wBits = waterBits;
                                nonEmpty++;
                                fluidCount++;
                            } else if (state == lavaBs) {
                                if (lavaId < 0) {
                                    if (fast4) {
                                        for (int fy = 0; fy < 16; fy++) {
                                            raw[(fy << 4) | zi] = zRaw[fy];
                                        }
                                    }
                                    lavaId = pal.idFor(lavaState, resize);
                                    PalettedDataAccess<T> dAfter = chunking$data();
                                    if (dAfter != d) {
                                        d = dAfter;
                                        pal = d.chunking$palette();
                                        storage = d.chunking$storage();
                                        fast4 = chunking$isStandard4Bit(storage);
                                        raw = fast4 ? storage.getRaw() : null;
                                        if (fast4) {
                                            for (int fy = 0; fy < 16; fy++) {
                                                zRaw[fy] = raw[(fy << 4) | zi];
                                            }
                                        }
                                        solidId = pal.idFor(defaultBlock, resize);
                                        lavaId = pal.idFor(lavaState, resize);
                                        if (waterId >= 0) waterId = pal.idFor(waterState, resize);
                                        solidBits = ((long) solidId) << shift;
                                        waterBits = waterId >= 0 ? ((long) waterId) << shift : 0L;
                                        this.chunking$idCachePalette = pal;
                                        this.chunking$idCacheDefId = solidId;
                                    }
                                    lavaBits = ((long) lavaId) << shift;
                                }
                                wId = lavaId;
                                wBits = lavaBits;
                                nonEmpty++;
                                fluidCount++;
                                if (lavaBlockTick) tickingBlock++;
                                if (lavaFluidTick) tickingFluid++;
                            } else {
                                if (fast4) {
                                    for (int fy = 0; fy < 16; fy++) {
                                        raw[(fy << 4) | zi] = zRaw[fy];
                                    }
                                }
                                wId = pal.idFor((T) state, resize);
                                PalettedDataAccess<T> dAfter = chunking$data();
                                if (dAfter != d) {
                                    d = dAfter;
                                    pal = d.chunking$palette();
                                    storage = d.chunking$storage();
                                    fast4 = chunking$isStandard4Bit(storage);
                                    raw = fast4 ? storage.getRaw() : null;
                                    if (fast4) {
                                        for (int fy = 0; fy < 16; fy++) {
                                            zRaw[fy] = raw[(fy << 4) | zi];
                                        }
                                    }
                                    solidId = pal.idFor(defaultBlock, resize);
                                    if (waterId >= 0) waterId = pal.idFor(waterState, resize);
                                    if (lavaId >= 0) lavaId = pal.idFor(lavaState, resize);
                                    wId = pal.idFor((T) state, resize);
                                    solidBits = ((long) solidId) << shift;
                                    waterBits = waterId >= 0 ? ((long) waterId) << shift : 0L;
                                    lavaBits = lavaId >= 0 ? ((long) lavaId) << shift : 0L;
                                    this.chunking$idCachePalette = pal;
                                    this.chunking$idCacheDefId = solidId;
                                }
                                wBits = ((long) wId) << shift;
                                if (!state.isAir()) {
                                    nonEmpty++;
                                    if (state.isRandomlyTicking()) tickingBlock++;
                                }
                                net.minecraft.world.level.material.FluidState fs = state.getFluidState();
                                if (!fs.isEmpty()) {
                                    fluidCount++;
                                    if (fs.isRandomlyTicking()) tickingFluid++;
                                }
                            }
                        }
                    }

                    if (fast4) {
                        zRaw[yi] |= wBits;
                    } else {
                        storage.set((yi << 8) | (zi << 4) | xi, wId);
                    }
                    if (!oDone && oceanFloor.update(xi, by, zi, state)) {
                        oDone = true;
                        oceanDone[wordIdx] |= bit;
                    }
                    if (!sDone && worldSurface.update(xi, by, zi, state)) {
                        sDone = true;
                        surfDone[wordIdx] |= bit;
                    }
                    if (schedFluid && !state.getFluidState().isEmpty()) {
                        chunk.markPosForPostProcessing(mutPos.set(bx, by, bz));
                    }
                }
            }
            if (fast4) {
                for (int fy = 0; fy < 16; fy++) {
                    raw[(fy << 4) | zi] = zRaw[fy];
                }
            }
        }
        outCounts[0] = nonEmpty;
        outCounts[1] = tickingBlock;
        outCounts[2] = fluidCount;
        outCounts[3] = tickingFluid;
        return true;
    }
}
