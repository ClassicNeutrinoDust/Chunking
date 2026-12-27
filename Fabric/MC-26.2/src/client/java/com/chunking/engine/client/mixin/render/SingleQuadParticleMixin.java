package com.chunking.engine.client.mixin.render;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.client.mixin.accessor.ParticlePositionAccessor;
import com.chunking.engine.scheduler.FrameGuard;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// Reuses a thread-local Quaternionf in SingleQuadParticle.extract to eliminate one heap allocation per
// visible particle per frame.
@Mixin(SingleQuadParticle.class)
public abstract class SingleQuadParticleMixin {
    @Unique
    private static final ThreadLocal<Quaternionf> CHUNKING$QUAT_TL =
            ThreadLocal.withInitial(Quaternionf::new);
    @Unique
    private static final Quaternionf CHUNKING$RENDER_QUAT = new Quaternionf();
    @Unique
    private static volatile Thread chunking$renderThread;

    @Inject(method = "extract", at = @At("HEAD"), cancellable = true)
    private void chunking$cullFarOrBehindParticlesOnIgpu(
            QuadParticleRenderState state,
            Camera camera,
            float partialTick,
            CallbackInfo ci
    ) {
        if (!ModConfig.CLIENT_FPS_OPTIMIZATIONS
                || !FrameGuard.get().isIntegratedGpu()
                || camera == null
                || com.chunking.engine.client.ClientRuntime.isIrisShadowPass()) {
            return;
        }
        ParticlePositionAccessor p = (ParticlePositionAccessor) this;
        Vec3 cam = camera.position();
        double dx = p.chunking$x() - cam.x;
        double dy = p.chunking$y() - cam.y;
        double dz = p.chunking$z() - cam.z;
        double distSq = dx * dx + dy * dy + dz * dz;
        if (distSq > 4096.0D) {
            ci.cancel();
            return;
        }
        if (distSq > 16.0D) {
            Vector3fc fwd = camera.forwardVector();
            double dot = dx * fwd.x() + dy * fwd.y() + dz * fwd.z();
            if (dot < 0.0D && (dot * dot) > (0.0625D * distSq)) {
                ci.cancel();
            }
        }
    }

    @com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(
            method = "extract",
            at = @At(value = "NEW", target = "org/joml/Quaternionf")
    )
    private Quaternionf chunking$reuseQuaternion(
            com.llamalad7.mixinextras.injector.wrapoperation.Operation<Quaternionf> original
    ) {
        if (ModConfig.CLIENT_FPS_OPTIMIZATIONS) {
            Thread cur = Thread.currentThread();
            Thread rt = chunking$renderThread;
            if (cur == rt) {
                return CHUNKING$RENDER_QUAT.identity();
            }
            if (rt == null) {
                net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
                if (mc != null && mc.isSameThread()) {
                    chunking$renderThread = cur;
                    return CHUNKING$RENDER_QUAT.identity();
                }
            }
            return CHUNKING$QUAT_TL.get().identity();
        }
        return original.call();
    }
}
