package com.chunking.engine.client.mixin.render;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.scheduler.FrameGuard;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Arrays;

// Caches the (2 * radius + 1)^2 heightmap and precipitation grid per camera block every 4 game ticks
// and reuses a BlockPos.MutableBlockPos in WeatherEffectRenderer.extractRenderState.
@Mixin(WeatherEffectRenderer.class)
public abstract class WeatherEffectRendererMixin {
    // Non-static @Unique fields must have no inline initializers (JEP 513 / Mixin 0.8.7).
    @Unique
    private BlockPos.MutableBlockPos chunking$weatherPos;
    @Unique
    private int[] chunking$heightCache;
    @Unique
    private Biome.Precipitation[] chunking$precipCache;
    @Unique
    private int chunking$cacheCamX;
    @Unique
    private int chunking$cacheCamY;
    @Unique
    private int chunking$cacheCamZ;
    @Unique
    private int chunking$cacheRadius;
    @Unique
    private long chunking$cacheTickBucket;
    @Unique
    private boolean chunking$cacheValid;
    @Unique
    private ClientLevel chunking$cacheLevel;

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
            return;
        }
        int radius = Minecraft.getInstance().options.weatherRadius().get();
        if (FrameGuard.get().isIntegratedGpu() && radius > 6) {
            radius = 6;
        }
        int camX = Mth.floor(cameraPos.x);
        int camY = Mth.floor(cameraPos.y);
        int camZ = Mth.floor(cameraPos.z);
        long tickBucket = level.getGameTime() >> 2;
        int side = (radius << 1) + 1;
        int cells = side * side;
        if (!this.chunking$cacheValid
                || this.chunking$cacheLevel != level
                || this.chunking$cacheCamX != camX
                || this.chunking$cacheCamY != camY
                || this.chunking$cacheCamZ != camZ
                || this.chunking$cacheRadius != radius
                || this.chunking$cacheTickBucket != tickBucket
                || this.chunking$heightCache == null
                || this.chunking$heightCache.length < cells) {
            if (this.chunking$heightCache == null || this.chunking$heightCache.length < cells) {
                this.chunking$heightCache = new int[cells];
                this.chunking$precipCache = new Biome.Precipitation[cells];
            }
            Arrays.fill(this.chunking$heightCache, 0, cells, Integer.MIN_VALUE);
            Arrays.fill(this.chunking$precipCache, 0, cells, null);
            this.chunking$cacheLevel = level;
            this.chunking$cacheCamX = camX;
            this.chunking$cacheCamY = camY;
            this.chunking$cacheCamZ = camZ;
            this.chunking$cacheRadius = radius;
            this.chunking$cacheTickBucket = tickBucket;
            this.chunking$cacheValid = true;
        }
    }

    @WrapOperation(
            method = "extractRenderState",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/OptionInstance;get()Ljava/lang/Object;"
            )
    )
    private Object chunking$clampIgpuWeatherRadius(OptionInstance<?> opt, Operation<Object> original) {
        Object val = original.call(opt);
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS
                && FrameGuard.get().isIntegratedGpu()
                && val instanceof Integer r
                && r > 6) {
            return Integer.valueOf(6);
        }
        return val;
    }

    @Redirect(
            method = "extractRenderState",
            at = @At(value = "NEW", target = "net/minecraft/core/BlockPos$MutableBlockPos")
    )
    private BlockPos.MutableBlockPos chunking$reuseWeatherPos() {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            BlockPos.MutableBlockPos pos = this.chunking$weatherPos;
            if (pos == null) {
                pos = new BlockPos.MutableBlockPos();
                this.chunking$weatherPos = pos;
            }
            return pos;
        }
        return new BlockPos.MutableBlockPos();
    }

    @Unique
    private int chunking$weatherCellIndex(int x, int z) {
        int r = this.chunking$cacheRadius;
        int dx = x - this.chunking$cacheCamX + r;
        int dz = z - this.chunking$cacheCamZ + r;
        int side = (r << 1) + 1;
        if (dx < 0 || dz < 0 || dx >= side || dz >= side) {
            return -1;
        }
        return dz * side + dx;
    }

    @Redirect(
            method = "extractRenderState",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/multiplayer/ClientLevel;getHeight(Lnet/minecraft/world/level/levelgen/Heightmap$Types;II)I"
            )
    )
    private int chunking$cachedWeatherHeight(ClientLevel level, Heightmap.Types type, int x, int z) {
        if (this.chunking$cacheValid) {
            int idx = chunking$weatherCellIndex(x, z);
            if (idx >= 0) {
                int cached = this.chunking$heightCache[idx];
                if (cached != Integer.MIN_VALUE) {
                    return cached;
                }
                int h = level.getHeight(type, x, z);
                this.chunking$heightCache[idx] = h;
                return h;
            }
        }
        return level.getHeight(type, x, z);
    }

    @Redirect(
            method = "extractRenderState",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/multiplayer/ClientLevel;getPrecipitationAt(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/biome/Biome$Precipitation;"
            )
    )
    private Biome.Precipitation chunking$cachedWeatherPrecip(ClientLevel level, BlockPos pos) {
        if (this.chunking$cacheValid) {
            int idx = chunking$weatherCellIndex(pos.getX(), pos.getZ());
            if (idx >= 0) {
                Biome.Precipitation cached = this.chunking$precipCache[idx];
                if (cached != null) {
                    return cached;
                }
                Biome.Precipitation p = level.getPrecipitationAt(pos);
                this.chunking$precipCache[idx] = p;
                return p;
            }
        }
        return level.getPrecipitationAt(pos);
    }
}
