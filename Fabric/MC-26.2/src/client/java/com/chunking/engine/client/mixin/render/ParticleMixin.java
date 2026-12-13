package com.chunking.engine.client.mixin.render;

import com.chunking.engine.base.config.ModConfig;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import net.minecraft.core.BlockPos;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.Mth;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// Caches packed light coordinates per particle for up to 4 ticks at the same block position and reuses
// a thread-local BlockPos.MutableBlockPos to avoid per-frame allocations.
@Mixin(Particle.class)
public abstract class ParticleMixin {
    @Shadow
    @Final
    protected ClientLevel level;

    @Shadow
    protected double x;

    @Shadow
    protected double y;

    @Shadow
    protected double z;

    @Shadow
    protected int age;

    @Unique
    private static final int CHUNKING$FULL_BLOCK_LIGHT = 15728640;

    @Unique
    private static final ThreadLocal<BlockPos.MutableBlockPos> CHUNKING$LIGHT_POS_TL =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    // Non-static @Unique fields must have no inline initializers (JEP 513 / Mixin 0.8.7).
    @Unique
    private boolean chunking$hasCachedLight;
    @Unique
    private int chunking$lastBx;
    @Unique
    private int chunking$lastBy;
    @Unique
    private int chunking$lastBz;
    @Unique
    private int chunking$lastLightAge;
    @Unique
    private int chunking$cachedLight;

    @Inject(method = "getLightCoords", at = @At("HEAD"), cancellable = true)
    private void chunking$cachedLightCoords(float partialTick, CallbackInfoReturnable<Integer> cir) {
        if (!ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            return;
        }
        int bx = Mth.floor(this.x);
        int by = Mth.floor(this.y);
        int bz = Mth.floor(this.z);
        int curAge = this.age;
        if (this.chunking$hasCachedLight
                && bx == this.chunking$lastBx
                && by == this.chunking$lastBy
                && bz == this.chunking$lastBz
                && curAge >= this.chunking$lastLightAge
                && (curAge - this.chunking$lastLightAge) < 4) {
            cir.setReturnValue(this.chunking$cachedLight);
            return;
        }
        BlockPos.MutableBlockPos pos = CHUNKING$LIGHT_POS_TL.get().set(bx, by, bz);
        int light = this.level.hasChunkAt(pos)
                ? LightCoordsUtil.getLightCoords(this.level, pos)
                : CHUNKING$FULL_BLOCK_LIGHT;
        this.chunking$lastBx = bx;
        this.chunking$lastBy = by;
        this.chunking$lastBz = bz;
        this.chunking$lastLightAge = curAge;
        this.chunking$cachedLight = light;
        this.chunking$hasCachedLight = true;
        cir.setReturnValue(light);
    }
}
