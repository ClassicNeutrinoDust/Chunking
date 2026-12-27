package com.chunking.engine.client.mixin.render;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.scheduler.FrameGuard;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Arrays;

// Caches heightmap and precipitation columns in a 32x32 toroidal ring buffer keyed by packed (x, z)
// and 4-tick game-time bucket (decoupled from camY), and reuses a BlockPos.MutableBlockPos.
@Mixin(WeatherEffectRenderer.class)
public abstract class WeatherEffectRendererMixin {
    @Unique
    private static final int CHUNKING$RING_SIDE = 32;
    @Unique
    private static final int CHUNKING$RING_MASK = CHUNKING$RING_SIDE - 1;
    @Unique
    private static final int CHUNKING$RING_SIZE = CHUNKING$RING_SIDE * CHUNKING$RING_SIDE;

    // Non-static @Unique fields must have no inline initializers (JEP 513 / Mixin 0.8.7).
    @Unique
    private BlockPos.MutableBlockPos chunking$weatherPos;
    @Unique
    private long[] chunking$posKeyCache;
    @Unique
    private long[] chunking$precipKeyCache;
    @Unique
    private long[] chunking$tickCache;
    @Unique
    private int[] chunking$heightCache;
    @Unique
    private Biome.Precipitation[] chunking$precipCache;
    @Unique
    private long chunking$currentTickBucket;
    @Unique
    private boolean chunking$cacheValid;
    @Unique
    private java.lang.ref.WeakReference<ClientLevel> chunking$cacheLevel;

    @Inject(method = "extractRenderState", at = @At("HEAD"))
    private void chunking$prepareWeatherCache(
            ClientLevel level,
            float partialTick,
            Vec3 cameraPos,
            WeatherRenderState renderState,
            CallbackInfo ci
    ) {
        if (!ModConfig.CLIENT_FPS_OPTIMIZATIONS || level == null || level.getRainLevel(partialTick) <= 0.0F) {
            this.chunking$cacheValid = false;
            this.chunking$cacheLevel = null;
            return;
        }
        if (this.chunking$posKeyCache == null) {
            this.chunking$posKeyCache = new long[CHUNKING$RING_SIZE];
            this.chunking$precipKeyCache = new long[CHUNKING$RING_SIZE];
            this.chunking$tickCache = new long[CHUNKING$RING_SIZE];
            this.chunking$heightCache = new int[CHUNKING$RING_SIZE];
            this.chunking$precipCache = new Biome.Precipitation[CHUNKING$RING_SIZE];
            Arrays.fill(this.chunking$tickCache, Long.MIN_VALUE);
        }
        java.lang.ref.WeakReference<ClientLevel> ref = this.chunking$cacheLevel;
        if (!this.chunking$cacheValid || ref == null || ref.get() != level) {
            Arrays.fill(this.chunking$tickCache, Long.MIN_VALUE);
            this.chunking$cacheLevel = new java.lang.ref.WeakReference<>(level);
            this.chunking$cacheValid = true;
        }
        this.chunking$currentTickBucket = level.getGameTime() >> 2;
    }

    @WrapOperation(
            method = "extractRenderState",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/OptionInstance;get()Ljava/lang/Object;"
            )
    )
    private Object chunking$clampWeatherRadius(OptionInstance<?> opt, Operation<Object> original) {
        Object val = original.call(opt);
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS
                && FrameGuard.get().isIntegratedGpu()
                && val instanceof Integer r
                && r > 6) {
            return Integer.valueOf(6);
        }
        return val;
    }

    @WrapOperation(
            method = "extractRenderState",
            at = @At(value = "NEW", target = "net/minecraft/core/BlockPos$MutableBlockPos")
    )
    private BlockPos.MutableBlockPos chunking$reuseWeatherPos(Operation<BlockPos.MutableBlockPos> original) {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            BlockPos.MutableBlockPos pos = this.chunking$weatherPos;
            if (pos == null) {
                pos = original.call();
                this.chunking$weatherPos = pos;
            }
            return pos;
        }
        return original.call();
    }

    @Unique
    private int chunking$prepareRingSlot(int x, int z) {
        int idx = ((z & CHUNKING$RING_MASK) << 5) | (x & CHUNKING$RING_MASK);
        long key = ((long) x << 32) | (z & 0xFFFFFFFFL);
        long bucket = this.chunking$currentTickBucket;
        if (this.chunking$tickCache[idx] != bucket || this.chunking$posKeyCache[idx] != key) {
            this.chunking$posKeyCache[idx] = key;
            this.chunking$precipKeyCache[idx] = Long.MIN_VALUE;
            this.chunking$tickCache[idx] = bucket;
            this.chunking$heightCache[idx] = Integer.MIN_VALUE;
            this.chunking$precipCache[idx] = null;
        }
        return idx;
    }

    @WrapOperation(
            method = "extractRenderState",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/multiplayer/ClientLevel;getHeight(Lnet/minecraft/world/level/levelgen/Heightmap$Types;II)I"
            )
    )
    private int chunking$cachedWeatherHeight(
            ClientLevel level,
            Heightmap.Types type,
            int x,
            int z,
            Operation<Integer> original
    ) {
        if (this.chunking$cacheValid) {
            int idx = chunking$prepareRingSlot(x, z);
            int cached = this.chunking$heightCache[idx];
            if (cached != Integer.MIN_VALUE) {
                return cached;
            }
            int h = original.call(level, type, x, z);
            this.chunking$heightCache[idx] = h;
            return h;
        }
        return original.call(level, type, x, z);
    }

    @WrapOperation(
            method = "extractRenderState",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/multiplayer/ClientLevel;getPrecipitationAt(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/biome/Biome$Precipitation;"
            )
    )
    private Biome.Precipitation chunking$cachedWeatherPrecip(
            ClientLevel level,
            BlockPos pos,
            Operation<Biome.Precipitation> original
    ) {
        if (this.chunking$cacheValid) {
            int x = pos.getX();
            int yBucket = pos.getY() >> 2;
            int z = pos.getZ();
            int idx = chunking$prepareRingSlot(x, z);
            long precipKey = (((long) x & 0x3FFFFFL) << 42)
                    | (((long) z & 0x3FFFFFL) << 20)
                    | ((long) yBucket & 0xFFFFFL);
            if (this.chunking$precipKeyCache[idx] == precipKey) {
                Biome.Precipitation cached = this.chunking$precipCache[idx];
                if (cached != null) {
                    return cached;
                }
            }
            Biome.Precipitation p = original.call(level, pos);
            this.chunking$precipKeyCache[idx] = precipKey;
            this.chunking$precipCache[idx] = p;
            return p;
        }
        return original.call(level, pos);
    }
}
